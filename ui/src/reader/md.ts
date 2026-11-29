/**
 * 阅读页 Markdown 渲染管线（markdown-it）。
 *
 * 与编辑器（ByteMD）相互独立：阅读页只需要「Markdown 源码 → HTML」，
 * 因此使用体积更小的 markdown-it，并可在 Web Worker 中运行（不占用主线程）。
 *
 * 支持的增强：
 * - GFM 表格 / 删除线（markdown-it 内置）
 * - 标题锚点 id
 * - KaTeX 行内与块级公式
 * - prism 代码高亮
 * - mermaid 占位（真实 SVG 由主线程按需渲染）
 * - MyST grid 语法（:::{grid} / :::{grid-item-card} / :::{grid-item}）
 */
import MarkdownIt from "markdown-it";
import katex from "katex";

/** 渲染器版本：产物结构变化时必须递增，用于让前端缓存失效 */
export const RENDER_VERSION = "12";

type Token = any;
type MdInstance = InstanceType<typeof MarkdownIt>;

const LANG_ALIAS: Record<string, string> = {
  shell: "bash",
  sh: "bash",
  js: "javascript",
  py: "python",
  "c++": "cpp",
  cxx: "cpp",
  cs: "csharp",
  md: "markdown",
  yml: "yaml",
  html: "markup",
  htm: "markup",
  xml: "markup",
  svg: "markup",
  vue: "markup",
  ts: "typescript",
  docker: "docker",
  dockerfile: "docker",
  ps: "powershell",
  ps1: "powershell",
  powershell: "powershell",
};

let prism: any = null;

const PRISM_LANG_WAVES: Array<Array<() => Promise<any>>> = [
  [
    () => import("prismjs/components/prism-clike.js"),
    () => import("prismjs/components/prism-markup.js"),
    () => import("prismjs/components/prism-markup-templating.js"),
    () => import("prismjs/components/prism-css.js"),
    () => import("prismjs/components/prism-python.js"),
    () => import("prismjs/components/prism-bash.js"),
    () => import("prismjs/components/prism-shell-session.js"),
    () => import("prismjs/components/prism-sql.js"),
    () => import("prismjs/components/prism-json.js"),
    () => import("prismjs/components/prism-yaml.js"),
    () => import("prismjs/components/prism-go.js"),
    () => import("prismjs/components/prism-rust.js"),
    () => import("prismjs/components/prism-csharp.js"),
    () => import("prismjs/components/prism-docker.js"),
    () => import("prismjs/components/prism-powershell.js"),
    () => import("prismjs/components/prism-diff.js"),
    () => import("prismjs/components/prism-ini.js"),
    () => import("prismjs/components/prism-toml.js"),
    () => import("prismjs/components/prism-http.js"),
  ],
  [
    () => import("prismjs/components/prism-javascript.js"),
    () => import("prismjs/components/prism-java.js"),
    () => import("prismjs/components/prism-c.js"),
    () => import("prismjs/components/prism-ruby.js"),
    () => import("prismjs/components/prism-swift.js"),
    () => import("prismjs/components/prism-kotlin.js"),
    () => import("prismjs/components/prism-groovy.js"),
    () => import("prismjs/components/prism-markdown.js"),
    () => import("prismjs/components/prism-php.js"),
  ],
  [
    () => import("prismjs/components/prism-typescript.js"),
    () => import("prismjs/components/prism-cpp.js"),
    () => import("prismjs/components/prism-scala.js"),
  ],
];

/** 加载 prism 与常用语言（只在 Worker 初始化时执行一次） */
export async function ensurePrismLoaded(): Promise<any> {
  if (prism) {
    return prism;
  }
  const mod = await import("prismjs");
  const p = mod.default ?? mod;
  (self as any).Prism = p;
  prism = p;
  for (const wave of PRISM_LANG_WAVES) {
    await Promise.all(
      wave.map((loader) =>
        loader().catch((e) => {
          console.warn("prism 语言组件加载失败，该语言将按纯文本渲染", e);
        })
      )
    );
  }
  return p;
}

function escapeHtml(str: string): string {
  return str
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function highlight(code: string, lang: string): string {
  try {
    if (!prism) {
      return escapeHtml(code);
    }
    const name = LANG_ALIAS[lang] || lang;
    const grammar = prism.languages[name] || prism.languages[lang];
    if (!grammar) {
      return escapeHtml(code);
    }
    return prism.highlight(code, grammar, name);
  } catch (e) {
    return escapeHtml(code);
  }
}

/**
 * MyST grid 容器语法：`:::{grid} ...` / `:::{grid-item} ...` / `:::{grid-item-card} ...`
 * 用同长度冒号闭合，内部内容递归交给 markdown-it 渲染。
 */
function mystGridPlugin(md: MdInstance) {
  md.block.ruler.before("fence", "myst_grid", (state: any, startLine: number,
    endLine: number, silent: boolean) => {
    const start = state.bMarks[startLine] + state.tShift[startLine];
    const max = state.eMarks[startLine];
    const line = state.src.slice(start, max).trim();
    const m = /^(:{3,})\{(grid(?:-item(?:-card)?)?)\}(.*)$/.exec(line);
    if (!m) {
      return false;
    }
    if (silent) {
      return true;
    }
    const fence = m[1];
    const kind = m[2];
    const opts = m[3] || "";
    const openRe = new RegExp(`^:${fence.length},?\\{`);
    const closeRe = new RegExp(`^:${fence.length},?\\s*$`);
    let depth = 1;
    let nextLine = startLine + 1;
    for (; nextLine < endLine; nextLine++) {
      const s = state.bMarks[nextLine] + state.tShift[nextLine];
      const e = state.eMarks[nextLine];
      const t = state.src.slice(s, e).trim();
      if (openRe.test(t)) {
        depth++;
      } else if (closeRe.test(t)) {
        depth--;
        if (depth === 0) {
          break;
        }
      }
    }
    if (depth !== 0) {
      return false;
    }
    const content = state.getLines(startLine + 1, nextLine, state.blkIndent, false);
    const inner = md.render(content, state.env);
    const cols = /:columns:\s*(\d+)/.exec(opts)?.[1];
    const link = /:link:\s*(\S+)/.exec(opts)?.[1];
    const style = cols ? ` style="grid-column: span ${Math.min(12, Number(cols))}"` : "";
    let body = inner;
    if (link) {
      body = inner.replace(/^(\s*<p>)/, `$1<a class="myst-card-link" href="${escapeHtml(link)}">`);
      if (body.includes('class="myst-card-link"')) {
        body = body.replace(/<\/p>(\s*)$/, "</a></p>$1");
      }
    }
    let cls = "myst-grid-item";
    if (kind === "grid") {
      cls = "myst-grid";
    } else if (kind === "grid-item-card") {
      cls = "myst-grid-item myst-grid-card";
    }
    const openToken = state.push("html_block", "", 0);
    openToken.content = `<div class="${cls}"${kind === "grid" ? gridStyle(opts) : style}>`;
    if (body) {
      const innerToken = state.push("html_block", "", 0);
      innerToken.content = body;
    }
    const closeToken = state.push("html_block", "", 0);
    closeToken.content = "</div>";
    state.line = nextLine + 1;
    return true;
  });
}

/** `:::{grid} 2` 或 `:::{grid} 1 2 3 4` → CSS 变量，供样式计算列数 */
function gridStyle(opts: string): string {
  const nums = (opts.match(/\d+/g) || []).slice(0, 5).map(Number);
  if (!nums.length) {
    return "";
  }
  if (nums.length === 1) {
    return ` style="--myst-cols:${nums[0]}"`;
  }
  return ` style="--myst-cols:${nums[0]};--myst-cols-sm:${nums[1] || nums[0]};` +
    `--myst-cols-md:${nums[2] || nums[1] || nums[0]};--myst-cols-lg:${nums[3] || nums[2] || nums[0]}"`;
}

/** 标题锚点 id（用于右侧目录跳转） */
function headingAnchorPlugin(md: MdInstance) {
  md.core.ruler.push("heading_anchor", (state: any) => {
    const used = new Map<string, number>();
    const tokens: Token[] = state.tokens;
    tokens.forEach((token, i) => {
      if (token.type !== "heading_open") {
        return;
      }
      const inline = tokens[i + 1];
      const text = (inline?.content || "").trim();
      let slug = text
        .toLowerCase()
        .replace(/[^\p{L}\p{N}]+/gu, "-")
        .replace(/^-+|-+$/g, "");
      if (!slug) {
        slug = `h-${i}`;
      }
      const count = used.get(slug) || 0;
      used.set(slug, count + 1);
      if (count) {
        slug = `${slug}-${count}`;
      }
      token.attrSet("id", slug);
    });
    return true;
  });
}

/** KaTeX 行内 / 块级公式 */
function katexPlugin(md: MdInstance) {
  md.inline.ruler.after("escape", "katex_inline", (state: any, silent: boolean) => {
    const src: string = state.src;
    const pos: number = state.pos;
    if (src[pos] !== "$" || src[pos + 1] === "$") {
      return false;
    }
    const end = src.indexOf("$", pos + 1);
    if (end < 0) {
      return false;
    }
    const tex = src.slice(pos + 1, end);
    if (!tex.trim() || /^\s|\s$/.test(tex)) {
      return false;
    }
    if (!silent) {
      const token = state.push("html_inline", "", 0);
      try {
        token.content = katex.renderToString(tex, { throwOnError: false });
      } catch (e) {
        token.content = escapeHtml(`$${tex}$`);
      }
    }
    state.pos = end + 1;
    return true;
  });

  md.block.ruler.before("fence", "katex_block", (state: any, startLine: number,
    endLine: number, silent: boolean) => {
    const start = state.bMarks[startLine] + state.tShift[startLine];
    const max = state.eMarks[startLine];
    const first = state.src.slice(start, max).trim();
    if (!first.startsWith("$$")) {
      return false;
    }
    let tex = "";
    let closeLine = -1;
    if (first.length > 4 && first.endsWith("$$")) {
      tex = first.slice(2, -2);
      closeLine = startLine;
    } else {
      const lines: string[] = [first.slice(2)];
      for (let l = startLine + 1; l < endLine; l++) {
        const s = state.bMarks[l] + state.tShift[l];
        const e = state.eMarks[l];
        const t = state.src.slice(s, e);
        if (t.trim().endsWith("$$")) {
          lines.push(t.trim().slice(0, -2));
          closeLine = l;
          break;
        }
        lines.push(t);
      }
      tex = lines.join("\n");
    }
    if (closeLine < 0) {
      return false;
    }
    if (silent) {
      return true;
    }
    const token = state.push("html_block", "", 0);
    try {
      token.content = katex.renderToString(tex, { throwOnError: false, displayMode: true });
    } catch (e) {
      token.content = `<pre class="md-math">${escapeHtml(tex)}</pre>`;
    }
    state.line = closeLine + 1;
    return true;
  });
}

let md: MdInstance | null = null;

/** 创建（或复用）markdown-it 实例 */
export function createRenderer(): MdInstance {
  if (md) {
    return md;
  }
  md = new MarkdownIt({
    html: true,
    linkify: true,
    breaks: false,
    typographer: false,
  });

  mystGridPlugin(md);
  headingAnchorPlugin(md);
  katexPlugin(md);

  // mermaid 输出占位，真实图形由主线程按需渲染；其余代码块默认用 prism 高亮。
  // 当站点已安装 Shiki 代码高亮插件时（env.highlight === "none"），只输出语言类标记，
  // 由插件统一高亮，保证与全站文章风格一致且不重复计算。
  md.renderer.rules.fence = (tokens: Token[], idx: number, _options: any, env: any) => {
    const token = tokens[idx];
    const info = (token.info || "").trim().split(/\s+/)[0].toLowerCase();
    if (info === "mermaid") {
      return `<div class="md-mermaid" data-mermaid="${encodeURIComponent(token.content)}"></div>`;
    }
    const lang = info || "";
    const code = token.content;
    const useHighlight = env?.highlight !== "none";
    const highlighted = useHighlight && lang ? highlight(code, lang) : escapeHtml(code);
    const cls = lang ? ` class="language-${escapeHtml(lang)}"` : "";
    return `<pre class="md-code"><code${cls}>${highlighted}</code></pre>`;
  };

  // 外链新窗口打开
  const defaultLinkOpen = md.renderer.rules.link_open;
  md.renderer.rules.link_open = (tokens: Token[], idx: number, options: any,
    env: any, self: any) => {
    const href = tokens[idx].attrGet("href") || "";
    if (/^https?:\/\//i.test(href) && !href.includes(location?.host || "\u0000")) {
      tokens[idx].attrSet("target", "_blank");
      tokens[idx].attrSet("rel", "noopener noreferrer");
    }
    return defaultLinkOpen
      ? defaultLinkOpen(tokens, idx, options, env, self)
      : self.renderToken(tokens, idx, options);
  };

  return md;
}

/** 渲染选项：站点已启用 Shiki 时传 highlight="none"，让插件接管代码高亮 */
export interface RenderOptions {
  highlight?: "prism" | "none";
}

/** Markdown → HTML */
export function renderMarkdown(raw: string, options: RenderOptions = {}): string {
  const renderer = createRenderer();
  return renderer.render(raw || "", {
    highlight: options.highlight ?? "prism",
  });
}
