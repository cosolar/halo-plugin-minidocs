# minidocs-halo 技能安装

本技能遵循 [Agent Skills 开放标准](https://agentskills.io)（`SKILL.md`），用于让 AI 智能体通过
`minidocs halo ...` 管理 **Halo 平台**上的 MiniDocs 知识库与文档。

## 前置条件

1. **Node.js >= 22**。
2. 安装 CLI：

   ```bash
   npm install -g minidocs-cli
   minidocs --version
   ```

3. 目标 Halo 站点满足：
   - Halo `>= 2.26.0`；
   - 已安装 `halo-plugin-minidocs`；
   - 已创建 Personal Access Token（或可用的 Basic Auth 账号）。

## 安装技能

### 方式一：skills CLI（推荐）

```bash
# 安装到当前宿主的用户级目录
npx skills add cosolar/halo-plugin-minidocs -g -s minidocs-halo
```

### 方式二：手动复制

把 `skills/minidocs-halo` **整个目录**复制到目标智能体的 skills 目录，目录名保持
`minidocs-halo`（必须与 `SKILL.md` 的 `name` 一致）。

```bash
# Claude Code（用户级）
mkdir -p ~/.claude/skills
cp -r skills/minidocs-halo ~/.claude/skills/

# Windows PowerShell
New-Item -ItemType Directory -Path "$HOME\.claude\skills" -Force
Copy-Item -Path skills\minidocs-halo -Destination "$HOME\.claude\skills\" -Recurse
```

常见位置：

| 智能体 | 用户级 | 项目级 |
| --- | --- | --- |
| Claude Code | `~/.claude/skills/` | `.claude/skills/` |
| OpenAI Codex | `~/.agents/skills/` | `.agents/skills/` |
| GitHub Copilot | `~/.agents/skills/` | `.agents/skills/` |
| OpenCode | `~/.config/opencode/skills/` | `.opencode/skills/` |
| TRAE | TRAE 技能目录 | `.trae/skills/` |

## 首次认证

```bash
minidocs halo auth login \
  --profile my-site \
  --url https://example.halo.run \
  --auth-type bearer \
  --token <personal-access-token>

minidocs halo auth current
minidocs halo auth profile doctor
```

凭据保存在系统钥匙串；配置文件不落明文 token。

## 校验

```bash
# 查看技能格式（需安装 uv / uvx）
uvx skilllint@latest check skills/minidocs-halo

# 验证 CLI 与技能命令一致
minidocs halo --help
minidocs halo kb --help
minidocs halo doc --help
```
