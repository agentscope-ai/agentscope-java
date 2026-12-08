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
    QUEUED --> PAUSING: pause
    RUNNING --> PAUSING: pause
    WAITING --> PAUSING: pause
    PAUSING --> PAUSED: no Brain is executing the Turn
    PAUSED --> QUEUED: resume, never started
    PAUSED --> WAITING: resume, still waiting
    PAUSED --> RUNNING: resume
    RUNNING --> SUCCEEDED
    RUNNING --> FAILED
    WAITING --> FAILED
    QUEUED --> CANCELLED: cancel
    PAUSED --> CANCELLED: cancel, never started
    QUEUED --> CONVERTED: convertQueuedToSteer
    RUNNING --> CANCELLING: cancel
    WAITING --> CANCELLING: cancel
    PAUSING --> CANCELLING: cancel
    PAUSED --> CANCELLING: cancel
    CANCELLING --> CANCELLED: outstanding work settled
    SUCCEEDED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
    CONVERTED --> [*]
```

`PAUSING` and `CANCELLING` exist because a request to stop is not the same as having stopped. A Brain that is executing the Turn must reach a point where its progress is recorded, and a tool that was already dispatched must report what it did. When no Brain holds the Turn, `PAUSING` becomes `PAUSED` in the same step. `resume` returns a paused Turn to where it would otherwise be: `QUEUED` if it never started, `WAITING` if a tool or an answer is still outstanding, `RUNNING` otherwise.

Whether a Turn "has started" matters more than its status name. A Turn has started once a Brain claimed it for the first time. Cancelling a Turn that never started ends it at once, and a Turn that never started cannot be steered.

### Accepted, applied, finished

An operation has three stages that you need to tell apart. They can be far apart in time, and they can also complete in one write.

| Stage | What it means | How you see it |
| --- | --- | --- |
| **Accepted** | The operation was recorded in the Backend. Whether it already had an effect depends on the operation | The method returns a `CommandReceipt` with status `accepted` |
| **Applied** | The Turn acted on it: the input reached the agent, the pause took hold, the answer was used | An event such as `signal.applied`, `turn.paused` or `interaction.resolved`, or the Turn's status |
| **Finished** | The Turn reached a final state | `turn.succeeded`, `turn.failed`, `turn.cancelled`, or `turn.await(...)` completing |

A receipt is not proof of an effect. A `steer` can be accepted just as the Turn finishes, and then the input is never applied. A `cancel` is accepted while a dispatched tool is still running, and the Turn stays `CANCELLING` until that tool reports. Wait for the applied stage before you tell the user that something happened.

Some operations are applied when they are accepted, and others still have to wait:

| Accepted and applied | Operations |
| --- | --- |
| Applied in the transaction that records the operation. The result can be read when the receipt returns | `editQueuedInput`, `withdraw`, `cancel` on a Turn that never started, and `pause` when no Brain holds the Turn. The same holds for the source Turn of `convertQueuedToSteer` becoming `CONVERTED` |
| Accepted first, then applied when the Brain that executes the Turn reaches a suitable point | `steer`, `inject`, and the moment the agent receives converted guidance; `pause` while a Brain holds the Turn; `cancel` on a Turn that has started |

When in doubt, treat an operation as the second kind: wait for the event or status in the "applied" column of the table below.

### Operations and where they apply

Every control operation takes a request ID of its own, which must differ from the request IDs used for `submit` on the same Thread. Repeating an operation with the same request ID and the same content returns the original receipt, so a retry after a lost response is safe.

| Operation | Accepted when | Effect once applied | Applied when you see |
| --- | --- | --- | --- |
| `session.submit(requestId, input)` | The Thread is open. It creates a new Turn | A Turn in `QUEUED`, behind the Turns already on the Thread | The returned Turn handle, event `turn.queued` |
| `turn.steer(requestId, input)`, `turn.inject(requestId, input)` | The Turn is the one at the head of its Thread, has started, and is neither final nor being cancelled. A Turn still waiting in the queue is refused | The input is added at the next point where the agent takes input. A model request in flight is not interrupted | Event `signal.applied` |
| `turn.withdraw(requestId, signalId)` | The input exists and the agent has not received it yet. The Turn is not being cancelled or final. A tool-result reconciliation signal submitted by the host program cannot be withdrawn | The input is removed and the agent never receives it | Event `signal.withdrawn` |
| `thread.editQueuedInput(requestId, turnId, inputRevision, input)` | The Turn is `QUEUED`, was submitted by a user, has not started, and the input revision is current | Replaces the input, keeping its message ID and position | The new `inputRevision` in the result |
| `thread.convertQueuedToSteer(requestId, sourceTurnId, targetTurnId, inputRevision)` | The source meets every condition of `editQueuedInput`: it is `QUEUED`, has not started, was submitted by a user (it is neither a delegated child task nor a wakeup after a background task), and `inputRevision` is current. The target is the started head of the Thread and is not being cancelled or final | The queued input becomes guidance for the target. The source ends as `CONVERTED` | Event `turn.converted` |
| `turn.respond(requestId, interactionId, answer)`, `turn.respondTool(...)` | The interaction belongs to this Turn, is still pending and has no answer yet. The Turn is neither final nor being cancelled. An approval takes a boolean | Records the answer. It can be given while the Turn is paused, and is used after `resume` | Event `interaction.resolved` |
| `turn.pause(requestId)` | The Turn is neither final nor being cancelled. On a Turn that is already pausing or paused it changes nothing | `PAUSING`, then `PAUSED`. Dispatched tools keep running | Status `PAUSED`, event `turn.paused` |
| `turn.resume(requestId, expectedRevision)` | The status is `PAUSED` and `expectedRevision` equals the revision you read in that status | The Turn continues. Pending approvals and running tools still apply | Event `turn.resumed` |
| `turn.cancel(requestId)` | Always. On a Turn that is final or already being cancelled it changes nothing | A Turn that never started ends as `CANCELLED` at once. A started Turn is `CANCELLING` until outstanding tools are settled | Status `CANCELLED`, event `turn.cancelled` |
| `turn.signal(requestId, key, value)` | The key starts with `x.`, and the Turn is neither final nor being cancelled | Satisfies a custom wait condition with that key | Event `signal.applied` |

`turn.await(timeout)` is not a control operation. It takes no request ID, changes nothing, and returns a `CompletionStage<TurnView>` that completes with the final view of the Turn, whatever the final state is. When the timeout passes first, the stage completes with a `TimeoutException` and the Turn continues.

An operation that is refused fails with `DurableException` and a code.

| Code | Typical cause |
| --- | --- |
| `CONFLICT` | The Turn is final or being cancelled. `steer` on a Turn that is not the started head of its Thread. `resume` when the Turn is not `PAUSED` or the revision has changed. A request ID reused with different content, or already used for a `submit`. An interaction that already has an answer. Withdrawing input the agent has already received. Editing or converting when the source Turn has started or `inputRevision` has changed |
| `NOT_FOUND` | The Session, Thread, Turn, interaction or input does not exist |
| `INVALID` | An approval answered with something other than a boolean. A custom signal whose key does not start with `x.`. Withdrawing a tool-result reconciliation signal |

Once `cancel` has been accepted, every other control on that Turn is refused, including `pause`. Read the Turn again after a refusal instead of retrying the same operation.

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
