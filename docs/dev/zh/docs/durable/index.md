---
title: "概览"
description: "了解 AgentScope Durable 的运行架构、任务控制与恢复能力，以及 Session、Thread、Turn、Run 和 Step 的关系。"
en_link: /dev/en/docs/durable/index
---

AgentScope Durable 为 Harness 提供持久执行能力。应用提交的请求一经受理，就成为可独立查询和控制的任务（**Turn**）。Durable 保存任务的执行进度、等待条件和已收到的结果。客户端可以断开后重新观察任务，兼容的执行实例可以在原进程退出后接手任务。

## 按任务查找

- [第一次运行](/dev/zh/docs/durable/quickstart)介绍如何提交任务并查看执行结果。
- 客户端断线后，按[会话事件](/dev/zh/docs/durable/features/session-events)中的游标规则恢复订阅。执行进程退出后，按[中断与恢复](/dev/zh/docs/durable/features/interruption-recovery)检查任务状态。
- 需要把工具放到独立环境执行时，查看 [Brain 与 Hands 分离部署](/dev/zh/docs/durable/deployment/brain-and-hands)。

## 总体架构

`DurableRuntime` 作为 Java 组件嵌入应用进程，与 Harness 一起运行。`HarnessAgent` 负责模型推理、工具选择和权限检查。Runtime 受理和调度 Turn，通过 `SessionBackend` 保存执行记录。`AgentScopeAdapter` 将两者连接起来，根据 Thread 绑定的 Agent 定义构建 HarnessAgent，并接入原生执行日志，使 Agent 能从已提交的位置继续。

![应用进程内的会话 API 调用 DurableRuntime。Runtime 通过 AgentScopeAdapter 驱动 HarnessAgent，通过 SessionBackend 读写进度。图中的模型服务和持久存储在进程外。](/imgs/durable-deployment/architecture-zh.svg)

1. **受理与调度。** 应用通过 Session 或 Thread 提交请求。后端持久受理后返回 Turn ID。有可用容量时，Runtime 领取已就绪的任务，由 Adapter 驱动 Agent 执行。
2. **推理与等待。** Agent 可以执行多轮推理和工具调用。需要审批、外部工具结果或信号时，Durable 保存等待条件和恢复位置。执行实例可以释放本次调用占用的容量，处理其他就绪任务。
3. **恢复与完成。** 等待条件满足后，兼容实例可以领取已就绪的原 Turn，将已确认的结果交回 Agent，继续推进任务。恢复需要实例能够访问原后端、匹配的 Agent 定义及所需的工具环境。

工具可以在 Harness 内直接执行，也可以通过执行器访问已有的远程服务。需要隔离工具环境或独立扩缩容时，可以选择 **Brain / Hands 分离部署**。在这种部署中，Brain 推进 Turn，Hands 执行指定工具。双方使用同一个执行 ID 交接命令和结果。[Brain 与 Hands 分离部署](/dev/zh/docs/durable/deployment/brain-and-hands)

![可选的 Brain / Hands 分离部署。Brain 向 Hands 派发工具命令，Hands 按原执行 ID 回传结果。兼容的 Brain 可以接手同一 Turn。](/imgs/durable-deployment/brain-and-hands-zh.svg)

<span id="什么时候使用-durable" />
<span id="when-to-use-durable" />

## 核心价值

Harness 保存对话上下文并驱动 Agent 执行。Durable 进一步记录请求是否已受理、外部操作是否已有结果，以及 Agent 是否已应用该结果。应用可以据此决定重连后展示什么、重启后从哪里继续，以及哪些外部操作仍需核实。

以下以 AgentScope 原生接入说明推理、工具和协作能力。其他框架的支持范围见[框架适配](#框架适配)。

### 用户可以做什么

- **提交与重连。** 提交后即可离开。重新打开同一任务，可以查看当前进度、等待原因和最终结果。如果受理回执丢失，应用可在同一 Thread 上使用原请求 ID 和相同输入重试，找回已受理的 Turn。
- **调整当前任务或安排后续任务。** 补充指令可以在当前 Turn 的执行边界生效。独立的后续请求进入队列，开始前可以编辑或撤回。[多端协作](/dev/zh/docs/durable/features/multi-client)
- **控制执行。** 用户可以请求暂停、恢复或取消任务。暂停在 Agent 可以保存进度并交还执行权的边界生效，已经发出的工具调用可能继续执行。Turn 进入暂停状态后，即使结果到达，也会等待用户恢复。
- **跨端审批。** 有权限的用户可以在其他客户端查看并答复待处理的审批。Durable 将决定关联到原工具调用，参与者可以观察同一任务的后续进度。

### 开发者可以做什么

- **恢复中断的执行。** 兼容实例可以复用已保存的模型决定与工具结果。对于外部效果不确定的操作，应用可以通过工具提供方查询原操作，或由授权人员核实，再将确认结果交回原调用。[中断与恢复](/dev/zh/docs/durable/features/interruption-recovery)
- **定义可恢复的工具。** 开发者声明工具的业务阶段、等待条件和截止时间。Durable 保存阶段进度，接收回调或在到期后调度。应用还可以保存后续 Turn 可读的业务状态。[工具执行环境](/dev/zh/docs/durable/features/tool-execution)
- **提供一致的进度视图。** 客户端可以先读取当前快照，再订阅后续事件，断线后补读已提交的变化。任务图支持查询模型调用、工具执行、委派关系和阻塞原因。[会话事件与重连](/dev/zh/docs/durable/features/session-events)
- **跟踪子 Agent 的工作。** 父任务可以等待子任务结果，也可以先完成当前答复，再由后台任务触发后续处理。Durable 保存委派关系和结果的交付位置，使接手实例仍能找到原任务。[子 Agent 与后台任务](/dev/zh/docs/durable/applications/super-agent)

## 核心概念

Session、Thread 和 Turn 确定任务属于哪个会话、使用哪段上下文以及在处理哪次请求。AgentScope 原生适配器还会通过 Run 和 Step 记录 Agent 的执行过程。

![Session 包含一个或多个 Thread，每个 Thread 按顺序推进 Turn。一个 Turn 可以有多次 Run，每个已执行的 Step 都归属于一次 Run。](/imgs/durable-execution-model-zh.svg)

- **Session** 是业务会话，由 namespace 和 `sessionId` 标识。它包含主 Thread 和按需创建的其他 Thread，并提供会话范围的公共时间线。
- **Thread** 绑定 Agent 定义，维护独立的对话上下文和 Turn 队列。同一 Thread 按序推进 Turn。队首等待或暂停时，后续 Turn 继续排队。不同 Thread 可以并行。
- **Turn** 是一次被持久受理的完整任务，通过 `turnId` 查询和控制。一个 Turn 可以经历多轮模型推理，每轮可以直接生成答复，也可以请求一个或多个工具。
- **Run** 是 Agent 为某个 Turn 发起的一次实际调用。尚在排队的 Turn 可以没有 Run。同一 Turn 在中断或等待后再次调用 Agent 时，会产生新的 Run。
- **Step** 是 Run 内可定位的执行步骤，关联模型请求、工具调用或结果应用。恢复时可以用一个 Step 将已有工具结果交回 Agent，再在后续 Step 发起模型请求，因此 Step 数和模型调用次数可以不同。

### 执行身份与恢复

| 对象 | 接手时的行为 |
| --- | --- |
| Session、Thread、Turn | 沿用原来的身份与队列位置。客户端重新连接只恢复观察，执行进度仍以原 Turn 为准。 |
| Run、Step | 接手实例实际调用 Agent 时创建新的 `runId`，后续步骤获得新的 `stepId`。之前的 Run 和 Step 保留在同一 Turn 的执行历史中。 |
| 工具调用与外部执行 | `callId` 标识原工具调用，已交给执行器的操作由 `executionId` 标识。恢复时沿用原操作身份。工具记录的 `origin` 指向发起调用的 Run 和 Step，`appliedAt` 指向结果进入 Agent 上下文的位置，两者可以分属不同 Run。 |

### 状态与恢复记录

| 概念 | 职责 |
| --- | --- |
| Agent 定义与绑定 | Thread 固定 Harness 名称、定义版本和状态版本，Runtime 据此匹配可接手的适配器。 |
| Checkpoint 与 Commit | Checkpoint 标记已保存的恢复位置，Adapter 根据 Thread 的原生日志和检查点恢复执行上下文。可恢复工具还可以在一次原子提交中保存下一阶段、等待条件和业务状态。[检查点](/dev/zh/docs/durable/internals/checkpoints) |
| Interaction 与 Signal | Interaction 表示需要答复的交互，答复绑定到原交互。Signal 将外部事件交给指定 Turn，可唤醒正在等待匹配信号的工具。 |
| 工具阶段与 ThreadState | 阶段记录一次工具调用的私有进度。`defineTool` 定义可恢复工具，`defineTask` 可复用其中的阶段逻辑。ThreadState 保存同一 Thread 的多个 Turn 可以共享的业务状态。 |
| 历史、事件与任务图 | Thread 历史保存公开消息，Session 事件记录对外可见的变化。`turn.taskGraph()` 展示单个 Turn 的执行关系和等待状态。 |

## 框架适配

`DurableRuntime` 统一受理请求、管理队列、保存 Turn 并调度接管。**适配器决定了任务的恢复位置和客户端能看到的执行进度。** 同一 Thread 上的请求按序执行，是否自动带入上一轮对话取决于适配器。

AgentScope 接入原生推理循环。Spring AI 可以托管整次客户端调用，也可以接管工具调用。Spring AI Alibaba 通过可选的 `durable-saa` Profile 接入图检查点和中断。LangChain4j 一列以应用实现的同步文本适配器为准。点击表头查看各入口的配置和限制。

| 核心功能 | [AgentScope](/dev/zh/docs/durable/adapters/agentscope) | [Spring AI](/dev/zh/docs/durable/adapters/spring-ai) | [Spring AI Alibaba](/dev/zh/docs/durable/adapters/spring-ai-alibaba) | [LangChain4j](/dev/zh/docs/durable/adapters/langchain4j) |
| --- | --- | --- | --- | --- |
| [持久运行](/dev/zh/docs/durable/features/durable-execution) | 原 Turn 接管 | 原 Turn 接管 | 原 Turn 接管 | 原 Turn 接管 |
| [中断与恢复](/dev/zh/docs/durable/features/interruption-recovery) | 模型回复、工具与等待条件 | 整次调用，或托管工具边界 | 图检查点，可增加工具边界 | 整次调用 |
| [会话管理（Session Event Stream）](/dev/zh/docs/durable/features/session-events) | Turn、推理步骤、工具、实时增量 | Turn，托管时另有审批与工具事件 | Turn、图中断、托管工具事件 | Turn 状态 |
| [工具执行环境](/dev/zh/docs/durable/features/tool-execution) | 本地、客户端、外部执行器 | 仅 `forTools` 显式路由的工具 | 仅 `DurableGraphTool` 显式路由的工具 | 不支持工具托管 |
| [多端协作](/dev/zh/docs/durable/features/multi-client) | 任务控制、审批、插话 | 任务控制，可选工具审批 | 任务控制、审批、图信号 | 任务控制 |
| [上下文压缩管理](/dev/zh/docs/durable/features/context-compaction) | `HarnessAgent` 支持 | 由应用管理 | 由图管理 | 由应用管理 |
| [配额与使用跟踪](/dev/zh/docs/durable/features/quotas-and-usage) | 模型预算、模型与工具用量 | 仅统计托管工具次数 | 仅统计托管工具次数 | 未接入模型计量 |

**任务控制**包括多端查看、排队、暂停、恢复和取消。暂停在可交还执行权时生效，外部操作可能仍在进行。

各入口都可配置 `recoveryPolicy` 处理可重试的执行失败。调用次数与 token 预算要求适配器接入模型计量。未接入时，启用这两类上限会在执行前使 Turn 失败。

## 继续阅读

| 章节 | 适合何时阅读 |
| --- | --- |
| [快速开始](/dev/zh/docs/durable/quickstart) | 接入 Agent，提交并观察第一个 Turn。 |
| [核心功能](/dev/zh/docs/durable/features/durable-execution) | 从持久运行开始，了解审批、会话事件和工具执行。 |
| [生产部署架构](/dev/zh/docs/durable/deployment/in-process) | 从应用同进程部署开始，了解何时分离 Brain 与 Hands，以及如何选择 SSE/HTTP 或 RocketMQ。 |
| 应用场景 | 用 [Managed Agents](/dev/zh/docs/durable/applications/managed-agents) 部署托管平台，用 [Personal Agent](/dev/zh/docs/durable/applications/personal-agent) 在本机或托管平台上接续任务，用 [Super Agent](/dev/zh/docs/durable/applications/super-agent) 组织多 Agent 分工。 |
| [工作原理](/dev/zh/docs/durable/internals/checkpoints) | 了解 Harness 状态重建、[调度与接管](/dev/zh/docs/durable/internals/turn-scheduling)、[模型回复重放](/dev/zh/docs/durable/internals/model-recovery)、[工具结果应用](/dev/zh/docs/durable/internals/tool-recovery)和[跨实例交接](/dev/zh/docs/durable/internals/brain-and-hands)。 |
