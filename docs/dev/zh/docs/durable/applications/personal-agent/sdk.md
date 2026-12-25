---
title: "SDK 与跨环境接续"
description: "用 TypeScript SDK 连接两种后端，订阅和控制任务，在本机与托管平台间传递已完成的对话。"
en_link: /dev/en/docs/durable/applications/personal-agent/sdk
---

Personal Agent SDK 为 Node.js 应用提供一组会话操作。连接本机时，SDK 负责找到或启动 Java 进程。连接托管平台时，它复用 Managed Agents 客户端，通过 Gateway 提交请求。先选定运行位置，再决定是打开原会话，还是把已有结论带到另一个环境。

## 准备客户端

完成[本机构建](/dev/zh/docs/durable/applications/personal-agent/local)后，在 `agentscope-examples/personal-agent` 下可以直接运行源码示例。将 `new` 换成会话 ID 即可继续对话。

```bash
AGENTSCOPE_BACKEND=local node examples/typescript/chat.mjs new "Hello"
```

在自己的项目中使用时，先在示例目录执行 `pnpm run bundle`，再从项目目录运行 `npm install /绝对路径/生成的包.tgz`。该包包含当前操作系统和处理器对应的 Java 运行环境，要求 Node.js 22.13+。构建需要带 `jlink` 的 JDK。独立 CLI 和 ACP 分发方式见[打包说明](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/personal-agent/README_zh.md)。

## 创建会话和跟踪任务

本例默认使用当前目录的本机助手。要连接平台，设置 `AGENTSCOPE_BACKEND=managed`、Gateway 地址 `AGENTSCOPE_URL` 和已发布的 `AGENTSCOPE_AGENT`。示例从 `AGENTSCOPE_API_KEY` 读取应用密钥。也可省略 `apiKey`，沿用该地址对应的 CLI 登录配置。

```ts
import { AgentScopeClient } from "@agentscope-ai/personal-agent-sdk";

const managed = process.env.AGENTSCOPE_BACKEND === "managed";
const client = managed
  ? new AgentScopeClient({
      backend: "managed",
      endpoint: process.env.AGENTSCOPE_URL,
      apiKey: process.env.AGENTSCOPE_API_KEY,
    })
  : new AgentScopeClient({ backend: "local", workspace: process.cwd() });

const session = await client.createSession({
  title: "Project",
  requestId: "project-42-session",
  agentId: managed ? process.env.AGENTSCOPE_AGENT : undefined,
});
const snapshot = await session.snapshot();
const turn = await session.submit("Hello", { requestId: "project-42-msg-01" });
console.log(session.sessionId, turn.turnId);

for await (const update of turn.stream({
  cursor: snapshot.cursor,
  sequence: snapshot.sequence,
})) {
  console.log(update);
}
console.log(await turn.status());
```

在提交前取得快照，再从这个位置订阅，可以收到建立连接前已经提交的结果。`turn.stream` 跟踪这一个任务，收到终态后结束。若任务等待审批，可从另一个客户端处理。将示例中的固定请求号替换为每次操作独立生成并保存的 ID。回执丢失时用原 ID 和相同内容重试。

## 重新打开和操作原任务

应用要保存后端、账号和空间，或本机的项目、助手和版本，以及 `sessionId` 和 `turnId`。重新连接同一环境后，按保存的 ID 读取状态。下面的订阅会持续接收整个会话的变化，离开页面时结束迭代。

```ts
const reopened = await client.resumeSession(sessionId);
const task = reopened.getTurn(turnId);
console.log(await task.status(), await task.interactions());

for await (const update of reopened.subscribe({ fromSnapshot: true })) {
  console.log(update);
}
```

| 意图 | 操作 |
| --- | --- |
| 纠正当前任务的方向 | `task.steer(text)`，在后续可接收输入的位置生效 |
| 审批或拒绝工具请求 | 用 `task.interactions()` 核对操作和交互 ID，取得用户决定后调用 `task.approve(id, approved)` |
| 回传工具结果 | 对要求返回结果的交互使用 `task.respond(id, response)` |
| 请求停止 | `task.cancel()`，再用 `task.status()` 核对终态 |

按当前连接的能力展示操作入口。`sharing`、`teams`、`devices` 对应托管协作能力。`localResources` 允许操作本机资源。使用 `localAgent` 和 `revision` 可以指定本机助手和版本。

```ts
const capabilities = await client.capabilities();
if (capabilities.localResources) {
  const resources = await client.localResources();
  console.log(await resources.workspace.files());
  console.log(await resources.memory.search("language"));
  console.log(await resources.skills.list(), await resources.mcp.list());
}
```

## 把已完成的问答带到另一个环境

切换后端后，原任务仍属于原环境。若要在平台继续本机对话，请先登录目标平台，准备目标会话，设置原工作区和 `AGENTSCOPE_URL`。从 Personal Agent 示例目录运行以下命令。先检查预览中的内容，确认可以传送后，将 `DIGEST` 换成预览返回的摘要。

```bash
node cli/dist/index.js --agent atlas sync preview push SOURCE_SESSION
node cli/dist/index.js --agent atlas sync continue push SOURCE_SESSION TARGET_SESSION DIGEST "Continue the review" --yes
```

- `push` 从本机发往平台，`pull` 方向相反。源会话的所有任务和审批都要结束。只传递主 Thread 上成功完成的问答，序列化后最多 64,000 字节。内容变化后要重新预览。
- 目标会话收到这些问答和新指令，创建一个**新的 Turn**。原任务 ID、执行进度、工具和审批不会迁移。SDK 中对应 `AgentTransfer` 的 `preview` 和 `continue`。
- 助手定义可以单独发布。使用 `sync publish MODEL_ALIAS ENV_ID --request REQUEST_ID --yes` 发布名称和提示词，`sync update REMOTE_ID EXPECTED_VERSION --yes` 更新，`sync pull REMOTE_ID NEW_LOCAL_ID --yes` 创建本机配置。Skill 和文本附件用 `sync skill push WORKSPACE_ID NAME --yes` 或 `pull` 单独传递。密钥、项目记忆、MCP 和设备配对仍由各环境管理。
