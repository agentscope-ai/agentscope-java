---
title: "在本机运行"
description: "在项目中启动助手，验证进程重启后的审批接续，配置模型、记忆、Skill、MCP 和后台任务。"
en_link: /dev/en/docs/durable/applications/personal-agent/local
---

本机模式只需要一个项目目录。首次连接时，客户端在后台启动 Java 进程，进程内的 Harness 调用模型和工具，Durable SDK 把任务进度写入本机 SQLite。CLI、编辑器和应用可以复用这个进程，退出任一客户端都不会停止任务。

## 启动第一个助手

准备 JDK 17+、Maven、Node.js 22.13+ 和 pnpm 11。从仓库根目录构建。客户端会用到 Managed Agents 的客户端依赖，无需启动托管平台。

```bash
mvn -T1C -pl :personal-agent-local -am package -DskipTests
cd agentscope-examples/personal-agent
pnpm --dir ../managed-agents install --frozen-lockfile
pnpm install --frozen-lockfile
pnpm run build
```

后续命令均在 `agentscope-examples/personal-agent` 下运行。将工作区设为一个已存在、可信的项目目录。新终端也要设置相同的环境变量。

```bash
export AGENTSCOPE_BACKEND=local
export AGENTSCOPE_CWD=/absolute/path/to/project
```

将以下配置保存为 `atlas.json`。默认的 `demo` 模型支持离线体验预设指令，`research` 是稍后可以委派任务的子 Agent。

```json
{
  "name": "Atlas",
  "workers": { "research": "Check sources" }
}
```

```bash
node cli/dist/index.js agent create atlas atlas.json
node cli/dist/index.js agent use atlas
node cli/dist/index.js new "Project"
node cli/dist/index.js send /approve --request confirm-01
node cli/dist/index.js status
```

`send` 返回会话和任务 ID 后退出。`/approve` 会请求读取工作区的目录名。等到 `status` 显示 `waiting` 后，记下会话 ID、Turn ID 和待审批的交互 ID。

## 验证重启后接续原任务

重启本机进程，重新查询状态。确认三个 ID 都与重启前一致，检查操作内容，再把下面的占位符替换为实际 ID 批准请求。

```bash
node cli/dist/index.js local restart
node cli/dist/index.js status
node cli/dist/index.js approve TURN_ID INTERACTION_ID
node cli/dist/index.js watch
```

原 Turn 应进入 `succeeded`，无需重发 `/approve`。用 Ctrl+C 结束订阅。`status` 查看会话，`local status` 查看进程。`local stop` 可以停止后台进程，下次访问时客户端会重新启动它。

在支持 ACP 的编辑器中，将命令设为 `node`，参数设为 `/绝对路径/acp/dist/index.js --backend local --agent atlas`。打开同一项目，通过 `session/list` 和 `session/load` 选中原会话，也可以直接在编辑器里审批。

## 让助手使用项目资源

```bash
node cli/dist/index.js workspace files
node cli/dist/index.js tools
node cli/dist/index.js chat
```

在 `chat` 内输入 `/read README.md`，检查路径和参数后批准。再输入 `/remember - [user] Prefer Chinese`，批准保存后用 `/exit` 退出。运行 `node cli/dist/index.js new "Next"`，重新进入 `chat`，输入 `/recall Chinese`。新会话能检索已保存的偏好，同时拥有独立的对话历史。

| 资源 | 如何配置 | 作用范围 |
| --- | --- | --- |
| 项目文件 | 使用相对路径，根目录的 `AGENTS.md` 提供项目指令 | `workspace diff 路径` 查看文件工具上一次文本变更。内容未被另行修改时可用 `workspace undo 路径 --yes` 撤销 |
| 记忆 | `memory list`、`memory search 关键词` | 同一助手版本在同一项目的多个会话共享。默认由用户批准写入，自动提取需开启 `autoMemory` |
| Skill | 安装带有 `name` 和 `description` 的 `SKILL.md`，可附带文本资源 | 供助手按需加载，用 `disabledSkills` 限制可用的 Skill |
| MCP | 注册服务，选择工具 | 由用户显式注册。Agent 发起的调用需要审批 |

下面两条命令需要准备名为 `review` 的 Skill 文件和提供 `echo` 的 MCP 服务。可在离线对话中用 `/skill review` 或 `/mcp desk echo {"value":"hello"}` 试用。

```bash
node cli/dist/index.js skill put review ./SKILL.md
node cli/dist/index.js mcp set desk http://127.0.0.1:8080/mcp --tools echo
```

需要认证时为 `mcp set desk` 添加 `--bearer`，在 Java 进程启动前设置 `AGENTSCOPE_MCP_DESK_TOKEN`。更换令牌后执行 `local restart`。`mcp stdio 名称 /程序绝对路径 --yes -- 参数` 会在注册时启动程序，请先核对来源和参数。

## 配置模型与版本

要用自然语言交办工作，在助手配置中同时指定 `provider` 和 `model`，例如 `{"provider":"dashscope","model":"qwen-plus"}`。启动对应版本前准备密钥。模型服务会收到推理输入，其中可能包含项目文件、记忆和工具结果。

| `provider` | 密钥环境变量 | 额外配置 |
| --- | --- | --- |
| `dashscope` | `DASHSCOPE_API_KEY` | — |
| `openai` | `OPENAI_API_KEY` | — |
| `anthropic` | `ANTHROPIC_API_KEY` | — |
| `compatible` | `AGENTSCOPE_COMPATIBLE_API_KEY` | `baseUrl` |

把改动保存到 `change.json` 后，运行 `node cli/dist/index.js agent update atlas change.json` 创建新版本。`agent revisions atlas` 列出历史版本，在命令前加 `--agent atlas --revision 版本号` 可回到旧版本处理未完成的工作。

- **进程复用**取决于本机配置目录、工作区真实路径、助手 ID 和版本。进程只监听回环地址。请保护 `~/.agentscope/local/` 下的数据库、凭据和日志。可用 `AGENTSCOPE_HOME` 更改配置根目录。
- **版本隔离**覆盖会话、项目记忆、MCP 和触发器。需要跨项目、跨版本使用的助手偏好和 Skill 可通过 `agent preferences atlas 文件` 和 `shared-skill put 名称 SKILL.md` 设置。
- **授权**由助手配置和工具策略共同决定。`trustedReads` 会放行项目读取、查找和记忆检索。`web` 和 `shell` 需要显式开启。获批的 Shell 命令使用当前用户的系统权限，其影响无法通过 `workspace undo` 撤销。

## 委派和主动触发

回到使用离线模型的 Atlas 会话，可以把工作交给 `research`。每项子任务有独立的 Thread。`tasks` 查看当前会话的进度，`job cancel 任务ID` 取消子任务，`inbox --pending` 汇总当前项目和版本下各会话的待办。分工机制见 [Super Agent](/dev/zh/docs/durable/applications/super-agent)。

```bash
node cli/dist/index.js send "/delegate research Check sources"
node cli/dist/index.js tasks
node cli/dist/index.js inbox --pending
```

还可以让事件在指定会话发起新任务。将以下规则保存为 `rule.json`，填入会话 ID。重复投递同一事件时沿用原事件 ID `batch-42`。

```json
{"id":"review","sessionId":"SESSION_ID","prompt":"Review the materials","event":"materials-ready"}
```

```bash
node cli/dist/index.js trigger add rule.json
node cli/dist/index.js trigger emit materials-ready batch-42
node cli/dist/index.js trigger list
```

用 `"file":"notes.md"` 替换 `event` 字段可监听文件，换成 `"at":1893456000000` 可指定 Unix 毫秒时间，再加 `"everyMs":3600000` 可设置每小时触发。进程停止期间不会执行规则，重新启动后补一次已到期的定时任务。用 `trigger remove review --yes` 停止后续触发。
