---
title: "Event streams and SSE frames"
description: "Read the public stream, render live previews and resume a client from a cursor or snapshot."
zh_link: /v2.1.0-beta2/zh/docs/durable/core/events
---

Frontends, audit consumers and other services can observe an existing task. Use `subscribeEvents` in the SDK or the host's SSE endpoint over HTTP. The public stream carries application-facing messages, tool facts and task state. The Agent’s native journal supplies execution recovery.

## Build a frontend that follows a task

A chat page has to show a task that may have started before the page was opened, keep up with it while it runs, and survive a dropped connection or a refresh. All of this is done with two things: a snapshot, which is the complete state at one position, and a stream of events after that position.

```mermaid
sequenceDiagram
    participant UI as Frontend
    participant S as Server (API)
    UI->>S: open the stream from a snapshot
    S-->>UI: SnapshotReset: Turns, messages, tools, cursor
    Note over UI: render the page from the snapshot
    UI->>S: submit(requestId, input)
    S-->>UI: Committed turn.queued, turn.started
    S-->>UI: EventDelta message.delta ... (preview)
    S-->>UI: Committed message.completed
    Note over UI: replace the preview with the committed message,<br/>then store the cursor
    S--xUI: connection lost, page state kept
    UI->>S: continue after the cursor of the page state
    S-->>UI: Committed events since that cursor
    Note over UI: page refreshed, state gone
    UI->>S: open the stream from a snapshot again
    S-->>UI: SnapshotReset
```

### Three ways to open the stream

Which one applies depends on what the page still has. A cursor only says where to continue. It is useful together with the state that was built up to that position, and not without it.

| Situation | The page has | Open the stream with | First item delivered |
| --- | --- | --- | --- |
| **First load** | Nothing | `EventStreamOptions.builder().fromSnapshot()` | A `SnapshotReset` with the Turns, the committed messages and tool views, and a cursor |
| **Connection dropped**, the page is still open | Its state and the cursor that belongs to it | `EventStreamOptions.builder().after(cursor)`. Over HTTP, the `Last-Event-ID` header | The committed events after that cursor, in order |
| **Page refreshed**, or the state was lost in any other way | At most a cursor saved somewhere | `fromSnapshot()` again | A `SnapshotReset` |

The third row is the one that is easy to get wrong. A new, empty `EventProjection` starts at position zero. If you open the stream after a saved cursor and feed its events into that empty projection, the first event is not the next one the projection expects, and `accept` fails with `CURSOR_EXPIRED: Event gap requires a snapshot`. The subscription does not recover from this by itself, because the error comes from your callback and not from the server. Load a snapshot instead.

Continuing after a refresh without a snapshot is possible only if you stored your own page state and the cursor together, in one write, and restore both. In that case apply the events to your own state. `EventProjection` cannot be rebuilt from a cursor.

A cursor can also be too old for the server. When the events after it are no longer kept, the SDK delivers a `SnapshotReset` instead of events, and you replace the page state with it. Over HTTP this is status 410 when connecting, or a `resync` frame during the stream. Nothing about the task itself has changed.

### The subscription

```java
import io.agentscope.durable.EventProjection;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.SessionStreamEvent;

// One projection per open page. Keep it for as long as the page keeps its state.
var projection = new EventProjection(sessionKey);

// First load, and every time the page state was lost: start from a snapshot.
var options = EventStreamOptions.builder()
        .fromSnapshot().deltas(EventDeltaType.MESSAGE).build();

var subscription = runtime.getSession(sessionKey).subscribeEvents(options, event -> {
    if (event instanceof SessionStreamEvent.SnapshotReset reset) {
        projection.reset(reset.snapshot());          // replace everything
        renderAll(projection.value());
    } else if (event instanceof SessionStreamEvent.Committed committed) {
        projection.accept(committed.event());        // ignores an event it has already applied
        renderAll(projection.value());               // redraw from the current state, safe to repeat
    } else if (event instanceof SessionStreamEvent.EventDelta delta) {
        renderPreview(delta);                        // provisional, never stored
    }
});
```

`renderAll` and `renderPreview` stand for your own UI code. `renderAll` draws the page from the current state of the projection every time, so the result is the same when an event arrives twice, or when rendering failed and the same event is delivered again. To continue after a dropped connection, keep `projection` and open a new subscription with `EventStreamOptions.builder().after(projection.cursor())`. A subscription that is still open needs nothing: it retries failed reads by itself and continues from its own position.

### Committed events can arrive twice

Delivery is at least once. After a reconnect, or when a callback failed and is retried, the same committed event can be handed to your callback again. If the callback appends a chat bubble for every `message.completed` it receives, the user sees the message twice.

- `EventProjection.accept` ignores an event whose position it has already passed, so a repeated delivery adds nothing to the state in the projection. The code above always redraws from `projection.value()` after `accept` and does not ask whether the event is new.
- Do not use "did the projection's cursor move" to decide whether to render. If rendering throws after `accept` succeeded, the subscription delivers the event again. By then the cursor has already moved, the check says the event is not new, rendering is skipped, and the page never shows that update.
- If you keep your own state, key every element by its identifier: a message by `messageId`, a tool view by its call ID, a Turn by `turnId`. Applying the same event again then overwrites the element instead of adding one. Use `eventId` to recognize a repeated event where a side effect must not happen twice, such as a notification.
- Updating only the part that changed is an optional optimization. If you do it, make the rendering overwrite by identifier, as in the previous item, or keep your own record of the position you have rendered and advance it only after rendering succeeded.
- Previews are not committed events. When `message.completed` arrives, replace the preview for that message. A client that missed every preview still ends with the right page.

### When to save the cursor

Save the cursor after you have applied the event it belongs to, never before. A cursor saved first and a crash right after it would skip that event for good. Saving it late only means the event is delivered again, which the rules above make harmless.

- In memory, the projection already does this: `projection.cursor()` moves when `accept` or `reset` has finished.
- If you persist state, write the state and the cursor in the same transaction.
- The subscription advances its own position only when your callback returns normally. An exception leaves the event unacknowledged, and it is delivered again.
- Only a committed event or a snapshot has a cursor. A preview never moves it.

Closing the page, a wait that times out and a dropped stream do not cancel the Turn. Cancelling is an explicit operation, see [Turn queues and controls](/v2.1.0-beta2/en/docs/durable/core/turn-controls).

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
`SnapshotReset` replaces local durable state after resynchronization. `Committed` and
`SnapshotReset` carry a Durable cursor. Previews and deltas do not. `EventStreamOptions.deltas(...)` enables message, thinking or tool-argument previews for one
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
serialized observer worker. Committed events, snapshot resets and the scan progress of a filtered stream can all advance
`subscription.cursor()`: after the callback handled a `Committed` or `SnapshotReset` item the cursor
moves to its position, and a filtered subscription moves its cursor after scanning a page of events
even when none of them matched. Live deltas do not advance the durable cursor, are not replayed after
a disconnect and must not update a durable projection. A final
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
