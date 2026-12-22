---
title: "Brain 与 Hands 分离部署"
description: "把工具部署到独立的执行环境，了解 Brain 如何交接调用、释放执行容量，以及 Hands 如何通过 SSE/HTTP 或 RocketMQ 交回结果。"
en_link: /dev/en/docs/durable/deployment/brain-and-hands
---

有些工具需要访问内网服务或使用专用凭据，有些需要在沙箱中长时间运行。可以把这些工具交给独立的 **Hands Worker**，让推理和工具执行分别扩容。其他工具仍可在[应用进程内](/dev/zh/docs/durable/deployment/in-process)执行。

**Brain** 是内嵌 `DurableRuntime` 的应用实例。它运行 Agent 的推理循环，调用模型，并按 Harness 的权限策略决定能否派发工具。**Hands** 在有权访问目标网络、凭据和工作区的环境中执行工具。两端共享工具契约，工具实现和访问目标系统所需的凭据可以只部署在 Hands。

如果已经有作业服务，可以直接通过 [Executor](/dev/zh/docs/durable/features/tool-execution#接入自己的作业服务) 提交作业，保存作业号并跟踪结果。下面介绍使用独立 Hands Worker 的两种部署方式。

拆分前可以先看[同一个 Turn 如何跨实例执行](/dev/zh/docs/durable/internals/brain-and-hands)，确认各副本需要共享哪些状态。

## 两端怎样接续同一次调用

1. **Brain 保存调用并派发。** Runtime 在派发前保存工具调用、执行标识 `executionId` 和 Agent 的恢复位置。Hands 收到命令后，先按这个标识将调用记入持久执行账本，再按绑定的环境执行。
2. **原 Turn 等待，Brain 处理其他请求。** 异步交接完成后，Brain 可以结束本次 Run，释放执行槽，处理其他 Thread 的就绪任务。原 Turn 仍在队首等待，同一 Thread 的后续请求继续排队。
3. **Hands 交回结果。** Runtime 按原执行标识保存结果。本轮需要的结果到齐后，任一兼容的 Brain 都可以接手原 Turn，在新的 Run 中把结果交给原工具调用，继续推理。

Brain 在等待期间下线，已交接的工作仍可在 Hands 继续。若 Hands 也重启，替换它的 Worker 需要读到原账本，并能重新连接工具使用的作业或工作区。无法确认外部操作是否生效时，先[核实原操作](/dev/zh/docs/durable/features/interruption-recovery#工具执行与结果返回)，避免重复执行。

两种部署都可以通过公共 Agent API 接收请求、通过[会话 SSE](/dev/zh/docs/durable/features/session-events)向用户推送进展。**下面两张图只展示工具通道。** 图中两端共用 PostgreSQL，分别保存 Turn 进度和工具执行账本。也可以分库，但同一角色的副本必须共享各自的记录。

## SSE/HTTP 部署

如果工具节点位于内网，只能主动向外建立连接，可以沿用现有 HTTP 基础设施。Hands 主动连接 Brain 的私有入口，工具节点无需对外开放监听端口。

![Hands 主动连接 Brain 的私有入口。Brain 沿 SSE 连接下发命令，Hands 通过 HTTP POST 回传受理回执和结果。](/imgs/durable-deployment/hands-sse-zh.svg)

**请求如何到达 Hands。** Agent API 将 Turn 写入 PostgreSQL，Brain 扫描就绪记录并取得租约。Hands Worker 主动建立私有 SSE 连接，入口沿这条连接推送工具命令。Hands 持久受理后用 HTTP POST 发送回执，执行完成后再用 POST 交回结果。

**断线后如何继续。** Hands 会重新建立连接。未获回执的命令可以在投递租约到期后重投，Hands 按原 `executionId` 识别重复命令。若结果已保存但尚未获得 Brain 确认，Hands 会从账本补送结果。用户关闭页面只会断开自己的会话流。

[配置私有 SSE 入口和 Worker](/dev/zh/docs/durable/deployment/sse-and-mq#worker-主动连接的-sse) · [运行双进程沙箱示例](/dev/zh/docs/durable/features/tool-execution#将沙箱工具部署到独立的-hands)

## RocketMQ 部署

已有 RocketMQ 集群、需要缓冲突发工具请求，或希望按工具类型独立扩展 Worker 池时，可以用消息队列传递工具命令和执行结果。

![Brain 分别通过命令和控制 Topic 派发工具调用和取消请求。Hands 通过更新 Topic 交回状态与结果。](/imgs/durable-deployment/hands-rocketmq-zh.svg)

**请求如何到达 Hands。** 在同时启用消息调度的部署中，Agent API 先将 Turn 写入 PostgreSQL，提交成功后发布就绪消息。Brain 收到消息后到数据库领取租约。需要执行工具时，Brain 向命令 Topic 发送请求。Hands 将命令记入账本后确认消费，通过更新 Topic 交回终态结果或需要核实的执行状态。取消请求走控制 Topic。Brain 查询时读取已保存的状态。

**积压或重投时如何继续。** Broker 可以缓冲工具命令。等待期间，原 Turn 和恢复位置保留在数据库中。Hands 按执行标识识别重复命令，Brain 按执行标识和事件序号处理重复更新。Broker 确认收到了命令，只能说明消息已进入队列。工具完成后，Hands 还需要送回结果，由 Brain 保存并应用。

**Turn 调度和工具通道可以分开选择。** 只给工具接入 RocketMQ 时，Brain 仍可扫描数据库领取 Turn。要让就绪消息驱动 Turn 调度，需另外配置 `RocketMqTurnScheduler`。

[配置 Topic、消费组和执行器](/dev/zh/docs/durable/deployment/sse-and-mq#rocketmq-执行) · [配置 Turn 调度](/dev/zh/docs/durable/deployment/sse-and-mq#配置-turn-调度) · [RocketMQ 与 MCP 示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/brain-hands/mcp-tool)

## 验证工具交接与恢复

在测试环境中提交会触发长时间工具调用的请求。待 Hands 受理且 Turn 进入 `WAITING` 后，停止原 Brain，保留 Hands 和存储。启动连接同一后端的兼容 Brain，用 `turn.getToolExecution(executionId)` 读取原 Turn 的工具记录，再检查以下字段。

| 在原 Turn 上检查 | 预期结果 |
| --- | --- |
| `callId()` 和 `executionId()` | 工具调用和执行标识与交接前一致。 |
| `status()` 和 `applied()` | 工具已成功但结果尚未用于推理时，可以看到 `SUCCEEDED` 和 `false`。结果进入上下文后，`applied()` 变为 `true`。 |
| `origin()` 和 `appliedAt()` | 前者指向发起调用的 Run 和 Step，后者记录应用结果的位置。换实例恢复后，两者可能属于不同的 Run。 |

若原 Turn 仍在等待，检查本轮是否还有其他工具或审批未完成。更多排查方法见[滚动发布与故障排查](/dev/zh/docs/durable/deployment/sse-and-mq#滚动发布与故障排查)。
