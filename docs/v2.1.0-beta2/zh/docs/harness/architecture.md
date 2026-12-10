---
title: Harness 架构
description: 跟着一次请求走完 HarnessAgent：从身份和工作区加载，到模型输入、工具、事件，以及状态在哪些位置保存。
en_link: /v2.1.0-beta2/en/docs/harness/architecture
---

`HarnessAgent` 运行的推理与行动循环和 `ReActAgent` 是同一个，并在它周围配齐了一个长时间工作的助手需要的东西：提供指令和文件的工作区，每一步都重新构建并控制在预算内的模型输入，读写文件、执行命令和委派任务的工具，以及记录发生过什么的执行日志。本页先跟着一次请求走过这些部分，再列出可以开启的能力。

还没有运行过 Agent 的话，先看[快速开始](/v2.1.0-beta2/zh/docs/quickstart)。

## 跟踪一次请求

以快速开始里的请求为例：Alice 问现在几点，以及怎样准备她的分享。应用用 `userId=alice` 和 `sessionId=first-session` 调用 `agent.streamEvents(message, ctx)`。

```mermaid
flowchart TD
    A["应用调用<br/>call / streamEvents"] --> B["1 确定身份<br/>agentId · userId · sessionId · threadId"]
    B --> C["2 打开 Thread<br/>取得写入租约，恢复工作状态"]
    C --> D["3 加载工作区材料<br/>AGENTS.md、技能、MEMORY.md"]
    D --> E["4 构建模型输入<br/>指令、历史、状态、参考材料<br/>超出预算时压缩或卸载"]
    E --> F["5 模型请求"]
    F --> G{"模型要求<br/>调用工具？"}
    G -- 是 --> H["6 对每个工具：<br/>检查权限，执行"]
    H --> E
    G -- 否 --> I["7 最终消息<br/>释放租约"]

    J[("Thread 执行日志")]
    C -. "提交：运行开始" .-> J
    F -. "请求发出前提交<br/>回复结束时提交" .-> J
    H -. "派发前提交<br/>结果确定时提交" .-> J
    I -. "提交：运行结束" .-> J

    F == "文本和工具调用事件" ==> K["应用<br/>或前端"]
    H == "工具进度和结果事件" ==> K
```

实线箭头是这次请求的控制流。虚线箭头是写入 Thread 执行日志的位置。粗箭头是请求运行期间发给调用方的事件，只有 `streamEvents` 才有。

1. **确定身份。** builder 上的 `agentId`，加上 `RuntimeContext` 里的 `userId`、`sessionId` 和 `threadId`，确定一个 Thread，也就是这次请求要接着往下走的那条对话线。同一组值也决定了用户在工作区里使用哪个目录。
2. **打开 Thread。** Harness 取得 Thread 执行日志上的写入租约，这样不会有第二个调用同时写入这段会话，然后从最新的检查点恢复工作状态。没有日志的 Thread 从空开始。
3. **加载工作区材料。** `AGENTS.md`、技能目录、`MEMORY.md` 和其他工作区文件在这次请求里读取一次。所以修改 `AGENTS.md` 会在下一次请求生效，不需要重新构建 Agent。
4. **构建模型输入。** 每次模型请求之前，Harness 把系统指令、对话、当前任务状态和参考材料组装成一个请求。对话超出模型的预算时，较早的部分会被总结，过大的工具结果会被替换成指向文件的引用。[上下文管理](/v2.1.0-beta2/zh/docs/harness/context)说明模型看到的是什么，以及为什么。
5. **模型请求。** 请求发出之前提交一次日志，回复完整之后再提交一次。回复到达的过程中，文本和工具调用的片段作为事件发出。
6. **工具执行。** 对模型要求的每个工具，权限系统决定允许、拒绝还是询问用户。允许的调用在派发之前提交到日志，结果确定之后再提交一次。然后循环带着结果回到第 4 步。
7. **结束。** 模型不再要求调用工具时，返回最终消息，日志记录运行结束并写入最后一个检查点，工作状态的一份副本写入状态存储，写入租约被释放。开启了长期记忆时，随后有一个后台任务从对话里提取事实。

### 哪些只发生一次，哪些会重复

| 范围 | 发生的事情 | 带来的结果 |
| --- | --- | --- |
| 每次请求一次 | 确定身份、取得写入租约、恢复状态、加载工作区、最终保存 | 工作区文件的修改从下一次请求开始生效。一次请求独占这段会话 |
| 每个推理步骤一次 | 构建模型输入、检查预算、必要时压缩、读取动态上下文来源、模型请求前后提交日志 | 模型输入始终是最新的。一次很长的请求可以在中途被压缩 |
| 每次工具调用一次 | 权限判定、派发前和结果确定后提交日志、卸载过大的结果 | 结果已经记录的工具，在会话继续时不会再执行 |

一次请求并不是只在结束时保存。进程在中途停止时，日志停在最后一次提交处，同一个 Thread 上的下一次调用从那里继续。已经派发、但没有记录结果的工具，是唯一需要你来做决定的情况。[状态与恢复](/v2.1.0-beta2/zh/docs/harness/state#续接一次没有跑完的调用)逐一说明了每种情况。

<span id="核心工作原理" />
<span id="状态怎么流转" />

## Builder、实例和上下文

三个对象有三种不同的生命周期，把它们分清楚可以避免大部分并发错误。

| 对象 | 生命周期 | 持有的内容 |
| --- | --- | --- |
| `HarnessAgent.Builder` | 整个应用。启动时配置一次，然后共享 | 模型、指令、工具、工作区、文件系统模式、middleware |
| `HarnessAgent` | 一次请求。用 `builder.build()` 创建，执行结束后关闭 | 正在运行的循环及其资源 |
| `RuntimeContext` | 一次请求 | `userId`、`sessionId`、`threadId` 和请求级属性 |

会话不属于其中任何一个。它保存在 Thread 执行日志里，通过 `RuntimeContext` 里的身份重新找到，所以新的实例或新的进程都能继续同一段对话。[智能体](/v2.1.0-beta2/zh/docs/building-blocks/agent#实例生命周期)用代码展示了这个生命周期，也说明了使用一个长期存活实例的做法。

## 选择调用方式

- **获取回复，或把 Agent 作为工作流里的一步**：`call(input, ctx)`。
- **在当前请求内展示实时文本和工具进度**：`streamEvents(input, ctx)`。
- **把工作作为持久任务运行，可以排队、接受补充要求、不随请求结束，并能被另一个进程接管**：[Durable](/v2.1.0-beta2/zh/docs/durable/index)。

直接调用能让会话持续下去，并把它记录在执行日志里，但这次执行属于调用方：调用方取消或进程停止时，工作随之停止，只有应用再次调用时才会继续。Durable 补上了任务记录、队列和接管。它通过适配器运行 `ReActAgent` 或 `HarnessAgent`，并不要求使用 Harness。已经有工作流调度器的应用，可以继续使用直接调用，由这个调度器决定什么时候调用。

## 能力一览

每项能力都在 builder 上配置，或者通过在工作区里放置文件来配置。

| 能力 | 提供什么 | 配置 | 默认 | 详细文档 |
| --- | --- | --- | --- | --- |
| 工作区 | 以文件形式存在的指令、知识、技能、子 Agent 声明和工具配置 | `.workspace(path)` | 工作目录下的 `.agentscope/workspace` | [工作区](/v2.1.0-beta2/zh/docs/harness/workspace) |
| Thread 执行日志 | 会话连续性、历史、检查点 | `.threadJournalStore(...)`、`.journalEnabled(false)` | 开启，和工作区文件存在一起 | [状态与恢复](/v2.1.0-beta2/zh/docs/harness/state) |
| 对话压缩 | 输入过大时，用一份总结替换较早的消息 | `.compaction(...)` | 开启 | [上下文管理](/v2.1.0-beta2/zh/docs/harness/context) |
| 大工具结果卸载 | 超过 80,000 字符的结果写入文件，模型拿到预览和路径 | `.toolResultEviction(...)` | 开启 | [上下文管理](/v2.1.0-beta2/zh/docs/harness/context) |
| 长期记忆 | 通过 `MEMORY.md` 跨会话保留的事实 | `.enableLongTermMemory()`、`.memory(...)` | 关闭 | [记忆](/v2.1.0-beta2/zh/docs/harness/memory) |
| 文件系统模式 | 本地磁盘加 shell、共享存储，或沙箱 | `.filesystem(...)` | 本地磁盘加 shell | [文件系统](/v2.1.0-beta2/zh/docs/harness/filesystem) |
| 沙箱 | 文件和命令在隔离环境里运行 | `.filesystem(new DockerFilesystemSpec()...)` | 关闭 | [沙箱](/v2.1.0-beta2/zh/docs/harness/sandbox) |
| 子 Agent | 把工作委派给子 Agent，同步或后台执行 | `.subagent(...)`，或 `subagents/` 下的声明文件 | 提供一个 `general-purpose` 子 Agent | [子 Agent](/v2.1.0-beta2/zh/docs/harness/subagent) |
| 技能 | 按需加载的可复用指令 | 工作区里的 `skills/`、`.skillRepository(...)` | 加载工作区里的技能 | [技能](/v2.1.0-beta2/zh/docs/harness/skill) |
| 计划模式 | 一个只读阶段，以交给用户批准的计划结束 | `.enablePlanMode()` | 关闭 | [计划模式](/v2.1.0-beta2/zh/docs/harness/plan-mode) |
| MCP 与工具白名单 | 声明的 MCP server，以及按工具的允许或拒绝 | 工作区里的 `tools.json` | 不限制 | [工作区](/v2.1.0-beta2/zh/docs/harness/workspace) |
| 重复失败提醒 | 模型反复发起同一个失败调用时给一条简短提醒 | `.disableRepeatedFailureGuard()` | 开启 | [工具](/v2.1.0-beta2/zh/docs/building-blocks/tool#工具重复失败) |
| Channel | 面向消息类入口的会话路由、按会话的顺序保证和流式输出 | `agent.channel(...)`、`GatewayBootstrap` | 关闭 | [Channel](/v2.1.0-beta2/zh/docs/harness/channel) |
| 持久任务 | 排队、补充要求、暂停和接管 | `DurableRuntime` | 独立模块 | [Durable](/v2.1.0-beta2/zh/docs/durable/index) |

<span id="核心组件" />

## 工具重复失败

`HarnessAgent` 在请求期间观察工具结果。模型反复发起一个以同样方式失败的调用，或者反复拿到完全相同的结果时，Harness 会在下一次模型请求里加一条简短的提醒。它不会重试工具、改写参数或中止运行。用 `.disableRepeatedFailureGuard()` 可以关闭。失败的分类方式、触发阈值，以及自定义工具可以设置的元数据，见[工具](/v2.1.0-beta2/zh/docs/building-blocks/tool#工具重复失败)。

## 自己加 middleware 时要注意什么

middleware 在循环的固定位置插入行为，不需要替换 Agent 类。

- 用 `.middleware(...)` 注册。你的 middleware 在 Harness 内置的 middleware 之前运行。
- 从这次调用的 `RuntimeContext` 读取当前身份，不要从共享对象的字段上读。
- 通过 `harnessAgent.getWorkspaceManager()` 读写工作区文件。它在本地、共享存储和沙箱模式下都能正确解析路径。`java.nio.Files` 始终写入宿主机磁盘，在本地模式之外会写到错误的地方。

[中间件](/v2.1.0-beta2/zh/docs/building-blocks/middleware)列出了挂载点和内置的 middleware。

<span id="模型输入的统一构建" />

## 相关文档

- [状态与恢复](/v2.1.0-beta2/zh/docs/harness/state) — 每一类状态、它存在哪里，以及重启后哪些能继续
- [上下文管理](/v2.1.0-beta2/zh/docs/harness/context) — 每一步模型看到什么，压缩与卸载
- [工作区](/v2.1.0-beta2/zh/docs/harness/workspace) — 目录结构、指令与参考文件、`tools.json`
- [文件系统](/v2.1.0-beta2/zh/docs/harness/filesystem)和[沙箱](/v2.1.0-beta2/zh/docs/harness/sandbox) — 文件和命令在哪里运行，由谁共享
- [子 Agent](/v2.1.0-beta2/zh/docs/harness/subagent) — 委派、后台任务和结果送达
- [Thread 执行日志与恢复](/v2.1.0-beta2/zh/docs/harness/session-log) — 执行日志事件、存储后端和恢复 API
- [教程：一个笔记助手](/v2.1.0-beta2/zh/docs/harness/tutorial) — 一个应用，从第一次调用到两个用户
- [上生产](/v2.1.0-beta2/zh/docs/others/going-to-production) — 多副本配置与排障
