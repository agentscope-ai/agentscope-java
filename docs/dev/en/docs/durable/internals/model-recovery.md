---
title: "Model inference and response replay"
description: "Find out when a request can be repeated, how a saved response is reused, and what changes with an independent ModelWorker."
zh_link: /dev/zh/docs/durable/internals/model-recovery
---

Why can a restart trigger another model call after the page has already displayed the last sentence? **The decisive facts are whether a matching complete response was committed and whether Harness has applied it.**

## Calls within one Turn

A Turn may include several rounds of inference. Each round can produce a direct answer or several tool calls. After tool results enter context, the model decides what to do next. A Run can contain several Steps. Invoking the Agent again creates another Run.

| Scope | Identifiers or accessors | Meaning after interruption |
| --- | --- | --- |
| User task | `turnId` | Work continues on the same request |
| Agent invocation | `runId`, `previousRunId` | A new Run can build on earlier committed work |
| Execution step | `stepId`, `phase`, `resumedFromStepId` | `REASONING`, `ACTING`, and `FINALIZATION` locate the work. Later Steps may reference their recovery source |
| Logical model call | `modelCallId`, `purpose`, `iteration` | Distinguish main reasoning from auxiliary calls such as summarization. Message counts alone cannot tell you how many calls occurred |
| Provider request | `requests()`, `observation()` | One logical call can issue several requests. Internal retries that the model integration never reports are invisible here |

An instance switch can increase the Run count while leaving the provider request count unchanged. Replaying a completed response lets Harness continue processing an existing result.

## Recovering a direct model call

In the AgentScope adapter, `ModelCapture` collects streaming output and records a replayable response on completion. Recovery checks the completion status and response in `model/end`. Client previews, bytes sent by the provider, and even a complete response held only in process memory cannot prove that the result was saved.

```mermaid
flowchart TD
    A["Recover this inference round"] --> B{"Already applied?"}
    B -->|"Yes"| C["Continue tools or finalization"]
    B -->|"No"| D{"Matching reply?"}
    D -->|"Yes"| E["Replay the saved response"]
    D -->|"No"| F["Check error and retry budget"]
    E --> C
```

For direct replay the adapter searches the relevant journal range of this Turn for eligible successes it has yet to replay. The request digest covers model, purpose, normalized messages, tool definitions, and generation parameters. It excludes fields such as message IDs and timestamps that may change during reconstruction. Comparing only the user's last sentence would conflate requests with different tool results.

For example, a model returns a structured lookup call and the process exits before handling it. If the request and recovery position still match, the adapter can read back the original call. If only half the arguments arrived, it cannot resume generation from a JSON fragment. An allowed retry makes a fresh request that may produce a different answer and incur a new charge.

## The extra handoff to a ModelWorker

When `withModelExecutions(...)` delegates main reasoning to a separate Worker, the adapter first records the request and iteration position in the native journal. It then submits the original identity to the model execution store. Once accepted, the Turn can save a wait key and reply deadline and release execution capacity. A `ModelWorker` claims matching requests under its own lease.

| Interruption | Recovery |
| --- | --- |
| Request prepared but acceptance receipt lost | Retry acceptance with the same execution key and check any existing request |
| Worker acquired the request but has yet to record provider start | Another Worker can claim the same work after lease expiry |
| Provider start recorded, Worker lost its lease, and no complete outcome committed | For still-valid work, the next owner marks the model execution `UNKNOWN`. Automatic resubmission is disabled by default in this case |
| Complete result and readiness committed | The next Agent reads the response by its execution key, validates model and iteration, and continues |

`UNKNOWN` describes the model execution. The adapter determines how this affects the Turn. Explicit retryable provider errors follow a separate retry path. If the wait expires, inspect routing, execution records, and provider status. A timeout alone cannot establish whether the provider ran the request.

### Receive requests over RocketMQ

Create a `RocketMqTurnScheduler` in each process using the same MQ namespace. Pass the local scheduler to `TransactionalModelExecutionStore(records, outputs, scheduler)` on both sides. Also use `withWakeups(scheduler)` on the Brain backend. Share the model ledger and output storage, and match the route configured in `withModelExecutions(...)`.

Calling `worker.start()` subscribes explicitly to that route. On delivery, `claim(key, route, workerId, duration)` checks the route, lease, and Turn state in one transaction. Unrelated Session changes do not query the queue. The default Worker checks once at startup and then checks for due work every two seconds with keyed notifications, or every 100 milliseconds without them. The constructor accepts a custom `pollInterval`. Close the Worker before its scheduler. See [RocketMQ routing](/dev/en/docs/durable/internals/rocketmq-routing).

## Work after the answer is generated

Harness may still need to organize memory, update the workspace, or finish other tasks. On entry to finalization the adapter records the final answer, native state, execution position, and workspace version. Recovery can reuse that answer and complete outstanding work. For model calls made during finalization, the adapter also verifies order and request digests.

`message.completed` records completion of a message. Check the Turn's terminal state and output to confirm the whole task succeeded. Extensions performing external writes during finalization must handle retries safely.

## Check for additional requests

```java
for (var run : turn.listRuns(null, 20).items()) {
    for (var call : turn.listModelCalls(run.runId(), null, null, 50).items()) {
        System.out.printf("%s %s %s %s %s %d%n",
                run.runId(), call.modelCallId(), call.purpose(), call.status(),
                call.observation(), call.requests().size());
    }
}
```

This reads only the first page of each list. A null `stepId` in the second argument includes all Steps in that Run. `PROVIDER_ATTEMPTS` means individual provider attempts are observable. `MODEL_CALL` gives only logical call information. Check `usageComplete()` and provider records to reconcile actual request counts and charges.

`modelRetry` controls retries within a call for supported integrations. `recoveryPolicy` controls runtime rescheduling after an execution failure. An independent Worker has its own provider request policy. See [Quotas and usage](/dev/en/docs/durable/features/quotas-and-usage) and [Model recovery settings](/dev/en/docs/durable/features/interruption-recovery#requests-and-model-inference).
