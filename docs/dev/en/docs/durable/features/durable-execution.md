---
title: "Durable execution"
description: "Follow the same Turn as a client disconnects, an agent process exits, or a tool runs independently."
zh_link: /dev/zh/docs/durable/features/durable-execution
---

When `submit` returns successfully, Durable has saved the request as a **Turn**. At each recovery point, Durable saves progress, wait conditions or tool results to the backend. The user can go offline, another instance can take over, and long-running tools can finish in a separate environment. The same `turnId` identifies the task throughout.

Every integration supports takeover of the original Turn. This page uses `AgentScopeAdapter`. See the [framework comparison](/dev/en/docs/durable/index#framework-adapters) for the intermediate results other adapters can reuse.

For example, a user asks an agent to run regression tests and analyze the failures. The tests take half an hour. During that time the user closes the page and the service rolls out a new version.

| Turn status | What happens |
| --- | --- |
| `RUNNING` | The user submits the request and closes the page. Instance A continues reasoning and decides to run the tests. |
| `WAITING` | The sandbox runs the tests independently. A releases the lease and shuts down during the rollout. |
| `RUNNING` | The results are saved. Instance B picks up the same Turn and analyzes the failures while the user is still offline. |
| `SUCCEEDED` | B saves the final reply. The user reopens the page to read the test results and analysis. |

## Work continues after a client disconnects

Closing the page, losing an SSE connection or reaching an `await(timeout)` deadline ends only that subscription or wait. The agent can keep reasoning and independent tools can keep running. To stop the task, the application must explicitly request cancellation.

Save the `SessionKey`, Thread ID and Turn ID so the user can open the task on another device. The page can load a snapshot and follow subsequent changes through [Session events](/dev/en/docs/durable/features/session-events). If the task has finished, the user can read the saved reply. If it is waiting for approval, an authorized user can answer the original request. Live preview fragments missed during the disconnect may be unavailable.

If the connection drops before the application receives the Turn ID, retry with the same request ID and input on the same Thread to retrieve the accepted Turn.

## Another instance can take over automatically

In the example, A has already released the Turn while waiting for the tests. If A crashes during reasoning, a **lease** determines when B can take over. The backend grants this time-limited right to an execution host. Only the current lease holder can commit agent progress.

1. **The original instance releases its lease or the lease expires.** A renews the lease during execution. During a rolling update, the application can call `runtime.drain(timeout)` to stop taking new work and let the current invocation release its lease at the next recoverable point. If A crashes, renewals stop and other instances must wait for the lease to expire.
2. **Another instance claims ready work.** Each execution host calls `runtime.start()` once at startup. The scheduler then discovers Turns that can advance. Without a message queue, the runtime scans the backend for ready work. With RocketMQ, the scheduler sends dispatch messages. Even if several instances discover the same Turn, only one can acquire the new lease. The backend rejects updates from A that use the old lease.
3. **The new instance continues from committed progress.** Once B has the lease, the adapter rebuilds the agent’s context from the original Thread’s journal and [checkpoint](/dev/en/docs/durable/internals/checkpoints). If A saved a complete model response, B can process the tool calls in it. If A exited partway through a direct model response, B may need to repeat that model call.

**An existing replica or a newly started instance can take over.** It must connect to the same durable backend, support the agent name, definition version and state version bound to the Thread, and have access to the required workspace, tools and data. If all execution hosts are offline, users can still check committed progress through an available API service. The next agent step waits for a compatible instance with spare capacity.

Automatic takeover requires no new user message. Pending approvals and tool results still have to arrive. Only an explicitly paused Turn (`PAUSED`) needs a call to `turn.resume(...)`. See [Interruptions and recovery](/dev/en/docs/durable/features/interruption-recovery) for retry limits and failure handling.

## Independent tools return results to the original Turn

**The Turn can be `WAITING` while the tests are `RUNNING` in the sandbox.** Before dispatch, the runtime records the tool call, external execution ID (`executionId`) and the agent’s recovery point. While the sandbox runs the tests, A can end the current agent invocation and take other work or shut down.

When the tests finish, the executor can send the result back, or the runtime can look it up by execution ID if the executor supports queries. Durable records the result against the original tool call. Once all required results arrive, the scheduler makes the same Turn ready again. B adds the test results to the agent’s context and continues the analysis.

**Once the full result is saved, the agent can read it without reconnecting to the sandbox.** If the result only contains a reference to a test report, retain the referenced file as well.

Before the result has been saved, recovery depends on the [tool execution environment](/dev/en/docs/durable/features/tool-execution).

| Execution environment | What survives an interruption |
| --- | --- |
| Independent sandbox or remote service | If the original environment and records are accessible, the executor can reconnect to a running job or retrieve the result of a completed job. |
| Ordinary function in the agent process | The function stops with the process. The Turn and committed progress survive, but the function’s in-memory progress is lost. Retry only operations known to be safe to replay. |
| Original environment or execution records lost | If the external effect cannot be confirmed, the execution may be `UNKNOWN`. Verify the original operation by execution ID before considering another attempt. |

## Inspect progress and execution history

Look up the original Turn using the identifiers saved at submission. These read-only calls neither trigger takeover nor start the agent.

```java
var session = runtime.getSession(sessionKey);
var turn = session.getThread(threadId).getTurn(turnId);
var progress = turn.progress();
System.out.println(progress.turn().status());
System.out.println(progress.blockers());
```

`progress.blockers()` shows what the Turn is waiting for. Use `turn.taskGraph()` to see how model calls, tool executions and child tasks relate to each other.

**The Session, Thread and Turn IDs stay the same** across a takeover. With `AgentScopeAdapter`, invoking the agent again creates a new Run, and subsequent steps receive new Step IDs. Use `turn.listRuns(null, 100)` and `turn.listSteps(runId, null, 100)` to inspect execution history before and after takeover.

<Accordion title="Can other requests run while a tool is still working?">

Each Thread processes Turns in order. When the first Turn waits, later requests stay queued. Independent work can run in parallel on another Thread. This example uses the agent definition registered in the [quick start](/dev/en/docs/durable/quickstart).

```java
var research = session.createThread("research", "quickstart-demo");
research.submit("research-1", "Find related incidents");
```

Each Thread has its own context, checkpoints and queue. Applications still need to authorize access and coordinate concurrent writes to shared files or sandboxes. Use [child delegation](/dev/en/docs/durable/applications/super-agent) when the parent agent needs to wait for a child’s result.

</Accordion>

<Accordion title="What data must survive a local restart or a change of host?">

The [quick start](/dev/en/docs/durable/quickstart) uses `LocalBackend` to store records in SQLite. Reopen the same directory after a restart and retain its object files. Multiple instances can use a [shared PostgreSQL backend](/dev/en/docs/durable/deployment/in-process#deploy-multiple-replicas). Automatic takeover works without a message queue.

With `AgentScopeAdapter.forHarness`, the factory returns a fresh `HarnessAgent.Builder` and the adapter attaches the original Thread’s journal. For a Durable workspace, the checkpoint stores the resource version used by this Turn. Replacement instances still need access to external workspaces, object stores and sandboxes.

Submit asynchronous input through the Durable Thread and route external tools and background delegations through Durable executors. This lets a replacement instance receive the results for the original Turn. In this mode, Harness skips its local file inbox and local background tool registry.

</Accordion>
