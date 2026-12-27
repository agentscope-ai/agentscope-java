---
title: "RocketMQ 与 LiteTopic 路由"
description: "区分就绪派发、控制提示与工具传输，追踪消息确认、重复交付和故障补偿的边界。"
en_link: /dev/en/docs/durable/internals/rocketmq-routing
---

一条工具命令已经被消费，为什么 Turn 还在等待？排查时先区分三件事。**Turn 调度决定由哪个实例尝试接手，工具通道负责把操作送到 Hands，持久后端记录任务实际推进到了哪里。**

应用可以只开启工具通道，也可以只用 `RocketMqTurnScheduler` 调度 Turn。轻量的 `RocketMqWakeups` 只发送 Session 变更提示，接收端仍使用[默认就绪扫描](/dev/zh/docs/durable/internals/turn-scheduling)。下图展示同时使用消息调度和独立 Hands 的情况，省略控制消息。

```mermaid
flowchart TB
    API["应用 API"] -->|"保存 Turn"| DB[("Durable 后端")]
    DB -->|"就绪记录"| S["Turn 调度器"]
    S -->|"turn-ready"| B["任一兼容 Brain"]
    B -->|"认领并提交进度"| DB
    B -->|"hands-commands"| H["Hands Worker 池"]
    H <-->|"受理、执行与待发送结果"| L[("执行账本")]
    H -->|"hands-updates"| R["Brain 侧结果接收者"]
    R -->|"写入结果，更新就绪条件"| DB
```

## 为什么就绪消息与工具消息用不同路由

以默认 MQ 命名空间 `durable`、执行器路由 `hands` 为例。父 Topic 区分通道。LITE 类型的消息还带有 LiteTopic，用于在通道内标识 Session、Thread、执行或指定接收者。消息 Key 则用于核对负载身份。同一套父 Topic 可以服务大量会话，应用无需为每个会话创建一个 Topic。

| Topic | 类型与订阅 | LiteTopic 范围 | 消息 Key |
| --- | --- | --- | --- |
| `durable-turn-ready` | NORMAL，共享消费 | 无，任一匹配的执行者都可尝试认领 | 由 Thread、Turn 和派发代次生成的 `dispatch.id()` |
| `durable-turn-signal` | LITE，通配 | 目标 Thread | 普通变更和 `thread-ready` 使用路由值。`thread-result` 使用子 Turn ID |
| `durable-turn-owner` | LITE，显式 | Brain 的 `runnerId` 或独立模型路由 | 控制提示使用实例路由值，`model-ready` 使用模型调用的 `wakeKey()` |
| `durable-hands-commands` | LITE，通配 | Session | 一批执行请求的 `batchId` |
| `durable-hands-controls` | LITE，通配 | Session | 取消命令的 `commandId` |
| `durable-hands-updates` | LITE，通配 | Session 内的 `executionId` | 本批第一条更新的 `eventId` |

`RocketMqLiteRouting` 将各字段按 UTF-8 字节长度加前缀后拼接并计算摘要。Session 路由使用业务命名空间和 Session ID。Thread 或执行路由再加入相应 ID。实例路由使用固定前缀 `turn-owner` 和 `runnerId`。消费端会按负载重新校验路由与消息 Key。排查时应按表中标识关联消息，不能直接拿明文会话 ID 当 LiteTopic。

普通变更提示可以让接收者刷新本地观察。子 Turn 完成时，带 `thread-result` 标签的消息把结果通知送到父 Thread。暂停、取消等控制变化还可定向通知正在执行的实例，让它尽早检查状态。即使该提示丢失，执行端续租时仍会读取控制变化。执行权始终由后端租约决定。

## 哪些等待由消息结束

- **远程工具和取消。** 工具派发后，Brain 等待 Hands 提交更新。取消已派发的操作时，Brain 先将取消命令和等待标记一起持久化，随即尝试发送。如果所有未完成的操作都已登记取消且能回传结果，Turn 停在 `CANCELLING`，最后一项终态更新唤醒它。确认收到取消命令、`RUNNING` 和 `UNKNOWN` 都不能代替终态。已成功的外部操作仍保留成功结果。
- **同步子委派。** 子 Thread 入队时触发派发。父 Turn 可释放租约，等 `thread-result` 触发结果交付。独立后台任务是否唤醒父 Thread 取决于其完成通知和等待设置。
- **独立模型执行。** 模型路由以 `model-worker` 和路由名计算摘要，与 Brain 实例路由分开。`model-ready` 只带调用身份，Worker 从账本领取原请求。结果提交后，`thread-ready` 让 Brain 只检查目标 Thread 的调度记录。普通模型直接在 Brain 推理时不经过这两个消息。

需要主动查询的外部作业仍按执行器协议观察。租约到期、等待超时、发送失败和通知丢失由定时检查和到期索引补偿。

## 消息确认后，谁负责继续

| 观察到的事实 | 已经得到的保证 | 仍需等待什么 |
| --- | --- | --- |
| Broker 确认接收工具命令 | 消息已交给传输层 | Hands 受理和执行 |
| Hands 确认消费有效命令 | 已将命令记入执行账本，重复命令可按执行身份识别 | 作业完成，或报告需要核实的状态 |
| Brain 侧已保存工具终态 | 已能按原调用取得结果 | Agent 将结果应用到上下文 |
| `turn-ready` 已确认消费 | 执行权已持久交接，或后端已判定此次派发过期、无工作或仍需等待 | 有效认领后的推理、工具执行和 Turn 终态 |

例如，Brain 认领后立即崩溃，此时就绪消息可能已经确认。后端仍然保存租约期限，调度器到期后可再次派发。若数据库已经写入就绪记录，进程却没来得及发消息，调度器会检查 `pendingDispatches` 并补发。派发保留期限制重复发布，重新收到旧消息时还会校验 `generation`。待交付的子任务结果通过 `pendingThreadResults` 单独补偿。

## 重投和乱序会不会导致重复执行

**取消先于命令到达。** 命令和控制分属两个 Topic，即使使用相同 Session 路由，也没有跨通道顺序保证。Hands 按执行身份记录取消，迟到的命令不能重新启动已取消的操作。同一个 Session 的消息也可能落到不同 Worker，副本需要共享账本。

**执行更新重复或乱序到达。** 每批 `ExecutionUpdates` 只包含同一次执行、序号连续的事件。接收端按执行记录去重，保留提前到达的更新，等缺失序号补齐再推进。若 Hands 已保存结果但尚未确认发布，可以从账本补送。若 Broker 已接收而下游消费长期失败，需要检查更新消费组、积压和死信。

**外部系统已生效，Worker 尚未保存结果。** 消息去重只能识别原执行。此时仍要通过业务幂等键、作业句柄或查询接口[确认外部结果](/dev/zh/docs/durable/internals/tool-recovery)。重发一条新的 Turn 可能产生新的执行身份。

## 核对应用实际使用的通道

下面用扩展中的 `io.agentscope.extensions.durable.rocketmq.RocketMqTopology` 列出两组订阅。示例还需导入 `java.util.List`。替换为部署使用的命名空间和执行器名即可核对 Topic 类型、组名与订阅模式。调用只生成配置描述，不会创建 Broker 资源。

```java
var turns = RocketMqTopology.turns("durable");
var hands = RocketMqTopology.route("durable", "hands");
for (var group : List.of(turns.subscriptions(), hands.subscriptions())) {
    for (var sub : group) {
        System.out.printf("%s %s %s %s%n",
                sub.topic(), sub.consumerGroup(), sub.type(), sub.mode());
    }
}
```

实际部署时，独立的数据库环境应使用不同的 MQ 命名空间。给不同权限或网络环境的 Worker 池分配不同执行器路由。资源创建、访问配置与调度统计见[部署配置参考](/dev/zh/docs/durable/deployment/sse-and-mq)。
