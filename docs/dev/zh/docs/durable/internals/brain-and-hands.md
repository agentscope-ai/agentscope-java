---
title: "Brain 与 Hands 的跨实例交接"
description: "沿同一 Turn 追踪多次推理和一次独立工具执行，了解哪些状态必须共享，以及何时值得拆分部署。"
en_link: /dev/en/docs/durable/internals/brain-and-hands
---

给应用中的 Harness 接入 Durable 后，多个副本可以轮流推进同一个 Turn。**只要下一台机器能读到完成下一步所需的全部状态，执行就无需绑定原进程。** 即使所有工具都在进程内运行，这个机制也成立。

在需要隔离工具权限、访问特定网络或独立扩容时，可以进一步拆分。运行 `DurableRuntime` 和 Agent 适配器、驱动推理的进程称为 **Brain**。负责接收并执行指定工具的 Worker 称为 **Hands**。应用可以把部分工具交给 Hands，其他工具仍在原处执行。

## 同一个 Turn 如何经过三个 Brain

假设 Turn `T1` 的第一次推理提出工具调用 `C1`，需要用户确认。确认后，工具在独立环境中执行，第二次推理依据结果生成答复。下图展示一种可能的分配，每个 Run 都在实例取得 `T1` 的执行权后开始。同一实例也可以连续接手。

```mermaid
sequenceDiagram
    participant B as Brain 执行池
    participant D as 共享后端
    participant H as Hands
    Note over B: 实例 A · Run 1
    B->>D: 第一次推理后保存 C1 与待办
    Note over D: 任一 API 实例写入审批决定
    Note over B: 实例 B · Run 2
    B->>D: 恢复 C1，提交执行意图
    B->>H: 按执行标识派发
    Note over H: 独立执行
    H-->>D: 经结果通道保存结果
    Note over B: 实例 C · Run 3
    D-->>B: 读取 C1 的结果
    B->>D: 第二次推理后结束 T1
```

- **A 在等审批时退出。** 待办、调用参数和原生状态已经提交。用户从另一台设备确认时，应用按原 `interactionId` 调用 `respond`。等待期间无需保留 A 的调用栈。
- **B 派发后下线。** Hands 按 `executionId` 保存并执行工作。Brain 侧的结果接收者把更新写回共享后端，它可以运行在 B 以外的实例上。若派发回执丢失，接手者先[核实原操作](/dev/zh/docs/durable/internals/tool-recovery)。
- **C 继续推理。** C 读取原 Thread 的 Journal，把工具结果交回 `C1`。第二次模型请求包含第一次推理提出的工具调用及其结果。用户仍在原 Session 里看到同一条任务。

这里有一个 Turn、两轮模型推理和三次 Agent 执行。Hands 处理的是工具操作。一次认领如果只核对结果、尚不需要调用 Agent，就不会新增 Run。正常等待会让出执行权。进程在持有租约时突然退出，则需等[租约失效并重新认领](/dev/zh/docs/durable/internals/turn-scheduling)。跨实例恢复的粒度取决于提交位置，无法把正在生成的半段模型输出或运行中的 Java 栈迁到另一台机器。

## 无状态的 Brain 需要共享什么

运行期间，Brain 在内存里持有 Agent、租约续期任务、模型连接和缓存。可以随时替换的是承载它们的进程。部署时要逐项确认，移除这个进程及其本地磁盘后，其余实例还能取得哪些材料。

| 所需材料 | 接手时如何获得 | 缺失时的影响 |
| --- | --- | --- |
| Thread 绑定、队首、原生状态、工具记录与业务键 | 各 Brain 连接相同的持久后端和对象存储 | 找不到原任务，或无法重建上下文 |
| 兼容的 Agent 工厂、工具和 Hook | 在执行副本上注册匹配的定义和版本 | 无匹配执行者，或恢复时版本校验失败 |
| 工作区文件、沙箱与外部资源 | 按保存的版本、引用或环境绑定重新打开，并配置相应访问权限 | 可以恢复消息中的路径，后续工具却读不到文件 |
| Hands 的受理和结果记录 | 同一 Worker 池共享持久执行账本，并能按句柄连接原作业 | 无法确认外部操作，可能需要人工核实 |

Brain 和 Hands 可以使用同一 PostgreSQL，也可以各自维护数据库，通过工具通道交接。两端分别对 Turn 和工具作业负责。**Brain 租约过期不表示 Hands 作业失效。** 如果所有 Brain 都停止，已受理的独立作业仍可能完成。恢复 Turn 需要有兼容的执行实例重新启动。

## SSE 断开后如何换实例

`SseHandsWorker` 主动向配置的地址建立命令流，接收后先写执行账本，再通过 HTTP 提交回执和后续执行事件。**自动重连使用同一个地址。** 将这个地址指向能剔除故障副本的服务入口，并让所有接收副本共享邮箱和会话后端。

| 故障位置 | 接手条件与行为 |
| --- | --- |
| Brain 退出 | Worker 在断流或空闲超时后重连。新连接可以到另一副本。原 Turn 的执行租约独立到期，其他 Brain 按已提交进度接手 |
| Hands 尚未回执就退出 | 投递租约到期后，另一条连接可领取同一命令。重复投递按执行身份去重 |
| Hands 已回执后退出 | 接手 Worker 从共享的执行账本恢复工作或补送事件。仅共享 Brain 数据库无法找回已确认的作业 |

如果地址固定指向失效主机，重试仍会访问该地址。若使用各自独立的本地目录，新 Worker 也无法读取原账本。外部作业能否接续还取决于[工具执行环境](/dev/zh/docs/durable/internals/tool-recovery)。

## 如何选择部署边界

| 部署 | 适合的场景 | 需要接受的代价 |
| --- | --- | --- |
| 单进程与本地目录 | 开发、桌面应用、同机重启 | 依赖原目录，其他机器无法直接接管 |
| 多个应用副本与共享后端 | 需要滚动发布和故障接管，工具短且与应用同权限 | 进程内工具占用本机资源，副本退出可能打断工具 |
| 独立 Hands，使用 SSE/HTTP | Worker 适合主动连接私有入口，期望减少基础设施依赖 | 管理长连接、投递租约、回执和重连补送 |
| 独立 Hands，使用 RocketMQ | 需要缓冲突发请求、分池消费和独立扩容 | 运维 Broker、Proxy、消费组，监测积压、重投与死信 |

先根据工具生命周期选择是否拆分，再独立决定 [Turn 调度方式](/dev/zh/docs/durable/internals/turn-scheduling)。使用 RocketMQ 传输工具时，Brain 仍可扫描数据库领取 Turn。客户端订阅的[会话事件流](/dev/zh/docs/durable/features/session-events)也独立于这两项选择。

## 如何确认发生过交接

```java
for (var run : turn.listRuns(null, 20).items()) {
    System.out.printf("run=%s previous=%s owner=%s epoch=%d status=%s%n",
            run.runId(), run.previousRunId(), run.owner(), run.epoch(), run.status());
}
```

比如，A 保存审批等待时，Run 1 可以是 `STOPPED`，Turn 仍是 `WAITING`。B 接手并完成工作后，Run 2 是 `COMPLETED`，原 Turn 变为 `SUCCEEDED`。判断用户任务是否结束要读 `turn.status()`。

按 `previousRunId` 串起执行记录，结合 `turn.taskGraph()` 里的工具发起和应用位置，判断哪次执行完成了交接。`owner` 包含本次认领的唯一标识，同一实例重新认领也会变化。确认具体宿主时，把 Turn 和 Run 标识与各实例日志关联。计划下线可先调用 `runtime.drain(timeout)` 并检查返回值。关闭 Runtime 会停止本实例工作，已持久化的任务仍然保留。

- [部署应用内执行实例](/dev/zh/docs/durable/deployment/in-process)
- [搭建独立 Hands 并验证交接](/dev/zh/docs/durable/deployment/brain-and-hands)
- [理解 RocketMQ 与 LiteTopic 路由](/dev/zh/docs/durable/internals/rocketmq-routing)
