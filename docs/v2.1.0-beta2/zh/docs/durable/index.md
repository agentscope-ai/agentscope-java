---
title: Durable 概览
sidebarTitle: 概览
description: 了解何时使用 Durable，以及 AgentScope 如何让任务跨请求、审批、工具执行和服务重启继续推进。
en_link: /v2.1.0-beta2/en/docs/durable/index
---

Agent 查一笔订单，可能几秒就能给出答复。调查一笔重复扣款却可能要查两个系统，等财务复核，再通知客户。期间用户可能关闭页面，执行服务也可能发布新版本。AgentScope Durable 把应用已经受理的工作保存为一个 **Turn**。应用可以先返回任务 ID，稍后凭这个 ID 查进度、补充要求、回答审批或取回结果。

<span id="when-to-use-durable" style={{ display: "block", scrollMarginTop: "8rem" }} />

## 什么时候使用 Durable

判断依据是**请求结束或进程退出后，谁负责把任务做完**。一次很快的退款可能需要隔天审批，一次耗时很长的分析也可能已由现有工作流引擎托管。

| 应用需要什么 | 选择哪一层 | 怎么接入 |
| --- | --- | --- |
| 在一次调用内推理、调用工具、观察结果并回答 | **Agent Loop**。调用方管理这次执行。 | 在 `ReActAgent.builder()` 上配置模型和工具，使用 `call(...)` 或 `streamEvents(...)`。 |
| 用工作区、技能、规划、记忆或子 Agent 延续上下文 | **Harness**。应用决定下一次何时调用 Agent。 | 配置 `HarnessAgent.builder()` 和工作区，通过 `RuntimeContext` 传入身份与会话。 |
| 先受理再执行，允许排队、等人或工具、跨实例接管，并向客户端提供同一个可控制的任务 | **Durable**。Runtime 负责已受理 Turn 的调度、等待与恢复。 | 注册已有 Agent，通过 `session.submit(...)` 提交，保存返回的 Turn ID。 |

已有工作流引擎如果负责排队、唤醒、恢复和交付结果，可以继续用它调用 Agent Loop 或 Harness。聊天历史能告诉 Agent 客户说过什么。一笔在途退款还需要原工具执行 ID、接收结果的 Turn，以及继续执行的条件。需要管理这些状态时，就适合引入 Durable。[Agent Loop](/v2.1.0-beta2/zh/docs/building-blocks/agent) · [Harness 架构](/v2.1.0-beta2/zh/docs/harness/architecture) · [快速开始](/v2.1.0-beta2/zh/docs/durable/quickstart)

## 从哪里开始

| 你想 | 阅读 |
| --- | --- |
| 不用模型 Key 先看它跑起来 | [快速开始](/v2.1.0-beta2/zh/docs/durable/quickstart)：两次离线运行，然后接入自己的 Agent |
| 理解其中的对象和进程 | [Durable 的组成](/v2.1.0-beta2/zh/docs/durable/concepts) |
| 对任务排队、插话、暂停、答复和取消 | [任务队列与运行控制](/v2.1.0-beta2/zh/docs/durable/core/turn-controls) |
| 做一个能跟进任务并重连的前端 | [事件流与 SSE](/v2.1.0-beta2/zh/docs/durable/core/events#做一个跟进任务的前端) |
| 让一个 Agent 把工作委派给其他 Agent | [Super Agent](/v2.1.0-beta2/zh/docs/durable/super-agent/index) |
| 了解故障后哪些会继续、哪些需要你核实 | [中断场景与故障恢复](/v2.1.0-beta2/zh/docs/durable/recovery#各个阶段留下了什么) |
| 选择部署方式 | [部署拓扑](/v2.1.0-beta2/zh/docs/durable/deployment) |

## 核心架构

通过 `AgentScopeAdapter.forReAct(...)` 或 `forHarness(...)` 接入已有 Agent，沿用它的模型、指令、工具和权限。API 把受理的任务写入 **SessionBackend**。**Brain** 认领就绪的 Turn 并驱动 Agent 推理，**Hands** 在所需的环境中执行分配给它的工具。应用可以先把这些角色放在同一进程、用 SQLite 存储，再按需将 Brain 接入共享 PostgreSQL，把 Hands 部署到专用网络或计算节点。[Durable 的组成](/v2.1.0-beta2/zh/docs/durable/concepts) · [部署架构](/v2.1.0-beta2/zh/docs/durable/deployment)

```mermaid
flowchart LR
    App["业务应用"] <-->|提交、观察、控制| Api["会话 API / HTTP 宿主"]
    Api <-->|任务与公开事件| Store[("SessionBackend")]
    Brain["Brain · DurableRuntime"] <-->|租约与检查点| Store
    Brain <-->|推理与权限检查| Agent["AgentScope Agent"]
    Brain <-->|工具调用与结果| Hands["Hands · 工具执行器"]
    Hands <-->|按执行 ID 启动或查询| Tool["沙箱 / 业务工具"]
```

## 让应用可以独立管理一项任务

把一张工单映射为 **Session**。其中每个 **Thread** 有自己的上下文和队列。一次提交产生一个 **Turn**，Agent 为完成它发起的一次调用记为一个 **Run**。接管后可能产生新的 Run，业务系统仍查询原 Turn。

```java
// runtime 中已注册名为 "orders" 的 Agent 定义。
var key = new SessionKey("support", "ticket-4821");
var session = runtime.createSession(key, "orders");
var turn = session.submit("message-17", "查一下订单 4821 为什么重复扣款。");
var turnId = turn.turnId();

// 后续请求连接同一后端即可查询原任务。
var progress = runtime.getSession(key).getTurn(turnId).progress();
```

提交回执丢失时，在同一 Thread 用原请求 ID 和原输入重试，就能找回这次提交。业务服务也可以传入包含文本和凭证图片的 `DurableMessages.Input`，按工具 schema 传递订单号和金额，再读取结构化的消息和工具结果。多个调查需要独立推进时，创建不同 Thread，各自选择 Agent 定义。一个 Thread 等待审批期间，另一个仍可工作。[执行模型](/v2.1.0-beta2/zh/docs/durable/core/execution-model) · [公共 API 与协议适配](/v2.1.0-beta2/zh/docs/durable/core/public-api)

## 能恢复到哪里

假设模型正在生成工具调用时服务重启。原 Brain 的租约到期后，兼容实例能接管同一 Turn。直连模型尚未提交的回复可能重新生成，完整保存的回复则可以复用。对于路由到 Hands 的工具，Brain 将调用意图和原生检查点一起提交。接管者因此能找回原执行 ID，接着等结果，或把已经记录的结果应用到下一轮推理。[中断场景与故障恢复](/v2.1.0-beta2/zh/docs/durable/recovery)

遇到暂时性错误，运行时可按配置退避重试。如果退款已发出但回执丢失，应先向支付服务查询原交易。只有服务支持按同一身份幂等发起时，才能安全重试。无法查证的结果保留为 `UNKNOWN`。取消可以阻止后续工作，已经生效的退款或转账要由业务系统核实，并在需要时执行补偿。[重试与结果核实](/v2.1.0-beta2/zh/docs/durable/core/retry)

## 在工具执行前接入业务审批

同一个订单 Agent 可以直接查单，退款则需要主管批准。用原生权限规则为退款工具配置 `ASK`，由应用校验谁有权查看这张工单、谁能审批这笔金额。需要按业务规则改写参数、阻止调用或处理返回值时，可以注册 `AgentScopeToolHooks`。适配器在审批或执行前保存策略决定与实际参数，恢复时沿用已记录的决定。[工具策略与结果处理](/v2.1.0-beta2/zh/docs/durable/core/async-tools)

主管第二天打开审批台时，用 `turn.pendingInteractions()` 查到原请求，应用完成授权后通过 `turn.respond(...)` 提交决定。等待期间可释放 Agent 调用。若工具须由客户设备执行，例如上传本机凭证，可让客户端通过 `respondTool(...)` 交回结果。需要等待业务回调或到期时间时，自定义适配器可以持久化 `WaitCondition`，由匹配的 `turn.signal(...)` 或截止时间唤醒。[审批、外部输入与等待](/v2.1.0-beta2/zh/docs/durable/core/interactions)

## 让长耗时工具在资源所在的环境执行

例如，让 Agent 生成一份测试脚本并在内网沙箱运行半小时。Brain 记录工具调用，Hands 在获准的环境中启动脚本。沙箱与命令记录仍可访问时，替换的 Worker 可以重连原命令，取回结果并交给原 Turn。工具权限控制的是这次沙箱调用，脚本能访问的文件、网络和凭据由沙箱配置约束。[长耗时异步工具](/v2.1.0-beta2/zh/docs/durable/core/async-tools)

若一批操作需要逐项授权、观察或恢复，可以将它们声明为工具子调用，由宿主校验清单，使用 `BatchExecutor` 顺序执行或限制并发数。它为每项保留执行身份和结果。把整段程序作为一次沙箱命令提交时，程序内部每条语句的进度与补偿由程序自己管理。[工具绑定与沙箱](/v2.1.0-beta2/zh/docs/durable/core/tool-bindings)

## 长对话、工作区与业务状态

连续调查多天，完整对话和工具输出往往超出模型窗口。Harness 可以卸载大结果、压缩较早的消息，使下一次推理仍有空间。Durable 负责保存执行进度，应用仍可查询已保留的消息和事件。客服想从某个结论尝试另一个方案时，可从已结清且保留的检查点 `fork` 新 Thread，或用 `forkSession` 开新会话。新分支继承该位置的原生上下文，已经发生的付款仍然有效。[上下文管理](/v2.1.0-beta2/zh/docs/harness/context) · [检查点与分支](/v2.1.0-beta2/zh/docs/durable/core/checkpoints)

任务也有消息以外的状态。通过 `binding.workspace()` 接入版本化工作区后，检查点记录本次调用使用的工作区版本，接管实例能读到同一份材料。若工单状态保存在外部数据库，可通过 `CommittedEventOutbox` 投递已提交事件，用稳定的事件 ID 在接收方去重后更新工单。外部文件和数据库由各自的存储负责持久化。[工作区接入](/v2.1.0-beta2/zh/docs/durable/deploy/embedding) · [事件投递](/v2.1.0-beta2/zh/docs/durable/core/async-tools)

发布新模型、提示词、技能或工具时，可以并行注册新版 Agent 定义供新 Thread 使用。已有 Thread 固定使用原定义和状态版本。保留相应工厂、工具绑定与工作区访问，旧任务就能在发布后按原条件继续，包括昨天已经送审的工具调用。[宿主与版本配置](/v2.1.0-beta2/zh/docs/durable/deploy/embedding)

## 独立运行的 Job

Router 可以把复现和评审分给不同的子 Agent。评审 Agent 可以选择自己的模型、只读工具和工作区。父 Turn 需要子结果才能回答时，使用持久委派。Durable 在同一事务中记录父调用与子 Turn 的对应关系，父端恢复后找回同一个子任务。[Super Agent 模式](/v2.1.0-beta2/zh/docs/durable/super-agent/orchestration)

如果 Router 还要继续接待用户，可用 `start_job` 派发后台工作，先结束父 Turn。稍后用 `get_job` 取结果，或在子任务完成、父队列空闲时唤醒 Router。停止等待后，后台 Job 仍可继续。确实需要停止它时，针对该 Job 调用 `cancel_job`。这使慢任务可以独立推进，也给应用明确的取消对象。[后台 Job](/v2.1.0-beta2/zh/docs/durable/super-agent/jobs)

## 让应用订阅执行过程

同一张工单可以同时出现在客服聊天窗口、主管审批台和后台服务中。获授权的客户端可从快照加入，订阅同一任务的公开事件。后续要求用 `submit` 排队，调查中的订单号填错了则用 `steer` 给当前 Turn 插话。编辑排队中的输入或恢复已暂停的任务时，提交界面读到的版本，避免把另一位操作者刚做的修改覆盖掉。[任务队列与运行控制](/v2.1.0-beta2/zh/docs/durable/core/turn-controls)

前端可显示实时文字片段，再以已提交的完整消息更新界面。断线后按游标续读，游标过期则从快照重建。排查一次退款时，还可以回看保留的工具、审批和终态事件，并按 Run 查询模型尝试次数和已知用量。审计和评估服务可以独立消费这段记录。重放公开事件可以还原应用看到的过程，Brain 从原生检查点恢复实际执行。[事件流与 SSE 格式](/v2.1.0-beta2/zh/docs/durable/core/events) · [模型调用与用量](/v2.1.0-beta2/zh/docs/durable/core/model-execution)
