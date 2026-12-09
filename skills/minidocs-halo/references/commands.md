# `minidocs halo` 命令参考

## Contents

- [认证](#认证)
- [知识库](#知识库)
- [文档](#文档)
- [补全](#补全)

所有命令默认使用当前激活的 Halo profile；可用 `--profile <name>` 临时指定。
所有命令支持 `--json` 输出；`-h` / `--help` 查看当前命令帮助。

## 认证

| 命令 | 说明 |
| --- | --- |
| `halo auth login` | 登录并保存 profile |
| `halo auth current` | 显示当前激活的 profile |
| `halo auth profile list` | 列出所有 profile |
| `halo auth profile get <name>` | 查看指定 profile |
| `halo auth profile use <name>` | 切换激活 profile |
| `halo auth profile delete <name>` | 删除 profile 与钥匙串凭据 |
| `halo auth profile doctor` | 校验 profile 与凭据 |

`auth login` 参数：

- `--profile <name>`：profile 名称。
- `--url <url>`：Halo 站点地址。
- `--auth-type <basic|bearer>`：认证方式。
- `--username` / `--password`：Basic Auth 凭据。
- `--token <token>`：Bearer Personal Access Token。
- `--json`：JSON 输出。

```bash
minidocs halo auth login --profile my-site --url https://example.halo.run \
  --auth-type bearer --token <PAT>
```

## 知识库

| 命令 | 说明 |
| --- | --- |
| `halo kb list` | 分页列出知识库 |
| `halo kb get <name>` | 知识库详情（name 或 slug） |
| `halo kb create` | 创建知识库 |
| `halo kb update <name>` | 更新知识库 |
| `halo kb delete <name>` | 删除知识库（级联删除文档） |
| `halo kb stats` | 聚合统计 |
| `halo kb export` | 导出为 ZIP |
| `halo kb import` | 从 ZIP 导入 |
| `halo kb import-preview` | 预览导入项，不写数据 |

### `kb list`

`--keyword <text>`、`--public-visible <true|false>`、`--sort-by <field>`、
`--page <n>`、`--size <n>`。

排序字段：`updateTime`、`name`、`priority`、`createTime`、`docCount`。

### `kb create` / `kb update`

`--display-name`、`--slug`、`--description`、`--logo`、`--cover`、`--public`、
`--members`、`--tags`、`--priority`、`--share-enabled`、`--share-password`、
`--share-expires-at`。

`create` 必须提供 `--display-name`。

### `kb delete`

`--force` 跳过交互确认。删除知识库会级联删除其全部文档，不可恢复。

### `kb export`

`--names <a,b>` 必填；`--output <file>` 指定输出 ZIP 路径。

### `kb import`

`--file <zip>` 必填；`--strategy <overwrite|skip>`，默认 `overwrite`；
`--force` 跳过确认。

### `kb import-preview`

`--file <zip>` 必填；只预览，不写数据。

## 文档

| 命令 | 说明 |
| --- | --- |
| `halo doc list <kb>` | 分页列出文档 |
| `halo doc tree <kb>` | 文档层级树 |
| `halo doc get <kb> <doc>` | 文档详情 |
| `halo doc create <kb>` | 创建文档 |
| `halo doc update <kb> <doc>` | 更新文档 |
| `halo doc delete <kb> <doc>` | 删除文档（级联子树） |
| `halo doc publish <kb> <doc>` | 发布文档 |
| `halo doc unpublish <kb> <doc>` | 取消发布 |
| `halo doc move <kb> <doc>` | 移动 / 排序 |
| `halo doc export <kb> <doc>` | 导出为 Markdown |
| `halo doc import <kb>` | 批量导入 Markdown |

### `doc list`

`--keyword`、`--phase <draft|published>`、`--page`、`--size`。

### `doc create` / `doc update`

`--title`、`--slug`、`--raw`、`--file`、`--summary`、`--cover`、`--parent`、
`--priority`、`--tags`、`--phase`。

`create` 必须提供 `--title`；`--file` 优先于 `--raw`。

### `doc delete`

`--force` 跳过交互确认；删除会级联删除子树。

### `doc move`

`--parent <docName>`（省略表示移到顶层）、`--priority <n>`、
`--before <docName>`、`--after <docName>`。

### `doc export`

`--output <file>` 指定 Markdown 输出路径。

### `doc import`

`--files <a.md,b.md>` 必填；`--parent <docName>` 可选。

## 补全

```bash
eval "$(minidocs completion bash)"
eval "$(minidocs completion zsh)"
```
