---
title: "事件流与 SSE 格式"
description: "订阅公开事件、消费实时预览，并用游标或快照恢复客户端。"
en_link: /v2.1.0-beta2/en/docs/durable/core/events
---

前端、审计消费者和其他服务都可以观察既有任务。SDK 提供 `subscribeEvents`，HTTP 客户端订阅宿主挂载的 SSE 端点。公共流提供面向应用的消息、工具与任务状态。Agent 自己的原生日志用于恢复执行。

## 做一个跟进任务的前端

聊天页面要展示一个可能在页面打开之前就已经开始的任务，在它运行期间跟上进度，并且在连接断开或页面刷新之后恢复。这些都靠两样东西完成：快照，也就是某个位置上的完整状态；以及这个位置之后的事件流。

```mermaid
sequenceDiagram
    participant UI as 前端
    participant S as 服务端（API）
    UI->>S: 从快照开始打开事件流
    S-->>UI: SnapshotReset：Turn、消息、工具、游标
    Note over UI: 用快照渲染页面
    UI->>S: submit(requestId, input)
    S-->>UI: Committed turn.queued、turn.started
    S-->>UI: EventDelta message.delta ……（预览）
    S-->>UI: Committed message.completed
    Note over UI: 用已提交的消息替换预览，<br/>然后保存游标
    S--xUI: 连接断开，页面状态还在
    UI->>S: 从页面状态对应的游标之后续读
    S-->>UI: 该游标之后的 Committed 事件
    Note over UI: 页面刷新，状态没了
    UI->>S: 重新从快照开始打开事件流
    S-->>UI: SnapshotReset
```

### 打开事件流的三种方式

用哪一种，取决于页面手里还剩什么。游标只说明从哪里接着读。它要和读到这个位置为止建立起来的状态配套使用，单独拿着没有用。

| 情况 | 页面手里有 | 这样打开事件流 | 收到的第一项 |
| --- | --- | --- | --- |
| **首次加载** | 什么都没有 | `EventStreamOptions.builder().fromSnapshot()` | 一个 `SnapshotReset`，带有 Turn、已提交的消息和工具视图，以及一个游标 |
| **连接断开**，页面还开着 | 页面状态，以及与它对应的游标 | `EventStreamOptions.builder().after(cursor)`。HTTP 下使用 `Last-Event-ID` 请求头 | 该游标之后已提交的事件，按顺序送达 |
| **页面刷新**，或者状态因为其他原因丢了 | 最多只有一个存在别处的游标 | 再用一次 `fromSnapshot()` | 一个 `SnapshotReset` |

第三行最容易写错。新建的空 `EventProjection` 从位置零开始。如果从保存的游标之后打开事件流，再把事件喂给这个空投影，第一个事件就不是投影期待的下一个，`accept` 会以 `CURSOR_EXPIRED: Event gap requires a snapshot` 失败。订阅不会自己从这个错误里恢复，因为错误出自你的回调，不是服务端。这种情况应当重新读取快照。

刷新之后想不读快照直接续读，只有一种做法：你把自己的页面状态和游标在同一次写入里保存了下来，并且把两者一起恢复。这时事件要应用到你自己的状态上。`EventProjection` 无法只凭一个游标重建。

游标对服务端来说也可能太旧。它之后的事件已经不再保留时，SDK 送来的是一个 `SnapshotReset` 而不是事件，用它替换页面状态即可。HTTP 下表现为连接时返回状态码 410，或在流中收到 `resync` 帧。任务本身没有任何变化。

### 订阅代码

```java
import io.agentscope.durable.EventProjection;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.SessionStreamEvent;

// 每个打开的页面一个投影。页面状态还在，就一直留着它。
var projection = new EventProjection(sessionKey);

// 首次加载，以及每次页面状态丢失之后：从快照开始。
var options = EventStreamOptions.builder()
        .fromSnapshot().deltas(EventDeltaType.MESSAGE).build();

var subscription = runtime.getSession(sessionKey).subscribeEvents(options, event -> {
    if (event instanceof SessionStreamEvent.SnapshotReset reset) {
        projection.reset(reset.snapshot());          // 整体替换
        renderAll(projection.value());
    } else if (event instanceof SessionStreamEvent.Committed committed) {
        projection.accept(committed.event());        // 已经应用过的事件会被忽略
        renderAll(projection.value());               // 按当前状态重画，重复执行结果不变
    } else if (event instanceof SessionStreamEvent.EventDelta delta) {
        renderPreview(delta);                        // 临时展示，从不保存
    }
});
```

`renderAll` 和 `renderPreview` 代表你自己的 UI 代码。`renderAll` 每次都按投影的当前状态画出页面，所以同一个事件送达两次，或者渲染失败后同一个事件被重新送达，画出来的结果都一样。连接断开后要续读，就保留 `projection`，用 `EventStreamOptions.builder().after(projection.cursor())` 打开一个新的订阅。仍然开着的订阅什么都不用做：读取失败时它会自己重试，并从自己的位置继续。

### 已提交的事件可能送达两次

事件至少送达一次。重连之后，或者回调失败后重试时，同一个已提交的事件可能再次交给你的回调。如果回调每收到一个 `message.completed` 就追加一个聊天气泡，用户就会看到两条一样的消息。

- `EventProjection.accept` 会忽略位置已经越过的事件，所以投影里的状态不会因为重复送达而多出内容。上面的代码在 `accept` 之后总是按 `projection.value()` 重画，不去判断这个事件是不是第一次到达。
- 不要用“投影的游标有没有前进”来决定是否渲染。`accept` 成功之后，如果渲染抛出异常，订阅会重新送达这个事件。这时投影的游标已经前进，判断的结果是“不是新事件”，渲染被跳过，页面会一直缺少这次更新。
- 自己维护状态时，每个元素都按标识存放：消息按 `messageId`，工具视图按调用 ID，Turn 按 `turnId`。同一个事件再应用一次，就是覆盖原来的元素，不会多出一个。某个副作用不能发生两次时（例如发通知），用 `eventId` 识别重复的事件。
- 只更新变化的部分是一种可选的优化。这样做时，渲染本身要按标识覆盖（见上一条），或者由你单独记录“已经渲染到哪个位置”，并且只在渲染成功之后推进它。
- 预览不是已提交的事件。`message.completed` 到达时，替换这条消息的预览。一个错过了所有预览的客户端，最后的页面仍然是对的。

### 什么时候保存游标

先把事件应用完，再保存它的游标，顺序不能反。先保存游标，紧接着崩溃，这个事件就永远被跳过了。保存得晚，后果只是事件再送达一次，按上面的规则处理就没有影响。

- 只在内存里的话，投影已经替你做了：`accept` 或 `reset` 完成之后，`projection.cursor()` 才会移动。
- 状态要落盘的话，把状态和游标写在同一个事务里。
- 只有回调正常返回，订阅才会推进它自己的位置。抛出异常时这个事件不算确认，之后会再次送达。
- 只有已提交的事件和快照带游标。预览从不移动游标。

关闭页面、等待超时和事件流断开都不会取消 Turn。取消是一个显式操作，见[任务队列与运行控制](/v2.1.0-beta2/zh/docs/durable/core/turn-controls)。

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
失效后的状态替换。`Committed` 和 `SnapshotReset` 带有 Durable cursor，预览和 delta 没有。每条连接通过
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
已提交事件、快照重建和过滤流的扫描进度都可能推进 `subscription.cursor()`：回调处理完一个
`Committed` 或 `SnapshotReset` 后游标移到它的位置，带过滤条件的订阅扫描完一页事件后，
即使其中没有匹配的事件，游标也会前进。实时 delta 不推进持久游标，断线后不会重放，也不能
用于更新持久投影。客户端即使遗漏部分或全部预览，最终 `message.completed` 仍是权威结果。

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
