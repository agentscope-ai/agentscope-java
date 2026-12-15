# Personal Agent

[English](README.md) · [完整多端协作指南](docs/managed-clients.md)

[Personal Agent SDK](sdk/typescript/)、CLI 和 ACP 编辑器都可以创建会话、提交任务、接收进度、审批工具和取消任务。选择 `local` 时，电脑上的 Java 进程运行 Harness 和 AgentScope Durable SDK。选择 `managed` 时，客户端通过 Gateway 访问 Managed Agents，还可以在 Web Chat 中接续会话、与他人协作或配对设备。两个模式的会话分别保存，切换模式不会迁移任务。

## 本地运行

准备 JDK 17 或更高版本、Maven、Node.js 22.13 或更高版本和 pnpm 11。从仓库根目录构建一次。

```bash
mvn -T1C -pl :personal-agent-local -am package -DskipTests
cd agentscope-examples/personal-agent
pnpm --dir ../managed-agents install --frozen-lockfile
pnpm install --frozen-lockfile
pnpm run build
```

```bash
node cli/dist/index.js --backend local new "My project"
node cli/dist/index.js --backend local send "/slow hello"
node cli/dist/index.js local status
node cli/dist/index.js --backend local status
```

`send` 打印会话和 Turn 标识后直接退出。默认的 `demo` 模型可以离线运行。`/slow` 会延迟约 6 秒答复，`/approve` 会请求授权读取工作区目录名。可在另一个终端用 `approve TURN_ID INTERACTION_ID` 批准，或在 ACP 编辑器里打开原会话审批。用 `chat` 进入连续对话，`watch` 持续查看事件。结束订阅或关闭终端后，后台任务继续运行。

- **进程和存储**。首次使用自动启动 Java，CLI、SDK 和 ACP 按工作区真实路径、助手 ID 和版本复用进程。默认工作区是当前目录，ACP 默认采用编辑器传入的 `cwd`。指定相同的 `--workspace /absolute/path` 或 `AGENTSCOPE_CWD` 即可在不同目录连接。进程只监听 `127.0.0.1` 的动态端口。会话数据库、连接凭据及日志保存在 `~/.agentscope/local/`，可用 `AGENTSCOPE_HOME` 指定父目录。请保护该目录，不要提交到仓库。
- **进程管理**。用 `node cli/dist/index.js local start|status|restart|stop` 管理当前工作区。`local status` 只查询进程，`status` 查询所选会话。意外退出后，下一次访问自动拉起 JVM，继续处理 Durable 已持久化的任务。主动停止后可以重新连接。用 `AGENTSCOPE_LOCAL_JAR` 指定预构建的 JAR。
- **模型与工具**。首次启动新工作区时可以设置 `DASHSCOPE_API_KEY` 并执行 `node cli/dist/index.js local start --model qwen-plus`。模型名称绑定到该工作区，重启时需再次提供密钥。模型服务会收到推理输入。项目指令、记忆和工具结果可能随请求发给模型，请选择可信项目。团队、设备、跨端共享等平台能力需要托管模式。
- **编辑器**。配置 ACP 命令为 `node`，参数为 `/绝对路径/acp/dist/index.js --backend local`。选择同一工作区后用 `session/list` 和 `session/load` 继续会话。退出编辑器只断开订阅。

## 让本地 Agent 使用工作区

将路径替换为项目目录。若之前已经运行旧版 JAR，重新构建后执行 `node cli/dist/index.js local restart`。

```bash
export AGENTSCOPE_BACKEND=local
export AGENTSCOPE_CWD=/absolute/path/to/project
node cli/dist/index.js workspace files
node cli/dist/index.js tools
node cli/dist/index.js chat
```

在 `chat` 中用自然语言交办任务。默认离线模型只识别预设的工具指令。可以先输入 `/read README.md`，检查调用参数后输入 `y` 批准，或直接回车拒绝。输入 `/remember - [user] Prefer Chinese` 并批准，输入 `/exit` 退出。在同一工作区用 `new` 创建另一个会话，再进入 `chat` 输入 `/recall Chinese`，即可检索之前保存的偏好。

- **工作区**。文件工具在项目内查找、读取和编辑文件。请用相对路径。根目录的 `AGENTS.md`（最多 64 KiB）提供项目指令。项目不会自动注册 MCP 服务。默认不开放 Shell。
- **记忆**。同一工作区的会话共享私有目录中的 `MEMORY.md` 和按日记录，任务历史按会话保存。通过 `memory list`、`memory get [路径]` 和 `memory search 关键词` 检查记忆。Agent 通过获批的 `memory_save` 显式写入，默认关闭自动提取。删除 `MEMORY.md` 会保留独立的 `memory/YYYY-MM-DD.md` 记录。
- **Skill**。用 `skill put` 安装或更新完整的 Skill。下方示例要求 `SKILL.md` 的 YAML 头包含 `name: review` 和 `description`，正文写操作指引。可追加一个 JSON 文件，将相对路径映射到文本内容。离线模型可以用 `/skill review` 或 `/skill review refs/guide.md` 读取正文或已安装的附件。
- **MCP**。把地址和工具名换成已启动的服务。默认使用 Streamable HTTP，旧版 SSE 加 `--transport sse`。注册时探测并保存所选工具，省略 `--tools` 会保存当时发现的全部工具。远程服务使用 HTTPS 或回环 HTTP，URL 中不能包含凭据。离线模型可以用 `/mcp desk echo {"value":"hello"}` 请求调用。

```bash
node cli/dist/index.js skill put review ./SKILL.md
node cli/dist/index.js skill list
node cli/dist/index.js mcp set desk http://127.0.0.1:8080/mcp --tools echo
node cli/dist/index.js mcp list
```

**授权与接续**。CLI 和 SDK 的资源管理操作由用户直接发起，写入会直接生效。CLI 删除命令需要 `--yes`。Agent 发起的文件写入、记忆保存和 MCP 调用经过 Harness 审批。可在 ACP 编辑器载入同一会话接手审批。ACP 的 `/workspace`、`/skills`、`/servers`、`/tools` 和 `/memory` 只查看资源，不发起推理。编辑器传入的 MCP 服务须与已注册的名称、协议和地址一致。

## 管理本机助手

在构建好 Java 示例和客户端后运行 `pnpm run bundle`。命令为当前操作系统和处理器生成两个包。构建机需要带 `jlink` 的 JDK、Node.js 22.13+、npm 和 tar。若 Node 的安装目录缺少许可证，请设置 `NODE_LICENSE` 指向对应发行版的许可证文件。

- **独立包**。核对 `SHA256SUMS` 后解压 `.tar.gz`，运行 `./agentscope/agentscope doctor`。该目录内含 Node、Java 运行环境和 `agentscope-acp`。把目录加入 `PATH` 后可以直接运行下面的命令。
- **npm 包**。用 `npm install ./文件名.tgz` 安装 SDK，执行 `npx --no-install agentscope doctor`。npm 包内含 Java 运行环境，需要本机安装 Node。直接使用源码时，可将下文的 `agentscope` 换成 `node cli/dist/index.js`。

运行 `agentscope setup` 进行交互式配置，或将下面的内容保存到 `atlas.json`，再创建一个能委派工作的助手。

```json
{
  "name": "Atlas",
  "prompt": "列出结论和依据。",
  "workers": { "research": "核对材料并列出依据" }
}
```

```bash
agentscope --backend local agent create atlas atlas.json
agentscope --backend local agent use atlas
agentscope --backend local new "资料整理"
agentscope --backend local send "/delegate research 核对材料"
agentscope --backend local tasks
agentscope --backend local inbox --follow
```

- **版本与工作区**。`agent use` 只选择当前项目的助手。`agent update atlas change.json` 合并配置并生成新版本。同一助手的不同版本使用各自的后台进程、会话、项目记忆和 MCP 配置。用 `agent revisions atlas` 查看版本号，使用 `--agent atlas --revision 版本号` 连接旧版，旧任务和触发器留在原版。`agent preferences atlas 文件` 和 `shared-skill put 名称 SKILL.md` 在该助手的多个项目和版本间共享。SDK 用 `localAgents` 管理配置，用 `new AgentScopeClient({ backend: "local", localAgent: "atlas", workspace, revision })` 固定执行位置。
- **模型**。默认 `demo` 可离线体验。要使用在线模型，请同时指定 `provider` 和 `model`，启动进程前通过环境变量提供密钥。`dashscope`、`openai`、`anthropic` 分别读取 `DASHSCOPE_API_KEY`、`OPENAI_API_KEY`、`ANTHROPIC_API_KEY`。`compatible` 还需 `baseUrl` 和 `AGENTSCOPE_COMPATIBLE_API_KEY`。不要在配置或提示词中保存密钥。
- **授权**。`shell`、`web`、`autoMemory` 和 `trustedReads` 默认关闭。`trustedReads` 会对该助手版本放行项目文件读取、查找和记忆检索。用 `disabledSkills` 禁用指定 Skill。开启 `shell` 后，获批的命令具有当前用户的系统权限。`workspace diff 路径` 查看文件工具记录的上一次文本变更，核对后用 `workspace undo 路径 --yes` 撤销。若内容已被另行修改，撤销会被拒绝。Shell 和外部服务的操作不在撤销范围内。
- **MCP**。`mcp set desk URL --bearer` 从本机进程启动时的 `AGENTSCOPE_MCP_DESK_TOKEN` 取令牌。更新令牌后运行 `local restart`。`mcp stdio desk /绝对路径/可执行文件 --yes -- 参数` 会在注册时启动本机程序，只使用可信的程序和参数。每次调用仍需审批。
- **后台任务**。每个子任务都有独立的 Thread。用 `tasks` 查看进度，`job cancel 任务ID` 取消子任务，`inbox --pending` 查看本机当前版本各会话的未完成工作。编辑器可以用 `/jobs` 和 `/triggers` 查看任务和触发器。

### 主动触发

将下面的规则保存为 `rule.json`，填入本地会话 ID。执行 `agentscope --backend local trigger add rule.json` 后，`trigger emit materials-ready batch-42` 会在该会话提交请求。重复投递同一事件时沿用原事件 ID。

```json
{"id":"review","sessionId":"SESSION_ID","prompt":"检查新增材料","event":"materials-ready"}
```

将 `event` 替换为 `"file":"notes.md"` 可监听项目文件，换成 `"at":1893456000000` 可指定 Unix 毫秒时间。需要重复执行时再加 `"everyMs":3600000`。本机后台进程负责检查规则。停机期间不会执行，重新启动时补一次已到期任务。`trigger list` 查看上一次执行，`trigger remove review --yes` 停止后续触发。

### 在两个环境间接续

登录 Managed Agents 后，用 `sync publish 模型别名 环境ID --request 请求ID --yes` 发布当前助手的名称和提示词，或用 `sync pull 远端ID 新本机ID --yes` 建立本机配置。`sync update 远端ID 预期版本 --yes` 更新指定版本。Skill 及其文本附件用 `sync skill push 工作区ID 名称 --yes` 或对应的 `pull` 单独传输。密钥、项目记忆、MCP 和设备配对分别管理。

```bash
agentscope --agent atlas sync preview push SOURCE_SESSION
agentscope --agent atlas sync continue push SOURCE_SESSION TARGET_SESSION DIGEST "基于以上结论继续核对" --yes
```

使用预览返回的摘要替换 `DIGEST`，请先检查消息中是否含有敏感信息。`push` 从本机发往平台，`pull` 方向相反。源会话需结束执行并完成审批。只传递主线程中成功完成的问答，目标会话会新增一个 Turn。源内容变化后需重新预览。SDK 可用 `new AgentTransfer(localClient, managedClient)` 的 `preview` 和 `continue` 完成同样的操作。

## 在应用中使用

在示例目录中运行 `AGENTSCOPE_BACKEND=local node examples/typescript/chat.mjs SESSION_ID "hello"`，也可以将会话 ID 换成 `new`。应用可以显式选择后端。

```ts
import { AgentScopeClient } from "@agentscope-ai/personal-agent-sdk";

const client = new AgentScopeClient({ backend: "local", workspace: process.cwd() });
const session = await client.createSession({ title: "My project" });
const turn = await session.submit("Hello", { requestId: crypto.randomUUID() });
console.log(session.sessionId, turn.turnId);
for await (const update of turn.stream()) console.log(update);
console.log(await turn.status());
```

本地模式下，可以直接管理上述资源。检查 `(await client.capabilities()).localResources` 可判断当前连接是否支持这些接口。

```ts
const resources = await client.localResources();
console.log(await resources.workspace.files());
console.log(await resources.memory.search("language"));
console.log(await resources.skills.list(), await resources.mcp.list());
console.log(await resources.tools());
```

重新连接时使用 `client.resumeSession(sessionId)` 和 `session.getTurn(turnId)`。提交回执丢失时用原 `requestId` 重试。用 `session.subscribe({ fromSnapshot: true })` 读取快照并订阅后续变化。使用 `{ backend: "managed", endpoint, apiKey }` 访问托管平台，也可复用 CLI 的登录配置。显式选项优先于 `AGENTSCOPE_BACKEND`。未指定模式时，有平台地址或相应凭据就连接托管平台，否则在本地运行。平台连接失败会报错。

## 接续托管会话

按 [Managed Agents 本地部署](../managed-agents/README_zh.md) 启动平台。在控制台 **Work → Chat** 中创建 Agent 和会话，在 **CLI** 标签中复制会话 ID。在另一个终端从仓库根目录执行，将 `SESSION_ID` 替换为该 ID。`admin` 凭据仅用于全新的本地环境。

```bash
cd agentscope-examples/managed-agents
printf '%s' admin | tools/managed-native.sh cli login --user admin
tools/managed-native.sh cli recent
tools/managed-native.sh cli open SESSION_ID
tools/managed-native.sh cli watch
```

`watch` 期间可在 Web Chat 提交消息。用 Ctrl+C 断开订阅，或在终端执行 `tools/managed-native.sh cli send '你好'`，回到原会话查看任务进展。

## 客户端与 SDK

- [CLI](cli/) 和 [ACP](acp/) 在本地共享用户配置。将编辑器的 ACP 命令设为 `tools/managed-native.sh` 的绝对路径，参数为 `acp`，然后选择原会话。
- [TypeScript 示例](examples/typescript/chat.mjs) 复用登录配置。继续在上述目录运行 `AGENTSCOPE_URL=http://127.0.0.1:18080 node ../personal-agent/examples/typescript/chat.mjs SESSION_ID`。按实际端口调整地址，追加消息即可提交并跟踪一轮任务。
- [Java 示例](examples/java/PersonalChat.java) 通过 [Java SDK](../managed-agents/sdk/java/README_zh.md) 访问会话。公共 [TypeScript SDK](../managed-agents/sdk/typescript/) 和 [Web Chat](../managed-agents/control-plane/console/) 也在平台目录维护。
- 设备配对、本地工具、跨会话记忆、共享权限、子任务和通知见[详细指南](docs/managed-clients.md)。

构建本地 JAR 并安装依赖后，在 Personal Agent 示例目录运行 `pnpm run test:local`，可使用临时工作区和离线模型验证多端接续与崩溃恢复。

CLI 和 ACP 的命令名为 `agentscope` 和 `agentscope-acp`，保留 `saa` 和 `saa-acp` 别名。优先读取 `AGENTSCOPE_URL`、`AGENTSCOPE_HOME`、`AGENTSCOPE_TOKEN_FILE` 等配置，未设置时兼容同名 `SAA_*` 变量。
