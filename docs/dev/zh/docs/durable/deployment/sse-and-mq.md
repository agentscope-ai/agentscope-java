---
title: "部署配置参考"
description: "配置共享存储、会话事件、Hands 工具通道和 Turn 调度，检查滚动发布期间的任务交接。"
en_link: /dev/en/docs/durable/deployment/sse-and-mq
---

先确定[工具能否在应用进程内运行](/dev/zh/docs/durable/deployment/in-process)。需要[独立部署 Hands](/dev/zh/docs/durable/deployment/brain-and-hands)时，再为工具选择一种传输方式。

| 部署需求 | 需要配置什么 |
| --- | --- |
| 多个应用副本接管同一批任务 | [共享 PostgreSQL](/dev/zh/docs/durable/deployment/in-process#将应用部署为多个副本)、兼容的 Agent 定义和可访问的工作区。默认扫描就绪任务。 |
| 向客户端实时展示进展 | [公共会话 SSE](#会话事件与实时预览)。跨实例推送模型和工具预览时，再接入共享的 `LiveEvents`。 |
| 工具节点可以主动连接私有 HTTP 入口 | [SSE/HTTP 工具通道](#worker-主动连接的-sse)。 |
| 通过队列分发工具命令和结果 | [RocketMQ 工具通道](#rocketmq-执行)。 |
| 通过消息通知 Brain 领取 Turn | 单独启用 [`RocketMqTurnScheduler`](#配置-turn-调度)。 |

## 共享存储与执行实例

**应用副本共享会话记录。** API 和执行实例通过 `SessionBackend` 读写同一批 Session、Turn、检查点和事件。执行实例注册 Agent 后调用 `runtime.start()`。只负责提交请求和提供查询、订阅的 API 实例无需启动执行循环。两者可以部署在同一进程。

| 后端 | 用途与限制 |
| --- | --- |
| `LocalBackend.open(directory)` | 使用目录中的 SQLite 和对象文件。适合同机重启。每个容器各自的本地目录无法支持跨机器接管。 |
| `PostgresBackend.builder().dataSource(dataSource).build()` | 多副本共享数据库和 schema。应用管理驱动、连接池和建表权限。 |
| `new HttpSessionBackend(endpoint)` | 经受信任的内部服务访问后端。`SseHandsExecutor` 和 `RocketMqRemoteExecutor` 需要直接访问持久存储，无法只依赖这个 HTTP 客户端。 |

**同一 Hands 池共享执行账本。** 独立 Worker 用 `RecordStore` 保存命令受理、外部作业标识和待回传结果。可以共用会话数据库，也可以使用专用数据库。在目标 schema [初始化表结构](/dev/zh/docs/durable/deployment/in-process#将应用部署为多个副本)后，每个 Worker 用自己的连接池打开相同的账本。

```java
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;

var handsRecords = new JdbcRecordStore(
        handsDataSource::getConnection, JdbcRecordStore.Dialect.POSTGRESQL, false);
```

`false` 表示启动时不建表。账本记录工具执行进度。沙箱工作区、外部作业和产物的保留与恢复由对应的执行环境负责，详见[持久 Sandbox 绑定](/dev/zh/docs/durable/features/tool-execution#持久-sandbox-绑定)。

<Accordion title="对象存储、自定义 Backend 和进程内 Worker">

PostgreSQL 默认将对象保存在数据库中。可通过 `PostgresBackend.builder().objects(objectStore)` 存放大检查点和日志。`agentscope-extensions-durable-objects` 提供 S3、MinIO 和 OSS 适配，应用需引入对应 SDK 并管理客户端。接管实例必须能读取已有引用。

自定义存储可以用 `new TransactionalSessionBackend(recordStore)` 组合后端，或实现 `SessionBackend`。存储须保证检查点与工具调用意图、结果与恢复条件分别原子提交。普通 `Wakeups` 在提交后提示实例检查工作，提示丢失时由扫描补偿。用 `backend.capabilities()` 检查持久性、跨主机共享范围和调度能力。

在一个进程里给工具配置独立账本时，使用 `WorkerRuntime.builder().recordStore(handsRecords).executor("hands", toolExecutor).build()`。调用 `worker.start()`，并在 Runtime 注册 `worker.localExecutor()`。如已有可供 Brain 主动访问的 HTTP 服务，可用 `HttpExecutor` 调用由 `DurableWebFlux.executor(...)` 挂载的执行端点。

</Accordion>

## 会话事件与实时预览

用户始终连接应用的公共 API。即使工具通过 RocketMQ 执行，浏览器也可以用 SSE 订阅会话。客户端如何订阅和重连见[会话管理](/dev/zh/docs/durable/features/session-events)。

### 通过 PostgreSQL 推送已提交事件

API 副本可以从共享后端按游标读取已提交的事件。需要减少轮询时，在同一部署的所有读写副本上启用 `sessionEventPush`。每个监听实例使用专用 PostgreSQL 连接，支持直连或数据库会话级连接池，所有副本使用同一个 32 字节的 `deploymentKey` 对通知载荷进行认证和加密。

```java
var backend = PostgresBackend.builder()
        .dataSource(dataSource)
        .sessionEventPush(listenerDataSource, deploymentKey)
        .build();
```

PostgreSQL 在事务提交后通过 `LISTEN/NOTIFY` 通知 API。API 按 Session 分发事件，在重连、序号缺失或载荷超过通知上限时按持久游标补读。先让所有写入副本使用相同配置，再创建新 Session。启用前的 Session 继续使用轮询。

### 分离部署的实时预览传输

默认的 `LiveEvents.local()` 只在本地传递预览。当执行模型的实例和客户端连接的 API 实例不同，可以用 `agentscope-extensions-redis` 的 `RedisLiveEvents` 在同一应用频道上传递预览。同一副本同时执行和订阅时，为同一个 `RedisLiveEvents` 实例同时提供发布和订阅连接。

| 位置 | 配置方式 |
| --- | --- |
| Brain 或 Hands 发布预览 | 用 `new RedisLiveEvents(channel, redisConnection.sync(), null)` 创建发布端，在 Runtime 或 Worker 的 builder 上调用 `.liveEvents(publisher)`。 |
| API 实例订阅预览 | 用 `new RedisLiveEvents(channel, null, redisPubSubConnection)` 创建订阅端，传给 Runtime 的 `.liveEvents(subscriber)`。使用专用的订阅连接。 |

预览没有重放游标。连接中断、缓冲区满或单条消息超过 64 KiB 时，预览可能丢失。完整消息和工具结果仍从持久事件读取。需要保存完整工具日志时，将其存为产物并在结果中返回引用。

## Worker 主动连接的 SSE

在 Brain 和 Hands 两侧使用相同的[工具声明和路由](/dev/zh/docs/durable/features/tool-execution#将沙箱工具部署到独立的-hands)。下面以 `hands` 路由为例。

<Accordion title="查看包含公共 API、私有 SSE 入口和沙箱的完整部署图">

![Brain 通过 PostgreSQL 发现 Turn，Hands 经私有 HTTP 入口收发工具命令与结果。公共 API 单独向用户推送会话事件。](/imgs/durable-deployment/production-no-mq-zh.svg)

图中 Redis 只用于跨实例预览。沙箱、预热服务和外部对象存储按工具和数据需求选用。

</Accordion>

1. **Brain 注册执行器。** 创建 `remote = new SseHandsExecutor()`，在 Runtime builder 上调用 `.executor("hands", remote)`，构建并启动 Runtime。使用能直接访问持久存储的后端，例如 `PostgresBackend`。
2. **挂载私有入口。** 引入 Durable WebFlux 或 Web MVC starter，将同一个执行器传给 `web.hands("/internal/hands/", remote, authorizer)`，注册返回的路由。为私有入口配置 TLS 和 Worker 身份校验，关闭代理的 SSE 响应缓冲。建立命令流时 Session 为空，先校验 Worker 池身份。回执和结果还需校验目标 Session。
3. **Hands 连接入口。** 引入 `agentscope-durable-worker`，提供工具解析器 `resolver`、HTTP 客户端、认证请求头和权限检查。基地址 `baseUri` 包含完整私有路径，以 `/` 结尾。

```java
import io.agentscope.durable.worker.SseHandsWorker;

var worker = SseHandsWorker.builder(baseUri, "hands", handsRecords, resolver)
        .transport(client, headers)
        .authorize(checkCommand)
        .authorizeStart(checkStart)
        .build();
worker.start();
```

由应用提供两个权限检查函数。`checkCommand` 在受理前校验命令的租户、作用域和工具契约。`checkStart` 在启动单项工具前核实当前业务权限，返回 `Optional.empty()` 表示允许，返回拒绝理由时记录 `DENIED`。通过 `.parallelism(start, recovery)` 分别限制新调用和恢复调用的并发数。

| 相对于私有入口的路径 | 用途 |
| --- | --- |
| `GET commands/stream` | Hands 建立出站连接，接收命令。未确认的命令可在投递租约到期后重投。 |
| `POST receipts` | Hands 确认已持久受理命令。此时工具可能还在执行。 |
| `POST events` | Hands 交回执行更新和结果，未获确认时从账本补送。 |

单条内联命令或事件编码后上限为 16 MiB。为两个 POST 路径保留并发处理能力，避免长连接用尽连接池。可以先用[双进程示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/brain-hands/sse-sandbox-tests)验证连接与结果交付。示例在同一台机器上使用回环地址和两份 SQLite 存储。

## RocketMQ 执行

引入 `io.agentscope:agentscope-extensions-durable-rocketmq`。部署支持 LiteTopic 的 Broker 和 Cluster Proxy，两端的 `ClientConfiguration` 指向 gRPC Proxy 地址，分别配置凭据和 TLS。

<Accordion title="查看同时使用 RocketMQ 调度 Turn 和传输工具命令的完整部署图">

![API 提交 Turn 后发布就绪消息，Brain 和 Hands 通过 RocketMQ 交换工具命令和执行更新。](/imgs/durable-deployment/production-mq-zh.svg)

图中公共 API 与 Brain 分开部署。客户端仍通过公共 SSE 接收事件。仅使用队列传递工具命令和结果时，可以保留数据库扫描调度。

</Accordion>

### Topic 与消费组

各通道如何选择接收者、何时确认消费，以及消息丢失或乱序时如何恢复，见 [RocketMQ 与 LiteTopic 路由](/dev/zh/docs/durable/internals/rocketmq-routing)。

按实际启用的通道创建资源。默认 MQ 命名空间为 `durable`，以下工具路由为 `hands`。**只使用工具通道时，仅需前三行。** 使用多个 Worker 池时，为每条路由创建独立的一组工具 Topic 和消费组。

| Topic | 消费组 | 类型与用途 |
| --- | --- | --- |
| `durable-hands-commands` | `durable-hands-worker` | LITE，派发工具调用 |
| `durable-hands-controls` | `durable-hands-worker-controls` | LITE，取消工具调用 |
| `durable-hands-updates` | `durable-hands-brain` | LITE，交回执行更新和结果 |
| `durable-turn-ready` | `durable-turn-ready-runner` | NORMAL，派发就绪 Turn |
| `durable-turn-signal` | `durable-turn-signal` | LITE，通知 Thread 变更 |
| `durable-turn-owner` | `durable-turn-owner` | LITE，定向通知当前 Brain 实例或独立模型 Worker |

通过 `RocketMqTopology.route(namespace, "hands").subscriptions()` 和 `RocketMqTopology.turns(namespace).subscriptions()` 获取实际名称、类型和订阅模式。同一 Worker 池的副本共用消费组和执行账本。使用独立数据库的不同部署应使用不同的 MQ 命名空间，防止互相消费消息。

<Accordion title="创建 RocketMQ Topic 和消费组">

为就绪 Turn 创建 Topic 时设置 `-a '+message.type=NORMAL'`，并创建普通消费组。其余各行使用 LITE 父 Topic。将表中的 Topic 和消费组分别赋给 `PARENT`、`GROUP`，设置 NameServer 地址 `NAMESRV` 和集群名 `CLUSTER`。对每个 LITE 组执行下列命令。owner 组使用 `SUBSCRIPTION_MODE=EXPLICIT`，其他 LITE 组使用 `WILDCARD`。

```sh
mqadmin updateTopic -n "$NAMESRV" -c "$CLUSTER" -t "$PARENT" -a '+message.type=LITE'
attributes="+lite.bind.topic=$PARENT,+lite.sub.model=Shared"
if [ "$SUBSCRIPTION_MODE" = WILDCARD ]; then
  attributes="$attributes,+lite.sub.wildcard=true"
fi
if [ "$SUBSCRIPTION_MODE" = WILDCARD ] && [ -n "${LITE_CLIENT_EVENT_LIMIT:-}" ]; then
  attributes="$attributes,+lite.sub.client.max.event.cnt=$LITE_CLIENT_EVENT_LIMIT"
fi
mqadmin updateSubGroup -n "$NAMESRV" -c "$CLUSTER" -g "$GROUP" -o true -m true \
  --attributes "$attributes"
```

大量 Session 同时就绪并出现 `client event set is full` 时，可以根据单个消费者的突发量设置 `LITE_CLIENT_EVENT_LIMIT`。

为各组配置访问权限和消息保留期。Cluster Proxy 保持 `enableProxyAutoRenew` 开启。命令发送成功后，Broker 负责投递和重投。重试耗尽时检查消费组的死信队列，并按原执行标识核实和补投。

</Accordion>

### 装配 Brain 与 Hands

Brain 侧的 `adapter` 将工具绑定到 `hands` 路由。使用已连接 PostgreSQL 的 `backend`。Runtime 负责绑定、启动和关闭远端执行器。

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.extensions.durable.rocketmq.RocketMqRemoteExecutor;

var remote = RocketMqRemoteExecutor.builder()
        .namespace("durable")
        .clientConfiguration(clientConfiguration)
        .build();
var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("assistant", "v1", adapter)
        .executor("hands", remote)
        .build();
runtime.start();
```

Hands 在自己的进程中复用同一份工具契约和路由。与 SSE 接入一样，提供 `handsRecords`、`resolver`、命令校验和单项启动权限检查。

```java
import io.agentscope.extensions.durable.rocketmq.RocketMqWorker;

var worker = RocketMqWorker.builder()
        .namespace("durable")
        .resolver("hands", resolver)
        .recordStore(handsRecords)
        .clientConfiguration(clientConfiguration)
        .authorize(checkCommand)
        .authorizeStart(checkStart)
        .build();
worker.start();
```

同一轮推理中发往同一路由的调用可能合并投递，Hands 为每个 `executionId` 分别登记。Brain 按模型发起调用的顺序应用结果。超过 1 MiB 的消息需要两端可访问同一对象存储。Brain 使用后端的 `ObjectStore`，Hands 在构建 Worker 时配置 `.objects(objectStore)`。

### 配置 Turn 调度

默认情况下 Runtime 通过 `pollInterval` 控制就绪任务的扫描间隔。若要改用消息驱动，在**创建 Runtime 之前**用以下代码构建 `backend`。提交请求的 API 副本和执行副本都要配置相同的调度命名空间。

```java
import io.agentscope.extensions.durable.jdbc.PostgresBackend;
import io.agentscope.extensions.durable.rocketmq.RocketMqTurnScheduler;

var scheduler = RocketMqTurnScheduler.create(clientConfiguration, "durable");
var backend = PostgresBackend.builder()
        .dataSource(dataSource)
        .notifications(scheduler)
        .build();
```

提交方在事务成功后发布到期的派发消息。执行实例调用 `runtime.start()` 后开始消费，校验调度代次并在数据库中领取租约。此时 `backend.capabilities().messageDrivenScheduling()` 返回 `true`，Runtime 停止常规的就绪扫描。调度器仍会检查已到期或漏发的派发记录，原实例失联后可通过租约到期重新派发。

<Accordion title="调度、消费与结果发布的容量参数">

| 配置位置 | 默认值 | 调整依据 |
| --- | --- | --- |
| `RocketMqTurnScheduler.Options` | `publicationRepairInterval` 2 秒，`republishAfter` 5 秒 | 控制待派发记录的补漏频率，以及未确认发送的重试间隔。 |
| 同一调度器的消费参数 | `dispatchCacheSize` 64，`signalCacheSize` 64，`receiveWait` 1 秒 | 按可用执行容量调整缓存，长轮询等待时间要与 Proxy 匹配。 |
| `RocketMqRemoteExecutor` | `publicationLimit` 对执行和取消各为 2,048，`retryInterval` 2 秒 | 限制从发送到保存确认期间的在途消息数量，控制命令发送失败后的重试。 |
| Brain 结果消费 | `receiveBatchSize` 128，`receiveCacheBytes` 32 MiB，`consumptionThreads` 32 | 同时关注消息条数、字节数和结果写库耗时。 |
| `RocketMqWorker` 命令消费 | `commandCacheMessages` 256，`commandCacheBytes` 16 MiB，`commandConsumptionThreads` 32 | 缓存受条数和字节数共同限制。取消命令有独立的 `controlCacheSize`。 |
| Hands 结果发布 | `publicationSlots` 32，`publicationQueueCapacity` 256 页 | 两者都用尽时，生产者会在写入执行事件前等待。 |
| Hands 执行与补送 | `discoveryInterval` 2 秒，`publicationRepairInterval` 2 秒，`providerPollInterval` 1 秒 | 分别控制发现未完成的执行、补送结果、向工具服务查询的间隔。 |

</Accordion>

## 滚动发布与故障排查

先启动能读取原状态的兼容副本，再将旧实例从流量入口移除。按组件选择关闭方式，最后关闭应用持有的存储、连接池和客户端。

| 组件 | 下线时的操作 |
| --- | --- |
| 应用或 Brain | 停止承接新请求，调用 `runtime.drain(timeout)`。Runtime 停止领取新任务，等待当前调用到达可恢复位置。检查返回值，再关闭订阅和 Runtime。若启用了 MQ 调度，应用还需关闭 `scheduler`。最后关闭 Backend。 |
| `SseHandsWorker` | 新副本连接同一账本和私有入口后，调用旧副本的 `drain(timeout)`。旧副本停止接收命令和领取新任务，等待当前命令受理、执行器调用和结果 POST 确认，随后调用 `close()`。 |
| `RocketMqWorker` | 调用 `drain(timeout)` 停止受理，等待当前调用和待发送结果，再调用 `close()`。 |
| 进程内 `WorkerRuntime` | 调用 `drain(timeout)` 等待当前调用返回，再调用 `close()`。独立的外部作业可继续运行。 |

排空超时返回 `false`。SSE Worker 在关闭前仍会补送结果，包括处于退避期的 POST。可以再次调用 `drain` 等待，已排空的实例不能重新 `start`。如果必须下线，保留账本和工作区，让替换实例接手。排空只等待本地执行器调用和结果确认，外部异步作业可能仍在运行。

### 升级 Java 交互处理

旧会话可能保存带有 `interaction:` 字面前缀的待答投影。补充平面字符可使等待键超过 256 个 UTF-16 单元，同时仍符合 JSON 的 256 码点上限。升级后可向原公开 interaction ID 应答。运行时会使用有界的内部等待键。已进入终态的 Turn 保持原终态。

原生人工交互中的 provider call ID 对应交互的 `requestId`，上限是 256 个 Unicode 码点。Java 会话 ID 和提交或应答的幂等键上限是 256 个 UTF-16 单元。例如 129 个补充平面字符占 258 个单元。人工交互可保留这个 provider ID，应答须另选符合 Java 上限的请求键。

旧版若已停在 `external_execution`，审批和回填可能共用同一个 interaction ID 和等待键。升级后重新读取待答交互，用该 ID 和新的应答 requestId 提交实际工具输出。已持久化的 `confirmation.applied` 标识先前的审批决定。重试原审批请求会返回原回执。新版发起的两阶段交互各自拥有公开 interaction ID。

旧共享 ID 收到裸布尔值时会拒绝应答。需要回填布尔结果时，请用显式 `tool_response` 的文本块提交 `true` 或 `false`。

启用长 ID 或审批后的人工工具回填前，先排空旧版 Java Brain 和 API/backend 副本。例如新版已在 `interaction-ref:…` 下受理工具输出。旧版 adapter 重开后仍可能等待 `interaction:call-1`，使调用 `call-1` 的实际输出无法应用。旧版 backend 也可能在用长应答 requestId 生成事件 ID 时失败。审批通过后用当前 `external_execution` 的 interaction ID 回填工具输出。两个阶段保留同一个 provider call ID。

降级前先在新版副本上完成受影响的 Turn，或恢复一致的升级前备份。排空后仍可能有 Turn 在等待应答。把存储交回旧二进制前应检查待答交互。

### 观察调度状态

| 现象 | 优先检查 |
| --- | --- |
| Turn 长时间排队 | 查看 `runtime.schedulingStatistics()` 的扫描、领取结果和发现延迟。检查队首是否仍在等待、实例容量是否已满、定义版本是否匹配。 |
| 已启用 MQ 调度，Brain 没收到任务 | 检查 `scheduler.statistics()` 中的补发和失败次数，再核对 Topic、消费组、命名空间和租约。 |
| Hands 已受理，工具迟迟没有开始 | 在 `worker.statistics(limit)` 查看 `readyToStart`、`leased` 和 `oldestReadyAgeMillis`。若 `truncated` 为真，统计只覆盖已检查的记录。 |
| 工具已结束，Turn 仍在等待 | 检查 `pendingPublications` 和 `oldestPublicationBacklogAgeMillis`，核对回传通道。用 `turn.getToolExecution(executionId)` 查看结果是否已应用，以及是否还有其他等待条件。 |

更多状态判断见[排查任务为什么没有继续](/dev/zh/docs/durable/features/interruption-recovery#排查任务为什么没有继续)。
