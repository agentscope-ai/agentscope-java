---
title: "Session management and event streams"
description: "Subscribe to a Session, display Agent progress, and restore a client view from a cursor or snapshot."
zh_link: /dev/zh/docs/durable/features/session-events
---

A user submits a request on a laptop and later opens the same Session on a phone. They can see whether the Agent is reasoning, running a tool, or waiting for approval. If the task has finished, they can read the full answer.

The **Session Event Stream** lets a client load the current state and follow changes. After a disconnection, the client can catch up on committed events. Live previews such as streaming text may be lost. Use saved messages and tool results for the final display. Closing a subscription leaves the task and other subscribers running.

Java applications can [subscribe directly](#subscribe-with-the-java-sdk). Web and mobile clients can use [HTTP and SSE endpoints](#expose-http-and-sse-endpoints) provided by your application.

## Choose a subscription scope

The [quickstart](/dev/en/docs/durable/quickstart) uses `turn.subscribeEvents` to follow one request. A chat page usually subscribes to the entire Session. That way it also sees follow-up requests, decisions made on other devices, and subagents working in other Threads of the same Session.

| What the client displays | Subscription | Updates |
| --- | --- | --- |
| Entire conversation | `session.subscribeEvents` | Session and Thread creation and closure, plus progress across their Turns |
| A single conversation branch | `thread.subscribeEvents` | Queued and running requests on that Thread, including follow-ups |
| A single request | `turn.subscribeEvents` | Model calls, tools, and the outcome of the same Turn, even after a new Run starts or an instance takes over |

Use `session.submit(requestId, text)` for a follow-up that depends on earlier messages in the main Thread. Each new question creates a Turn. If the previous Turn is waiting for approval, the follow-up queues behind it. To guide the current task, use `turn.steer(requestId, text)`. Independent work can proceed in parallel in different Threads or Sessions. See [Multi-client collaboration](/dev/en/docs/durable/features/multi-client).

<Accordion title="How do I manage Sessions, follow a Run, or page through history?">

- Call `runtime.createSession(key, definition)` to create a Session and its main Thread. List Sessions with `runtime.listSessions(namespace, cursor, limit)` and reopen one with `runtime.getSession(key)`. Calling `session.close()` closes the Session. Close only the subscription when leaving the page.
- To list one user's conversations, set the owner with `runtime.createSession(key, definition, metadata, userId)`. Then call `runtime.listSessions(new DurableTypes.SessionQuery(namespace, userId, null, 20))`. A Session created by `thread.forkSession(...)` does not inherit the source Session's `userId`. The HTTP host must check that the caller can access the requested user's Sessions or, when the filter is absent, the entire namespace.
- The transactional backend sets `createdAt` and `updatedAt` when it creates a Session and updates `updatedAt` only when it closes the Session. Avoid using `updatedAt` to sort conversations by the latest Turn.
- To show the most recent Turns across all Threads, start with `session.listTurnsBefore(null, 20)`. Use `thread.listTurnsBefore(null, 20)` for one branch. Pass the returned `page.cursor()` to the same method to read older Turns until the cursor is null. User filtering and reverse pagination require backend support. If the backend returns `INCOMPATIBLE`, choose a backend that supports the query.
- `session.mainThread()` returns the main Thread. Create an independent branch with `session.createThread(id, definition)` or reopen one with `session.getThread(id)`. To branch from an earlier point, see [Checkpoints](/dev/en/docs/durable/internals/checkpoints).
- Select a Run with `new EventFilter(threadId, turnId, runId)`. Use the same filter for `session.snapshot(filter)`, `session.subscribeEvents(filter, options, listener)`, and `new EventProjection(key, filter)`. A Run requires its parent Turn and Thread IDs. A new Run after takeover falls outside the original Run filter.
- Each Thread has its own sequence and retention window. A Session subscription merges the streams while preserving order within each Thread. Turn and Run filters use the parent Thread's cursor. A scan can advance the cursor even when no events match.
- `session.history(cursor, limit)` reads messages from the main Thread. Page through committed events with `session.listEvents(filter, cursor, limit)`, using the returned `page.cursor()` for the next page. Use `streamEvents(options)` to manage the reader thread and stream lifetime yourself. Close the stream when finished.
- A filtered snapshot contains only the selected scope. A Thread snapshot keeps that branch's resource view. Turn and Run snapshots omit Session and Thread resource views. A Run snapshot still includes the parent Turn's status. Read parent details with `session.view()` or `thread.view()`.

</Accordion>

## Subscribe with the Java SDK

Use the `runtime` from the quickstart and the saved `SessionKey` to reopen the Session. On first load, `fromSnapshot()` returns a consistent snapshot. The SDK reads subsequent events from that snapshot's cursor, covering changes committed while the page loads. Enable text previews for this subscription with `deltas(...)`.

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

This example prints updates to the console. In a UI, handle three kinds of updates in the same listener.

1. **Load or rebuild the page.** On `SnapshotReset`, display task state from `snapshot.turns()`. Read `messages`, `tools`, and any `interactions` from `snapshot.projection()` to show messages, tools, and outstanding requests. Discard temporary previews when replacing the view.
2. **Apply committed changes.** On `Committed`, pass the enclosed `PublicEvent` to `EventProjection.accept` to update public data such as messages and tools. For Turn events, use `change.turnId()` and `change.type()` to update the task. Read `turn.progress()` for its current status and blockers.
3. **Show live previews.** On `PreviewStarted` or `EventDelta`, display content in a temporary area. Keep previews out of `EventProjection`.

The subscription starts immediately. Call `subscription.close()` when the page closes or switches Sessions. Each Session can have several independent subscribers.

## Display Agent progress

The client may receive `message.completed` as soon as the user's message is saved. The Agent may then go through several rounds of inference and tool calls, producing new messages along the way. **Use the Turn state to determine when the overall task has finished.**

All adapters support cursor replay of Turn events. `AgentScopeAdapter` provides the model calls, assistant messages and text deltas described here. With Spring AI, Spring AI Alibaba and the LangChain4j sample, read `turn.status().output()` after `turn.succeeded`. No assistant `message.completed` event is required. See the [framework comparison](/dev/en/docs/durable/index#framework-adapters).

| Stage | Common committed events | UI update |
| --- | --- | --- |
| Sessions and branches | `session.created`, `session.closed`, `thread.created`, `thread.closed` | Update the conversation list and branch states. |
| Admission | `turn.queued`, `turn.started` | Show the task as queued, then running when `turn.started` arrives. |
| Inference | `model.call.started`, `model.call.ended`, `message.completed` | Track the current model call. Save complete messages by `messageId`, replacing the corresponding previews. |
| Tool execution | `tool.call.updated`, `tool.requested`, `tool.progress` | Update the tool by Thread, Turn, and `callId`. Use `executionId` to look up a remote execution. |
| Waiting for a user or external result | `turn.waiting`, `interaction.requested`, `interaction.resolved` | Display the reason for waiting. [Show only unanswered requests](/dev/en/docs/durable/features/multi-client#show-only-unanswered-requests), excluding automatic tools and requests answered on another device. |
| External tool results | `tool.result.accepted`, `tool.result.applied` | The first event records that the Runtime saved the result. The second confirms the Agent added it to context. Another model call may follow. |
| Task control | `turn.paused`, `turn.resumed` | Show the pause or resume. A resumed task may still need an approval or a tool result. |
| Completion | `turn.succeeded`, `turn.failed`, `turn.cancelled` | Show the outcome. On success, read the final answer from `turn.status().output()`. |

Tool and approval events depend on the execution path. When a user approves a tool on another device, the first page updates its pending requests through the stream. The user only needs to answer once. See [Interruptions and recovery](/dev/en/docs/durable/features/interruption-recovery) for approvals and callbacks.

### What can a client replay?

| Event category | Java SDK and SSE | After reconnection |
| --- | --- | --- |
| **Committed events** include task state, completed messages, tool state, and results. | SDK `Committed`, SSE `durable` | Replay from a cursor within the retention window. After pruning, restore current state from a snapshot. |
| **Live previews** include text fragments, tool arguments, output, and progress updates. | SDK `PreviewStarted` and `EventDelta`, SSE `live` | Best effort, without a durable cursor. Slow or disconnected clients can miss previews. Previews cannot be replayed. |

For example, a `tool.progress.delta` preview might show 75% while the latest committed `tool.progress` records `RUNNING`. A refreshed page can show “Running” until it receives a new preview or the final result.

<Accordion title="How do I choose preview types and avoid duplicating text on reconnect?">

The Java SDK delivers only committed events by default. Pass multiple `EventDeltaType` values to `deltas(...)` to select previews. The execution host must publish the requested content.

| Option | Live events |
| --- | --- |
| `MESSAGE` | `message.started`, `message.delta` |
| `TOOL_ARGUMENTS` | `tool.arguments.delta` |
| `TOOL_OUTPUT` | `tool.output.delta` |
| `TOOL_PROGRESS` | `tool.progress.delta` |
| `THINKING` | `thinking.delta`, if the adapter permits public previews |

Use `messageId` to distinguish messages in the same Turn. A new model attempt increments `attempt`. Presenting a saved response again can change `revision`. Discard older fragments when a newer version arrives. Replace the preview with the full message on `message.completed` to avoid duplicating text.

Enable thinking previews on the AgentScope adapter with `withThinking(new AgentScopeAdapter.ThinkingPolicy(true, false))`. The second argument controls whether the completed public message includes aggregated thinking blocks. Both flags default to false. The backend manages the private context used for model recovery separately.

</Accordion>

## Restore the page after a disconnect

A **cursor** records the client's read position. Save it together with the corresponding Session view. To reconnect, restore the subscription. The original Turn continues whenever its own execution conditions are met.

| What the client has | How to subscribe | What the SDK delivers |
| --- | --- | --- |
| First visit, a new device, or a lost local view | `fromSnapshot()` | The current snapshot, followed by changes committed after it. |
| A complete local view with its matching cursor | `after(savedCursor)` | Committed events after the cursor, followed by new events. If the cursor expires, the SDK delivers a fresh `SnapshotReset` and continues. |
| A need to review retained history in order | `EventStreamOptions.defaults()` | Retained committed events, followed by new events. |

Suppose a tool returns and the Agent finishes its reply while the page is offline. If the application still has the `projection` from the previous example, resume from the last cursor it applied and reuse the same `listener`.

```java
subscription.close();
String savedCursor = projection.cursor();
var resumeOptions = EventStreamOptions.builder()
        .after(savedCursor)
        .deltas(EventDeltaType.MESSAGE)
        .build();
var resumed = session.subscribeEvents(resumeOptions, listener);
```

The client can catch up on the tool result, complete reply, and terminal state. Even if a different instance took over, the client can recover without resubmitting the question or calling `turn.resume`. Only an explicit pause requires a resume command.

<Accordion title="How should I save cursors and handle duplicate delivery?">

- Each client stores a cursor per Session and filter scope. Pass the cursor string back unchanged. When the scope changes, load a snapshot of the new scope.
- Inside the callback, commit the processing result together with `reset.snapshot().cursor()` or `committed.event().cursor()`. The SDK acknowledges delivery after a successful callback return. During the callback, `subscription.cursor()` may still point to the previous position.
- Committed events can be delivered more than once. An `EventProjection` for the same scope ignores events it has already applied. Make external actions such as notifications idempotent using the Session, source, and `eventId`. Live previews are never retried.
- Each subscription runs callbacks serially on observer threads separate from Agent execution. `observerParallelism` controls the shared pool size and defaults to 2. The Runtime checks for changes on Session notifications and periodically according to `observationInterval`. If a committed event read or callback fails, the Runtime reports the error through `onError` and retries after `observationRetryInterval`. Inspect `subscription.lastFailure()` and `isClosed()` for subscription health.

</Accordion>

## Expose HTTP and SSE endpoints

Map a tenant and your application's conversation ID to a `SessionKey(namespace, sessionId)`. Accept operations over HTTP and push progress to web or mobile clients with Server-Sent Events (SSE). The client connects to your application. The Agent can run in the same application or on a separate execution host.

Use the same `durable.v1` schema on both sides of each HTTP connection. A client with an older schema can reject a Session response that includes new fields such as `createdAt`.

| Example route | Client actions |
| --- | --- |
| `POST /api` | Create a Session with `createSession`, submit a request and get a `turnId` with `submit`, load the current view with `snapshot`, check blockers with `getTurnProgress`, and approve or cancel with `control`. |
| `GET /events` | Subscribe to SSE by `namespace` and `sessionId`. Narrow the scope with `threadId`, `turnId`, and `runId`. Resume with `cursor` and select previews with `deltas`. |

<Accordion title="Register routes on a Spring MVC server">

For Spring MVC, add `io.agentscope:agentscope-durable-webmvc-spring-boot-starter` and register the routes in a configuration class. Provide an `Authorizer<ServerRequest>` bean that checks the signed-in user's access to the tenant, Session, and operation on every request, including SSE connections and reconnections. Expose only public operations and events to clients. Keep lease management and internal state endpoints within trusted services.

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

Your application chooses the paths. An API-only instance can omit `runtime.start()`. A separate execution instance connects to the same backend, starts its Runtime, and runs the Agent. Sharing the database is enough to read committed events. To display live previews across processes, [configure shared LiveEvents transport](/dev/en/docs/durable/deployment/sse-and-mq#preview-transport-for-separate-hosts). See [Build a Session service with Durable](/dev/en/docs/durable/applications/managed-agents/custom-service) for WebFlux integration and separate execution hosts.

</Accordion>

### Load the Session and subscribe in a browser

This example assumes a same-origin API and an existing Session the user can access. Fetch the initial view with `snapshot`, then pass the returned `result.cursor` to `EventSource`. The example logs the data a page needs to render.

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

After a brief disconnection, the browser's `EventSource` automatically attempts to reconnect with the latest SSE `id` in `Last-Event-ID`. The server checks that header first, then the URL's `cursor`. On a page reload, call `openSession()` again for a fresh snapshot. Call `stream.close()` when leaving the page.

| SSE frame or response | Client action |
| --- | --- |
| `event:durable` | Parse the `PublicEvent` in `data`. The SSE `id` is the resume cursor. The `eventId` identifies the event. |
| `event:live` | Update the preview only. This frame has no SSE `id` of its own and leaves the cursor unchanged. |
| `event:cursor` | When a filter skips unrelated events, the server can send a new `id` by itself. Advance the read position and leave the view unchanged. |
| `event:resync` | The cursor expired during streaming. Close the old stream, fetch a snapshot of the same scope, and subscribe from its new cursor. |
| HTTP 410 | The cursor had expired when connecting. Fetch a new snapshot. The native `EventSource` error callback does not expose the HTTP status. If it enters `CLOSED`, check access and offer a way to reload the Session. |

<Accordion title="View an SSE frame and filter by Turn">

This admission event uses illustrative identifiers and a sample cursor. The `sequence` is a string and `occurredAt` is a Unix timestamp in milliseconds. `:heartbeat` is a keepalive comment.

```text
id:cursor-A
event:durable
data:{"schemaVersion":"1","eventId":"admitted:turn-7","session":{"namespace":"demo","sessionId":"conversation"},"threadId":"main","turnId":"turn-7","runId":null,"stepId":null,"sequence":"4","cursor":"cursor-A","occurredAt":1800000000000,"type":"turn.queued","data":{"requestId":"request-1"}}

```

To watch a Turn on the main Thread, include `"filter":{"threadId":"main","turnId":"turn-7","runId":null}` alongside `session` in the `snapshot` request's `payload`. Use the matching `threadId=main&turnId=turn-7` and that snapshot's cursor on the SSE request.

The browser's automatic resume position reflects frames it has received. A service that needs to confirm successful processing should save results and cursor together and send the saved `Last-Event-ID` on reconnect.

</Accordion>

<Accordion title="How do I deliver committed events to a webhook?">

For external delivery, create a `CommittedEventOutbox` with a Session handle, a stable
subscription ID, an event filter and a persistent `RecordStore`. Call `capture(limit)` to save an
event page and its cursor atomically. Call `deliver(receiver)` on an application worker. A failure
schedules a retry with the original event ID. Use that ID for receiver deduplication and keep the
delivery timeout within its configured lease. If the uncaptured history has expired, capture
reports cursor expiry so the application can choose its resynchronization policy.
To send HTTP webhooks, pass a `DurableWebhookPublisher` from the Runtime module to
`deliver`. It sends the event ID, type, resource IDs, sequence, cursor and commit time
with Standard Webhooks headers and an HMAC-SHA256 signature. Fetch the current
resource through the authorized API, or read event history after the receiver's
last applied cursor to catch up. Verify the signature and timestamp before
deduplicating by `webhook-id`, which stays stable across retries.
[Standard Webhooks verification](https://www.standardwebhooks.com/verify)

</Accordion>

<Accordion title="Try a subscription with the HTTP example">

Start the [HTTP Server example](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/integrated/http-server) and create a Session.

```sh
curl -sS http://127.0.0.1:8080/api -H 'Content-Type: application/json' \
  -d '{"version":"durable.v1","operation":"createSession","payload":{"session":{"namespace":"demo","sessionId":"conversation"},"definition":"http-server-demo","metadata":null}}'
```

Open the browser console at `http://127.0.0.1:8080/jobs.html`, run the subscription code above, then send a message from the terminal.

```sh
curl -sS http://127.0.0.1:8080/api -H 'Content-Type: application/json' \
  -d '{"version":"durable.v1","operation":"submit","payload":{"session":{"namespace":"demo","sessionId":"conversation"},"threadId":"main","requestId":"request-1","input":{"schemaVersion":"1","content":[{"type":"text","text":"Hello"}]}}}'
```

The API returns `result.turnId`. The page receives `turn.queued` and `message.completed` for the user's message. This example runs only the API service, so the task stays queued. Connect a compatible execution instance to see inference and replies.

To test reconnection, wait until the first message appears, then take the browser offline. Change `requestId` to `request-2` in the terminal and submit again. When the browser reconnects, the second request's admission and user message appear.

</Accordion>
