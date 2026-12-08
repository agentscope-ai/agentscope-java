---
title: "事件流与 SSE 格式"
description: "订阅公开事件、消费实时预览，并用游标或快照恢复客户端。"
en_link: /v2.1.0-beta2/en/docs/durable/core/events
---

前端、审计消费者和其他服务都可以观察既有任务。SDK 提供 `subscribeEvents`，HTTP 客户端订阅宿主挂载的 SSE 端点。公共流提供面向应用的消息、工具与任务状态。Agent 自己的原生日志用于恢复执行。

## 做一个跟进任务的前端

聊天页面需要展示一个可能在页面打开之前就已经开始的任务，在它运行期间跟上进度，并且在连接断开后恢复。下面的流程用一份快照和一条事件流做到这些。

```mermaid
sequenceDiagram
    participant UI as 前端
    participant S as 服务端（API）
    UI->>S: 1 从快照开始打开事件流
    S-->>UI: SnapshotReset：Turn、消息、工具、游标
    Note over UI: 用快照渲染页面
    UI->>S: 2 submit(requestId, input)
    S-->>UI: Committed turn.queued、turn.started
    S-->>UI: 3 EventDelta message.delta ……（预览）
    S-->>UI: 4 Committed message.completed
    Note over UI: 用已提交的消息替换预览，<br/>保存游标
    S--xUI: 连接断开
    UI->>S: 5 从保存的游标之后重连
    S-->>UI: 该游标之后的 Committed 事件
    UI->>S: 6 用一个过旧的游标重连
    S-->>UI: SnapshotReset
    Note over UI: 丢弃本地状态，用快照渲染
```

| 步骤 | 前端做什么 | API |
| --- | --- | --- |
| 1. 加载 | 在提交任何内容之前，先从快照开始打开事件流。第一项是 `SnapshotReset`，带有 Turn、已提交的消息和工具视图，以及一个游标。用它渲染页面 | `EventStreamOptions.builder().fromSnapshot()`，或者先 `session.snapshot()`，再从它的游标之后打开事件流 |
| 2. 提交 | 发送用户的输入，请求 ID 由客户端生成并保留用于重试。新的 Turn 以 `turn.queued` 出现在事件流里 | `session.submit(requestId, input)` |
| 3. 预览 | 文本一边生成一边展示。预览需要每个连接单独开启。它们不被保存，没有游标，重连后不会重发 | `.deltas(EventDeltaType.MESSAGE)`，类型为 `EventDelta` 的项 |
| 4. 提交完成 | `message.completed` 到达时，用它替换预览。已提交的消息才是历史记录和其他客户端会看到的内容。每应用完一个已提交的项，保存它的游标 | 类型为 `Committed` 的项，`subscription.cursor()` |
| 5. 重连 | 从保存的游标之后打开事件流。此后已提交的事件按顺序送达。连接断开时正在预览的文本会重新开始，或者被完成的消息替换 | `EventStreamOptions.builder().after(savedCursor)`。HTTP 下使用 `Last-Event-ID` 请求头 |
| 6. 游标过期 | 服务端已经不再保留你的游标之后的事件时，你会收到一份新的快照。丢弃本地状态，用它重新渲染。任务本身没有任何变化 | SDK 里是 `SnapshotReset`。HTTP 下，连接时返回状态码 410，或在流中收到 `resync` 帧 |

```java
import io.agentscope.durable.EventProjection;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.SessionStreamEvent;

var projection = new EventProjection(sessionKey);
var options = savedCursor == null
        ? EventStreamOptions.builder().fromSnapshot().deltas(EventDeltaType.MESSAGE).build()
        : EventStreamOptions.builder().after(savedCursor).deltas(EventDeltaType.MESSAGE).build();

var subscription = runtime.getSession(sessionKey).subscribeEvents(options, event -> {
    if (event instanceof SessionStreamEvent.SnapshotReset reset) {
        projection.reset(reset.snapshot());        // 第 1、6 步：整体替换
        renderAll(projection);
    } else if (event instanceof SessionStreamEvent.Committed committed) {
        projection.accept(committed.event());      // 第 4 步：已保存的事实
        renderCommitted(committed.event());
    } else if (event instanceof SessionStreamEvent.EventDelta delta) {
        renderPreview(delta);                      // 第 3 步：临时展示
    }
});
```

`renderAll`、`renderCommitted` 和 `renderPreview` 代表你自己的 UI 代码。`EventProjection` 把已提交的事件应用到快照上，所以不论页面状态是重放得到的还是直接加载的，结果都一样。

三条规则可以保证页面正确。

- 已提交的事件至少送达一次。按 `eventId` 应用它们，或者交给 `EventProjection` 处理，这样重复的事件不会改变任何东西。
- 预览永远不更新已保存的状态。一个错过了所有预览的客户端，最后的页面仍然是对的，因为 `message.completed` 带有完整的消息。
- 关闭页面、等待超时和事件流断开都不会取消 Turn。取消是一个显式操作，见[任务队列与运行控制](/v2.1.0-beta2/zh/docs/durable/core/turn-controls)。

本页其余部分是帧格式、SDK 类型和按范围订阅的参考。

## HTTP 帧格式

以挂载到 `/events` 的服务为例，请求 `GET /events?namespace=demo&sessionId=ticket-42&threadId=main`，接受 `text/event-stream`。下面是一条受理事件，示例中的 ID 和游标均为示意值。实际续读时原样传回服务返回的游标。

```text
id:cursor-A
event:durable
data:{"schemaVersion":"1","eventId":"admitted:turn-7","session":{"namespace":"demo","sessionId":"ticket-42"},"threadId":"main","turnId":"turn-7","runId":null,"stepId":null,"sequence":"4","cursor":"cursor-A","occurredAt":1800000000000,"type":"turn.queued","data":{"requestId":"ticket-message-1"}}

```

| SSE 类型 | 载荷与客户端处理 |
| --- | --- |
| `durable` | `data` 是 `PublicEvent`。按 `type` 解释载荷，如 `turn.queued`、`message.completed`、`turn.succeeded`。保存已处理事件的 `id` 供重连。 |
| `live` | 已订阅的文本或工具参数预览，没有 SSE `id`。显示临时片段，收到完整消息后替换。 |
| `cursor` | `data` 为 `{}`，`id` 为新的扫描位置。筛选后的流可能只推进游标。 |
| `resync` | `data` 为 `{"code":"CURSOR_EXPIRED"}`。读取同范围的新快照，从它的游标重新连接。`:heartbeat` 是 SSE 注释。 |

`eventId` 标识业务事件，`sequence` 是字符串形式的序号，`occurredAt` 使用 Unix 毫秒时间。`turnId`、`runId`、`stepId` 是否有值取决于事件范围。重连时使用 `Last-Event-ID`，它优先于查询参数 `cursor`。持久事件可能重投，有副作用的消费者应同时保存消费位置和处理结果。

## SDK 事件类型

Durable 内部区分两类事件存储语义，对 SDK 用户提供一条强类型事件流：

| 交付类型 | 契约 | 常见用途 |
| --- | --- | --- |
| `PublicEvent` | 持久化、有序号、有游标、可重放 | 任务状态、完成消息、工具状态、审计与恢复 |
| 内部 `LiveEvent` | 尽力而为、只在连接期间交付、无游标和重放 | 文本、thinking 与工具参数预览 |

应用统一消费 sealed `SessionStreamEvent`：`Committed` 包装持久 `PublicEvent`，
`PreviewStarted` 表示预览开始，`EventDelta` 携带显式订阅的增量，`SnapshotReset` 用于游标
失效后的状态替换。只有 `Committed` 包含 Durable cursor。每条连接通过
`EventStreamOptions.deltas(...)` 显式启用消息、thinking 或工具参数预览，默认只交付持久事实。

```java
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;

var options = EventStreamOptions.builder()
        .after(savedCursor)
        .deltas(EventDeltaType.MESSAGE)
        .build();

try (var stream = session.streamEvents(options)) {
    stream.forEach(event -> render(event));
}
```

AgentScope Agent 可通过 `withThinking(new AgentScopeAdapter.ThinkingPolicy(true, false))`
启用 thinking 预览，客户端用 `EventDeltaType.THINKING` 订阅。`thinking.delta` 是实时展示帧，
没有持久游标。第二个策略开关控制完成后的公开消息是否包含聚合的 `thinking` 块。
两个开关默认关闭，可独立启用。公开展示策略不改变模型恢复所用的私有 Provider 上下文。

`listEvents(cursor, limit)` 永远只返回持久 `PublicEvent`。Durable 应用不需要消费
Core/Harness 的 `AgentEvent`、`JournalEvent` 或内部实时传输类型。

## 独立观察任务

普通应用直接使用 Runtime 管理的强类型事件订阅：

```java
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventProjection;
import io.agentscope.durable.SessionStreamEvent;

var projection = new EventProjection(sessionKey);
var subscription = runtime.getSession(sessionKey).subscribeEvents(
        EventStreamOptions.defaults(),
        event -> {
            if (event instanceof SessionStreamEvent.SnapshotReset reset) {
                projection.reset(reset.snapshot());
            } else if (event instanceof SessionStreamEvent.Committed committed) {
                projection.accept(committed.event());
            }
        });
// 无需编写轮询循环或配置观察线程。
// 连接存在期间保留订阅，观察者断开时调用 subscription.close()。
```

默认先重放保留的持久历史，再持续接收新事件。恢复消费进度时传入
`EventStreamOptions.builder().after(savedCursor).build()`，游标过期时交付 `SnapshotReset`。
首次建立投影时，使用 `EventStreamOptions.builder().fromSnapshot().build()` 先读取一致快照，再沿其游标继续。
需要渲染预览的连接可在同一个 options 中启用 delta。

创建和关闭 Session/Thread 会产生持久的 `session.created/closed`、`thread.created/closed`
事件。创建 Session 同时创建主 Thread；重复相同操作不重复追加生命周期事件。
`snapshot.projection.session` 和 `snapshot.projection.threads` 提供同一游标下的资源状态，
事件回放与直接查询一致，日志裁剪后仍可通过快照恢复。

按 Thread、Turn 或 Run 观察时，使用同一 `EventFilter` 读取事件和快照：

```java
import io.agentscope.durable.DurableTypes.EventFilter;

var filter = new EventFilter("main", turnId, runId);
var scopedProjection = new EventProjection(sessionKey, filter);
var scoped = runtime.getSession(sessionKey)
        .subscribeEvents(filter, EventStreamOptions.defaults(), event -> apply(event));
// 从已有游标继续：EventStreamOptions.builder().after(savedCursor).build()
```

turnId 必须有 threadId，runId 必须有 turnId；错误归属会被拒绝。
`sessionHandle.listEvents(filter, cursor, limit)` 和 `snapshot(filter)` 使用相同范围；
Thread/Turn 句柄的快捷方法也遵守这些规则，Turn 快照不包含其他任务。
Thread 过滤只保留该 Thread 的资源视图；Turn/Run 过滤不包含资源生命周期事件或资源投影。
过滤快照中的 `projection.session` 为 null，需要父资源当前状态时显式调用 `view()`。
Run 快照仍带所属 Turn 的逻辑状态，投影只保留当前关联该 Run 的记录。
每个 Thread 有独立的事件序号、游标、水位和保留边界。Turn 和 Run 过滤扫描所属 Thread，
即使筛选结果为空，游标也可能推进。续读使用同一 Thread 的游标。未指定 Thread 的 Session
订阅在读取时合并各条流，游标分别记录各流的位置，合并保留每个 Thread 内的顺序。
重放和快照恢复使用同一范围的 `EventProjection(sessionKey, filter)`。

每个订阅的回调串行运行，使用独立于 Agent 执行的观察线程。Session 变更提示会唤醒
`await()` 和事件订阅。`observationInterval` 控制低频补读，有通知时默认为 2 秒，
纯轮询传输默认为 100 毫秒。`observationRetryInterval` 控制事件读取或回调失败后的重试。
只有回调成功返回才推进游标。错误交给 Runtime 的 `onError`，
订阅提供 `cursor()`、`lastFailure()` 和 `isClosed()`；
错误报告失败不会阻断重试。`observerParallelism` 配置共享回调容量，默认为 2。
容量耗尽时慢回调可能延迟其他观察者，但不占用 Agent 执行线程。

关闭单个订阅只解除该监听，不影响其他观察者，也不取消 Turn。
关闭 Runtime 会关闭全部订阅；已经执行中的回调可能完成，Runtime 关闭会协作式中断观察线程。
订阅立即启动，独立于启动 Agent 调度的 Runtime `start()`。

跨消费进程重启恢复时，在回调中将事件/快照游标与自己的投影一起保存。
交付语义为至少一次，外部副作用需要幂等。
需要自行管理轮询或执行器的高级宿主仍可使用 `SessionEventClient`。

`turn.subscribeEvents(options, listener)` 会在同一串行观察线程交付持久事件和显式订阅的 delta。
只有 `Committed` 会推进 `subscription.cursor()`；delta 断线后不重试，也不能用于更新持久
投影。客户端即使遗漏部分或全部预览，最终 `message.completed` 仍是权威结果。

通过 `runtime.getSession(sessionKey)` 重新取得会话句柄，再使用
`mainThread().getTurn(turnId)` 获取主 Thread 的任务；查询、历史和事件均不认领或执行任务。
快照包含 Turn 视图和公共投影，私有原生恢复点保留在后端内部。

Runtime 模块提供 Backend 和 Executor HTTP 客户端。宿主用所选 starter 的 `backend(...)` 和 `executor(...)` 挂载内部服务。两种 starter 共用 Durable 的重放与游标逻辑。
自定义 HTTP 服务可以用 `SseEventWriter(OutputStream)` 把事件写入响应输出流。
写入/flush 失败不确认该事件。初始游标过期返回 HTTP 410，
流中途过期发送 `resync`，客户端重新获取同一过滤范围的快照后连接。
SSE 查询支持 threadId/turnId/runId，Last-Event-ID 优先于 cursor 参数。过滤后的
扫描位置通过 `cursor` 控制帧续传。`durable` 帧是可重放公共事件，可交给 EventProjection；
`live` 帧只携带预览且刻意不设置 SSE `id`，因此 Last-Event-ID 不会确认或请求它。
认证、操作/Session 授权和阻塞 I/O 线程由宿主提供。
租约、原生恢复点、结果接收和全局发现属于特权操作。

## 消息与工具结果的显示

同一 Turn 可以产生多条 assistant 消息，不同推理轮次分别保留。消息的逻辑 ID 不随
Run/Step 更换而改变；重新调用模型时增加 attempt，重放已提交模型结果时用 revision
替换未完成文本，避免重连后重复拼接。`message.completed` 是权威持久事实；
`message.delta` 与 `tool.arguments.delta` 是由 middleware 处理后展示事实产生的尽力而为
`LiveEvent` 预览，携带本次执行内的顺序以过滤滞后分片。持久游标、history、snapshot 和重放
使用已提交的事实。模型私有推理
仍不公开。history 按首次公共 sequence 排序；直接读取 snapshot 的 messages 映射时也应
使用 sequence 排序。

工具调用统一保存在 snapshot 的 tools 投影中，按 Thread、Turn 和 callId 关联完整参数、
已提交的进度与结果。
本地工具与远程 Hands 共用调用视图，只有真实外部执行携带 executionId。工具执行完成、
结果接收和结果应用分别记录；恢复后仍展示真实工具输出，UNKNOWN 保留到结果被明确核实。
