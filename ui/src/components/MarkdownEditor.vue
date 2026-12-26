<template>
  <div
    class="markdown-editor-wrapper"
    :class="{
      'preview-only': viewMode === 'preview',
      'md-code-no-lines': !codeSettings.lineNumbers,
    }"
    :data-code-block-style="codeSettings.style"
    :style="{ '--md-code-font-size': codeSettings.fontSize }"
    ref="wrapperRef"
  >
    <!-- 始终使用同一个 ByteMD 实例（分屏）。预览模式通过 CSS 隐藏编辑区，
         切换零重建、零重新解析，不会出现切换卡顿。 -->
    <Editor
      class="md-bytemd"
      :value="innerValue"
      :plugins="plugins"
      mode="split"
      :preview-debounce="400"
      :locale="zhHans"
      :upload-images="uploadImages"
      @change="onChange"
    />
  </div>
</template>

<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from "vue";
import { Editor } from "@bytemd/vue-next";
import gfm from "@bytemd/plugin-gfm";
import highlight from "@bytemd/plugin-highlight";
import math from "@bytemd/plugin-math";
import mermaidPluginFactory from "@bytemd/plugin-mermaid";
import mermaidDiagram from "mermaid";
import type { BytemdPlugin } from "bytemd";
import javaGrammar from "highlight.js/lib/languages/java.js";
import zhHans from "bytemd/locales/zh_Hans.json";
import { axiosInstance, consoleApiClient } from "@halo-dev/api-client";

import "bytemd/dist/index.css";
import "github-markdown-css/github-markdown.css";
import "katex/dist/katex.min.css";

const API_PREFIX = "/apis/console.api.minidocs.halo.run/v1alpha1";
const THEME_LINK_ID = "minidocs-hljs-theme";

// 直接收录 highlight.js 当前版本自带的顶层主题，升级依赖后自动同步
const themeModules = import.meta.glob<string>(
  [
    "../../node_modules/highlight.js/styles/*.css",
    "!../../node_modules/highlight.js/styles/*.min.css",
  ],
  { query: "?url", import: "default", eager: true }
);

const THEME_URLS: Record<string, string> = {};

for (const [path, url] of Object.entries(themeModules)) {
  const file = path.split("/").pop();
  if (file) {
    THEME_URLS[file.replace(/\.css$/, "")] = url;
  }
}

const props = withDefaults(
  defineProps<{
    content?: string;
    // 初始/当前视图模型：edit=分屏实时预览，preview=只读预览
    model?: "edit" | "preview";
  }>(),
  {
    content: "",
    model: "edit",
  }
);

const emit = defineEmits<{
  (e: "update:content", value: string): void;
}>();

const wrapperRef = ref<HTMLElement | null>(null);

const codeSettings = reactive({
  theme: "github",
  themeDark: "github-dark",
  style: "mac",
  fontSize: "0.9em",
  lineNumbers: true,
});

const darkModeMedia = window.matchMedia?.("(prefers-color-scheme: dark)");

/**
 * 是否处于深色模式：
 * 优先跟随 Halo 控制台的显式标记（html.dark / data-theme="dark"），
 * 控制台没有标记时再回退到系统偏好，避免“控制台深色、代码块仍亮色”。
 */
function isDarkActive() {
  const root = document.documentElement;
  const attrTheme = root.getAttribute("data-theme");
  if (root.classList.contains("dark") || attrTheme === "dark") return true;
  if (root.classList.contains("light") || attrTheme === "light") return false;
  return !!darkModeMedia?.matches;
}

function activeCodeTheme() {
  return isDarkActive() ? codeSettings.themeDark : codeSettings.theme;
}

let themeObserver: MutationObserver | null = null;

/**
 * 扩展 Java 语法着色：highlight.js 自带的 Java grammar 不会给类名与方法调用上色，
 * 像 list.stream().filter(...) 这种方法链看起来就像"没有高亮"。
 * 这里在原有 grammar 末尾追加两条规则（放在末尾避免抢占字符串/注释的匹配）。
 */
function extendJavaGrammar(language: (hljs: any) => any) {
  return (hljs: any) => {
    const definition = language(hljs);
    definition.contains = [
      ...(definition.contains || []),
      { className: "type", begin: /\b[A-Z][A-Za-z0-9_$]*\b/ },
      {
        className: "title.function.invoke",
        begin: /\.[a-zA-Z_$][\w$]*(?=\s*\()/,
      },
    ];
    return definition;
  };
}

// ByteMD 官方 mermaid 插件自带 mermaid 10.9.8，且对多个代码块并发渲染，
// 并发时 mermaid 全局状态会互相污染，偶发地报 “Syntax error in text”。
// 这里保留插件的工具栏能力，但改用项目内的 mermaid 11 串行渲染，避免误报。
let mermaidQueue: Promise<void> = Promise.resolve();
let mermaidSeq = 0;

// 串行排队渲染，避免同一时刻多个 mermaid 实例争用全局配置；
// 每次渲染前按当前控制台深浅模式初始化，主题切换后重渲染即可跟随。
function enqueueMermaidRender(container: HTMLElement, source: string) {
  mermaidQueue = mermaidQueue.then(async () => {
    try {
      mermaidDiagram.initialize({
        startOnLoad: false,
        theme: isDarkActive() ? "dark" : "default",
      });
      const { svg } = await mermaidDiagram.render(
        `bytemd-mermaid-${Date.now()}-${++mermaidSeq}`,
        source
      );
      container.innerHTML = svg;
    } catch (err) {
      console.error("Mermaid 渲染失败", err);
    }
  });
}

function rerenderMermaid() {
  const containers = wrapperRef.value?.querySelectorAll<HTMLElement>(
    ".bytemd-mermaid[data-mermaid-source]"
  );
  containers?.forEach((container) => {
    enqueueMermaidRender(container, container.dataset.mermaidSource || "");
  });
}

function createMermaidPlugin(): BytemdPlugin {
  const base = mermaidPluginFactory();
  return {
    ...base,
    viewerEffect({ markdownBody }: { markdownBody: HTMLElement }) {
      const codes = markdownBody.querySelectorAll<HTMLElement>(
        "pre > code.language-mermaid"
      );
      if (!codes.length) return;
      codes.forEach((code) => {
        const pre = code.parentElement;
        if (!pre) return;
        const source = code.textContent || "";
        const container = document.createElement("div");
        container.className = "bytemd-mermaid";
        container.style.lineHeight = "initial";
        container.dataset.mermaidSource = source;
        pre.replaceWith(container);
        enqueueMermaidRender(container, source);
      });
    },
  };
}

function fallbackCopy(text: string) {
  const textarea = document.createElement("textarea");
  textarea.value = text;
  textarea.style.position = "fixed";
  textarea.style.opacity = "0";
  document.body.appendChild(textarea);
  textarea.select();
  let ok = false;
  try {
    ok = document.execCommand("copy");
  } catch {
    ok = false;
  }
  textarea.remove();
  return ok;
}

async function copyCode(text: string, button: HTMLButtonElement) {
  let ok = false;
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      ok = true;
    } else {
      ok = fallbackCopy(text);
    }
  } catch {
    ok = fallbackCopy(text);
  }
  button.textContent = ok ? "已复制" : "复制失败";
  window.setTimeout(() => {
    button.textContent = "复制";
  }, 1500);
}

let refreshCodeBlocks: (() => void) | null = null;

// 给代码块补上标题栏、语言标签、复制按钮与行号；highlight.js 主题本身只负责 token 配色
function createCodeBlockPlugin(): BytemdPlugin {
  function decorate(markdownBody: HTMLElement) {
    if (codeSettings.style === "none") return;
    markdownBody.querySelectorAll<HTMLPreElement>("pre").forEach((pre) => {
      if (pre.dataset.mdDecorated === "true") return;
      const code = pre.querySelector<HTMLElement>("code");
      if (!code) return;
      const langClass = Array.from(code.classList).find((name) =>
        name.startsWith("language-")
      );
      const lang = langClass ? langClass.slice("language-".length) : "text";
      const source = code.textContent || "";
      const lineCount = source.replace(/\n$/, "").split("\n").length || 1;

      const wrapper = document.createElement("div");
      wrapper.className = "md-code-block";

      const header = document.createElement("div");
      header.className = "md-code-header";
      const dots = document.createElement("span");
      dots.className = "md-code-dots";
      dots.setAttribute("aria-hidden", "true");
      for (let i = 0; i < 3; i++) {
        dots.appendChild(document.createElement("i"));
      }
      const label = document.createElement("span");
      label.className = "md-code-lang";
      label.textContent = lang;
      const copy = document.createElement("button");
      copy.type = "button";
      copy.className = "md-code-copy";
      copy.textContent = "复制";
      copy.setAttribute("aria-label", `复制 ${lang} 代码`);
      copy.addEventListener("click", () => copyCode(source, copy));
      header.append(dots, label, copy);

      const body = document.createElement("div");
      body.className = "md-code-body";
      const lines = document.createElement("div");
      lines.className = "md-code-lines";
      lines.setAttribute("aria-hidden", "true");
      lines.textContent = Array.from({ length: lineCount }, (_, i) =>
        String(i + 1)
      ).join("\n");

      // 注意顺序：先把 wrapper 插进文档，再把 pre 移进 body。
      // 反过来会让 pre 先脱离文档，replaceWith 时 wrapper 又已是 pre 的祖先，
      // 会抛 HierarchyRequestError，导致整个代码块从页面上消失。
      const parent = pre.parentNode;
      if (!parent) return;
      parent.insertBefore(wrapper, pre);
      body.append(lines, pre);
      wrapper.append(header, body);
      pre.dataset.mdDecorated = "true";
    });
  }

  refreshCodeBlocks = () => {
    const body = wrapperRef.value?.querySelector<HTMLElement>(".markdown-body");
    if (body) decorate(body);
  };

  return {
    viewerEffect({ markdownBody }) {
      decorate(markdownBody as HTMLElement);
    },
  };
}

// ByteMD 渲染能力：GFM（表格/任务列表/删除线）、代码高亮、KaTeX 公式、mermaid、代码块装饰
const plugins = [
  gfm(),
  highlight({
    init: (hljs) => {
      hljs.registerLanguage("java", extendJavaGrammar(javaGrammar));
      // 限制自动识别候选语言，避免未标注语言的 Java 代码被误判为 dart 等
      hljs.configure({
        languages: [
          "java",
          "bash",
          "json",
          "javascript",
          "typescript",
          "xml",
          "sql",
          "python",
          "yaml",
        ],
      });
    },
  }),
  math(),
  createMermaidPlugin(),
  createCodeBlockPlugin(),
];

const innerValue = ref(props.content || "");
const viewMode = ref<"edit" | "preview">(props.model);

watch(
  () => props.content,
  (val) => {
    if ((val || "") !== innerValue.value) {
      innerValue.value = val || "";
    }
  }
);

watch(
  () => props.model,
  (mode) => {
    viewMode.value = mode;
  }
);

// 编辑区曾以 display:none 隐藏（预览模式），恢复显示时 CodeMirror 不会自动重算尺寸，
// 会出现左侧整片空白。这里强制 refresh 一次，并广播 resize 让内部布局重新计算。
watch(viewMode, async (mode) => {
  await nextTick();
  if (mode !== "edit") {
    return;
  }
  requestAnimationFrame(() => {
    const cmEl = wrapperRef.value?.querySelector<HTMLElement>(".CodeMirror");
    (cmEl as any)?.CodeMirror?.refresh?.();
    window.dispatchEvent(new Event("resize"));
  });
});

function onChange(value: string) {
  innerValue.value = value;
  emit("update:content", value);
}

/**
 * 图片上传：走 Halo 控制台附件接口，返回 ByteMD 需要的 { url } 数组。
 */
async function uploadImages(files: File[]): Promise<{ url: string }[]> {
  const results: { url: string }[] = [];
  for (const file of files) {
    try {
      const { data } = await consoleApiClient.storage.attachment.uploadAttachmentForConsole({
        file,
      });
      const url = data.status?.permalink;
      if (url) {
        results.push({ url });
      }
    } catch (e) {
      console.error("图片上传失败", e);
    }
  }
  return results;
}

function getContent() {
  return innerValue.value;
}

function setContent(content: string) {
  innerValue.value = content || "";
}

/** 取预览区当前渲染出的 HTML（仅供兼容旧调用） */
function getHtml() {
  const body = wrapperRef.value?.querySelector(".markdown-body");
  return body ? body.innerHTML : "";
}

function scrollToTop() {
  const root = wrapperRef.value;
  if (!root) {
    return;
  }
  const candidates = [
    root.querySelector<HTMLElement>(".CodeMirror-scroll"),
    root.querySelector<HTMLElement>(".bytemd-preview"),
    root.querySelector<HTMLElement>(".bytemd-body"),
    root.querySelector<HTMLElement>(".md-bytemd-viewer"),
  ];
  for (const el of candidates) {
    if (el && el.scrollHeight > el.clientHeight) {
      el.scrollTop = 0;
      break;
    }
  }
}

function switchToPreview() {
  viewMode.value = "preview";
}

function switchToEdit() {
  viewMode.value = "edit";
}

let disposed = false;

/** 从当前主题样式里读取代码块背景/前景色，避免被 github-markdown.css 的固定浅色覆盖 */
function syncHighlightThemeVars() {
  if (disposed) return;
  const probe = document.createElement("code");
  probe.className = "hljs";
  probe.style.position = "absolute";
  probe.style.visibility = "hidden";
  document.body.appendChild(probe);
  try {
    const style = window.getComputedStyle(probe);
    const root = wrapperRef.value;
    if (root) {
      const rootStyle = window.getComputedStyle(root);
      root.style.setProperty(
        "--md-code-bg",
        style.backgroundColor || rootStyle.getPropertyValue("--md-surface") || "#ffffff"
      );
      root.style.setProperty(
        "--md-code-color",
        style.color || rootStyle.getPropertyValue("--md-fg") || "#24292e"
      );
    }
  } finally {
    probe.remove();
  }
}

function applyHighlightTheme(theme?: string) {
  let link = document.getElementById(THEME_LINK_ID) as HTMLLinkElement | null;
  if (!link) {
    link = document.createElement("link");
    link.id = THEME_LINK_ID;
    link.rel = "stylesheet";
    link.onload = syncHighlightThemeVars;
    document.head.appendChild(link);
  }
  const href = THEME_URLS[theme || "github"] || THEME_URLS.github;
  if (link.getAttribute("href") !== href) {
    link.setAttribute("href", href);
  } else {
    syncHighlightThemeVars();
  }
}

function handleDarkModeChange() {
  if (!disposed) {
    applyHighlightTheme(activeCodeTheme());
    rerenderMermaid();
  }
}

async function loadEditorSettings() {
  try {
    const { data } = await axiosInstance.get(`${API_PREFIX}/knowledgebases/settings`);
    if (disposed) return;
    if (data?.codeBlockTheme) codeSettings.theme = data.codeBlockTheme;
    if (data?.codeBlockThemeDark) codeSettings.themeDark = data.codeBlockThemeDark;
    if (data?.codeBlockStyle) codeSettings.style = data.codeBlockStyle;
    if (data?.codeBlockFontSize) codeSettings.fontSize = data.codeBlockFontSize;
    if (typeof data?.codeBlockLineNumbers === "boolean") {
      codeSettings.lineNumbers = data.codeBlockLineNumbers;
    }
    applyHighlightTheme(activeCodeTheme());
    refreshCodeBlocks?.();
  } catch {
    // 读取失败时保持默认配置
  }
}

onMounted(() => {
  applyHighlightTheme(activeCodeTheme());
  darkModeMedia?.addEventListener?.("change", handleDarkModeChange);
  // Halo 控制台切换深色模式只会改 html 的 class/data-theme，不会触发 media change
  themeObserver = new MutationObserver(handleDarkModeChange);
  themeObserver.observe(document.documentElement, {
    attributes: true,
    attributeFilter: ["class", "data-theme"],
  });
  void loadEditorSettings();
});

onBeforeUnmount(() => {
  disposed = true;
  themeObserver?.disconnect();
  themeObserver = null;
  darkModeMedia?.removeEventListener?.("change", handleDarkModeChange);
  document.getElementById(THEME_LINK_ID)?.remove();
});

defineExpose({
  getContent,
  getHtml,
  setContent,
  scrollToTop,
  switchToPreview,
  switchToEdit,
});
</script>

<style scoped>
.markdown-editor-wrapper {
  --md-code-bg: var(--md-surface);
  --md-code-color: var(--md-fg);
  --md-code-font-size: 0.9em;
  --md-code-line-height: 1.7;
  position: relative;
  flex: 1 1 auto;
  min-height: 0;
  overflow: hidden;
  background: var(--md-surface);
}

/* ByteMD 的高度链是固定高度式的：
   .bytemd-body{height:calc(100% - 58px)}、.bytemd-editor/.bytemd-preview{height:100%}。
   因此 .bytemd 必须有一个确定高度，否则整条链会按内容高度展开、滚动失效。
   这里用绝对定位把 .bytemd 钉满 wrapper，不去改动 body 的高度规则。 */
.markdown-editor-wrapper :deep(.bytemd) {
  position: absolute;
  inset: 0;
  height: auto;
  border: none;
}

/* ByteMD 全屏模式：上面的绝对定位优先级更高，会把固定定位覆盖掉，
   这里显式恢复铺满视口的固定定位 */
.markdown-editor-wrapper :deep(.bytemd.bytemd-fullscreen) {
  position: fixed;
  inset: 0;
  height: 100vh;
  z-index: 1000;
  border: none;
  background: var(--md-surface);
}

.markdown-editor-wrapper :deep(.bytemd-toolbar) {
  background: var(--md-surface-subtle);
  border-bottom-color: var(--md-border);
}

.markdown-editor-wrapper :deep(.bytemd-editor),
.markdown-editor-wrapper :deep(.bytemd-preview) {
  height: 100%;
  background: var(--md-surface);
}

.markdown-editor-wrapper :deep(.CodeMirror) {
  height: 100%;
  font-size: 14px;
  color: var(--md-fg);
  background: var(--md-surface);
}

/* ============ ByteMD / CodeMirror 跟随控制台深浅模式 ============ */
.markdown-editor-wrapper :deep(.bytemd) {
  color: var(--md-fg);
  background-color: var(--md-surface);
  border-color: var(--md-border);
}

.markdown-editor-wrapper :deep(.bytemd-toolbar-icon) {
  color: var(--md-fg-muted);
}

.markdown-editor-wrapper :deep(.bytemd-toolbar-icon:hover) {
  background-color: var(--md-surface-muted);
}

.markdown-editor-wrapper :deep(.bytemd-toolbar-icon-active),
.markdown-editor-wrapper :deep(.bytemd-toolbar-tab-active) {
  color: var(--md-info);
}

.markdown-editor-wrapper :deep(.bytemd-dropdown-title) {
  color: var(--md-fg-secondary);
  border-bottom-color: var(--md-border);
}

.markdown-editor-wrapper :deep(.bytemd-dropdown-item:hover) {
  background-color: var(--md-surface-muted);
}

.markdown-editor-wrapper :deep(.bytemd-sidebar) {
  border-left-color: var(--md-border);
}

.markdown-editor-wrapper :deep(.bytemd-sidebar-close:hover),
.markdown-editor-wrapper :deep(.bytemd-sidebar li:hover),
.markdown-editor-wrapper :deep(.bytemd-status-right span:hover) {
  color: var(--md-info);
}

.markdown-editor-wrapper :deep(.bytemd-toc-active) {
  color: var(--md-info);
  background-color: var(--md-surface-muted);
}

.markdown-editor-wrapper :deep(.bytemd-status) {
  color: var(--md-fg-muted);
  background: var(--md-surface-subtle);
  border-top-color: var(--md-border);
}

.markdown-editor-wrapper :deep(.bytemd-status-error) {
  color: var(--md-danger);
}

.markdown-editor-wrapper :deep(.bytemd-split .bytemd-preview) {
  border-left-color: var(--md-border);
}

.markdown-editor-wrapper :deep(.CodeMirror-gutters) {
  background-color: var(--md-surface-subtle);
  border-right-color: var(--md-border);
}

.markdown-editor-wrapper :deep(.CodeMirror-linenumber) {
  color: var(--md-fg-subtle);
}

.markdown-editor-wrapper :deep(.CodeMirror-cursor) {
  border-left-color: var(--md-fg);
}

.markdown-editor-wrapper :deep(.CodeMirror-selected) {
  background: var(--md-info-soft-hover);
}

.markdown-editor-wrapper :deep(.CodeMirror-focused .CodeMirror-selected) {
  background: color-mix(in srgb, var(--md-info) 26%, transparent);
}

.markdown-editor-wrapper :deep(.CodeMirror-activeline-background) {
  background: var(--md-surface-subtle);
}

.markdown-editor-wrapper :deep(.bytemd-editor .CodeMirror pre.CodeMirror-placeholder) {
  color: var(--md-fg-subtle);
}

.markdown-editor-wrapper :deep(.cm-s-default .cm-header),
.markdown-editor-wrapper :deep(.cm-s-default .cm-def),
.markdown-editor-wrapper :deep(.cm-s-default .cm-link),
.markdown-editor-wrapper :deep(.cm-s-default .cm-attribute),
.markdown-editor-wrapper :deep(.cm-s-default .cm-atom),
.markdown-editor-wrapper :deep(.cm-s-default .cm-variable-2),
.markdown-editor-wrapper :deep(.cm-s-default .cm-variable-3),
.markdown-editor-wrapper :deep(.cm-s-default .cm-type) {
  color: var(--md-info);
}

.markdown-editor-wrapper :deep(.cm-s-default .cm-quote),
.markdown-editor-wrapper :deep(.cm-s-default .cm-tag) {
  color: var(--md-success);
}

.markdown-editor-wrapper :deep(.cm-s-default .cm-keyword),
.markdown-editor-wrapper :deep(.cm-s-default .cm-builtin) {
  color: var(--md-purple);
}

.markdown-editor-wrapper :deep(.cm-s-default .cm-number) {
  color: var(--md-warning);
}

.markdown-editor-wrapper :deep(.cm-s-default .cm-string),
.markdown-editor-wrapper :deep(.cm-s-default .cm-string-2),
.markdown-editor-wrapper :deep(.cm-s-default .cm-error),
.markdown-editor-wrapper :deep(.cm-invalidchar) {
  color: var(--md-danger);
}

.markdown-editor-wrapper :deep(.cm-s-default .cm-comment) {
  color: var(--md-warning-ink);
}

.markdown-editor-wrapper :deep(.cm-s-default .cm-meta),
.markdown-editor-wrapper :deep(.cm-s-default .cm-qualifier),
.markdown-editor-wrapper :deep(.cm-s-default .cm-hr),
.markdown-editor-wrapper :deep(.cm-s-default .cm-url) {
  color: var(--md-fg-muted);
}

/* ============ 预览区排版（迁移自原 cherry 主题样式） ============ */
.markdown-editor-wrapper :deep(.markdown-body) {
  max-width: none;
  width: 100%;
  margin: 0;
  padding: 20px 26px 48px;
  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto,
    "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", "Helvetica Neue",
    Arial, sans-serif;
  font-size: 15px;
  line-height: 1.8;
  color: var(--md-fg-secondary);
  background: var(--md-surface);
  word-break: break-word;

  /* ---- 标题 ---- */
  h1,
  h2,
  h3,
  h4,
  h5,
  h6 {
    margin: 1em 0 0.8em;
    font-weight: 600;
    line-height: 1.4;
    color: var(--md-fg);
    position: relative;
  }
  h1 {
    font-size: 1.7em;
    padding-bottom: 0.45em;
    background-image: linear-gradient(
      90deg,
      color-mix(in srgb, var(--md-info) 60%, transparent),
      color-mix(in srgb, var(--md-info) 4%, transparent)
    );
    background-repeat: no-repeat;
    background-position: left bottom;
    background-size: 100% 2px;
  }
  h2 {
    font-size: 1.45em;
    padding-bottom: 0.4em;
    background-image: linear-gradient(
      90deg,
      color-mix(in srgb, var(--md-info) 45%, transparent) 0%,
      color-mix(in srgb, var(--md-info) 12%, transparent) 50%,
      transparent 100%
    );
    background-repeat: no-repeat;
    background-position: left bottom;
    background-size: 100% 1px;
  }
  h3 {
    font-size: 1.25em;
    color: var(--md-fg);
  }
  h4 {
    font-size: 1.1em;
  }
  h5 {
    font-size: 1em;
  }
  h6 {
    font-size: 0.9em;
    color: var(--md-fg-muted);
  }
  /* 标题装饰已改为底部的主题色渐变线，不再使用左侧竖条 */

  /* ---- 段落与间距 ---- */
  p {
    margin: 0.7em 0;
  }

  /* ---- 加粗：主题蓝 ---- */
  strong {
    font-weight: 700;
    color: var(--md-info);
  }

  /* ---- 链接 ---- */
  a {
    color: var(--md-info);
    text-decoration: none;
    border-bottom: 1px solid transparent;
    transition: color 0.15s, border-color 0.15s;
  }
  a:hover {
    color: var(--md-info-ink);
    border-bottom-color: currentColor;
  }

  /* ---- 行内代码 ---- */
  code:not(pre code) {
    padding: 2px 6px;
    border: none;
    border-radius: 4px;
    background: var(--md-surface-muted);
    color: var(--md-danger-ink);
    font-family: "SFMono-Regular", Consolas, "Liberation Mono", Menlo, monospace;
    font-size: 0.88em;
  }

  /* ---- 代码块：背景色由当前 highlight.js 主题提供 ---- */
  pre {
    margin: 1em 0;
    padding: 0;
    background: var(--md-code-bg);
    border-radius: 8px;
    overflow: auto;
    font-size: var(--md-code-font-size);
    line-height: var(--md-code-line-height);
  }
  pre code {
    display: block;
    padding: 14px 16px;
    background: var(--md-code-bg);
    color: var(--md-code-color);
    border-radius: inherit;
    font-family: "SFMono-Regular", Consolas, "Liberation Mono", Menlo, monospace;
    font-size: inherit;
  }

  /* ---- 代码块窗口装饰 ---- */
  .md-code-block {
    margin: 1em 0;
    border: 1px solid rgba(127, 127, 127, 0.28);
    border-radius: 8px;
    overflow: hidden;
    background: var(--md-code-bg);
    color: var(--md-code-color);
    font-size: var(--md-code-font-size);
    line-height: var(--md-code-line-height);
  }
  .md-code-header {
    display: flex;
    align-items: center;
    gap: 10px;
    height: 32px;
    padding: 0 10px;
    background: rgba(0, 0, 0, 0.06);
    border-bottom: 1px solid rgba(127, 127, 127, 0.18);
  }
  .md-code-dots {
    display: inline-flex;
    gap: 6px;
    flex: 0 0 auto;
  }
  .md-code-dots i {
    width: 10px;
    height: 10px;
    border-radius: 50%;
  }
  .md-code-dots i:nth-child(1) {
    background: #ff5f57;
  }
  .md-code-dots i:nth-child(2) {
    background: #febc2e;
  }
  .md-code-dots i:nth-child(3) {
    background: #28c840;
  }
  .md-code-lang {
    flex: 1 1 auto;
    min-width: 0;
    overflow: hidden;
    text-align: right;
    text-overflow: ellipsis;
    white-space: nowrap;
    font-size: 0.85em;
    opacity: 0.65;
  }
  .md-code-copy {
    flex: 0 0 auto;
    white-space: nowrap;
    padding: 2px 8px;
    font: inherit;
    font-size: 0.85em;
    color: inherit;
    background: transparent;
    border: 1px solid rgba(127, 127, 127, 0.4);
    border-radius: 4px;
    cursor: pointer;
    opacity: 0.8;
    transition: opacity 0.15s ease, background 0.15s ease;
  }
  .md-code-copy:hover {
    opacity: 1;
    background: rgba(127, 127, 127, 0.14);
  }
  .md-code-body {
    display: flex;
    align-items: stretch;
  }
  .md-code-lines {
    flex: 0 0 auto;
    padding: 14px 10px 14px 12px;
    text-align: right;
    white-space: pre;
    user-select: none;
    opacity: 0.45;
    border-right: 1px solid rgba(127, 127, 127, 0.18);
  }
  .md-code-body pre {
    flex: 1 1 auto;
    min-width: 0;
    margin: 0;
    border-radius: 0;
    background: transparent;
  }
  .md-code-body pre code {
    padding: 14px 16px;
    background: transparent;
    color: inherit;
    border-radius: 0;
  }

  /* ---- 引用 ---- */
  blockquote {
    margin: 1em 0;
    padding: 10px 16px;
    border-left: 4px solid var(--md-info);
    border-radius: 8px;
    background: var(--md-info-soft);
    color: var(--md-fg-muted);
  }
  blockquote p {
    margin: 0.4em 0;
  }

  /* ---- 删除线 / 键盘按键 ---- */
  del {
    color: var(--md-fg-muted);
  }
  kbd {
    padding: 0.15em 0.4em;
    font-size: 0.85em;
    color: var(--md-fg);
    background: var(--md-surface-muted);
    border: 1px solid var(--md-border-strong);
    border-radius: 4px;
    box-shadow: inset 0 -1px 0 var(--md-border-strong);
  }

  /* ---- 列表 ---- */
  ul,
  ol {
    margin: 0.6em 0;
    padding-left: 1.6em;
  }
  li {
    margin: 0.3em 0;
  }
  ul > li::marker {
    color: var(--md-info);
  }
  ol > li::marker {
    color: var(--md-info);
    font-weight: 600;
  }
  /* 任务清单 */
  input[type="checkbox"] {
    margin-right: 6px;
    accent-color: var(--md-info);
  }

  /* ---- 表格 ----
     github-markdown-css 默认是 display:block + width:max-content（按内容宽度、超宽才横向滚动），
     这里显式改回 display:table 并撑满容器宽度。 */
  table {
    display: table;
    width: 100%;
    max-width: 100%;
    table-layout: auto;
    margin: 1em 0;
    font-size: 0.95em;
    border-collapse: separate;
    border-spacing: 0;
    border: 1px solid var(--md-border);
    border-radius: 8px;
    overflow: hidden;
  }
  th,
  td {
    padding: 8px 12px;
    border-bottom: 1px solid var(--md-border);
    border-right: 1px solid var(--md-border);
    text-align: left;
  }
  th:last-child,
  td:last-child {
    border-right: none;
  }
  tbody tr:last-child td {
    border-bottom: none;
  }
  th {
    background: var(--md-surface-muted);
    font-weight: 600;
    color: var(--md-fg);
  }
  tbody tr:nth-child(even) {
    background: var(--md-surface-subtle);
  }
  tbody tr:hover {
    background: var(--md-info-soft);
  }

  /* ---- 图片 ---- */
  img {
    max-width: 100%;
    height: auto;
    border-radius: 6px;
    display: block;
    margin: 0.8em auto;
    box-shadow: 0 2px 8px rgba(31, 45, 61, 0.08);
  }

  /* ---- 分隔线 ---- */
  hr {
    margin: 1.6em 0;
    border: none;
    height: 1px;
    background: linear-gradient(90deg, transparent, var(--md-border), transparent);
  }

  /* ---- mermaid 图 ---- */
  .mermaid,
  .bytemd-mermaid {
    margin: 1em auto;
    text-align: center;
  }
  .mermaid svg,
  .bytemd-mermaid svg {
    max-width: 100%;
    height: auto;
  }

  /* ---- 公式（KaTeX）---- */
  .katex-display {
    margin: 1em 0;
    overflow-x: auto;
    overflow-y: hidden;
  }
}

/* 简洁风格：隐藏 Mac 窗口圆点；无装饰风格：回到纯代码块 */
.markdown-editor-wrapper[data-code-block-style="simple"] :deep(.md-code-dots),
.markdown-editor-wrapper[data-code-block-style="none"] :deep(.md-code-header),
.markdown-editor-wrapper[data-code-block-style="none"] :deep(.md-code-lines),
.markdown-editor-wrapper.md-code-no-lines :deep(.md-code-lines) {
  display: none;
}

.markdown-editor-wrapper[data-code-block-style="none"] :deep(.md-code-block) {
  margin: 1em 0;
  border: none;
  border-radius: 0;
  background: transparent;
}

/* 预览模式：隐藏工具栏与状态栏，body 占满容器，滚动交给 .bytemd-preview 自身 */
.markdown-editor-wrapper.preview-only :deep(.bytemd-toolbar),
.markdown-editor-wrapper.preview-only :deep(.bytemd-status) {
  display: none !important;
}

.markdown-editor-wrapper.preview-only :deep(.bytemd-editor) {
  display: none !important;
}

.markdown-editor-wrapper.preview-only :deep(.bytemd-body) {
  height: 100% !important;
  overflow: hidden;
}

.markdown-editor-wrapper.preview-only :deep(.bytemd-preview) {
  width: 100% !important;
  height: 100% !important;
  overflow: auto;
  border-left: none !important;
}

.markdown-editor-wrapper.preview-only :deep(.markdown-body) {
  max-width: none;
  width: 100%;
  margin: 0;
  padding: 28px 32px 56px;
}
</style>
