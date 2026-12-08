---
title: "Interruptions and failure recovery"
description: "Determine who takes over, what may be retried and what the user should do after an interruption."
zh_link: /dev/zh/docs/durable/recovery
---

Retain the original `requestId`, `SessionKey` and `turnId`. If a submission receipt is missing, retry the same ID and input. Once you have a Turn ID, query `turn.status()` and `turn.progress()`. The latter distinguishes a blocked queue head, pause, approval, outstanding execution or retry deadline. Execution takeover and client reconnection can happen independently.

## What survives, by phase

Durable continues a task from what was committed to the Backend. The table lists, for each phase of a Turn, what is on record, who can continue and what may happen a second time.

| The Turn stopped while | On record | Continues through | May be repeated | You need to |
| --- | --- | --- | --- | --- |
| **Submitted**, not started | The Turn, its input and the receipt | Any compatible Brain | Nothing | Nothing. Retry `submit` with the same request ID if the response was lost |
| **Running**, before a model reply was committed | Input, context and the last checkpoint | A new Run, after the previous owner's lease expired | The model request. The new reply can differ from the text that was being streamed | Wait. Treat streamed text as provisional until `message.completed` |
| **Running**, model reply committed | The reply, including its tool calls | A new Run that reads the reply | Nothing. The reply is reused without another model request | Wait |
| **Tool pending** on Hands | The tool intent with its execution ID, committed together with the checkpoint | Hands looks the command up by execution ID. The Brain applies the result | Not the tool, when it can be queried or its start is idempotent. Otherwise the outcome is `UNKNOWN` | Verify an `UNKNOWN` outcome against the external system and record it |
| **Tool running inside the Brain** (a native tool) | The intent. A result only if it was committed | A new Run reuses a committed result | Only a tool you declared safe to replay. Without a result, any other tool makes the Turn wait for reconciliation | With `withNativeToolRecovery` (requires the development version, not in `2.1.0-beta2`), declare which tools may be replayed and supply an evidence lookup. A model may only suggest where to look. Whether the external action happened is decided by your read-only lookup against an independent record, and an inconclusive check leaves the Turn waiting for an operator. See [Recover native tools](/dev/en/docs/durable/core/async-tools#recover-native-tools). Otherwise check the original call and supply its outcome, see [Retries and reconciliation](/dev/en/docs/durable/core/retry) |
| **Waiting for an approval or external input** | The interaction and the wait condition | Any API host accepts the answer, then any Brain continues | Nothing | Answer the original interaction |
| **Paused** | The status and its revision | `resume` with the observed revision, then any Brain | Nothing | Resume when ready |
| **Delegated**, a child job is running | The parent call, the child Thread and Turn, and their mapping | Parent and child are recovered independently. The result is delivered through the parent's inbox | Not the delegation. A retried parent finds the same child | Nothing |
| **Finished**, client missed it | The final status, messages and events | Nothing needs to continue | Nothing | Query the Turn, or reconnect to the stream |

Three limits apply to every row.

- **Takeover needs a second Brain that can reach the Backend** and has the same agent definition, tool bindings and workspace. With SQLite there is one host, and the work continues when that host starts again.
- **Takeover is not immediate.** A replacement claims the Turn after the previous lease has expired, 30 seconds by default, and when it has capacity.
- **Durable does not promise that an external action happens exactly once.** It avoids repeating a tool by asking for the original execution, and it reports `UNKNOWN` when it cannot find out. Events are delivered at least once, so consumers apply them by event ID.

## What each deployment can recover

The three arrangements differ in who can take over and in what has to be running.

| | Embedded, SQLite | Shared PostgreSQL, SSE and HTTP | Shared PostgreSQL, RocketMQ |
| --- | --- | --- | --- |
| Hosts that can run a Turn | One | Several Brains | Several Brains |
| After the host or a Brain stops | Work continues when the same host starts again on the same directory | Another Brain claims the Turn after the lease expires | Another Brain claims the Turn after the lease expires |
| How a ready Turn is found | The scheduler polls the local database | Brains poll PostgreSQL | A message announces it. The claim is still made in PostgreSQL |
| Tool execution | In the process, directly or through an embedded Hands worker | Hands opens a command stream to the Brain and posts results over HTTP | Commands, controls and results travel over topics |
| A lost command or result | Not applicable in one process | Redelivered over the stream. Hands recognizes the execution ID | Redelivered by the broker. Both sides recognize duplicates |
| Extra infrastructure | None | PostgreSQL. Redis for live previews across hosts | PostgreSQL, RocketMQ. Redis for live previews across hosts |
| If the storage is lost | The tasks are lost. Back up the data directory | The tasks are lost. Use your database's backup and failover | The same. A broker outage delays work and does not lose accepted Turns |
| Fits | Development, a single-node service, an agent embedded in a desktop or batch application | Services that need failover and tools inside a private network that can only connect outward | Larger deployments that scale Brains and Hands separately and already run RocketMQ |

[Deployment topologies](/dev/en/docs/durable/deployment) describes how each arrangement is wired.

## Recovery by deployment and dependency

| Interruption | What Durable does | Application or operator action |
| --- | --- | --- |
| The application process using SQLite exits | When a host opens the retained SQLite directory, registers compatible definitions and calls `runtime.start()`, the scheduler can find unfinished work. | Restart the host against the same directory. If a temporary directory was deleted, restore an available backup. |
| A Brain exits in a deployment without MQ | A compatible Brain sharing PostgreSQL can claim the work after the old lease expires. Late writes by the old owner are fenced. | Keep the Turn ID. Check for an active replica with the required definitions, tool bindings and workspace. |
| The private Hands SSE stream disconnects or a receipt/result POST is lost | Outstanding commands or results can be redelivered. Hands recognizes work already admitted under the same execution ID. | Restore connectivity and inspect the ledger. Command redelivery alone does not establish that repeating an external effect is safe. |
| A separate `ModelWorker` started the provider request but has no committed result | Brain can reuse a committed result. If the worker loses its lease before committing it, the execution can become `UNKNOWN`. | Inspect the original request and execution. The table below describes regeneration for direct Brain inference. [Model execution](/dev/en/docs/durable/core/model-execution) |
| The replacement lacks the pinned definition, workspace, sandbox or object data | A Turn record may remain readable while execution is blocked on a missing dependency. | Restore the compatible application version and required resources. Keep the original operation identity to verify uncertain effects. |
| A child job was admitted before the parent restarted or a wait timed out | The admission mapping survives. The parent can find the original child Turn, and a detached job can outlive the wait. | Query the original job with `get_job`. Explicitly cancel the target child Turn to stop it. [Background jobs](/dev/en/docs/durable/super-agent/jobs) |
| A cursor has expired at subscription or the stream emits `resync` | Committed state remains available through a snapshot for the same scope. Live preview fragments may be missing. | Fetch a snapshot and reconnect from its cursor. The original submission remains valid. [SSE frames](/dev/en/docs/durable/core/events) |

## Locate the interrupted execution phase

The diagram and tables below illustrate tool handoff with RocketMQ. SSE/HTTP uses the same admission, native checkpoint, execution identity and result application boundaries. Its commands and receipts travel over the HTTP channel described above.

![Turn recovery architecture. The API dispatches Turns through MQ. Brain calls the model and uses MQ to send tool commands to Hands and receive results. Services recover from persistent storage. Live previews travel from Brain through Redis to the API.](/imgs/durable-turn-recovery-en.svg)

Task dispatch, tool execution commands, cancellations, and results all follow the same MQ rule. Until the sender records confirmation that MQ accepted a message, it may send the original message again. Once the confirmation is recorded, MQ handles delivery and any redelivery. The recipient can recognize duplicates.

## Submission and model inference

| Where execution stopped | Who resumes the work and how | What you see and what to do |
| --- | --- | --- |
| You submitted a request but received no receipt | If the service had yet to accept the request, your retry submits it. If it already accepted the request, the Turn can progress independently. The same request ID and input in the same Thread retrieve the original Turn. | **Retry the original request.** A timeout can appear while the task is already running. If you lost the request ID, check the Thread's tasks first. A new ID can create a second task. |
| The Turn was accepted, but Brain has yet to start it | The service retries dispatches whose MQ send confirmation is still outstanding. Once confirmation is recorded, MQ handles delivery. MQ also redelivers if Brain exits before claiming the task. | **Wait.** The Turn may appear queued. If an earlier Turn in the same Thread is paused or awaiting approval, resolve that Turn so the queue can advance. |
| Brain was preparing input and had yet to call the model | A Brain instance renews its execution lease while it is running. If it stops renewing and the lease expires, the Brain service schedules the same Turn. A replacement loads the saved input and context and starts this round of inference. | **Wait for takeover.** The first output may take longer. The original input is retained. |
| The model was generating, or Brain had received the full reply but had yet to save it | The Brain taking over requests this round again from the last saved recovery point. The model may generate a different answer. | **Wait.** Streaming text may pause and resume with different wording. Use the final saved message. |
| Brain saved the complete model reply but had yet to process its tool call | When the original instance's lease expires, the Brain service schedules a replacement. It reads the saved reply and handles the tool call or finishes the answer, without another model request for that reply. | **Wait.** The reply may appear before its tool call or approval prompt. Recovery proceeds even if you close the page. |

## Tool dispatch and execution

| Where execution stopped | Who resumes the work and how | What you see and what to do |
| --- | --- | --- |
| Brain identified a tool call but the command had yet to reach MQ, or the send confirmation was still outstanding | Brain resumes permission checks and dispatch from the saved model reply or tool request. The service keeps the original tool execution ID when retrying a send, so Hands can recognize duplicates. | **Wait.** A tool request may be visible before any output appears. If prompted for approval or a manual result, answer the original interaction. |
| MQ accepted the command, but Hands had yet to receive it or exited before saving it | MQ delivers or redelivers the original command. Hands acknowledges consumption after saving the accepted work. | **Wait.** The tool may appear dispatched for a while. You can continue watching the original call. |
| Hands accepted the tool but had yet to start it | Hands normally schedules execution as soon as it accepts a call. If it restarts in between, an available Hands instance finds the saved work and starts the original call. | **Wait.** Tool logs may remain empty until execution starts. |
| The tool may have started, is running, or finished before Hands saved the result | Hands uses the original call identity to check the tool service. It follows work still in progress and retrieves completed results. It can safely retry a start only if the tool service guarantees that the same identity refers to the same operation. | **Allow time for verification.** A queryable tool may simply take longer to report its result. If the outcome is `UNKNOWN`, the external action may already have taken effect. Have an authorized operator verify it. |
| Hands stops after preparing a Sandbox call and before launching the tool | The replacement resumes the prepared operation in the original Sandbox. Concurrent launchers compete for one durable execution permit. | Keep the same execution ID. If the permit and outcome are both missing, inspect the original operation before retrying. |
| A Sandbox command lost its connection or log reading stopped partway through | Hands reconnects to the original Sandbox, checks the same command, and reads available output from the last saved position. The command may have continued while disconnected. Loss of the Sandbox or its execution record can leave the outcome unconfirmed. | **Follow the original call.** Logs may arrive late or show an explicit gap. If the outcome is `UNKNOWN`, provide the original execution ID for verification. |

A provider with idempotent Sandbox creation can reopen the resource identified by the original creation receipt. The local POSIX adapter atomically publishes the initialized workspace and its identity marker together. Once ready, a missing workspace requires reconciliation.

For example, a tool creates a support ticket and Hands restarts before saving the ticket number. If the external service can look up the ticket by the original call identity, Hands can recover its result. If lookup is unavailable and creation is not idempotent, issuing the command again could create a second ticket. An authorized operator should locate the original ticket and record the verified outcome against the original tool call.

## Tool results, subsequent inference, and completion

| Where execution stopped | Who resumes the work and how | What you see and what to do |
| --- | --- | --- |
| Hands saved the tool result but had yet to send it to MQ or record send confirmation | Hands sends the saved result again if needed. Brain recognizes a duplicate if MQ received the earlier send. | **Wait for the result.** The external operation may have finished while the tool still appears active. You can leave the tool call as it is. |
| MQ accepted the result, but Brain had yet to receive it or exited before saving it | MQ delivers or redelivers the original result. If the completion message arrives ahead of earlier output, Brain saves it and applies the messages in order once MQ delivers the rest. | **Wait.** Output or completion may appear late. If MQ exhausts its delivery retries, an operator must inspect the dead-lettered message and redeliver it if appropriate. |
| Brain saved a tool result but had yet to start the next inference | Once the required results are ready, the service schedules the original Turn. Brain adds the saved results to the model context. If that step already finished, the Brain taking over continues with the next inference. | **Wait for the next reply.** The tool result may already be visible. With parallel calls, completed results are kept while Brain waits for the remaining required tools. |
| The next round of inference was interrupted | Brain resumes with the tool results already in context. It can reuse a saved complete model reply or request the current round again if the reply was still unsaved. | **Wait.** Subsequent wording may change. Completed tools from the preceding round keep their results. |
| The final reply was generated, but the Turn still appears active | Brain uses the saved reply and progress to finish any remaining work, such as saving workspace updates, then records the final Turn status. | **Wait for the final status.** The answer may become visible before the Turn shows completion. |
| The Turn ended, but the client missed the completion notification | The service retains the committed final status and reply. The client can query the original Turn ID. With SSE, use `Last-Event-ID` to reconnect from the last event position processed. | **Query or reconnect.** If the event cursor expired, read a current snapshot for the same scope and resume from its position. |

## When a task keeps waiting

| What you see | What lets the Turn progress |
| --- | --- |
| A pending approval, a request for a manual result, or an explicit pause | Answer the original interaction by approving, declining, or supplying the requested result. If the response receipt is uncertain, retry the same action with its original request ID. An explicitly paused Turn requires a resume. Outstanding approvals and tools still apply afterward. |
| An approval response or follow-up instruction was accepted, but progress has yet to change | Accepted input is saved. Brain reads it at the next point where it can apply input, including after a restart. Once you have the receipt, keep watching the original Turn. |
| Cancellation was accepted, but the tool still appears active | The service delivers the cancellation to Hands. The external tool must confirm it stopped or report its actual outcome. Keep watching the original Turn and have an authorized operator verify any unresolved effect. |
| A native tool was interrupted while executing in Brain | If a trustworthy result exists, Brain reuses it. If the tool may have affected an external system and its result is missing, an authorized operator must verify the original call and supply the outcome. An ordinary approval cannot resolve this wait. |
| A model or service error triggered retries, or the Turn ended as `FAILED` | Retryable errors follow the deployment's backoff policy within the same Turn. If retries are exhausted or the error is permanent, the service settles outstanding tools. Once failure is final, submit a new Turn if you intend to run the task again. |
| A parent task is still waiting on a child | The service locates the existing child task by its original identity. A parent Turn waiting for the result continues when it becomes available. Check the original child or the deadline for that wait. |

## When a service or connection is unavailable

| Failure | Impact and action |
| --- | --- |
| A Brain or Hands instance exits | An available compatible instance takes over. If all instances for that work are offline, an operator must restore service. Takeover time depends on the remaining execution lease, queued work, and capacity. You can keep checking the original Turn. |
| MQ is unavailable or a message enters the dead-letter queue | When MQ recovers, the service resumes sends whose confirmation is still outstanding, and MQ continues delivering accepted messages. An operator must inspect dead-lettered messages and redeliver them if appropriate. Keep watching the original task. |
| The client disconnects, its wait times out, or Redis previews stop | Reconnect to the original Turn. Missed live fragments may be unavailable, but saved messages, tool output, and the final status remain queryable. If the deployment connects to Redis at startup, replacement instances may also have to wait for Redis to recover. |
| PostgreSQL or the configured object store is unavailable | Submission, queries, or execution may stall. Once storage recovers, the service continues from the last saved point. Recovery also requires the task's Agent definition, tool bindings, and necessary workspace data. Permanent loss of required data can make the original Turn unrecoverable. |

For an uncertain outcome, see [retries and reconciliation](/dev/en/docs/durable/core/retry).
