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

## 从小开始，有理由时再往前走

这些部署形态是一条演进路线。每一步都保留上一步的代码，只为一个理由增加一件基础设施。从第一个能满足要求的步骤开始，等下一步的理由出现了再往前走。

```mermaid
flowchart LR
    A["1 单进程<br/>SQLite"] --> B["2 多实例<br/>共享 PostgreSQL"]
    B --> C["3 Hands 从 Brain<br/>分离出来"]
    C --> D["4 多 Brain 多 Hands<br/>RocketMQ"]
    B --> E["5 API 主机与<br/>Brain 分开"]
    D --> E
```

| 步骤 | 什么时候走到这一步 | 需要增加什么 | 它不提供什么 |
| --- | --- | --- | --- |
| **1 单进程，SQLite**<br/>API、Brain 和工具在同一个 JVM 里，使用 `LocalBackend` | 开发阶段，或者一个节点就够用 | 不需要 | 由另一台主机接管。数据库文件属于一台主机，要等进程在这台主机上再次启动，工作才会继续 |
| **2 多实例，PostgreSQL**<br/>同一个应用部署在多个节点上，使用 `PostgresBackend` | 一个节点故障不能让运行中的任务停下来，或者一个节点扛不住负载 | PostgreSQL。用 `PostgresBackend.initializeSchema(dataSource)` 建一次表 | 工具隔离。每个实例仍然执行所有工具 |
| **3 分离 Hands**<br/>Brain 运行 Agent，Hands 在自己的环境里执行工具 | 工具需要的凭据、网络区域或算力不应该给 Agent 服务 | 一个 `WorkerRuntime` 服务，以及到它的传输通道：SSE 加 HTTP，或者 RocketMQ | 另一套 Turn 队列。Brain 仍然从 PostgreSQL 里找工作 |
| **4 多 Brain 多 Hands，RocketMQ**<br/>Brain 和 Hands 各自扩容，通过消息交换 | 靠轮询数据库找就绪的 Turn、为每个 Hands 保持一条流已经撑不住，或者你本来就在运维 RocketMQ | RocketMQ 5 和相应的 Topic | 第二个事实来源。Turn 仍然在 PostgreSQL 里认领 |
| **5 API 主机与 Brain 分开**<br/>API 主机受理请求、提供事件流，不运行 Agent | 客户端连接和 Agent 执行需要各自独立的容量 | Redis，前提是客户端要看到另一台主机上的 Brain 产生的实时文本 | 如果每台主机同时也是 Brain，而且客户端只需要已提交的事件，这一步没有任何收益 |

第 3、4 步解决的是工具的问题，第 5 步解决的是客户端的问题，两者互不依赖。很多服务只需要走到第 2 步。

### 每件基础设施承载什么

| 组件 | 承载的内容 | 是不是事实来源 | 没有它时 |
| --- | --- | --- | --- |
| **PostgreSQL** | Session、Turn、租约、事件、检查点、工具意图 | 是。认领记录提交在这里的那个 Brain 拥有这个 Turn | 没有多实例部署。SQLite 只服务一台主机 |
| **公开的 HTTP 和 SSE** | 客户端操作进来，已提交事件和实时预览出去 | 不是。它读写的是后端 | 客户端在同一个进程里使用 Java API |
| **Brain 与 Hands 之间私有的 SSE 和 HTTP** | 工具命令通过 Hands 主动建立的流下发，回执和结果通过 POST 回传 | 不是。丢失的消息会重新投递，并按 execution ID 对上 | 工具在 Brain 的进程里执行，或者命令走 RocketMQ |
| **RocketMQ** | “有 Turn 就绪”的提示，以及工具的命令、控制和更新 | 不是。消息丢失或重复只会让工作延迟，或者被识别为重复 | Brain 默认每 100 毫秒轮询一次 PostgreSQL，Hands 使用 SSE 加 HTTP 的传输方式 |
| **Redis** | 实时预览片段，例如文本增量，从产生它的 Brain 传到为客户端提供服务的 API 主机 | 不是。预览尽力而为，永远不进入历史 | 只有连接在 Brain 所在进程上的客户端能看到预览。已提交的事件不受影响 |
| **PostgreSQL LISTEN/NOTIFY**，可选 | 事件提交时的推送，这样 API 主机不需要轮询 | 不是 | 事件流通过轮询数据库获得新事件 |

从这张表可以得出两条规律。PostgreSQL 之外的任何组件出故障都不会丢失已经接受的任务，任务会等到组件恢复。加上 RocketMQ 或 Redis，改变的是工作被发现得有多快、事件流看起来有多实时，不改变哪些东西可以恢复。

每种部署在故障后能恢复什么，见[中断场景与故障恢复](/v2.1.0-beta2/zh/docs/durable/recovery#每种部署能恢复什么)。[故障接管实验](/v2.1.0-beta2/zh/docs/durable/failover)让一个运行中的 Brain 异常退出，再由另一个进程接管。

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
