---
title: "Turn queues and controls"
description: "Queue follow-ups, steer an active Turn, pause at a safe boundary, resume or cancel."
zh_link: /v2.1.0-beta2/zh/docs/durable/core/turn-controls
---

Use `submit` for a queued Turn, `steer` for new instructions to an active Turn, and `cancel` to request the end of a particular Turn. Give each user action its own request ID and retain that ID for retries.

```java
var queued = session.submit("report-2", "Prepare a second report.");
queued.cancel("cancel-report-2");
```

## Turn states and available actions

A Turn is in exactly one state. Six states are active, and four are final.

```mermaid
stateDiagram-v2
    [*] --> QUEUED: submit
    QUEUED --> RUNNING: a Brain claims the Thread
    RUNNING --> WAITING: approval, external tool, retry delay
    WAITING --> RUNNING: answer or result arrives
    RUNNING --> PAUSING: pause
    WAITING --> PAUSING: pause
    QUEUED --> PAUSING: pause
    PAUSING --> PAUSED: safe boundary reached
    PAUSED --> RUNNING: resume
    PAUSED --> WAITING: resume
    PAUSED --> QUEUED: resume
    RUNNING --> SUCCEEDED
    RUNNING --> FAILED
    QUEUED --> CANCELLED: cancel
    QUEUED --> CONVERTED: convertQueuedToSteer
    RUNNING --> CANCELLING: cancel
    WAITING --> CANCELLING: cancel
    PAUSED --> CANCELLING: cancel
    CANCELLING --> CANCELLED: outstanding work settled
    SUCCEEDED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
    CONVERTED --> [*]
```

`PAUSING` and `CANCELLING` exist because a request to stop is not the same as having stopped. The Brain must reach a point where its progress is recorded, and a tool that was already dispatched must report what it did. A Turn that nobody is executing moves from `PAUSING` to `PAUSED` at once. `resume` returns a paused Turn to the state it would otherwise be in.

### Operations and where they apply

Every operation takes a request ID of its own. The value returned is a receipt: it confirms that the operation was recorded, not that it has taken effect. The last column says what to observe for the effect.

| Operation | Accepted when the Turn is | Effect | How to confirm |
| --- | --- | --- | --- |
| `session.submit(requestId, input)` | Any. It creates a new Turn | A Turn in `QUEUED`, behind the Turns already on the Thread | The returned Turn handle, event `turn.queued` |
| `turn.steer(requestId, text)`, `turn.inject(...)` | Active, and not being cancelled | Input is added at the next point where the agent accepts it. A model request in flight is not interrupted | Event `signal.applied` |
| `turn.withdraw(...)` | Active, and the input is not applied yet | The pending input is removed | Event `signal.withdrawn` |
| `thread.editQueuedInput(requestId, turnId, inputRevision, input)` | `QUEUED` | Replaces the input, keeping its message ID and position | The new `inputRevision` in the result |
| `thread.convertQueuedToSteer(requestId, sourceTurnId, targetTurnId, inputRevision)` | Source `QUEUED`, target active | The queued input becomes guidance for the target Turn. The source ends as `CONVERTED` | Event `turn.converted` |
| `turn.respond(requestId, interactionId, answer)` | `WAITING`, `PAUSING` or `PAUSED`, with that interaction pending | Records the answer to an approval or question | Event `interaction.resolved` |
| `turn.respondTool(...)` | Waiting for a result the client supplies | Records the tool result | Event `tool.result.accepted` |
| `turn.pause(requestId)` | Active | `PAUSING`, then `PAUSED` at a safe boundary. Dispatched tools keep running | Status `PAUSED`, event `turn.paused` |
| `turn.resume(requestId, expectedRevision)` | `PAUSED`, and the revision is the one you observed | The Turn continues. Pending approvals and running tools still apply | Event `turn.resumed` |
| `turn.cancel(requestId)` | Any active state | `QUEUED` ends as `CANCELLED` at once. Otherwise `CANCELLING` until outstanding tools are settled | Status `CANCELLED`, event `turn.cancelled` |
| `turn.await(timeout)` | Any | Waits for a final state. A timeout ends the wait and leaves the Turn unchanged | The returned `TurnView` |

An operation that does not apply fails with `DurableException` and a code. `CONFLICT` covers a Turn that is already final, a revision that is no longer current, and a request ID reused with different content. `NOT_FOUND` means the Session, Thread or Turn does not exist. Sending the same request ID with the same content again returns the original receipt, which makes a retry after a lost response safe.

Controls can race with completion. If a `steer` is accepted just as the Turn finishes, the receipt exists and the input is never applied. Read the Turn again instead of assuming the effect.

### What to do in each state

| Observed state | Application action |
| --- | --- |
| `QUEUED` | Wait for the head Turn, or edit or cancel an input that has not started. |
| `RUNNING` | Observe, send guidance, or request pause or cancellation. |
| `WAITING` | Read `turn.progress()` to identify the condition. Answer a pending interaction or wait for the external result. |
| `PAUSING` / `PAUSED` | Wait for a safe boundary. Once `PAUSED`, resume using the observed `revision`. |
| `CANCELLING` | Wait for outstanding executions to settle. Verify the original operation if its effect is uncertain. |
| `SUCCEEDED` / `FAILED` / `CANCELLED` / `CONVERTED` | Read the original Turn's final state. `CONVERTED` means the queued input became guidance for another Turn. |

## Reopen an existing task

Persist the `SessionKey`, Thread ID and Turn ID with your application's task record.
After a page refresh or application restart, use those identities to query the same
task. Here `runtime` is connected to the original Backend or public HTTP endpoint:

```java
var conversation = runtime.getSession(new SessionKey("application", "conversation-1"));
var thread = conversation.getThread("main");
var turn = thread.getTurn(savedTurnId);
var current = turn.status();
var history = thread.history(null, 100);
```

These reads do not start execution. A compatible Brain Runtime must be running to
advance unfinished work. Reattach an [observer](/v2.1.0-beta2/en/docs/durable/core/events) to receive
the snapshot and subsequent events. A wait timeout or disconnected stream does not
cancel the Turn.

If the submit response was lost before you saved the Turn ID, retry with the original
request ID and input. Request IDs are deduplicated within each Thread. Reusing an
ID for a different operation or input on that Thread produces a conflict.

## Queue follow-ups or change the current task

After observing that the investigation Turn is `RUNNING`, use its saved ID to send new constraints. Submit the follow-up summary as a separate Turn on the same Thread.

```java
var investigation = conversation.getTurn(activeTurnId);
var summary = conversation.submit("summary-1", "Summarize the investigation");
investigation.steer("constraint-1", "Focus on database access; do not change the API");
```

The summary waits behind the investigation in the primary Thread. A WAITING or PAUSED
head also blocks later Turns. `steer` and `inject` add input to the existing Turn at
a safe boundary; they do not interrupt a model mid-token or undo a dispatched tool.
`withdraw` can remove input only before it is applied. If completion wins a race with
a control, re-read the Turn rather than assuming the control took effect.

Read the queued Turn's input revision before editing or redirecting its input.
Both operations require the revision observed by the caller.

```java
var thread = conversation.mainThread();
var edit = thread.editQueuedInput(
        "edit-summary-1", summary.turnId(), summary.status().inputRevision(),
        Input.text("Include only findings from the database investigation"));
thread.convertQueuedToSteer(
        "redirect-summary-1", summary.turnId(), investigation.turnId(), edit.inputRevision());
```

The edit preserves the message ID and history position. Conversion changes the source Turn
to `CONVERTED` and uses the same message ID in the target Turn's model context. A stale input
revision, a started source, or a finished target returns a conflict. Retry an uncertain
response with the same operation ID and payload.

A control receipt confirms admission. Observe `signal.applied` or the resulting Turn
state to confirm processing. A queued Turn can be cancelled immediately. When active
work is cancelled, the Brain can interrupt an in-flight direct Executor call and then
settles that execution using the provider's observed outcome. Unconfirmed effects
remain `UNKNOWN`.

The AgentScope adapter closes planned calls that never started and preserves results
received before cancellation. Result hooks run before those results are carried into
the next Turn. The first committed decision determines the terminal Turn outcome.

## Pause and resume deliberately

Call `turn.pause("pause-1")`, then observe PAUSED before reporting that the Agent has
stopped advancing. In a later request, resume using the observed revision:

```java
import io.agentscope.durable.DurableTypes.TurnStatus;

var paused = turn.status();
if (paused.status() == TurnStatus.PAUSED) {
    turn.resume("resume-1", paused.revision());
}
```

Pause does not cancel dispatched Hands operations. Tool results and interaction
answers can still be recorded while paused. Resume removes the explicit pause but
does not bypass approvals, running tools or UNKNOWN outcomes. Terminal Turns cannot
be resumed; submit a new Turn when the user wants another task.

## Command receipts

`submit` returns a durable Turn handle. Retrying the same requestId/content returns
the original Turn; different content produces CONFLICT. Controls return a CommandReceipt
for atomic admission, while `signal.applied`, `interaction.resolved` or a terminal Turn
confirm subsequent processing. submit/steer/inject/respond also commit public user
messages carrying requestId/inputKind; responses add interactionId. History reads the
public projection, never private native logs. Event pruning preserves projected history.

`session.call(requestId, input, timeout)` combines submit + await as a CompletionStage. For event
delivery, subscribe or open the event stream before `submit`; this preserves live previews even for
a fast Agent.
Retries use the same requestId; observing an existing Turn never resubmits. Timeout errors
include Thread/Turn identity. A status read or an earlier timeout callback can still be
in progress when another wait expires. Closing a subscription, cancelling a Future or
closing Runtime never cancels durable work; cancellation is explicit. Short operations can
perform database/network I/O; Web hosts must call them off event-loop threads.
