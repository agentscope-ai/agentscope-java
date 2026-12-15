---
title: "Sessions, Threads, Turns and Runs"
description: "Choose the scope for conversations, queues and independent work, and locate individual execution attempts."
zh_link: /v2.1.0-beta2/zh/docs/durable/core/execution-model
---

A support ticket can own a Session. Submit a Turn to the same Thread when support and finance add requirements to one conversation. Create a separate Thread for work needing independent context and a queue of its own. Persist the Turn ID in the application. Use Run and Step IDs to diagnose an individual model or tool attempt.

## Task and execution identities

| Object | Scope and purpose | Which ID to keep |
| --- | --- | --- |
| Session | A business conversation within a namespace, with a main Thread and a public timeline. | Use a ticket or conversation ID as sessionId so clients can reopen the conversation. |
| Thread | One pinned Agent definition, continuing context and a FIFO queue. Different Threads in one Session can run concurrently. | Use main for the primary conversation and a separate threadId for independent work or a child agent. |
| Turn | One durably admitted task. It may span multiple rounds and recoveries. | Save turnId for observation, approval and cancellation. If the receipt is lost, resubmit the original requestId and input on the same Thread. |
| Run | One actual Agent invocation. Another Run can continue the same Turn after takeover. | Use runId to inspect an invocation or its model usage. |
| Step | A step within one Run, associated with model requests, tool calls or result application. | Use runId and stepId together to locate a particular interruption. |

Recovery preserves Session, Thread and Turn identity. A replacement invocation creates
a new Run and new Steps; it does not create another user task. Most applications use
the Session's primary Thread. Create additional Threads for independent contexts or
durable child Agents, not for every retry or reconnect.

## Run independent work in another Thread

```java
var research = conversation.createThread("research", "assistant");
research.submit("research-1", "Find related incidents");
// A later request reuses that Agent's context.
conversation.getThread("research").submit("research-2", "Compare their mitigations");
```

Different Threads can execute concurrently within the host's capacity. Their histories,
checkpoints and queues are independent. Session event visibility does not copy one
Thread's conversation into another Agent's context. Use [durable delegation](/v2.1.0-beta2/en/docs/durable/super-agent/orchestration)
when the parent Agent must wait for a child's result. Shared files, credentials and
Sandboxes need explicit configuration and access control; Thread isolation does not
serialize writes to shared resources. Close a Thread or Session after its tasks settle;
closure rejects unfinished work and does not implicitly cancel it.

## Unified user API

`DurableRuntime` is the thread-safe assembly, lifecycle and business entry point.
Session/Turn handles retain identity only and can be rehydrated by any application
instance. The backend holds authoritative state; queries never start an Agent.

| Object | Operations |
| --- | --- |
| Runtime | `createSession(key, definition)`, `getSession(key)`, `listSessions(namespace, cursor, limit)`, `capabilities()` |
| Session | `submit/call`, `getTurn/listTurns/history`, `snapshot()`, `close()` default to or aggregate the primary Thread as appropriate; `mainThread()`, `createThread(id, definition)`, `getThread(id)`, `listThreads(cursor, limit)` expose explicit Threads |
| Thread | `submit(requestId, Input)`, `getTurn(turnId)`, `listTurns(cursor, limit)`, `history(cursor, limit)`, `view()`, `close()` |
| Turn | `status()`, `result()`, `await(timeout)`, `steer`, `inject`, `withdraw`, `cancel`, `pendingInteractions`, `respond`, `pause`, `resume` |
| Session / Thread / Turn | `listEvents(cursor, limit)`, `streamEvents(options)`, `subscribeEvents(options, listener)`; Thread and Turn filters use the Thread sequence |
| Thread | `checkpoints(after, limit)`, `restore(position, expectedPosition, requestId)`, `fork(position, targetThreadKey, requestId)`, `forkSession(position, targetSessionKey, requestId)` |

## Inspect Runs and Steps

DurableTurn represents a persistent logical task. Native AgentRun is one in-process
invocation sharing runId with Durable's RunView; StepView records its steps. Recovery
retains turnId and creates a new Run/Step. Query history through `turn.listRuns(cursor, limit)`,
`turn.getRun(runId)`, `turn.listSteps(runId, cursor, limit)` and `turn.getStep(runId, stepId)`;
queries never start an Agent.
