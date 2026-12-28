---
title: "部署拓扑与 Brain–Hands 分工"
description: "按隔离与容量需求选择嵌入式部署、SSE/HTTP 或 RocketMQ。"
en_link: /v2.1.0-beta2/en/docs/durable/deployment
---

**Brain** 取得 Turn 租约，通过原生 Agent 检查工具权限，并把结果应用回 Agent。**Hands** 接收带稳定身份的工具命令，在自己的环境执行，向 Brain 交回状态和结果。**Agent API** 受理用户操作并返回公共事件。三者可以共享进程，也可以分别部署。需要隔离工具凭据、网络或算力时，先分离 Hands。需要独立扩展前端长连接时，再分离 API 和 Brain。

[嵌入式部署](/v2.1.0-beta2/zh/docs/durable/deploy/local) · [无 RocketMQ 的分离部署](/v2.1.0-beta2/zh/docs/durable/deploy/http) · [RocketMQ 部署](/v2.1.0-beta2/zh/docs/durable/deploy/rocketmq) · [生产存储与跨实例事件](/v2.1.0-beta2/zh/docs/durable/deploy/storage)

| 部署形态 | 谁领取 Turn | 工具执行通道 | 用户如何看到输出 |
| --- | --- | --- | --- |
| 嵌入式部署 | Brain 从 `LocalBackend` 调度 Turn | 工具在应用进程内执行，可直接调用，也可交给嵌入的 Hands Worker | 应用通过 Session API 订阅事件 |
| 生产 · RocketMQ | API 提交后发布就绪消息，Brain 消费消息并在 PostgreSQL 认领 | RocketMQ 命令、控制和更新 Topic | 独立 Agent API 提供 SSE。已提交事件来自 PostgreSQL，实时 delta 来自 Redis |
| 生产 · SSE/HTTP | Brain 从 PostgreSQL 发现到期任务并认领 | Hands 主动建立命令 SSE，通过 HTTP POST 回传回执和结果 | 与 RocketMQ 方案共用同一套公开事件通道 |

## Hands Worker 与分布式执行

Hands 请求的 `call.origin` 保留最初产生工具调用的 Run/Step，重投、换实例和结果回传不会改变它。
`ToolExecution.appliedAt` 与公共工具视图的 `data.appliedAt` 则记录结果进入 Agent 状态的位置，
恢复后可以属于新的 Run/Step；该位置随 checkpoint 一起提交。调用结束后的宿主结清使用空位置，
不会额外创建 Run。视图的 `data.origin` 保留原始来源。
批量子工具和 Sandbox 路由继续携带父请求来源；AgentScope Hands 工具可从 RuntimeContext 的
`durable.origin` 取得 `RunStepRef`，`getRunId()` 对应原始 Brain Run。

Hands 是可嵌入的独立组件，不要求每个应用部署一个工具服务：

`WorkerRuntime` 负责 Hands 的调度、恢复和生命周期，本身不再实现 `Executor`。Brain 与
Hands 在同一进程部署时，把借入的 `worker.localExecutor()` 注册到 `DurableRuntime`；该端点把
执行协议调用委托给其所属的 WorkerRuntime。
默认本地装配直接接收 Hands 的 `RecordStore`，并在内部创建事务执行账本：

```java
var worker = WorkerRuntime.builder()
        .recordStore(handsRecords)
        .executor("hands", toolExecutor)
        .build();
```

只有自定义 Hands 账本时才使用 `executionStore(customStore)`。Brain 继续接收
`SessionBackend`，底层 JDBC RecordStore 不负责创建该领域对象。

| 部署方式 | 接线与存储 |
| --- | --- |
| 直接执行 | 直接注册 Executor，不启用 Worker 或 MQ |
| 进程内 Worker | 注册 `worker.localExecutor()`，WorkerRuntime 的执行账本可使用 SQLite |
| HTTP Sidecar / 独立服务 | HttpExecutor → `DurableWebFlux.executor(...)` → `worker.localExecutor()` |
| 独立 MQ Worker | RocketMqRemoteExecutor → 命令队列 → RocketMqWorker → 执行更新队列 |
| Worker 主动连接 HTTP | SseHandsExecutor → 持久命令 → SseHandsWorker → HTTP 结果 |
