# 开发文档

## 克隆仓库

```bash
git clone https://github.com/cosolar/halo-plugin-minidocs.git

# 或者当你 fork 之后
git clone https://github.com:cosolar/halo-plugin-minidocs.git
```

## 启动开发环境

所需环境依赖：

1. JDK 21
2. Docker（DevTools 运行 Halo 服务时可能需要）
3. Node.js 24
4. pnpm 11

```bash
# macOS / Linux
./gradlew haloServer

# Windows
./gradlew.bat haloServer
```

启动完成后，访问 `http://localhost:8090/console`，默认账号密码为 `admin` / `admin`。插件 Console 页面路径为左侧菜单的**知识库**。

代码变更后热重载插件：

```bash
# macOS / Linux
./gradlew reload

# Windows
./gradlew.bat reload
```

监听文件变更自动重载：

```bash
./gradlew watch
```

## 前端开发

前端代码位于 `ui/` 目录，使用 Vite + Vue 3 + TypeScript 构建，UI 产物通过 Gradle 任务打包进插件 JAR。

```bash
cd ui

pnpm install
pnpm dev          # 开发监听模式
pnpm build        # 生产构建
pnpm type-check   # vue-tsc --noEmit
```

前端直接依赖 `@halo-dev/api-client` 调用 Halo 与插件接口，无需额外的 API 客户端生成步骤。

> 注意：`ui/build.gradle` 中的 `pnpmBuild` 任务在 Windows 下通过 `cmd /c pnpm build` 包装，以正确解析 `pnpm.cmd`；构建插件 JAR 时会自动先执行前端构建。

## 运行测试

```bash
./gradlew test
```

## 构建插件

```bash
# macOS / Linux
./gradlew build

# Windows
./gradlew.bat build
```

构建产物位于 `build/libs/`。该任务会先构建 `ui/` 子项目，将其 `dist` 产物打包进插件 JAR 的 `ui` 资源目录。

如需构建后通过 `halo` CLI 直接升级线上 Halo 的插件，可执行：

```bash
./gradlew upgradePlugin
```

使用前需先配置线上服务器：`halo auth login`（或 `halo auth login --profile 线上环境名`）。

## 阅读页（前台）前端

前台阅读页由三部分组成，均打包进插件 JAR 的 `static/` 资源目录：

| 位置 | 说明 |
| --- | --- |
| `ui/src/reader/` | Markdown 渲染器（markdown-it / KaTeX / Prism / mermaid），由 `ui/vite.reader.config.ts` 单独构建为 `reader.js`，经 Worker 渲染并带 IndexedDB 缓存 |
| `src/main/resources/static/doc-page.js` | 阅读页交互脚本：目录树展开、无刷新切换文档、阅读快照、灯箱、大纲等 |
| `src/main/resources/static/doc-page.css` | 阅读页样式（`doc.html` / `doc_share.html` 共用） |

模板 `templates/doc.html`、`templates/doc_share.html` 通过带版本号的 query 引用静态资源，例如：

```html
<script th:src="@{/plugins/halo-plugin-minidocs/assets/static/doc-page.js(v=1.5.7)}" defer></script>
```

修改 `doc-page.js` / `doc-page.css` 后，**必须同步递增两个模板里的 `v=` 版本号**，否则浏览器会继续使用旧缓存。

渲染相关版本约定：`src/main/resources/static/doc-page.js` 中的 `READER_VERSION` 与 `ui/src/reader/md.ts` 中的 `RENDER_VERSION` 必须同步递增，用于刷新渲染器缓存。

阅读页行为要点（`doc-page.js`）：

- **目录模式**（知识库 `spec.docMode = catalog`）：目录节点只展开/收起，不会被当作文章加载；首屏优先打开 URL 指定的文章，其次是本地阅读快照，最后是第一个目录下的第一篇文章。
- **阅读快照**：按知识库 / 分享链接写入 `localStorage`（键前缀 `minidocs:read:`），记录最后阅读的文档与每个文档的滚动位置，刷新后恢复；URL 中显式 `?ds=` 时优先。
- **无刷新切换**：点击文章走 fetch + `history.pushState`，只替换 `#md-prose` 内容，并派发 `pjax:complete` 让 shiki 插件重新高亮代码块。
