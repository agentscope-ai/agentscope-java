---
title: "会话管理（Session Event Stream）"
description: "订阅会话事件，显示 Agent 的执行进度，断线后用游标或快照恢复页面。"
en_link: /dev/en/docs/durable/features/session-events
---

用户在电脑上提交请求，稍后用手机打开同一个会话，可以看到 Agent 正在推理、执行工具，还是等待审批。如果任务已经结束，用户可以直接查看完整答复。

**会话事件流（Session Event Stream）** 让客户端先读取当前状态，再持续接收变化。断线后，客户端可以补读已提交的事件。逐字输出等实时预览可能丢失，页面最终以已保存的完整消息和工具结果为准。关闭订阅只会停止当前客户端的观察，后台任务和其他订阅仍会继续。

Java 应用可以[直接订阅会话](#用-java-sdk-订阅会话)。网页和移动端可以通过业务系统提供的 [HTTP API 和 SSE](#业务系统如何提供-http-api) 接入。

## 选择订阅范围

[快速开始](/dev/zh/docs/durable/quickstart)用 `turn.subscribeEvents` 跟踪一次请求。聊天页面通常订阅整个 Session，用户继续提问、其他设备提交审批或子 Agent 在同一会话的其他 Thread 中工作时，页面都能收到更新。

| 客户端要展示什么 | 订阅入口 | 能看到的变化 |
| --- | --- | --- |
| 整个会话 | `session.subscribeEvents` | Session 和各 Thread 的创建、关闭，以及其中各个 Turn 的进展 |
| 一个对话分支 | `thread.subscribeEvents` | 该 Thread 上排队和执行的请求，包括后续追问 |
| 一次请求 | `turn.subscribeEvents` | 同一 Turn 的多轮推理、工具调用和最终结果，换实例或新建 Run 后仍可继续跟踪 |

依赖前文的追问可以用 `session.submit(requestId, text)` 提交到主 Thread。每个新问题对应一个 Turn。如果前一个 Turn 还在等待审批，追问会排在它后面。若要补充当前任务的要求，可调用 `turn.steer(requestId, text)`。互不依赖的工作可以在不同 Thread 或 Session 中并行推进。详见[多端协作](/dev/zh/docs/durable/features/multi-client)。

<Accordion title="如何管理会话、选择 Run 或分页读取历史？">

- 调用 `runtime.createSession(key, definition)` 创建会话和主 Thread。用 `runtime.listSessions(namespace, cursor, limit)` 列出会话，`runtime.getSession(key)` 重新打开。调用 `session.close()` 会关闭会话，离开页面时只需关闭订阅。
- 要列出某个用户的会话，先用 `runtime.createSession(key, definition, metadata, userId)` 指定会话所属用户，再调用 `runtime.listSessions(new DurableTypes.SessionQuery(namespace, userId, null, 20))`。通过 `thread.forkSession(...)` 创建的新会话不继承源会话的 `userId`。HTTP 宿主必须验证调用者能否访问该用户的会话。若未指定用户，则需验证调用者对整个 namespace 的访问权限。
- 事务后端在创建会话时设置 `createdAt` 和 `updatedAt`，之后仅在关闭会话时更新 `updatedAt`。因此，按最近一次 Turn 的时间排列会话时，请勿使用 `updatedAt` 排序。
- 用 `session.listTurnsBefore(null, 20)` 读取整个会话中最新的 Turn，或用 `thread.listTurnsBefore(null, 20)` 只读一个分支。将返回的 `page.cursor()` 传给同一方法，继续读取更早的 Turn，直到游标为 null。按用户筛选和倒序分页都需要后端支持。如果收到 `INCOMPATIBLE`，请选用支持该查询的后端。
- `session.mainThread()` 返回主 Thread。通过 `session.createThread(id, definition)` 创建独立分支，或用 `session.getThread(id)` 找回原分支。若需从某个历史位置分叉，参阅[检查点](/dev/zh/docs/durable/internals/checkpoints)。
- 用 `new EventFilter(threadId, turnId, runId)` 选择一次 Run。将同一过滤器传给 `session.snapshot(filter)`、`session.subscribeEvents(filter, options, listener)` 和 `new EventProjection(key, filter)`。指定 Run 必须同时指定所属 Turn 和 Thread。接管后新建的 Run 不在原 Run 的订阅范围内。
- 每个 Thread 有独立的事件序号和保留范围。Session 订阅合并各条流，保持每个 Thread 内的顺序。Turn 和 Run 的筛选沿用所属 Thread 的游标，匹配结果为空时扫描位置也可能前进。
- `session.history(cursor, limit)` 读取主 Thread 的消息。`session.listEvents(filter, cursor, limit)` 分页读取已提交事件，下一页使用返回的 `page.cursor()`。需要自己控制读取线程和流生命周期时，可使用 `streamEvents(options)`，用完后关闭。
- 过滤快照只包含所选范围。Thread 快照只保留该分支的资源信息，Turn 和 Run 快照不含 Session、Thread 的资源视图。Run 快照仍包含所属 Turn 的状态。需要父资源详情时调用 `session.view()` 或 `thread.view()`。

</Accordion>

## 用 Java SDK 订阅会话

沿用快速开始创建的 `runtime`，用保存的 `SessionKey` 找回原会话。首次打开页面时，使用 `fromSnapshot()` 取得一致快照。SDK 会从快照的游标继续读取，因此获取快照期间新提交的变化也能补上。用 `deltas(...)` 为这条连接开启文本预览。

```java
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.EventProjection;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.SessionStreamEvent;
import java.util.function.Consumer;

var key = new SessionKey("demo", "conversation");
var session = runtime.getSession(key);
var projection = new EventProjection(key);

Consumer<SessionStreamEvent> listener = event -> {
    if (event instanceof SessionStreamEvent.SnapshotReset reset) {
        projection.reset(reset.snapshot());
        System.out.println(reset.snapshot().turns());
        System.out.println(projection.value());
    } else if (event instanceof SessionStreamEvent.Committed committed) {
        var change = committed.event();
        projection.accept(change);
        System.out.println(change.turnId() + " " + change.type());
    } else if (event instanceof SessionStreamEvent.EventDelta delta
            && delta.deltaType() == EventDeltaType.MESSAGE) {
        System.out.print(delta.data().path("text").asText());
    }
};

var options = EventStreamOptions.builder()
        .fromSnapshot()
        .deltas(EventDeltaType.MESSAGE)
        .build();
var subscription = session.subscribeEvents(options, listener);
```

这段代码把信息打印到控制台。接入页面时，在同一个监听器中处理三类更新。

1. **首次加载或重建页面。** 收到 `SnapshotReset` 后，用 `snapshot.turns()` 显示任务状态，用 `snapshot.projection()` 中的 `messages`、`tools` 和已有的 `interactions` 显示消息、工具和待办。替换旧视图时清除临时预览。
2. **更新已保存的内容。** 收到 `Committed` 后，将其中的 `PublicEvent` 交给 `EventProjection.accept` 更新消息、工具等公开数据。对于关联到 Turn 的事件，用 `change.turnId()` 和 `change.type()` 更新对应任务卡片。需要查看当前状态和阻塞原因时，读取 `turn.progress()`。
3. **显示实时预览。** 收到 `PreviewStarted` 或 `EventDelta` 时，在页面临时区域显示正在生成的内容。预览不写入 `EventProjection`。

订阅立即启动。页面关闭或切换会话时调用 `subscription.close()`。同一会话可以有多个独立订阅。

## 根据事件展示执行进度

用户提交问题后，页面就可能收到一条 `message.completed`，因为用户的消息已保存。接下来 Agent 可能经历多轮推理和工具调用，每轮都可以生成新的消息。**判断整个任务是否完成，要看 Turn 的状态。**

各框架都支持按游标补读 Turn 事件。表中的模型调用、助手消息和文本分片由 `AgentScopeAdapter` 提供。Spring AI、Spring AI Alibaba 和 LangChain4j 示例应在 `turn.succeeded` 后读取 `turn.status().output()`，无需等待助手的 `message.completed`。详见[框架适配对照表](/dev/zh/docs/durable/index#框架适配)。

| 阶段 | 常见的持久事件 | 页面如何更新 |
| --- | --- | --- |
| 会话和分支 | `session.created`、`session.closed`、`thread.created`、`thread.closed` | 更新会话列表和对话分支的状态。 |
| 受理请求 | `turn.queued`、`turn.started` | 先显示排队，收到 `turn.started` 后显示执行中。 |
| 模型推理 | `model.call.started`、`model.call.ended`、`message.completed` | 跟踪本轮模型调用。按 `messageId` 保存完整消息，替换对应预览。 |
| 工具执行 | `tool.call.updated`、`tool.requested`、`tool.progress` | 按 Thread、Turn 和 `callId` 更新工具卡片。远程操作还可以用 `executionId` 关联执行记录。 |
| 等待用户或外部结果 | `turn.waiting`、`interaction.requested`、`interaction.resolved` | 根据等待原因展示状态。[筛选仍可答复的待办](/dev/zh/docs/durable/features/multi-client#筛选仍可答复的待办)，排除自动执行的工具和其他设备已答复的交互。 |
| 使用外部工具结果 | `tool.result.accepted`、`tool.result.applied` | 前者表示 Runtime 已保存结果，后者表示 Agent 已将结果用于上下文。接下来可能再次推理。 |
| 任务控制 | `turn.paused`、`turn.resumed` | 展示已暂停或已恢复。恢复后可能仍需等待审批或工具结果。 |
| 任务结束 | `turn.succeeded`、`turn.failed`、`turn.cancelled` | 显示最终状态。成功时可从 `turn.status().output()` 取回最终答复。 |

工具和审批事件取决于实际执行路径。用户在另一台设备上批准工具调用后，原页面通过事件流更新待办，无需再次提交决定。审批和回调的处理方式见[中断与恢复](/dev/zh/docs/durable/features/interruption-recovery)。

### 哪些事件能在重连后补读

| 事件类型 | Java SDK 与 SSE | 重连后的行为 |
| --- | --- | --- |
| **持久事件**。包括任务状态、完整消息、工具状态和结果。 | SDK 的 `Committed`，SSE 的 `durable` | 在事件保留期内可按游标重放。历史裁剪后可从快照恢复当前状态。 |
| **实时预览**。包括文本片段、工具参数、输出和进度片段。 | SDK 的 `PreviewStarted` 和 `EventDelta`，SSE 的 `live` | 尽力推送，没有持久游标。断线或消费过慢都可能丢失，重连后无法补播。 |

例如，工具通过 `tool.progress.delta` 推送了“已完成 75%”，最近一次持久事件 `tool.progress` 记录的状态是 `RUNNING`。此时刷新页面，客户端可以先显示“运行中”，等新的预览或最终结果到达后再更新。

<Accordion title="如何选择预览类型，避免重连后重复拼接文字？">

Java SDK 默认只订阅持久事件。可以给 `deltas(...)` 传入多个 `EventDeltaType`。只有执行端实际发布的内容才会送达。

| 订阅选项 | 实时事件 |
| --- | --- |
| `MESSAGE` | `message.started`、`message.delta` |
| `TOOL_ARGUMENTS` | `tool.arguments.delta` |
| `TOOL_OUTPUT` | `tool.output.delta` |
| `TOOL_PROGRESS` | `tool.progress.delta` |
| `THINKING` | `thinking.delta`，还需要适配器允许公开预览 |

按 `messageId` 区分同一个 Turn 中的多条消息。模型重新调用时 `attempt` 会增加，重新展示已保存的回复时 `revision` 可能变化。收到更新版本时清除旧片段，收到 `message.completed` 时用完整消息替换预览。不要把完整答复再追加到已显示的文字后面。

AgentScope 适配器可通过 `withThinking(new AgentScopeAdapter.ThinkingPolicy(true, false))` 允许实时展示 thinking。第二个参数控制是否把汇总的 thinking 块保存在公开的完整消息中。两个选项默认都关闭。模型恢复所需的私有上下文由后端单独管理。

</Accordion>

## 断线后恢复页面

**游标（cursor）记录客户端已经读到哪里。** 将它与对应的会话视图一起保存。连接中断后，客户端只需要恢复订阅，原 Turn 会按自己的执行条件继续推进。

| 客户端保留的内容 | 如何订阅 | SDK 会交付什么 |
| --- | --- | --- |
| 首次访问、换设备或本地视图已丢失 | `fromSnapshot()` | 先交付当前快照，再交付快照之后的变化。 |
| 有完整的本地视图和对应游标 | `after(savedCursor)` | 补读游标之后的持久事件，再跟踪新事件。若游标过期，自动交付新的 `SnapshotReset` 并继续。 |
| 需要按顺序查看仍然保留的历史 | `EventStreamOptions.defaults()` | 先重放保留的持久事件，再跟踪新事件。 |

例如，页面断线期间工具返回了结果，Agent 也完成了答复。如果应用仍保留上面的 `projection`，可以从它最后应用的游标续读，复用同一个 `listener`。

```java
subscription.close();
String savedCursor = projection.cursor();
var resumeOptions = EventStreamOptions.builder()
        .after(savedCursor)
        .deltas(EventDeltaType.MESSAGE)
        .build();
var resumed = session.subscribeEvents(resumeOptions, listener);
```

客户端能补到工具结果、完整答复和 Turn 终态。即使这段时间 Agent 换了实例，也无需重发用户问题或调用 `turn.resume`。只有用户主动暂停的任务才需要显式恢复。

<Accordion title="如何保存游标并处理重复交付？">

- 每个客户端按 Session 和过滤范围独立保存游标。游标是服务端返回的字符串，原样传回。改变过滤范围时，重新读取该范围的快照。
- 在回调中使用 `reset.snapshot().cursor()` 或 `committed.event().cursor()`，把处理结果与游标一起提交。回调成功返回后，SDK 才确认这次交付。回调期间的 `subscription.cursor()` 可能仍指向上一个位置。
- 持久事件可能重复交付。使用同一范围的 `EventProjection` 可忽略已应用的事件。发送通知等外部操作需按会话、来源和 `eventId` 做幂等处理。实时预览不会重试。
- 同一订阅的回调在独立于 Agent 执行的观察线程上串行运行。`observerParallelism` 控制共享回调线程数，默认为 2。Runtime 收到会话变化通知后会提前读取事件，并按 `observationInterval` 定期补读。持久事件读取或回调失败时，Runtime 通过 `onError` 报告，按 `observationRetryInterval` 重试。可通过 `subscription.lastFailure()` 和 `isClosed()` 查看订阅状态。

</Accordion>

## 业务系统如何提供 HTTP API

业务系统可以将租户和业务会话 ID 映射为 `SessionKey(namespace, sessionId)`，通过 HTTP 接收操作，通过 SSE（Server-Sent Events）向网页或移动端推送进度。客户端只需连接业务服务。Agent 可以在同一应用内执行，也可以由独立的执行实例处理。

请确保 HTTP 客户端和服务端使用同一份 `durable.v1` schema。使用旧版 schema 的客户端可能会拒绝包含 `createdAt` 等新增字段的会话响应。

| 示例路由 | 业务客户端如何使用 |
| --- | --- |
| `POST /api` | 使用 `createSession` 创建会话，`submit` 提交请求并获得 `turnId`，`snapshot` 获取当前视图，`getTurnProgress` 查询等待原因，`control` 提交审批或取消等操作。 |
| `GET /events` | 按 `namespace` 和 `sessionId` 订阅 SSE。可指定 `threadId`、`turnId`、`runId` 缩小范围，使用 `cursor` 续读，使用 `deltas` 选择实时预览。 |

<Accordion title="在 Spring MVC 服务端注册路由">

Spring MVC 应用引入 `io.agentscope:agentscope-durable-webmvc-spring-boot-starter`，在配置类中注册路由。由业务系统提供 `Authorizer<ServerRequest>` Bean，按当前登录身份校验租户、会话和操作权限，包括每次 SSE 连接和重连。只向客户端开放公共操作和事件接口，将执行租约和内部状态接口留在受信任的服务之间。

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.http.DurableHttpApi.Authorizer;
import io.agentscope.extensions.durable.webmvc.DurableWebMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

@Bean
RouterFunction<ServerResponse> sessionRoutes(
        DurableWebMvc web, DurableRuntime runtime, Authorizer<ServerRequest> authorizer) {
    return web.publicApi("/api", "/events", runtime, authorizer);
}
```

路由路径由应用指定。只提供 API 的实例无需调用 `runtime.start()`。另一个执行实例连接同一持久后端，启动 Runtime 并运行 Agent。两个实例共享数据库即可读取持久事件。跨进程显示实时预览还需要[配置共享的 LiveEvents 传输](/dev/zh/docs/durable/deployment/sse-and-mq#分离部署的实时预览传输)。WebFlux 接入和执行实例的部署方式见 [用 Durable SDK 自建会话服务](/dev/zh/docs/durable/applications/managed-agents/custom-service)。

</Accordion>

### 在浏览器中加载会话并订阅 SSE

下面的代码假设页面与 API 同源，用户有权访问已有会话。先通过 `snapshot` 读取初始视图，再将响应中的 `result.cursor` 传给 `EventSource`。示例在控制台打印页面需要的数据。

```javascript
const session = { namespace: "demo", sessionId: "conversation" };
let stream;

async function openSession() {
  stream?.close();
  const response = await fetch("/api", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      version: "durable.v1", operation: "snapshot", payload: { session }
    })
  });
  if (!response.ok) throw new Error("HTTP " + response.status);
  const { result: snapshot } = await response.json();
  console.log(snapshot.turns, snapshot.projection);

  const query = new URLSearchParams({
    ...session, cursor: snapshot.cursor, deltas: "MESSAGE,TOOL_PROGRESS"
  });
  stream = new EventSource("/events?" + query);
  stream.addEventListener("durable", event => {
    const change = JSON.parse(event.data);
    console.log(change.turnId, change.type, change.data, event.lastEventId);
  });
  stream.addEventListener("live", event => {
    const preview = JSON.parse(event.data);
    console.log(preview.type, preview.data);
  });
  stream.addEventListener("resync", () => openSession().catch(console.error));
  stream.onerror = () => {
    if (stream.readyState === EventSource.CLOSED) {
      console.warn("Stream closed. Check access and reopen the session.");
    }
  };
}

openSession().catch(console.error);
```

短暂断线时，浏览器的 `EventSource` 会自动尝试重连，使用最近收到的 SSE `id` 作为 `Last-Event-ID`。服务端优先使用这个请求头，其次使用 URL 中的 `cursor`。刷新页面后可重新调用 `openSession()` 加载最新快照。离开页面时调用 `stream.close()`。

| SSE 帧或响应 | 客户端处理方式 |
| --- | --- |
| `event:durable` | 解析 `data` 中的 `PublicEvent`。SSE `id` 就是续读游标，`eventId` 标识事件。 |
| `event:live` | 仅更新预览。该帧没有自己的 SSE `id`，不会推进游标。 |
| `event:cursor` | 过滤掉不相关事件时，服务端可单独发送新的 `id`。更新读取位置，页面内容不变。 |
| `event:resync` | 连接期间游标过期。关闭旧流，重新读取同一范围的快照，从新游标订阅。 |
| HTTP 410 | 建立连接时游标已过期。重新获取快照。原生 `EventSource` 的错误回调拿不到响应状态码，连接进入 `CLOSED` 后应检查访问权限，并提供重新加载入口。 |

<Accordion title="查看 SSE 帧格式和按 Turn 筛选的参数">

下面是一条受理事件，ID 和游标均为示意值。`sequence` 是字符串形式的序号，`occurredAt` 使用 Unix 毫秒时间。`:heartbeat` 是保活注释。

```text
id:cursor-A
event:durable
data:{"schemaVersion":"1","eventId":"admitted:turn-7","session":{"namespace":"demo","sessionId":"conversation"},"threadId":"main","turnId":"turn-7","runId":null,"stepId":null,"sequence":"4","cursor":"cursor-A","occurredAt":1800000000000,"type":"turn.queued","data":{"requestId":"request-1"}}

```

若只看主 Thread 的某个 Turn，`snapshot` 请求的 `payload` 中除 `session` 外还要传入 `"filter":{"threadId":"main","turnId":"turn-7","runId":null}`。SSE 请求使用相同的 `threadId=main&turnId=turn-7`，并携带这份快照的游标。

浏览器的自动续读位置反映它收到了哪些帧。若业务服务需要确认某条事件已经处理成功，应自行保存处理结果和游标，重连时传入已保存的 `Last-Event-ID`。

</Accordion>

<Accordion title="如何把已提交的会话事件可靠地投递给 Webhook？">

需要向外部投递时，使用 Session 句柄、稳定的订阅 ID、事件过滤条件和持久 `RecordStore`
构造 `CommittedEventOutbox`。调用 `capture(limit)` 原子保存一页事件和游标，再由应用 Worker
调用 `deliver(receiver)`。投递失败后使用原事件 ID 重试，接收方可用该 ID 去重。投递超时应
小于配置的租期。若尚未保存的历史已被裁剪，采集会报告游标过期，由应用决定如何重新同步。
通过 HTTP 投递时，可将 Runtime 模块中的 `DurableWebhookPublisher` 传给 `deliver`。
它只发送事件 ID、类型、资源 ID、序号、游标和提交时间，并添加 Standard Webhooks
请求头和 HMAC-SHA256 签名。接收方可通过授权 API 取资源当前状态，或从上次已应用
游标继续补读历史。先验证签名和时间，再用重试时保持稳定的 `webhook-id` 去重。
[Standard Webhooks 验签](https://www.standardwebhooks.com/verify)

</Accordion>

<Accordion title="用仓库里的 HTTP 示例验证订阅">

按 [HTTP Server 示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/integrated/http-server)启动服务，先创建会话。

```sh
curl -sS http://127.0.0.1:8080/api -H 'Content-Type: application/json' \
  -d '{"version":"durable.v1","operation":"createSession","payload":{"session":{"namespace":"demo","sessionId":"conversation"},"definition":"http-server-demo","metadata":null}}'
```

在 `http://127.0.0.1:8080/jobs.html` 打开浏览器控制台，运行上面的订阅代码，再从终端提交一条消息。

```sh
curl -sS http://127.0.0.1:8080/api -H 'Content-Type: application/json' \
  -d '{"version":"durable.v1","operation":"submit","payload":{"session":{"namespace":"demo","sessionId":"conversation"},"threadId":"main","requestId":"request-1","input":{"schemaVersion":"1","content":[{"type":"text","text":"Hello"}]}}}'
```

接口返回 `result.turnId`，页面收到 `turn.queued` 和用户消息的 `message.completed`。这个示例只运行 API 服务，任务会保持排队。接入匹配的执行实例后，才能看到后续推理和答复。

要验证重连，等第一条消息显示后断开浏览器网络，在终端将 `requestId` 改为 `request-2` 再提交一次。恢复浏览器网络后，可以看到第二次请求的入队事件和用户消息。

</Accordion>
