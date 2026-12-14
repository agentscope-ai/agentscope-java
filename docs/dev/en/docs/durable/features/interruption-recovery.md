---
title: "Interruptions and recovery"
description: "Find the recovery point for each stage, identify who needs to act, and see how different deployments schedule the original Turn."
zh_link: /dev/zh/docs/durable/features/interruption-recovery
---

If an Agent instance exits, Durable keeps the original `turnId`. Once the lease is released or expires, a compatible instance connected to the same backend can [take over a ready Turn](#how-deployments-trigger-recovery). With `AgentScopeAdapter`, it restores context from the execution journal and [checkpoints](/dev/en/docs/durable/internals/checkpoints). Invoking the Agent again creates a new Run. Previously committed results remain available.

**A returning client resumes its event stream. A replacement application instance resumes execution.** The client reads missed events from its saved [cursor](/dev/en/docs/durable/features/session-events). Each application replica embeds `DurableRuntime` and coordinates leases through the shared backend. A replica can take over a ready Turn while the user is offline.

![The client reads events after its cursor. After instance A exits, instance B acquires a new lease, restores the same Turn from the shared backend and checks the external job by its original ID.](/imgs/durable-deployment/instance-takeover-en.svg)

**Where execution resumes depends on what was saved before the interruption.** The table uses AgentScope. Spring AI can resume at a managed tool boundary and Spring AI Alibaba at a graph checkpoint. Wrapping only the client can repeat an entire uncommitted request. See the [framework comparison](/dev/en/docs/durable/index#framework-adapters).

If the Turn was waiting for approval, a callback, or a tool result, the same condition must still be met.

| Interruption | What Durable does automatically | Who needs to act |
| --- | --- | --- |
| The instance exits during direct model inference | Takes over the Turn and reuses a saved response or retries this round of inference when allowed. | Normally no action is needed. |
| A tool command was sent but the outcome is uncertain | Checks the original execution and retrieves or redelivers the result when available. | A developer or authorized operator verifies whether the operation took effect if its outcome remains uncertain. |
| The Turn is waiting for human approval or a callback | Keeps the interaction, waiting conditions, and any answers already received. | The reviewer makes a decision or the external service sends the callback. |
| The user pauses the Turn | Saves progress and accepts results during the pause. | The application calls `turn.resume(...)` when the user chooses to continue. |
| The client misses a completion notification | Retains the terminal state and final answer. | The client reads the original Turn or reconnects to the event stream. |

To see how a replacement chooses the next action, read about [model response replay](/dev/en/docs/durable/internals/model-recovery), [tool execution and result application](/dev/en/docs/durable/internals/tool-recovery), and [scheduling and takeover](/dev/en/docs/durable/internals/turn-scheduling).

## Requests and model inference

If the connection drops during submission, the application may not know whether Durable accepted the request. Retry `submit` on the same Thread with **the original request ID and identical input**. If Durable already accepted the request, it returns the original Turn. Changing the request ID could create a second Turn. If you have the Turn ID, look up that Turn directly.

For a direct model call, the recovery point depends on whether Durable saved the complete response.

| Interruption | Where execution resumes |
| --- | --- |
| Durable accepted the request but the Agent has yet to call the model | The Runtime schedules the Turn when it reaches the head of the queue. The Agent reads the original input and context and calls the model. |
| The client saw partial output, or the instance received a full response but exited before committing it | When retries are allowed, the Agent calls the model again with the input it can restore for this round. Streamed text is a preview. The new response may differ and incur additional [model costs](/dev/en/docs/durable/features/quotas-and-usage). |
| Durable saved the full response before the Agent handled the tool calls | The Agent reads that response and continues with permission checks, tool handling, or finalization. It can skip generating the response again. |

<Accordion title="How does a separate ModelWorker recover a model request?">

With `withModelExecutions`, the Runtime saves the recovery position and model request first. A separate `ModelWorker` claims requests for its route and calls the provider. The Worker periodically scans its own pending requests and responds to wakeup notifications. The Turn scheduler handles Agent work separately.

- **The Worker has yet to record the start of the provider call.** Another Worker can claim the same request after the lease expires.
- **The Worker recorded the start but lost its lease before committing a result.** The next Worker marks the execution `UNKNOWN` and does not automatically resend the request. The default policy treats this as a non-retryable failure. Check the provider's records and the terminal state of the Turn before deciding whether to submit a new task.
- **The Worker committed a complete result.** It commits the result reference, execution outcome, and ready condition for the original Thread together. The Agent reads the full result and continues even if live previews were lost.

A provider error classified as retryable can still trigger a new model call on the same Turn under the recovery policy. Set a deadline for the result with `withModelExecutions(executions, route, timeout)`.

This local example uses SQLite, an existing `model`, and the same `reasoning` route for the Runtime and Worker.

```java
var records = JdbcRecordStore.sqlite(Path.of("./durable.db"));
var objects = new RecordObjectStore(records);
var wakeups = Wakeups.local();
var backend = new TransactionalSessionBackend(records, objects).withWakeups(wakeups);
var executions = new TransactionalModelExecutionStore(
        records, new ObjectModelOutputStore(objects), wakeups);
var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder()
                .name("assistant")
                .workspace(Path.of("workspace").toAbsolutePath())
                .model(model), List.of())
        .withModelExecutions(executions, "reasoning");
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "definition-v1", adapter).build();
var worker = new ModelWorker(executions, "reasoning", ModelExecutor.using(name -> model));
worker.start();
runtime.start();
```

Close the Runtime, Worker, and storage on shutdown. When running separately, both sides need a shared transactional database and access to stored results by reference. If you configure `ModelWorker.Previews`, the host selects which content observers can see.

</Accordion>

## Tool execution and result delivery

**If a receipt is missing, first check whether the original operation took effect.** A tool might have created a support ticket in an external service just before the process exited, without saving the ticket number. Creating another ticket could cause a duplicate. If the service supports lookup by execution ID, retrieve the existing ticket number instead.

The Agent identifies the tool call by `callId`. Operations handed to an external executor also have an `executionId`. Keep these identifiers when reconnecting, checking status, or redelivering results.

| Interruption | How Durable continues | When to intervene |
| --- | --- | --- |
| The tool request was saved before dispatch | Continues permission checks or dispatch for the original call. It can reuse a saved approval decision. | An authorized user must answer any outstanding approval. |
| The command was sent but its outcome is unclear | If the executor supports lookup, Durable tracks the job or retrieves its result by execution or job ID. Durable can retry a start with the original ID only when the executor guarantees idempotent starts. | If the outcome is still uncertain, a developer or authorized operator must verify the original operation to avoid duplicating it. |
| The executor saved a result that the Runtime has yet to receive | The executor resends the result, or the Runtime queries it through the executor. | Restore connectivity if needed. Keep the original job and execution record. |
| The Runtime saved the result but the Agent has yet to apply it | Once all required results for this round arrive, the Agent adds them to context. Completed parallel calls can be reused. | Check for other pending tools or approvals if the Turn is still waiting. |
| The next model call was interrupted after the tool result entered context | Restores the checkpoint containing the tool result and follows the model recovery rules for the new call. | Normally no action is needed. |

Use `turn.getToolCall(callId)` or `turn.getToolExecution(executionId)` to distinguish **completion** from **application**. If `status()` is `SUCCEEDED` and `applied()` is `false`, the tool has succeeded and the Agent still needs to add its result to context.

The recovery point for an in-process tool depends on [how you define the tool](/dev/en/docs/durable/features/tool-execution).

- **Ordinary native tools.** A function loses its in-memory progress when the process exits. The default `NEVER` policy prevents automatic replay of a dispatched call with a missing result. Developers can mark an operation `SAFE` if it is safe to repeat.
- **Tools with explicit phases.** Durable resumes from the committed `phase` and the tool's private checkpoint. An interruption before commit can cause the same phase to run again. Make its external operations safe to retry or provide a way to verify them by their original IDs.

<Accordion title="How do I verify a tool with an UNKNOWN or missing result?">

`UNKNOWN` means the outcome is unconfirmed. A cancellation request alone cannot establish that an operation stopped. Look up the original operation in the external system, keep verifiable evidence, and authorize the operator in the host application.

**For external tools running on Hands**, the authorized host checks `ExecutionStore.reconciliation(request, requestId)` for a receipt. If none exists, claim the original execution with `claim(request, owner, lease)`. After acquiring the lease, use `reconcile(work, command)` to submit an `ExecutionReconciliation(requestId, verifiedTerminalResult, evidenceRef)`. This API handles only `UNKNOWN`. It saves the audit receipt and pending result together for delivery over the original channel. The host controls access to this operation. Durable does not automatically expose it over HTTP, MQ, or a model tool.

**For native tools in the Agent process**, you can configure a read-only evidence lookup. If the outcome remains unclear, the Turn waits on `NATIVE_TOOL_RECONCILIATION`. An authorized host must verify all unresolved calls. This example assumes a single call with evidence of success.

```java
var result = ToolResultBlock.text(verifiedOutput)
        .withIdAndName(callId, toolName)
        .withState(ToolResultState.SUCCESS);
new NativeToolReconciliation(requestId, evidenceRef, List.of(result))
        .submit(backend, threadKey, turnId);
```

Reuse the original request ID and evidence on retry. The next instance validates and applies the verified results, then continues the Turn or settles its pending cancellation. An ordinary approval cannot establish a tool's outcome.

</Accordion>

## Human approvals, callbacks, and child tasks

An instance can release its lease while waiting. The Runtime retains the interaction ID, conditions, and deadlines across restarts. **Durable processes answers it has already accepted. An outstanding decision still belongs to the original reviewer or service.**

### Answer an approval in an authorized handler

When [permission rules](/dev/en/docs/building-blocks/permission-system) require confirmation, show pending interactions on the original Turn. A user can approve or reject a request from a different device. Check that the user has permission for the session and action, then submit the decision for the selected `interactionId`. The `responseRequestId` identifies this answer, and `approved` is the user's choice.

```java
var pending = turn.pendingInteractions();
var approval = pending.stream()
        .filter(item -> item.id().equals(interactionId) && !item.automatic()
                && "confirmation".equals(item.kind()))
        .findFirst().orElseThrow();
turn.respond(responseRequestId, approval.id(), approved);
```

- **The user has yet to answer.** The original request remains pending. The user can reopen it. Neither a restart nor lease expiry grants approval.
- **Durable accepted the answer before the Agent applied it.** The next instance reads the saved decision and proceeds with or denies the tool call without asking again. The `confirmation.applied` event confirms that the Agent applied the decision.
- **The client lost the receipt.** Retry `respond` directly with the original `responseRequestId`, `interactionId`, and decision. The interaction may have left the pending list.

A single model response can request several tools. After one approval, check `turn.progress().blockers()` for any that remain.

### Other waiting conditions

| Waiting for | Who acts next | Where execution resumes |
| --- | --- | --- |
| Client-side tool execution | The application calls `turn.respondTool(requestId, interactionId, result)` with a `ToolResponse` that includes content and an error flag. | Durable delivers the result to the original interaction. The executor returns automatic tool results directly. |
| External callback or deadline | The service verifies the callback and calls `turn.signal(requestId, "x.receipt.R42", payload)`. The scheduler wakes the Turn when a configured deadline expires. | A tool using `DurableTool.await` resumes in the registered next phase. If a matching signal and an expired deadline are both visible, the signal takes precedence. `ctx.timedOut()` is true when the deadline expires without a match. |
| Child task | Durable delivers the child's result through the saved parent-child relationship. Answer any approval on the relevant child Turn. | The parent waits for the same child Turn. A [detached job](/dev/en/docs/durable/applications/super-agent#detached-jobs) can keep running after a wait times out. Use `get_job` to check it. |

### Explicit pause and resume

After calling `turn.pause(requestId)`, wait for `PAUSED` before confirming the pause to the user. When the user chooses to continue, read the current revision and submit the command with a request ID for this resume operation.

```java
import io.agentscope.durable.DurableTypes.TurnStatus;

var paused = turn.status();
if (paused.status() == TurnStatus.PAUSED) {
    turn.resume(resumeRequestId, paused.revision());
}
```

Dispatched tools may keep running during a pause. Durable can still save approval decisions and tool results. [Resuming](/dev/en/docs/durable/features/multi-client#turn-states-and-available-actions) lifts the pause and preserves any outstanding conditions. **Process failures and ordinary waits require no call to `resume`.**

## Final answers and recovery limits

- **The answer was saved before the Turn finished.** The next instance reuses the answer, finishes any remaining work such as workspace updates, and commits the terminal state.
- **The client missed a completion notification.** Look up the original Turn and read its saved output with `turn.status().output()`. SSE clients can [reconnect](/dev/en/docs/durable/features/session-events) with `Last-Event-ID`. If the cursor expired, resume from a fresh snapshot of the same scope.
- **The user requested cancellation while a tool was running.** Durable attempts to cancel or query dispatched operations and waits for confirmation that they stopped or for their actual results. Uncertain outcomes still require verification.
- **An invocation failed.** The Runtime backs off and automatically retries eligible failures on the same Turn. For a non-retryable error or exhausted retry budget, it stops invoking the Agent and settles outstanding tool calls. Once the Turn reaches `FAILED`, fix the cause before submitting a new Turn if needed.

<Accordion title="How do I configure retries and backoff?">

The default policy allows three additional attempts after delays of 1, 2, and 4 seconds. The third argument below caps each delay at 30 seconds. Model client retries and Runtime retries of the Agent invocation have separate counters.

```java
import io.agentscope.durable.DurableTypes.RecoveryPolicy;

var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("agent", "v1", adapter)
        .recoveryPolicy(new RecoveryPolicy(3, 1000, 30_000))
        .build();
```

By default, the Runtime retries I/O failures, timeouts, and internal `UNAVAILABLE` and `CONFLICT` errors within the budget. The AgentScope adapter distinguishes temporary provider errors such as 429 or 503 from invalid requests such as 400. Use `retryableFailure` to adjust the classification. This setting does not authorize replaying an external operation with an uncertain outcome.

On the first recorded invocation failure, Durable saves the policy, failure count, and next retry time on the Turn. Restarting, lifting a pause, or sending a signal preserves the count and backoff. Inspect `turn.status().recovery()` and `turn.recovery` events. Durable also limits consecutive takeovers when unfinished Runs repeatedly lose their leases without making progress.

</Accordion>

## How deployments trigger recovery

A saved approval decision, tool result, or callback can make a Turn ready again. A deadline, retry time, or lease expiry can do the same. **The Turn scheduler discovers ready Turns. The tool transport delivers commands and results.** Configure these independently. Client-facing SSE displays progress and can disconnect without affecting scheduling.

Consider an approval that the backend has already saved. The original instance exits before applying the decision. A single-instance application must restart first. With multiple instances, another compatible instance can take over automatically.

| Turn scheduling | How an instance discovers and claims the Turn | If a notification is lost or an instance exits |
| --- | --- | --- |
| Periodic scans without MQ | After `runtime.start()`, each execution instance periodically scans ready records in local SQLite or a shared database. `pollInterval` controls the interval. A session change notification can prompt an earlier check of that session. | Later scans pick up ready work even if a notification is lost. An outstanding lease must first be released or expire. |
| RocketMQ dispatch messages | After the decision commits, the scheduler publishes a Turn dispatch message when the Turn is due. A consumer checks that the dispatch is still valid and claims the lease in the backend. | Before a claim, the broker can redeliver an unacknowledged message. After a claim, lease expiry triggers a new dispatch. The scheduler uses timers for known deadlines and scans durable pending dispatches to recover missed deliveries. |

In both cases the next instance acquires a lease and reads **the same saved approval**. If the user has yet to answer, neither a scan nor a redelivery can bypass approval.

With [`RocketMqTurnScheduler`](/dev/en/docs/durable/deployment/sse-and-mq#schedule-turns), the Runtime stops its routine `pollInterval` scans for ready Turns. The scheduler still checks for due and unconfirmed dispatches. If you use RocketMQ only for tool commands and results, Turns can still use the default scans.

### How tool commands and results are redelivered

An embedded application can run local tools or query remote jobs through an Executor. In an optional [Brain and Hands deployment](/dev/en/docs/durable/deployment/brain-and-hands), Brain advances the Turn while Hands runs tools. Both sides use the same `executionId` to match a command to its result. After the result is saved and the wait conditions are met, the Turn scheduler wakes the Turn as described above.

- **SSE/HTTP.** Hands receives commands over private SSE, acknowledges durable acceptance with an HTTP POST, and posts results separately. After disconnection, unacknowledged commands can be redelivered when the delivery lease expires. Hands resends unacknowledged results from its execution records.
- **RocketMQ.** Queues carry commands and results. The sender may retry if it has yet to save the broker's acknowledgement. Once the broker confirms receipt, it handles delivery and redelivery. Hands acknowledges consumption after saving acceptance. Brain acknowledges consumption after saving the result. Both sides use the original identifiers to recognize duplicates.

<Accordion title="View recovery in a RocketMQ deployment">

![The API dispatches a Turn through RocketMQ. Brain claims the Turn and sends tool commands to Hands. Hands returns the results. A replacement instance recovers from persistent storage.](/imgs/durable-turn-recovery-en.svg)

A broker acknowledgement establishes that the queue accepted a command. Check the execution record for tool completion and `applied()` on the original call to see whether the Agent used its result. See [RocketMQ deployment](/dev/en/docs/durable/deployment/brain-and-hands#rocketmq-deployment).

</Accordion>

## Diagnose a Turn that has stopped advancing

Read progress using the original Session, Thread, and Turn identifiers. HTTP clients can use `getTurnProgress`. Reading progress does not start an Agent invocation.

```java
var turn = runtime.getSession(sessionKey).getThread(threadId).getTurn(turnId);
var progress = turn.progress();
System.out.println(progress.turn().status());
System.out.println(progress.blockers());
```

| Blocker | Next step |
| --- | --- |
| `QUEUE_HEAD` | Use `targetId()` to find the Turn ahead of this one on the same Thread and check what it is waiting for. |
| `APPROVAL`, `MANUAL_TOOL_RESULT` | Submit the approval decision or client-side tool result with the original interaction ID. |
| `SIGNAL`, `JOB`, `MODEL_REPLY` | Check the callback, child task, or Model Worker. Inspect `readyAt()` for any deadline. |
| `TOOL_DISPATCH`, `TOOL_EXECUTION` | Use the execution ID to check dispatch, acceptance, and result delivery. |
| `TOOL_OUTCOME_UNCONFIRMED`, `NATIVE_TOOL_RECONCILIATION` | Verify the external outcome by execution ID or native call ID. |
| `RETRY_BACKOFF`, `PAUSED` | Wait for an automatic retry in the first case. In the second, the user decides when to continue. |

If a Turn has no blockers and still makes no progress, first check whether it has finished. Then inspect `progress.leaseHeld()` and `turn.listRuns(null, 100)`. A replacement needs access to the same persistent backend, a matching Agent definition and state version, and available capacity. Use `runtime.capabilities(definition)` to check whether this instance can load the specified definition. The backend rejects progress from an instance whose lease has expired. See [Durable execution](/dev/en/docs/durable/features/durable-execution).

<Accordion title="Which problems require a developer or operator?">

- **No instance is available.** Start a compatible Runtime and restore tool or model Workers as needed. For a local single-instance SQLite deployment, reopen the original data directory and call `runtime.start()` after restarting the application. Multiple machines need shared persistent storage such as PostgreSQL.
- **Storage or workspace is unavailable.** Restore access to the database, object store, workspace, and tool bindings. Permanent data loss can make the original task unrecoverable.
- **Queue backlog or dead letters.** Check consumers, publication acknowledgements, and retry records. Review dead letters and redeliver them with their original identifiers.
- **Progress and results disagree.** Check `turn.listSteps(runId, null, 100)` and `turn.taskGraph()`. If Harness verification is configured, `progress.verifications()` returns the saved verdicts. Execution success and artifact acceptance are independent.

</Accordion>
