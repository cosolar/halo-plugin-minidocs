package cn.minims.minidocs.setting;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 插件基础设置（对应 settings.yaml 的 basic 分组）。
 *
 * @author Cosolar
 */
public record BasicSetting(
    @Schema(description = "允许未登录用户阅读公开知识库") Boolean allowAnonymousRead,
    @Schema(description = "允许导出文档（Markdown）") Boolean allowDocExport,
    @Schema(description = "控制台知识库管理页显示统计栏") Boolean showStats,
    @Schema(description = "代码块高亮主题") String codeBlockTheme,
    @Schema(description = "代码块风格") String codeBlockStyle,
    @Schema(description = "代码块字体大小") String codeBlockFontSize,
    @Schema(description = "代码块显示行号") Boolean codeBlockLineNumbers,
    @Schema(description = "代码块暗色主题") String codeBlockThemeDark) {

    public boolean anonymousReadEnabled() {
        return allowAnonymousRead == null || allowAnonymousRead;
    }

    public boolean docExportEnabled() {
        return allowDocExport == null || allowDocExport;
    }

    public boolean statsVisibleEnabled() {
        return showStats == null || showStats;
    }

    public String codeBlockThemeOrDefault() {
        return codeBlockTheme == null || codeBlockTheme.isBlank() ? "github" : codeBlockTheme;
    }

    public String codeBlockStyleOrDefault() {
        return codeBlockStyle == null || codeBlockStyle.isBlank() ? "mac" : codeBlockStyle;
    }

    public String codeBlockFontSizeOrDefault() {
        return codeBlockFontSize == null || codeBlockFontSize.isBlank() ? "0.9em" : codeBlockFontSize;
    }

    public boolean codeBlockLineNumbersEnabled() {
        return codeBlockLineNumbers == null || codeBlockLineNumbers;
    }

    public String codeBlockThemeDarkOrDefault() {
        return codeBlockThemeDark == null || codeBlockThemeDark.isBlank()
            ? "github-dark"
            : codeBlockThemeDark;
    }
}
