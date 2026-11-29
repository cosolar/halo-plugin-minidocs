/// <reference lib="webworker" />
/**
 * 渲染 Worker：接收 Markdown 源码，返回 HTML。
 *
 * markdown-it、KaTeX、prism 都是纯 JavaScript 实现，不依赖 DOM，
 * 因此可以完整运行在 Worker 中，避免阻塞主线程（目录树、搜索、滚动不受影响）。
 */
import { ensurePrismLoaded, renderMarkdown } from "./md";

interface RenderRequest {
  id: number;
  raw: string;
  /** prism=内置高亮；none=交由站点 Shiki 插件渲染 */
  highlight?: "prism" | "none";
}

const ctx = self as unknown as DedicatedWorkerGlobalScope;

ctx.onmessage = async (event: MessageEvent<RenderRequest>) => {
  const { id, raw, highlight } = event.data || ({} as RenderRequest);
  try {
    // 交给 Shiki 时无需加载 prism 语言包
    if (highlight !== "none") {
      await ensurePrismLoaded();
    }
    const html = renderMarkdown(raw || "", { highlight: highlight ?? "prism" });
    ctx.postMessage({ id, html });
  } catch (e) {
    ctx.postMessage({ id, error: e instanceof Error ? e.message : String(e) });
  }
};
