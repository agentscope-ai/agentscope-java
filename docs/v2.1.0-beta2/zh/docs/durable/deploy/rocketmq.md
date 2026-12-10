---
title: "RocketMQ 部署"
description: "配置 Turn 调度、工具命令、控制消息与结果消费组。"
en_link: /v2.1.0-beta2/en/docs/durable/deploy/rocketmq
---

## 生产部署 · RocketMQ

![RocketMQ 生产架构。API 通过 RocketMQ 发布 Turn 就绪消息。Brain 与 Hands 经 RocketMQ 交换工具命令、控制和结果。Redis 和 PostgreSQL 分别向 API 提供预览与已提交事件。](/v2.1.0-beta2/assets/imgs/durable-deployment/production-mq-zh.svg)

**Turn 调度。** 提交方将 Turn 写入 PostgreSQL，事务成功后由 `RocketMqTurnScheduler` 发布就绪消息。API-only 宿主也要装配发布端。Brain 消费消息时校验 Turn 修订与调度代次，在数据库事务中取得租约。持久派发记录支持漏发补偿和租约到期接管。

**工具执行。** Brain 的 `RocketMqRemoteExecutor` 向命令 Topic 派发工具调用。Hands 的 `RocketMqWorker` 将命令持久受理后确认消费，通过更新 Topic 回传执行状态和结果。Brain 持久去重并提交结果后确认更新消息。取消、查询等操作使用控制 Topic。Broker 对命令的确认只表示完成交接，工具终态以执行账本及结果更新为准。

**部署接线。** 部署支持 LiteTopic 的 RocketMQ Broker 与 Cluster Proxy，两侧客户端配置 gRPC Proxy 地址。在同一部署 namespace 下创建 Turn 就绪 NORMAL Topic、Turn 信号与 owner LITE 父 Topic，以及 Hands 的命令、控制和更新 LITE 父 Topic 和对应消费组。一个 Worker 池共用命令消费组与 Hands 账本。图中公共用户 SSE 由 API 提供，客户端通过该入口消费事件。 [Topic、消费组和调度器配置](/v2.1.0-beta2/zh/docs/durable/deploy/rocketmq#rocketmq-执行)

## RocketMQ 执行

Brain 将同一轮模型行动中获准派发、发往同一 Hands 路由的工具放在一条
RocketMQ 消息里。Hands 按各自的 `executionId` 登记全部子调用后才确认消息。
重投会补登记缺失项，复用已有的执行记录。取消、输出和结果继续按调用交付。
Brain 汇齐终态结果后，按模型原有的调用顺序交回结果。

MQ Worker 的 `authorize` 用于校验命令身份和作用域。宿主通过 RocketMqWorker 或
WorkerRuntime 的 `authorizeStart` 检查单项工具的当前业务权限。返回
`Optional.empty()` 允许开始；返回可对调用方展示的理由会持久记录该调用的 `DENIED`
结果，同批其他工具按各自的权限继续。授权服务异常沿用 Worker 重试策略。已开始的
操作继续按原执行身份查询和取消。

`worker.statistics(limit)` 区分可领取的新调用、持租调用、等待 Provider 的调用和退避项。
对比 `oldestReadyAgeMillis` 与结果发布积压年龄，可定位延迟发生在开始前还是结果提交后。
`truncated` 为 true 时，计数和年龄反映本次检查的子集。

所有 Worker 形态复用相同执行内核。进程内线程隔离不能代替进程或 Sandbox 隔离。
Brain 会话状态与 Hands 执行账本可以使用不同数据库；同一池的副本必须共享其账本，
不能使用每个容器独立的 SQLite 文件冒充跨主机共享存储。

### 装配 Brain 与 Hands

引入同版本 `agentscope-extensions-durable-rocketmq`，在 Brain 侧装配：

```java
var executor = RocketMqRemoteExecutor.builder()
        .clientConfiguration(clientConfiguration)
        .build();
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "v1", adapter)
        .executor("hands", executor).build();
runtime.start();
```

AgentScopeAdapter 的工具绑定指向 `"hands"`。在独立 Hands 进程中装配：

```java
var worker = RocketMqWorker.builder()
        .executor("hands", toolExecutor).recordStore(handsRecords)
        .clientConfiguration(clientConfiguration)
        .authorize(command -> policy.check(command))
        .parallelism(4).build();
worker.start();
```

Brain 的传输账本与 ObjectStore 自动复用 SessionBackend 的本地存储，Runtime 负责绑定、
启动和关闭远程 Executor；用户不再重复传入 store、backend 或 route name。Worker 的执行
账本、工具 Executor 和授权策略由宿主提供。命令入库、Worker 受理和 Outbox 事件提交后按
execution 触发处理。每个 RocketMQ Hands 用本地有界 FIFO 发布事件。第一批待发事件与发布租约一起落盘，
事务提交后开始发送。Broker 确认后，Hands 在推进游标的事务中为同一执行预留下一批事件。
排队或发送时间较长时，健康的 Hands 会续租。发布者退出或投递失败后，共享索引负责恢复，
接收方按执行 ID 和事件序号去重。

`publicationSlots` 控制发送至游标确认的并发数，默认 32。`publicationQueueCapacity` 提供额外的本地等候容量，
默认 256 页。槽位和等候容量都用完时，生产者在开启事件写事务之前等待。
索引补漏默认每 2 秒运行。Brain 发送工具命令失败后按
`retryInterval` 安排重试，默认 2 秒。发送确认被记录后，后续投递由 MQ 负责。
Brain 的 `RocketMqRemoteExecutor.Builder.publicationLimit` 分别限制 EXECUTE 和 CANCEL 从发送到确认落盘的在途数，默认各 2,048。调用方先取得额度，再提交派发意图。确认回写独立于恢复扫描。Hands 的首次执行和恢复各有本地 FIFO，分别可等待 256 个已受理工具。槽位归还时，下一个工具立即尝试认领自己的执行记录。

Turn 派发在本地排队期间按需续订发布预留，发送队列满时向调用方施加背压。Brain 执行槽满时保留原 MQ 投递，等待期间续延消息不可见时间，持久认领后才确认。定向控制和子 Thread 结果通知各有发送额度，普通变更提示使用独立通道。

可分别配置 `RocketMqWorker` 的 `discoveryInterval`、`publicationRepairInterval`
和 `providerPollInterval`，控制账本发现、Outbox 补漏及 provider 重试间隔。
用户只需要装配两侧适配；命令待发送记录、结果去重、补发与消费回调由内部管理。
Runtime 和 Worker 会关闭根据 ClientConfiguration 创建的 MQ 客户端；存储、SessionBackend
和底层工具 Executor 仍由宿主持有。

### Topic 与消费组

在支持 LiteTopic 的 Broker 和独立 Cluster Proxy 上为 Turn 派发创建 NORMAL Topic，
为信号和工具链配置 LITE 父 Topic。默认 MQ namespace 是 `durable`。

| Topic | 消费组 | 类型或 LiteTopic 作用域 |
| --- | --- | --- |
| `durable-turn-ready` | `durable-turn-ready-runner` | NORMAL |
| `durable-turn-signal` | `durable-turn-signal` | Session + Thread |
| `durable-turn-owner` | `durable-turn-owner` | Brain 实例，显式订阅 |
| `durable-hands-commands` | `durable-hands-worker` | Session |
| `durable-hands-controls` | `durable-hands-worker-controls` | Session |
| `durable-hands-updates` | `durable-hands-brain` | Session + execution |

将 `durable` 替换为部署 namespace，将 `hands` 替换为执行 route。
Turn 派发 Topic 使用 `-a '+message.type=NORMAL'`，其消费组无需 LiteTopic 属性。
对每一组 LITE 父 Topic 和消费组执行以下配置。owner 组使用 `SUBSCRIPTION_MODE=EXPLICIT`，
其他组使用 `WILDCARD`。RocketMQ 5.5.1 的显式订阅组省略 `lite.sub.wildcard` 属性。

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

在 Apache RocketMQ 5.5.1 中，Broker 为通配订阅组的每个消费者维护一个有界的就绪 LiteTopic 集合。
集合填满后，Broker 会安排新一轮分发。若大量 Session 的工具命令会同时就绪，可在创建 Hands 命令消费组时设置
`LITE_CLIENT_EVENT_LIMIT`，例如 `4096`。根据每个 Broker 上单个消费者遇到的突发量选值，并用
`client event set is full` 日志和从发送确认到首次 POP 的耗时验证效果。

每个 Worker 池使用独立命令路由及消费组；同池副本共用该组与执行账本。
Brain 结果消费者使用另一个组，同组副本必须共享 Brain 交付记录和 SessionBackend。
不同部署若使用不同数据库，应使用独立 namespace，避免互相消费无法识别的任务。
派生后的 Topic、消费组、ACL、TLS、凭证和消息保留期由应用部署管理；Worker 的 authorize
在账本访问前执行。
Cluster Proxy 保持 `enableProxyAutoRenew` 开启。Lite PushConsumer 接收消息时使用
Proxy 配置的消息不可见时长。

接入使用 [RocketMQ LiteTopic](https://rocketmq.apache.org/docs/domainModel/03litetopic/)。
Worker 持久受理后才确认命令。Brain 从 outbox 重试未确认的发送。Broker 确认发送后，
由 RocketMQ 投递和重投。重试耗尽时，从消费组的死信队列排查并按需补投。
取消先于执行到达会留下墓碑。
取消命令和 Hands 结果事件也会保留在各自的待发送索引，直至 Broker 确认。
Brain 持久去重并向 SessionBackend 提交后才确认结果事件。

执行消息使用 ExecutionMessages 和随 Runtime 打包的 JSON Schema，包含版本、请求摘要、
命令/事件 ID 和源序号。收件箱只应用连续前缀，重复消息幂等，乱序事件等待 Broker 送达缺失事件后再应用。
Hands 将终态结果和需要裁决的事件可靠地交给所属 Thread。工具输出和进度直接发给观察端。
在 `RocketMqWorker`、`SseHandsWorker` 或 `WorkerRuntime` 的 builder 上配置
`.liveEvents(publisher)`，并让 API Runtime 订阅同一通道。独立部署可使用同一频道的
`RedisLiveEvents`。原生 SSE 使用 `deltas=TOOL_OUTPUT,TOOL_PROGRESS` 订阅。
输出预览包含 Base64 字节范围，两种预览都没有 SSE 恢复 ID。慢客户端或断线期间可能错过预览。
使用最后提交的游标重连可以恢复决策和终态结果。Provider 可在启动调用期间通过 `Executor.Preview`
推送，或在非终态结果中携带展示用进度。需要交付完整日志的工具应保存产物，并在终态中返回引用。
Hands 保留接管所需的外部操作句柄，预览字节不写执行账本。预览缺失不会阻塞结果应用。
不承诺任意外部副作用 exactly-once，不可查询的未知结果保持 UNKNOWN。

信封上限为 1 MiB。Brain 自动使用 SessionBackend 的 ObjectStore，Worker 可通过
`objects(...)` 配置同一可访问的 ObjectStore，将大型信封转为对象引用；引用校验作用域和
摘要，不可访问或无效载荷不会被确认。

### 配置 Turn 调度

要启用 Turn 通道，创建 `RocketMqTurnScheduler` 并通过
`PostgresBackend.builder().notifications(scheduler)` 传入，也可以对本地后端调用
`backend.withWakeups(scheduler)`。执行 Runtime 启动消费，宿主在 Runtime 停止后关闭
scheduler。后端通过 `messageDrivenScheduling` 报告此装配。数据库保留 FIFO 顺序和调度代次。
提交方在事务成功后发布已到期的 dispatch，仅提供 API 的宿主也可以发布。消息携带生成时的
Turn 修订号和调度原因。派发消费者校验 Topic 和消息键，后端在领取事务中校验
具体 Turn 和代次。成功领取在同一个事务内固定日志水位和工作区版本，提交租约后加载 Frame。
AgentScope 适配器复用 Frame，按领取时取得的日志分支和水位读取不可变日志。在推理边界，
适配器一起读取当前控制状态和待应用的用户输入。普通终态提交保留当前 checkpoint，
提交事务会校验同时接收的新输入。Turn 租约续期会推迟恢复时间，保留对应的派发身份。Thread 信号提示读取已提交状态。
Brain 显式订阅自己的 owner LiteTopic。控制提示携带已提交序号、状态、修订号和租约代次。
Brain 忽略过期提示，续租时可以追回遗漏的控制变化。活动调用收到取消后可立即中断。
普通提示和持久派发使用独立的有界队列。持久索引负责在队列溢出、漏发或执行宿主故障后恢复派发。
Steer 在下一原生推理边界应用。排队 Model Worker 使用带 Tag 的消息传递调用身份、代次、
输出水位和终态标记，消费者通过持久模型输出记录追补遗漏。

使用数据库发现待运行任务时，`pollInterval` 配置查询间隔。收到 Session 提示时，只查询该 Session
的待运行工作。`releaseDelay` 控制未完成工作释放租约后的重新调度间隔。调度器为已知
期限设置本地定时器，到期时直接校验并预留该派发。持久索引记录到期租约和遗漏派发。
使用 `RocketMqTopology.turns(namespace).subscriptions()` 和
`RocketMqTopology.route(namespace, executor).subscriptions()` 读取运行时使用的
Topic 类型、消费组和订阅模式，再由部署工具创建资源。

创建调度器时传入 `RocketMqTurnScheduler.Options`，可以配置 Outbox 补漏间隔、
未确认发布的 dispatch 重试间隔、dispatch 容量和 signal 缓存。默认值分别为 2 秒、
5 秒和每个消费者 64 个槽位或 64 条消息。第五个参数 `receiveWait` 默认 1 秒，
需符合 Proxy 的长轮询限制。dispatch 的 `SimpleConsumer` 先预留可用容量，再按批拉取。在所有权
提交或存储确认认领结果之后确认消息。执行者在认领提交后加载认领时固定的恢复状态。
Broker 确认后，相应派发退出待发送索引。租约到期会有独立的恢复派发，
Outbox 按索引有界重试未确认的派发。Hands 可用
`RocketMqWorker.Builder.controlCacheSize` 独立设置控制通道缓存。

Brain 通过 `RocketMqRemoteExecutor.Builder.receiveBatchSize` 设置 Hands 结果消息缓存条数，
默认 128 条。`receiveCacheBytes` 单独控制缓存字节数，默认 32 MiB。
`consumptionThreads` 控制结果消费回调线程数，默认 32 个。并发回调数也受缓存条数约束。
每个 Hands Worker 默认允许 32 个命令回调同时执行，缓存上限为 256 条或 16 MiB，以先达到的为准，
并允许同时发布 32 批结果。

滚动发布时先将宿主摘流，Brain 调用 `runtime.drain(timeout)`，Hands 调用
`worker.drain(timeout)`，再关闭适配器和存储。排空会停止新受理。AgentScope adapter 在
进行中调用的下一个可恢复边界交还租约，Turn 仍可由替换 Brain 从保存的位置继续。已持久化的
重试时间继续生效。
Brain 排空时停止受理新 dispatch，继续续期正在处理的 Turn 租约，保留信号消费和 Outbox 发布。
Hands 还会等待待发送结果。
发布终止窗口需覆盖排空和 SDK 关闭时间。替换实例可在租约到期后接管剩余工作。

### 观察调度状态

通过 `runtime.schedulingStatistics()` 导出 Turn 调度指标。扫描次数按发现来源分组，
取一段时间内的 `total` 增量即可计算扫描 QPS。`emptyRatio()` 以完成的扫描为分母，
排除失败的扫描。领取结果区分新领取、复用租约、队列为空、租约占用、等待外部事件、
未到期和陈旧投递。用同一采样区间内各结果的增量除以全部结果的增量，可计算对应比例。
领取异常单独计数。发现延迟使用存储时钟，统计调度意图到期可领取至取得新租约的毫秒数。
直方图按区间独立计数，最后一档记录超过最大上界的样本。引入该指标前已生成的
调度意图可能缺少时间戳，领取时没有延迟样本。

`activeDispatchDuplicates` 统计同一 Runtime 对正在执行或已排队的相同调度意图的去重次数。
`scheduler.statistics()` 提供 Turn Outbox 补漏扫描次数、已确认补发次数、被发送资格检查
拦下的次数和发送失败次数。计数在进程内累计，标签固定，不包含 Session 或 Turn ID。
尚未出现的来源或结果按零处理。
