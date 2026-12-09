---
name: minidocs-halo
description: Manage MiniDocs knowledge bases and documents on a Halo site with the `minidocs halo` commands. Use when the target is a Halo-powered site with the halo-plugin-minidocs plugin installed, or the user mentions Halo, Halo Console, Halo profiles, personal access tokens for Halo, publishing documents in Halo, or exporting/importing Halo MiniDocs ZIP packages. Not for standalone/self-hosted MiniDocs deployments (use minidocs-app).
license: MIT
compatibility: Requires Node.js >= 22 and minidocs-cli; the target Halo site must run Halo >= 2.26.0 with halo-plugin-minidocs installed.
metadata:
  author: Cosolar
  version: "1.0.0"
  platform: halo
  upstream: https://github.com/cosolar/halo-plugin-minidocs
---

# MiniDocs for Halo

`minidocs halo ...` 管理 **Halo 平台**上的 MiniDocs 插件内容。它通过 Halo Console API
（`console.api.minidocs.halo.run/v1alpha1`）操作，认证使用 Halo 的 Personal Access Token（PAT）
或 Basic Auth，凭据保存在系统钥匙串，配置文件不落明文。

## 何时使用

- 目标站点由 Halo 驱动，并且安装了 `halo-plugin-minidocs`。
- 用户提到 Halo 后台、Halo Console、Halo 站点 profile、Halo PAT。
- 要管理 Halo 上的知识库 / 文档树 / 发布状态 / 导入导出 ZIP。
- 要在 Halo 站点之间迁移 MiniDocs 知识库。

**不适用**：独立部署的 MiniDocs（`docs.example.com`、`mdt_` 令牌、组织/租户、`app.json`）。
这种情况使用 `minidocs-app` 技能。

## 前置检查

```bash
minidocs --version                 # 确认 CLI 已安装（Node.js >= 22）
minidocs halo --help               # 查看当前版本的 Halo 命令
minidocs halo auth current         # 查看当前激活的 profile
```

如果命令不存在或版本过旧，先安装/升级：

```bash
npm install -g minidocs-cli
```

## 认证

### Bearer PAT（推荐，远程站点）

```bash
minidocs halo auth login \
  --profile my-site \
  --url https://example.halo.run \
  --auth-type bearer \
  --token <personal-access-token>
```

### Basic Auth（本地开发）

```bash
minidocs halo auth login \
  --profile local \
  --url http://127.0.0.1:8090 \
  --auth-type basic \
  --username admin \
  --password <password>
```

非交互环境必须显式提供 `--profile`、`--url`、`--auth-type` 以及对应凭据。

常用管理命令：

```bash
minidocs halo auth profile list
minidocs halo auth profile use my-site
minidocs halo auth profile doctor      # 校验配置与钥匙串凭据是否匹配
minidocs halo auth profile delete local --force
```

> Console API 需要 **Bearer PAT**。如果返回了 HTML 登录页，通常说明认证方式不对或请求被重定向。

## 核心概念与标识符

- **Profile**：一个 Halo 站点一条 profile，命令默认使用激活的 profile；用 `--profile <name>` 临时切换。
- **知识库**：同时有 `metadata.name` 与 `spec.slug`。`kb get/update/delete/export` 两者都接受。
- **文档**：`doc` 子命令里的 `<doc>` 通常是 **`metadata.name`**，不是 slug；用 `doc list --json` 获取。
- **状态**：文档分 `draft` 与 `published`。只有已发布文档会出现在主题端与公共 API。
- **可见性**：知识库 `publicVisible` 为 true/false；私有库仅创建者、成员与知识库管理员可见。
- **导入包**：只支持本插件导出的 ZIP（必须包含每个知识库目录下的 `config.json`）。

## 核心工作流

### 1. 先发现，再修改

```bash
minidocs halo kb list --json
minidocs halo kb get my-kb
minidocs halo doc tree my-kb
minidocs halo doc list my-kb --json
```

优先用 slug 定位知识库、用 `metadata.name` 定位文档；不要在不确定时猜测资源标识。

### 2. 创建知识库

```bash
minidocs halo kb create \
  --display-name "产品手册" \
  --slug product-manual \
  --description "对外产品文档" \
  --public true \
  --tags "手册,产品"
```

可选字段：`--logo`、`--cover`、`--members`、`--priority`、`--share-enabled`、
`--share-password`、`--share-expires-at`。

### 3. 创建与更新文档

```bash
# 从本地 Markdown 创建
minidocs halo doc create my-kb --title "安装指南" --file ./install.md

# 内联 Markdown
minidocs halo doc create my-kb --title "快速开始" --raw "# 快速开始"

# 更新已有文档
minidocs halo doc update my-kb <docName> --file ./install-v2.md --summary "更新安装步骤"
```

`--file` 优先于 `--raw`。创建/更新时可用 `--parent`、`--priority`、`--tags`、`--phase` 调整层级、排序与状态。

### 4. 发布与调整结构

```bash
minidocs halo doc publish my-kb <docName>
minidocs halo doc unpublish my-kb <docName>
minidocs halo doc move my-kb <docName> --parent <parentDocName>
minidocs halo doc move my-kb <docName> --priority 10
```

发布后文档才会在主题端/公共接口可见。批量导入的文档默认是草稿，需要显式发布。

### 5. 批量导入 Markdown

```bash
minidocs halo doc import my-kb --files a.md,b.md --parent <parentDocName>
```

标题取文件名（去掉 `.md`），UTF-8 BOM 会被剥离。

### 6. 知识库导入导出与迁移

```bash
# 导出（可多选）
minidocs halo kb export --names my-kb,other-kb --output kbs.zip

# 先预览，再导入
minidocs halo kb import-preview --file kbs.zip
minidocs halo kb import --file kbs.zip --strategy skip
minidocs halo kb import --file kbs.zip --force

# 单篇文档导出
minidocs halo doc export my-kb <docName> --output install.md
```

- `--strategy skip` 跳过同名知识库；默认 `overwrite` 需要交互确认或 `--force`。
- 覆盖导入是安全覆盖（失败回滚），但仍应先 `import-preview`。
- 只导入插件导出的 ZIP；`config.json` 丢失会导致知识库无法识别。

### 7. 查看统计

```bash
minidocs halo kb stats --json
```

统计只反映当前凭据可访问的资源。

## 安全与确认规则

- `kb delete`、`doc delete` 会级联删除，**不可恢复**；默认要求交互确认，非交互环境必须 `--force`。
- `kb import`（overwrite）默认要求确认；非交互环境用 `--force` 或 `--strategy skip`。
- 删除/覆盖前先读取并确认目标：`kb get`、`doc tree`、`doc get`。
- 不要输出或记录用户的完整 token；日志和示例中用占位符。
- 修改生产站点前，先确认 `auth current` 指向正确的 profile。

## 输出与脚本化

- 所有命令支持 `--json`，适合脚本与 Agent 解析。
- 失败时退出码非 0，原因写入 stderr；`--json` 模式下错误也会以 JSON 输出。
- 非交互脚本必须提供全部参数，并用 `--force`（危险操作）或 `--strategy skip`（导入）显式放行。

## 完成前检查清单

1. 目标 profile 正确（`auth current`）。
2. 知识库与文档标识来自 `kb list --json` / `doc list --json`，不是猜测。
3. 修改后通过 `doc get` 或 `doc tree` 复核内容与层级。
4. 需要对外可见的文档已 `publish`。
5. 危险操作已确认影响范围，反向操作（备份/导出）已准备好。

## 参考

- 完整命令与参数：[references/commands.md](references/commands.md)
- 常见错误与排查：[references/troubleshooting.md](references/troubleshooting.md)
- Halo 插件仓库：https://github.com/cosolar/halo-plugin-minidocs
