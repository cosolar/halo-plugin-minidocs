# `minidocs halo` 错误排查

## 认证与配置

### `No active MiniDocs profile found`

还没有登录，或 profile 被删除：

```bash
minidocs halo auth login --profile my-site --url https://example.halo.run \
  --auth-type bearer --token <PAT>
```

### `Credentials for profile "x" are missing from the system keyring`

配置文件存在，但系统钥匙串里的凭据丢失（换机器、重装系统、钥匙串被清理）。
重新执行登录即可覆盖：

```bash
minidocs halo auth login --profile x --url <url> --auth-type bearer --token <PAT>
```

### 返回 HTML 登录页而不是 JSON

说明请求没有真正通过 Console API 认证，通常是被重定向到了 Halo 登录页。

- Halo Console API 需要 **Bearer Personal Access Token**，不是普通密码。
- 确认 `--url` 指向 Halo 根地址（例如 `https://example.halo.run`），不是某个子路径。
- 重新用 `--auth-type bearer --token <PAT>` 登录。

### 401

PAT 无效、过期或被吊销。到 Halo 后台重新创建个人访问令牌，再 `auth login`。

### 403

当前用户没有该知识库的权限：

- 需要「知识库查看」角色才能读取；
- 需要「知识库管理」角色才能写入、发布、删除；
- 私有知识库还需要把用户加入成员列表，或是创建者/超级管理员。

## 资源定位

### 404 / `not found`

- 知识库：确认传的是 `metadata.name` 或精确 `spec.slug`；用 `kb list --json` 核对。
- 文档：`doc` 命令通常需要 `metadata.name`，用 `doc list --json` 获取。
- 无权访问私有资源时也可能返回 404，避免向无权限用户泄露资源是否存在。

## 导入导出

### 导入后没有出现知识库

- 只支持本插件导出的 ZIP。
- 每个知识库目录必须包含 `config.json`；缺失的目录会被忽略。
- 先运行 `kb import-preview --file <zip>` 查看识别结果。

### 导入的文档不可见

导入的文档默认是 **草稿**。用 `doc publish` 发布后才对外可见。

### 同名知识库冲突

- 默认 `overwrite` 是安全覆盖（失败回滚），需要确认或 `--force`。
- 想保留现有库时使用 `--strategy skip`。

### 导出返回 403

Halo 插件设置里关闭了「允许导出文档（Markdown）」。让站点管理员开启后再导出。

## 危险操作与非交互环境

- `kb delete` / `doc delete` 在非交互环境必须加 `--force`，否则直接报错。
- `kb import`（overwrite）在非交互环境必须加 `--force` 或改用 `--strategy skip`。
- 删除知识库会级联删除全部文档，且不可恢复；执行前先 `kb export` 备份。

## 其他

- `minidocs halo` 不带子命令会显示 Halo 命令总览。
- 所有命令可加 `--json`，便于脚本读取错误信息。
- 需要查看服务器原始响应时，可先用 `--json`，仍无法定位再查 Halo 日志。
