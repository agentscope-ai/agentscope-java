---
title: "Takeover, retries and reconciliation"
description: "Configure the failure budget, inspect blockers and reconcile uncertain tool outcomes."
zh_link: /v2.1.0-beta2/zh/docs/durable/core/retry
---

## Invocation failures and automatic recovery

For host replacement, run compatible Brain instances against the same persistent Backend.
After an owner's lease expires, another instance can claim its unfinished Thread and
continue from committed state. Hosts need the pinned Agent definition/state version,
tool bindings and access to the original workspace and external operations. PostgreSQL
can provide shared storage across hosts; separate container-local SQLite files cannot.
Fencing rejects stale owners' commits, while periodic scans recover missed wakeups.
No user resubmission is required. If every Brain stops, a process supervisor must restart one.

Runtime classifies invocation failures and records them through Backend. By default, I/O errors,
timeouts and internal UNAVAILABLE/CONFLICT failures receive bounded retries; unknown programming
errors do not. The AgentScope adapter uses Core's model-error classification: 429/5xx and network
failures are retryable, while definite client request errors are not. Model request retries and
Durable recovery through a new Run are separate layers with their own execution facts.

```java
import io.agentscope.durable.DurableTypes.RecoveryPolicy;

var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("agent", "v1", adapter)
        .recoveryPolicy(new RecoveryPolicy(3, 1000, 30000))
        .build();
```

This is also the default: at most 3 additional retries, exponential backoff starting at 1 second,
capped at 30 seconds. The first failure persists the policy, cumulative failure count and next
retry time on the Turn. Replacing Runtime, changing host configuration, pausing/resuming or sending
signals cannot reset that count or bypass backoff. `turn.status().recovery()` and `turn.recovery`
events expose recovery information; recovery is null before any recorded failure. The builder's
`retryableFailure` can customize host classification without authorizing repetition of UNKNOWN effects.

Retries require no user connection or manual signal. Permanent failures or exhausted budgets stop
new Agent invocations while existing tools are queried or cancelled by their original executionId.
UNKNOWN keeps the Turn WAITING until effects settle, then it becomes FAILED. `HarnessAdapter.settle`
unifies failed/cancelled settlement. AgentScope commits native cleanup, confirmed result application
and the terminal Turn atomically without starting a new Run, so the next Turn can reuse the cleaned
Thread context. Pause still takes
priority; cancellation bypasses backoff for settlement. Host shutdown, ownership loss and an
INCOMPATIBLE definition that another host may supply do not consume this failure budget. If Backend
cannot commit a failure record, its persistence is unconfirmed; a replacement host reconciles the
last valid state after lease expiry.

## Diagnose a task that is not advancing

Start with `turn.progress()`, or `getTurnProgress` over HTTP. The result contains
the current Turn, the Thread cursor, whether a lease is held, and typed blockers
from one transaction. `QUEUE_HEAD` names the earlier Turn. `APPROVAL` and
`MANUAL_TOOL_RESULT` identify interactions for `turn.respond`. Use the observed
revision to resume a `PAUSED` Turn. Execution wait blockers identify the routed
execution, and `NATIVE_TOOL_RECONCILIATION` identifies the native call awaiting
host evidence. Timed blockers report their deadline or retry time.

The same read returns the most recently committed verification for each criterion
and subject version. A configured Harness verifier publishes
`task.verification.completed` with its outcome and pinned evidence version. The
verification view survives event retention. The Turn's execution status remains
independent of the verification outcome.

Inspect `turn.listRuns` and `turn.listSteps` for invocation details.

| Observation | What to check or do |
| --- | --- |
| QUEUED behind a WAITING or PAUSED Turn | Resolve or cancel the head Turn, or submit independent work to a different Thread |
| QUEUED with no execution | Confirm Brain called `start()`, has capacity, can reach storage and resolves the Thread's pinned definition |
| WAITING for approval or a manual result | Read the original interaction and respond through `turn.respond`; automatic Hands results use the Executor path |
| PAUSED after a tool result arrives | Explicitly resume with the observed revision when the user is ready |
| Recovery backoff | Read `turn.status().recovery()`; replacing a host or sending another signal does not reset retries |
| UNKNOWN external outcome or cancellation that does not finish | Query the original execution and verify its outcome; do not resubmit a side effect to make the queue advance |
| Observer disconnected or cursor expired | Reopen observation; restore from a snapshot when required, without resubmitting the task |

## Pinned capabilities and verified UNKNOWN outcomes

The global capability view lists dynamic `resolvedHarnesses`. Use
`runtime.capabilities(definition)` to inspect one frozen definition without claiming work
or invoking a model. Static hosts discover work through an exact definition/state index,
so an unrelated version's backlog cannot block their Turns.

ExecutionStore provides a controlled host operations entry point. First check
`reconciliation(request, requestId)`. If no receipt exists, claim the original identity with
`claim(request, owner, lease)`, then submit an
`ExecutionReconciliation(requestId, verifiedTerminalResult, evidenceRef)` through
`reconcile(work, command)`. Only UNKNOWN can be resolved this way. The audit receipt and
ordinary result outbox commit atomically.
Brain still receives and applies the result through the original path. Hosts must authorize
the operator and independently verify the fact. No HTTP/MQ command or model tool is exposed
automatically; requesting cancellation does not prove the operation stopped.

For native Harness tools, a dispatched call with an unknown outcome parks its Turn.
The same Thread's next Turn stays queued, even if cancellation is requested. After verifying
every unresolved call in that Turn, use the AgentScope adapter's `NativeToolReconciliation`
to submit the original call IDs and terminal results from an authorized host.

```java
var result = ToolResultBlock.text("verified output")
        .withIdAndName(callId, toolName)
        .withState(ToolResultState.SUCCESS);
new NativeToolReconciliation(requestId, evidenceRef, List.of(result))
        .submit(backend, threadKey, turnId);
```

Reuse the request ID and evidence when retrying submission. An acquired worker checks that
the evidence covers the unresolved calls, applies the verified results at the native checkpoint,
and continues the Turn or settles its pending cancellation. Resumption reuses the verified results
and runs only subsequent work.
