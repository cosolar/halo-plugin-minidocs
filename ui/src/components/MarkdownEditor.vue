<template>
  <div
    class="markdown-editor-wrapper"
    :class="{ 'preview-only': viewMode === 'preview' }"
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
import { nextTick, ref, watch } from "vue";
import { Editor } from "@bytemd/vue-next";
import gfm from "@bytemd/plugin-gfm";
import highlight from "@bytemd/plugin-highlight";
import math from "@bytemd/plugin-math";
import mermaidPluginFactory from "@bytemd/plugin-mermaid";
import mermaidDiagram from "mermaid";
import type { BytemdPlugin } from "bytemd";
import javaGrammar from "highlight.js/lib/languages/java.js";
import zhHans from "bytemd/locales/zh_Hans.json";
import { consoleApiClient } from "@halo-dev/api-client";

import "bytemd/dist/index.css";
import "github-markdown-css/github-markdown.css";
import "katex/dist/katex.min.css";
import "highlight.js/styles/github.css";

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
let mermaidReady = false;
let mermaidQueue: Promise<void> = Promise.resolve();
let mermaidSeq = 0;

function createMermaidPlugin(): BytemdPlugin {
  const base = mermaidPluginFactory();
  return {
    ...base,
    viewerEffect({ markdownBody }: { markdownBody: HTMLElement }) {
      const codes = markdownBody.querySelectorAll<HTMLElement>(
        "pre > code.language-mermaid"
      );
      if (!codes.length) return;
      if (!mermaidReady) {
        mermaidDiagram.initialize({ startOnLoad: false, theme: "default" });
        mermaidReady = true;
      }
      codes.forEach((code) => {
        const pre = code.parentElement;
        if (!pre) return;
        const source = code.textContent || "";
        const container = document.createElement("div");
        container.className = "bytemd-mermaid";
        container.style.lineHeight = "initial";
        pre.replaceWith(container);
        // 串行排队渲染，避免同一时刻多个 mermaid 实例争用全局配置
        mermaidQueue = mermaidQueue.then(async () => {
          try {
            const { svg } = await mermaidDiagram.render(
              `bytemd-mermaid-${Date.now()}-${++mermaidSeq}`,
              source
            );
            container.innerHTML = svg;
          } catch (err) {
            console.error("Mermaid 渲染失败", err);
          }
        });
      });
    },
  };
}

// ByteMD 渲染能力：GFM（表格/任务列表/删除线）、代码高亮、KaTeX 公式、mermaid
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
  position: relative;
  flex: 1 1 auto;
  min-height: 0;
  overflow: hidden;
  background: #ffffff;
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
  background: #ffffff;
}

.markdown-editor-wrapper :deep(.bytemd-toolbar) {
  background: #fafbfc;
}

.markdown-editor-wrapper :deep(.bytemd-editor),
.markdown-editor-wrapper :deep(.bytemd-preview) {
  height: 100%;
}

.markdown-editor-wrapper :deep(.CodeMirror) {
  height: 100%;
  font-size: 14px;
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
  color: #2c3e50;
  background: #ffffff;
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
    color: #1f2d3d;
    position: relative;
  }
  h1 {
    font-size: 1.7em;
    padding-bottom: 0.45em;
    background-image: linear-gradient(
      90deg,
      rgba(76, 141, 255, 0.6),
      rgba(76, 141, 255, 0.04)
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
      rgba(76, 141, 255, 0.45) 0%,
      rgba(76, 141, 255, 0.12) 50%,
      rgba(76, 141, 255, 0) 100%
    );
    background-repeat: no-repeat;
    background-position: left bottom;
    background-size: 100% 1px;
  }
  h3 {
    font-size: 1.25em;
    color: #1a2b3c;
  }
  h4 {
    font-size: 1.1em;
  }
  h5 {
    font-size: 1em;
  }
  h6 {
    font-size: 0.9em;
    color: #5a6b7f;
  }
  /* 标题装饰已改为底部的主题色渐变线，不再使用左侧竖条 */

  /* ---- 段落与间距 ---- */
  p {
    margin: 0.7em 0;
  }

  /* ---- 加粗：主题蓝 ---- */
  strong {
    font-weight: 700;
    color: #2f6fed;
  }

  /* ---- 链接 ---- */
  a {
    color: #2f6fed;
    text-decoration: none;
    border-bottom: 1px solid transparent;
    transition: color 0.15s, border-color 0.15s;
  }
  a:hover {
    color: #1d4ed8;
    border-bottom-color: currentColor;
  }

  /* ---- 行内代码 ---- */
  code:not(pre code) {
    padding: 2px 6px;
    border: none;
    border-radius: 4px;
    background: #f0f4fa;
    color: #d6336c;
    font-family: "SFMono-Regular", Consolas, "Liberation Mono", Menlo, monospace;
    font-size: 0.88em;
  }

  /* ---- 代码块 ---- */
  pre {
    margin: 1em 0;
    padding: 14px 16px;
    border-radius: 8px;
    overflow: auto;
    font-size: 13px;
    line-height: 1.7;
  }
  pre code {
    display: block;
    padding: 0;
    background: transparent;
    font-family: "SFMono-Regular", Consolas, "Liberation Mono", Menlo, monospace;
    font-size: inherit;
  }

  /* ---- 引用 ---- */
  blockquote {
    margin: 1em 0;
    padding: 10px 16px;
    border-left: 4px solid #4c8dff;
    border-radius: 8px;
    background: #f5f8ff;
    color: #576a82;
  }
  blockquote p {
    margin: 0.4em 0;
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
    color: #4c8dff;
  }
  ol > li::marker {
    color: #4c8dff;
    font-weight: 600;
  }
  /* 任务清单 */
  input[type="checkbox"] {
    margin-right: 6px;
    accent-color: #4c8dff;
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
    border: 1px solid #e3e8ef;
    border-radius: 8px;
    overflow: hidden;
  }
  th,
  td {
    padding: 8px 12px;
    border-bottom: 1px solid #e3e8ef;
    border-right: 1px solid #e3e8ef;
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
    background: #f3f6fb;
    font-weight: 600;
    color: #1f2d3d;
  }
  tbody tr:nth-child(even) {
    background: #fafbfd;
  }
  tbody tr:hover {
    background: #f0f6ff;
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
    background: linear-gradient(90deg, transparent, #d7dee8, transparent);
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

/* Java 代码配色微调：类名用青蓝、方法名用紫色，比默认的红色更协调 */
.markdown-editor-wrapper :deep(.markdown-body .hljs-type) {
  color: #0f6fa8;
}

.markdown-editor-wrapper :deep(.markdown-body .hljs-title.function_) {
  color: #7c3aed;
}
</style>
