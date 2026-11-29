import TurndownService from "turndown";

const turndownService = new TurndownService({
  headingStyle: "atx",
  codeBlockStyle: "fenced",
  bulletListMarker: "-",
  emDelimiter: "*",
});

/**
 * 将 HTML 转回 Markdown，用于兼容历史以 HTML 保存的旧数据。
 * 当前文档由 ByteMD 编辑器写入原始 Markdown，阅读页由独立的 markdown-it 渲染器负责渲染。
 */
export function htmlToMarkdown(html: string): string {
  return turndownService.turndown(html || "");
}