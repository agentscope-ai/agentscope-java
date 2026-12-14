---
title: "Multi-client collaboration"
description: "Join a Session from another device, guide a running Agent, manage queued work, answer approvals, and handle concurrent edits."
zh_link: /dev/zh/docs/durable/features/multi-client
---

A support specialist starts a refund investigation in a browser. A supervisor reviews the evidence on a phone and approves the refund. The specialist can close the browser before the decision arrives. When they reopen the Session, they can see the decision and what the Agent did next.

**Clients share the tasks and progress in a Session. Each client chooses when to join and which events to follow.** The application decides who may view, change, or approve work. Durable records operations, checks task state, and delivers updates to subscribers.

| Scenario | What the application does |
| --- | --- |
| Switch devices or invite a colleague to observe | [Open the existing Session](#join-a-session-in-progress), load a snapshot, and subscribe to updates |
| Redirect the investigation or supply a bank receipt | [Send input to the current Turn](#send-input-to-a-running-agent) and keep the task in progress |
| Schedule work for after the investigation | [Manage the queue](#manage-queued-tasks). Edit, cancel, or redirect a request before it starts |
| Approve a tool from a phone or receive a bank callback | [Deliver the decision or result](#approvals-and-external-interactions) to the original task |
| Pause on a computer and continue from a phone | [Control the original Turn](#control-a-task-across-devices) and preserve completed work |
| Handle concurrent edits, competing approvals, or a lost response | [Resolve conflicts and retry requests](#concurrency-and-consistency) without duplicating work or overwriting changes |

## Collaboration model

![The application authorizes commands and calls the embedded DurableRuntime in the same process. Browser, phone and console clients subscribe to separate SSE streams for one Session.](/imgs/durable-deployment/multi-client-en.svg)

**Users and devices can share a Thread.** A Session identifies the business conversation. Tasks in the same Thread share context and run in order. Each Turn identifies one request. Two people investigating a refund work in the same Thread and target the original Turn when they change its instructions or answer an approval. Create another Thread for work that needs its own context and queue.

A browser can follow the entire Session with message and tool output previews. A phone can follow just the Turn awaiting approval. A console can display task status alone. Each subscription tracks its own cursor. Closing one page ends that subscription while other clients and the Agent continue working.

## Join a Session in progress

Use the `runtime` from the [quickstart](/dev/en/docs/durable/quickstart). Resolve `sessionKey` from a ticket the current user may access and reopen the Session. This Java example subscribes to the primary Thread. For work in another branch, use `session.getThread(threadId)`.

```java
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.SessionStreamEvent;

var session = runtime.getSession(sessionKey);
var thread = session.mainThread();
var options = EventStreamOptions.builder()
        .fromSnapshot()
        .deltas(EventDeltaType.MESSAGE, EventDeltaType.TOOL_OUTPUT)
        .build();

var subscription = thread.subscribeEvents(options, event -> {
    if (event instanceof SessionStreamEvent.SnapshotReset reset) {
        reset.snapshot().turns().forEach(turn ->
                System.out.println(turn.turnId() + " " + turn.status()));
    } else if (event instanceof SessionStreamEvent.Committed change) {
        System.out.println(change.event().turnId() + " " + change.event().type());
    } else if (event instanceof SessionStreamEvent.EventDelta preview) {
        System.out.println(preview.data());
    }
});
```

1. **On first load**, use `snapshot.turns()` to display tasks and the queue. Read messages, tools, and interactions from `snapshot.projection()`. Bind each control to its target `turnId`. The most recent submission may still be queued.
2. **While connected**, update the page from committed events. Use live previews for immediate feedback. Omit `deltas(...)` on clients that do not need previews.
3. **On departure or reconnection**, call `subscription.close()` when the page closes. Restore the saved view with its cursor or load a fresh snapshot when the user returns. Reopening the page requires neither a new submission nor a call to `resume`.

[Session events](/dev/en/docs/durable/features/session-events) explains how to apply events to the page, save cursors, and restore SSE connections.

## Send input to a running Agent

**Check the adapter before offering steering controls.** `adapter.capabilities().features().supplementalInputs()` indicates whether it consumes additional input during execution. AgentScopeAdapter supports `steer`, `inject` and `convertQueuedToSteer`. Spring AI, Spring AI Alibaba and the LangChain4j sample leave this capability off. These commands return `INVALID` for an active Turn on those adapters, preserving the original approval and queued messages.

Queue follow-ups with `submit`. Use `respond` or `signal` for approvals and callbacks where supported. To withdraw an unapplied input accepted before an upgrade, call `turn.withdraw(newRequestId, originalInputRequestId)` before the Turn ends. See the [framework comparison](/dev/en/docs/durable/index#framework-adapters).

The Agent is investigating a refund in Turn A. When a specialist sends another message, the application needs to know whether to **use it in the investigation** or **act on it after the investigation**.

```mermaid
flowchart TD
    B{"When should the Agent<br/>use this input?"} -->|Current task| C["steer for guidance<br/>inject for evidence"]
    B -->|Later| D["submit creates report B"]
    C --> E["A reads the input at the<br/>next reasoning boundary"]
    D --> F["B queues in the same Thread"]
    E --> G["Continue investigation A"]
    F -->|A ends| H["Start report B"]
```

### Guide the current task or submit a follow-up

Take `activeTurnId` from the investigation selected on the page. Assume it is still running. Each operation below represents a separate user action. The examples use readable IDs. Generate a distinct `requestId` for each new action in your application.

```java
var investigation = thread.getTurn(activeTurnId);

investigation.steer("guide-1", "Check for an earlier refund before issuing another");
investigation.inject("receipt-1", Input.text("The bank says the previous refund was returned"));

var report = thread.submit("report-1", "Write a report after the investigation");
```

- `steer` supplies instructions and `inject` provides supporting material. AgentScopeAdapter passes both to the original Turn as user input at the next reasoning boundary that accepts input. Neither operation interrupts generation midstream or reverses a tool call already sent.
- `submit` returns a handle to a new Turn. Each Thread processes tasks in the order the server accepts them. Report B stays queued even while investigation A waits for approval or remains paused.
- To withdraw guidance before the Agent uses it, call `investigation.withdraw("withdraw-1", "guide-1")`. The first ID identifies the withdrawal. The second identifies the original instruction. Withdrawing an input that the Agent has consumed returns `CONFLICT`.

### Manage queued tasks

A user can edit report B before it starts. Send the `turnId` and `inputRevision` that the page displayed together. Here `reportTurnId` and `displayedInputRevision` come from the same queue entry.

```java
var edit = thread.editQueuedInput(
        "edit-1", reportTurnId, displayedInputRevision,
        Input.text("List only the verified refund dates and amounts"));
```

An edit preserves the message ID and queue position. Once the page shows the revised text and `edit.inputRevision()`, the user may choose to send that requirement to investigation A instead.

```java
var moved = thread.convertQueuedToSteer(
        "move-1", reportTurnId, investigation.turnId(), edit.inputRevision());
```

Report B becomes `CONVERTED`. Its message keeps the same `messageId` and becomes guidance for investigation A. B no longer runs separately. Use `moved.sourceTurnId()` to remove the queue entry and `moved.turnId()` to keep tracking the investigation. **Conversion leaves pending approvals and explicit pauses in place.**

To cancel the queued task, call `thread.getTurn(reportTurnId).cancel("cancel-report-1")`.

## Approvals and external interactions

A refund tool can request confirmation through a [pre-execution policy](/dev/en/docs/durable/features/tool-execution#approvals-and-execution-hooks). A supervisor who opens the phone app after the request was issued can still find it in the snapshot. This diagram shows approval while the task is waiting and has no explicit pause.

```mermaid
sequenceDiagram
    participant W as Browser
    participant D as App and Durable
    participant M as Phone
    W->>D: Start refund investigation
    Note over D: Agent requests approval
    D-->>W: Waiting for approval
    M->>D: Open the same Session
    D-->>M: Snapshot with tool request
    M->>D: respond with decision
    D-->>M: accepted
    D-->>W: Answer recorded
    Note over D: Apply decision in original Turn
    D-->>W: Tool result and progress
    D-->>M: Tool result and progress
```

### Show only unanswered requests

**Use `turn.answerableInteractions()` to render action buttons.** It returns manual approvals and external tool requests that can still receive a response. The server reads one snapshot and excludes automatic work, requests with a response still on record, and cancelling or terminal Turns. For HTTP, set `"answerableOnly": true` in the `interactions` request payload.

```java
var requests = session.getThread(threadId).getTurn(turnId).answerableInteractions();
```

Use `turn.pendingInteractions()` for all unsettled interactions. If a phone submits an approval during a pause, the web client can remove the approval button on refresh. The interaction stays pending until the Agent applies the response. Withdrawing an unapplied response makes the request answerable again.

For an interaction of kind `confirmation`, the server verifies the approver's permission, the original tool call, and the arguments the user reviewed. Locate the request using its `threadId`, `turnId`, and `id`. Use a separate `responseRequestId` for the reply. Pass `true` to approve or `false` to decline.

```java
var turn = session.getThread(threadId).getTurn(turnId);
var receipt = turn.respond(responseRequestId, interactionId, approved);
```

The submitting client can disable the button on `accepted`. Other clients update their forms from the recorded reply. `confirmation.applied` tells you the Agent has applied the decision. `interaction.resolved` marks the interaction as settled. Check the business outcome returned by the tool to determine whether the refund succeeded.

### Choose how to deliver a result

| What the Turn needs | Who handles it | API |
| --- | --- | --- |
| Permission to issue a refund | An authorized approver | `turn.respond(requestId, interactionId, approved)` |
| A receipt photographed on a phone | A [client tool](/dev/en/docs/durable/features/tool-execution#run-tools-on-a-client) via the application | `turn.respondTool(requestId, interactionId, result)` |
| An asynchronous bank receipt | A backend service verifies the callback and looks up the wait key registered by the [custom tool](/dev/en/docs/durable/features/tool-execution#define-a-resumable-tool) | `turn.signal(requestId, "x.receipt.R42", payload)` |
| A result from an automatic tool | The configured executor or Hands Worker | Delivery is automatic. Clients display progress |

## Control a task across devices

After the browser calls `turn.pause(pauseRequestId)`, show “Pausing” until the Turn reaches `PAUSED`. A phone can then resume the task using the `revision` it observed for that Turn. Store that revision with the button as `pausedRevision`.

```java
var pausedTurn = session.getThread(threadId).getTurn(turnId);
pausedTurn.resume(resumeRequestId, pausedRevision);
```

Durable can still record decisions during a pause. After the supervisor approves, show “Answer recorded, task still paused.” If approval is outstanding when a user resumes the task, the Turn returns to `WAITING`. See [Interruption and recovery](/dev/en/docs/durable/features/interruption-recovery#explicit-pause-and-resume).

Pausing preserves committed progress. Resuming an uncommitted Spring AI `forChatClient` call or a call in the LangChain4j sample may resend the whole request.

To end the task, call `turn.cancel(cancelRequestId)`. A queued Turn can be cancelled immediately. An active Turn may need to reconcile dispatched tool calls. Cancelling does not reverse a completed refund.

### Turn states and available actions

| State | Actions to offer |
| --- | --- |
| `QUEUED` | Edit, cancel, or move the input to the active Turn in the same Thread |
| `RUNNING` | Observe, send guidance or evidence, request a pause, or cancel |
| `WAITING` | Inspect `turn.progress().blockers()`, answer a request, or wait for an external result |
| `PAUSING` / `PAUSED` | Wait for the pause to take effect. Offer resume or cancel on `PAUSED` |
| `CANCELLING` | Track cancellation and check any unconfirmed external outcomes |
| `SUCCEEDED` / `FAILED` / `CANCELLED` / `CONVERTED` | Show the result, failure, or conversion target. Use `submit` for a new independent request |

## Concurrency and consistency

### Distinguish retries from new actions

Generate a `requestId` when the user clicks a button. Retain the target and complete request until the outcome is clear. Within one Thread, retry a timeout with the same ID and content. `submit` returns the original Turn and control commands return the original receipt. Changing the target, content, or operation under that ID causes `CONFLICT`.

Give new actions new IDs. Two devices can create separate Turns with identical text by submitting separate requests. When several entry points represent the same business request, have them share its request ID.

### Resolve conflicts

| Concurrent actions | Server behavior | Client response |
| --- | --- | --- |
| Both clients saw input version 0. The browser saves first | The version advances to 1. Editing or converting version 0 on the phone returns `CONFLICT` | Show the latest text, keep the draft, and let the user decide whether to resubmit |
| Two supervisors answer one request | The first valid decision is accepted. The other request receives `CONFLICT` | Refresh the requests and answers to avoid duplicate approval |
| Two clients resume the same pause | Resume requires both `PAUSED` and a matching `revision` | Read the original Turn and display its current progress |
| An instruction arrives as the investigation ends | A completed Turn rejects new guidance. Guidance accepted first must be consumed or withdrawn before the Turn succeeds | Refresh the outcome and let the user decide whether to start another task |

**Use the revision the user actually saw.** Fetching the latest revision immediately before saving and substituting it for the user's version could overwrite another client's change. Use `inputRevision` for edits and conversions, and `revision` for resume.

### Confirm that an action took effect

A control operation returns a `CommandReceipt` when the server accepts the request. Confirm subsequent effects through events or a fresh read.

| Operation | Evidence to display |
| --- | --- |
| `steer` / `inject` | `signal.applied` means the Agent consumed the input. `signal.withdrawn` confirms withdrawal |
| `respond` | Update forms from the recorded answer. `interaction.resolved` confirms the interaction has settled |
| `pause` / `cancel` | Wait for `PAUSED` or `CANCELLED` respectively. If the task finished first, show its actual outcome |

The receipt's `cursor` points to the position of the operation in its Thread. Each client should save the cursor of the last event it processed. Jumping to the receipt's position could skip events from another client.

## Integrate collaboration into your application

Use the [HTTP and SSE endpoints from Session events](/dev/en/docs/durable/features/session-events#expose-http-and-sse-endpoints). Map the authenticated user and ticket to an authorized Session. Check access on each query, command, subscription, and reconnection. The following ticket system defines its own roles and permissions.

| Role | May view | May submit |
| --- | --- | --- |
| Support specialist | Progress and tool results for assigned tickets | New requests, guidance, and queue edits |
| Supervisor | Investigation history and approval arguments for supervised tickets | Approval, refusal, pause, resume, and cancellation |
| Observer | Authorized task status | Read only |
| Callback service | Business record associated with the receipt | The verified result for that request |

If observers may see only task status, return only permitted fields from the server. Disabling previews still allows committed messages and tool results through. Record the actor separately. A `requestId` identifies a single action.

<Accordion title="How can a mobile client submit an approval over HTTP?">

Send the `control` operation to the example `POST /api` route. Substitute the Session, Thread, Turn, and interaction IDs from the selected request. Set `target` to the interaction's `id` and `value` to the boolean decision. Preserve the entire request on a network retry.

```json
{
  "version": "durable.v1",
  "operation": "control",
  "payload": {
    "session": { "namespace": "demo", "sessionId": "conversation" },
    "threadId": "main",
    "command": {
      "turnId": "turn-7",
      "requestId": "approval-42",
      "kind": "RESPOND",
      "target": "interaction-3",
      "value": true,
      "expectedRevision": 0
    }
  }
}
```

Both Spring MVC and WebFlux public routes accept `Authorizer.scoped`. The four-argument callback still receives the request, operation, namespace and Session. Use the scoped callback to distinguish approvals from cancellation in the same Session. Here `access` is your application policy service. Deny requests without an explicit grant.

```java
import io.agentscope.durable.http.DurableHttpApi.Authorizer;
import org.springframework.web.servlet.function.ServerRequest;

Authorizer<ServerRequest> authorizer = Authorizer.scoped((request, scope) -> {
    if (!access.canAccess(request.principal(), scope)) {
        throw new SecurityException();
    }
});
```

For the request above, check `scope.session()`, `scope.threadId()` and `scope.turnId()`, then require `scope.controlKind()` to be `RESPOND` and `scope.target()` to identify an interaction the caller may approve. Cancelling the same Turn requires a separate `CANCEL` grant. Each SSE connection and reconnection also runs the policy. If Thread or Turn filters are absent, check access to the broader event stream.

</Accordion>

## Try it in two browser windows

Start the [Session Chat example](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/agents/agentscope-chat). It uses an offline model by default and has a Chinese UI. Open `http://127.0.0.1:8087` and copy the resulting URL, including `?session=...`, into a second window.

1. **Watch the same task.** Send `/slow` in A. Both windows show progress. In B, choose “新任务（忙时排队）” (new task) and submit “Write a report.”
2. **Manage the queue.** Click “暂停任务” (pause) in A. Once both show “已暂停” (paused), edit the report in B and choose “改为插话” (send as guidance). The queue entry disappears in both windows.
3. **Continue from another window.** Click “继续原任务” (resume) in B. Read the investigation response in A. “已转为插话” refers to the former queue entry. The investigation result belongs to the original running Turn.
4. **Answer from another window.** When the investigation ends, send `/ask` in A. Pause in A once the form appears and answer it in B. The form disappears in both windows while the task remains paused. Resume to let the Agent use the saved answer.
5. **Leave the Session.** Close A. You can still review history and submit new tasks in B.

`/ask` demonstrates a client answering a question. A real refund approval also needs a tool confirmation policy and approver permissions.
