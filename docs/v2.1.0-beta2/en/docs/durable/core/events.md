---
title: "Event streams and SSE frames"
description: "Read the public stream, render live previews and resume a client from a cursor or snapshot."
zh_link: /v2.1.0-beta2/zh/docs/durable/core/events
---

Frontends, audit consumers and other services can observe an existing task. Use `subscribeEvents` in the SDK or the host's SSE endpoint over HTTP. The public stream carries application-facing messages, tool facts and task state. The Agent’s native journal supplies execution recovery.

## Build a frontend that follows a task

A chat page has to show a task that may have started before the page was opened, keep up with it while it runs, and survive a dropped connection. The flow below does this with one snapshot and one stream.

```mermaid
sequenceDiagram
    participant UI as Frontend
    participant S as Server (API)
    UI->>S: 1 open the stream from a snapshot
    S-->>UI: SnapshotReset: Turns, messages, tools, cursor
    Note over UI: render the page from the snapshot
    UI->>S: 2 submit(requestId, input)
    S-->>UI: Committed turn.queued, turn.started
    S-->>UI: 3 EventDelta message.delta ... (preview)
    S-->>UI: 4 Committed message.completed
    Note over UI: replace the preview with the committed message,<br/>store the cursor
    S--xUI: connection lost
    UI->>S: 5 reconnect after the stored cursor
    S-->>UI: Committed events since that cursor
    UI->>S: 6 reconnect with a cursor that is too old
    S-->>UI: SnapshotReset
    Note over UI: discard local state, render from the snapshot
```

| Step | What the frontend does | API |
| --- | --- | --- |
| 1. Load | Open the stream from a snapshot before submitting anything. The first item is a `SnapshotReset` with the Turns, the committed messages and tool views, and a cursor. Render the page from it | `EventStreamOptions.builder().fromSnapshot()`, or `session.snapshot()` followed by a stream after its cursor |
| 2. Submit | Send the user's input with a request ID generated on the client and kept for retries. The new Turn arrives on the stream as `turn.queued` | `session.submit(requestId, input)` |
| 3. Preview | Show text as it is generated. Previews are opt-in per connection. They are not stored, carry no cursor and are not sent again after a reconnect | `.deltas(EventDeltaType.MESSAGE)`, items of type `EventDelta` |
| 4. Commit | When `message.completed` arrives, replace the preview with it. The committed message is the one that history and other clients will show. Store the cursor of each committed item after you have applied it | Items of type `Committed`, `subscription.cursor()` |
| 5. Reconnect | Open the stream after the stored cursor. Committed events since then are delivered in order. Text that was being previewed when the connection dropped restarts or is replaced by the completed message | `EventStreamOptions.builder().after(savedCursor)`. Over HTTP, the `Last-Event-ID` header |
| 6. Cursor expired | When the server no longer keeps the events after your cursor, you get a new snapshot instead. Discard the local state and render from it. Nothing about the task itself changed | `SnapshotReset` in the SDK. Over HTTP, status 410 on connect or a `resync` frame during the stream |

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
        projection.reset(reset.snapshot());        // steps 1 and 6: replace everything
        renderAll(projection);
    } else if (event instanceof SessionStreamEvent.Committed committed) {
        projection.accept(committed.event());      // step 4: the stored fact
        renderCommitted(committed.event());
    } else if (event instanceof SessionStreamEvent.EventDelta delta) {
        renderPreview(delta);                      // step 3: provisional
    }
});
```

`renderAll`, `renderCommitted` and `renderPreview` stand for your own UI code. `EventProjection` applies committed events to a snapshot, so the page state is the same whether it was reached by replay or loaded directly.

Three rules keep the page correct.

- Committed events are delivered at least once. Apply them by `eventId`, or let `EventProjection` do it, so that a repeated event changes nothing.
- Previews never update stored state. A client that missed every preview still ends with the right page, because `message.completed` carries the full message.
- Closing the page, a wait that times out and a dropped stream do not cancel the Turn. Cancelling is an explicit operation, see [Turn queues and controls](/v2.1.0-beta2/en/docs/durable/core/turn-controls).

The rest of this page is the reference for the frames, the SDK types and scoped subscriptions.

## HTTP frame format

For an endpoint mounted at `/events`, request `GET /events?namespace=demo&sessionId=ticket-42&threadId=main` with `Accept: text/event-stream`. This example shows a Turn admission with illustrative IDs. Send back the exact opaque cursor returned by the server when reconnecting.

```text
id:cursor-A
event:durable
data:{"schemaVersion":"1","eventId":"admitted:turn-7","session":{"namespace":"demo","sessionId":"ticket-42"},"threadId":"main","turnId":"turn-7","runId":null,"stepId":null,"sequence":"4","cursor":"cursor-A","occurredAt":1800000000000,"type":"turn.queued","data":{"requestId":"ticket-message-1"}}

```

| SSE event | Payload and client action |
| --- | --- |
| `durable` | `data` contains a `PublicEvent`. Interpret the payload by `type`, such as `turn.queued`, `message.completed` or `turn.succeeded`. Save the `id` after processing. |
| `live` | A subscribed preview of text or tool arguments, without an SSE `id`. Display it provisionally and replace it when the completed message arrives. |
| `cursor` | `data` is `{}`. Its `id` advances the scan position even if the filter excluded all events in that page. |
| `resync` | `data` is `{"code":"CURSOR_EXPIRED"}`. Read a fresh snapshot for the same scope and reconnect from its cursor. `:heartbeat` is an SSE comment. |

`eventId` identifies the business event, `sequence` is a string, and `occurredAt` is Unix time in milliseconds. `turnId`, `runId` and `stepId` are populated where applicable. On reconnect, `Last-Event-ID` takes precedence over the `cursor` parameter. A committed event can be delivered again. Persist the consumption position together with the consumer's effects.

## SDK event types

Durable stores two event classes internally and exposes one typed SDK stream:

| Delivery | Contract | Typical use |
| --- | --- | --- |
| `PublicEvent` | Persisted, sequenced, cursor-addressable and replayable | task state, completed messages, tool state, audit and recovery |
| internal `LiveEvent` | Best effort, connection-time only, no cursor or replay | text, thinking and tool-argument previews |

Applications consume the sealed `SessionStreamEvent` union: `Committed` wraps a `PublicEvent`,
`PreviewStarted` announces a preview, `EventDelta` carries an opted-in increment, and
`SnapshotReset` replaces local durable state after resynchronization. Only `Committed` contains a
Durable cursor. `EventStreamOptions.deltas(...)` enables message, thinking or tool-argument previews for one
stream connection; the default delivers durable facts only.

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

For AgentScope Agents, enable thinking previews on the adapter with
`withThinking(new AgentScopeAdapter.ThinkingPolicy(true, false))` and subscribe with
`EventDeltaType.THINKING`. Each `thinking.delta` is a live presentation frame with
no durable cursor. The second policy flag allows the completed public message to
include its aggregated `thinking` blocks. Both flags default to false and can be
set independently. The public policy does not change the private provider context
used for model recovery.

`listEvents(cursor, limit)` always returns only persisted `PublicEvent` values. Durable applications
do not consume Core/Harness `AgentEvent`, `JournalEvent` or the internal live transport type.

## Observe independently

Use Runtime-managed typed subscriptions for normal application integration:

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
// No polling loop or observer executor setup is needed.
// Keep the subscription while connected; close it when the observer disconnects.
```

The default subscription replays retained committed history, then tails new events. To restore a
saved consumer position, pass `EventStreamOptions.builder().after(savedCursor).build()`. An expired
cursor emits a `SnapshotReset`. Use `EventStreamOptions.builder().fromSnapshot().build()` to start a
new projection from a consistent snapshot and follow its cursor. Enable deltas when the connection
renders previews.

Creating or closing a Session/Thread produces persisted `session.created/closed` and
`thread.created/closed` events. Session creation also creates its primary Thread; identical retries
do not append another lifecycle event. `snapshot.projection.session` and `snapshot.projection.threads`
provide resource state at the same cursor. Replay agrees with direct queries, and snapshots retain
resource state after event pruning.

Use the same `EventFilter` for snapshots and events when observing a Thread, Turn or Run:

```java
import io.agentscope.durable.DurableTypes.EventFilter;

var filter = new EventFilter("main", turnId, runId);
var scopedProjection = new EventProjection(sessionKey, filter);
var scoped = runtime.getSession(sessionKey)
        .subscribeEvents(filter, EventStreamOptions.defaults(), event -> apply(event));
// Resume a saved cursor with EventStreamOptions.builder().after(savedCursor).build()
```

turnId requires threadId, and runId requires turnId; incorrect ownership is rejected.
`sessionHandle.listEvents(filter, cursor, limit)` and `snapshot(filter)` use the same scope,
as do Thread/Turn shortcuts. Turn snapshots exclude other tasks. Run snapshots retain the
parent Turn's logical state and select projection records currently associated with that Run.
A Thread filter retains only that Thread's resource view. Turn/Run filters exclude resource
lifecycle events and resource projections. Filtered snapshots have null `projection.session`;
explicitly call `view()` when current parent resource state is needed.
A Thread has its own event sequence, cursor, watermark and retention boundary. Turn and Run filters
scan the owning Thread, and an empty filtered page can still advance its cursor. Resume with a cursor
from the same Thread. Unfiltered Session observation merges the Thread streams on read and uses a
separate cursor with an offset for each stream. The merge preserves each Thread's order. Use
`EventProjection(sessionKey, filter)` with the same scope for replay and snapshot recovery.

Callbacks run serially per subscription on dedicated observer workers, separate from
Agent execution. Session-change hints wake both `await()` and event subscriptions.
`observationInterval` controls periodic reads for missed hints. The default is two seconds
with notifications and 100 milliseconds for polling-only transports.
`observationRetryInterval` controls retries after a failed event read or callback.
Only successful callback return
advances the cursor. The Runtime `onError` handler receives failures; the subscription
exposes `cursor()`, `lastFailure()` and `isClosed()`. Failed error reporting does not
stop retries. `observerParallelism` controls shared callback capacity (default 2);
a slow callback can delay other observers at capacity, but not Agent execution.

Closing one subscription detaches it without stopping other observers or cancelling
a Turn. Closing Runtime closes all its subscriptions. A callback already executing
may finish; Runtime shutdown interrupts observer workers cooperatively. Subscriptions
begin immediately, independently of Runtime `start()`, which starts Agent scheduling.

For consumer restart recovery, persist the event/snapshot cursor with your projection
inside the callback. External side effects need idempotency because delivery is at
least once. `SessionEventClient` remains available for hosts needing manual polling
or an externally managed executor.

`turn.subscribeEvents(options, listener)` delivers committed events and opted-in deltas on the same
serialized observer worker. Only a `Committed` item advances `subscription.cursor()`; deltas are
not retried after disconnect and must not update a durable projection. A final
`message.completed` remains authoritative if a client missed some or all previews.

Rehydrate the Session with `runtime.getSession(sessionKey)`, then use
`mainThread().getTurn(turnId)` to access a task in the primary Thread. Queries/history/events never claim or execute
work. Snapshots contain Turn views and public projections; native checkpoints remain private.

The Runtime module includes the Backend and Executor HTTP clients. Mount their corresponding
internal endpoints using the selected starter’s `backend(...)` and `executor(...)` route builders.
Both starters use the same Durable replay and cursor logic.
`SseEventWriter(OutputStream)` can write the event stream to a response output stream in a custom HTTP host. Failed writes/flushes
leave the event unacknowledged. Initial cursor expiry returns HTTP 410; expiry during
streaming emits `resync`, requiring a new snapshot with the same filter before reconnecting.
SSE queries accept threadId/turnId/runId, with Last-Event-ID taking precedence over cursor.
A `cursor` control frame advances the filtered scan position. `durable` frames are replayable
public events to pass to EventProjection; `live` frames carry previews and deliberately omit the
SSE `id`, so reconnecting with Last-Event-ID never acknowledges or requests them.
Hosts supply authentication, operation/session authorization and blocking-I/O threads.
Claims, native checkpoints, result intake and global discovery are privileged operations.

## Project messages and tool results

A Turn can produce several assistant messages, with distinct reasoning rounds retained separately.
Logical message IDs survive Run/Step changes. A new model request increments attempt; replaying a
committed response replaces incomplete text through revision, preventing duplicated text after
reconnection. `message.completed` is the authoritative durable fact. `message.delta` and
`tool.arguments.delta` are best-effort `LiveEvent` previews produced from middleware-processed
presentation facts. They carry an invocation-local order for filtering stale previews
and have no durable sequence or cursor. History, snapshots and replay contain the
committed facts.
Private reasoning remains excluded. History uses the first public sequence for ordering; consumers
reading the snapshot messages map should also sort by sequence rather than relying on object field
order.

The snapshot tools projection associates complete arguments, committed progress and results by
Thread, Turn and callId. Local tools and remote Hands share a call view. External executions
carry executionId.
Execution completion, result receipt and result application remain separate. Recovery preserves
the actual output, and UNKNOWN remains until the outcome is explicitly reconciled.
