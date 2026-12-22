---
title: "Tool execution and result application"
description: "Distinguish tool calls, dispatch, external outcomes, and context updates. Follow phased tools, approvals, and recovery of uncertain results."
zh_link: /dev/zh/docs/durable/internals/tool-recovery
---

A tool reports `SUCCEEDED`. Why is the Turn still waiting? After a restart should the runtime invoke the tool again, query the original job, or use an existing result? These decisions depend on three distinct events. **The model requests a call, the executor establishes its outcome, and the Agent applies the result.**

## Identities of a tool call

Suppose one model response requests an order lookup and a refund. Each has its own `callId`. After permission checks, Harness can run a call directly or delegate it to a client, an independent executor, or a phased tool.

| Identifier | Scope | Use after takeover |
| --- | --- | --- |
| `callId` | Tool call requested by the model | Match a result to its request. Native tools also have this ID |
| `interactionId` | Pending approval, manual result, or other interaction | Locate the outstanding interaction. Preserve the response's `requestId` when retrying it |
| `executionId` | Operation routed to an executor | Derived from the Thread, Turn, and call identity. A different Run can query the original execution |
| `handle` | Job handle returned by the execution service | Query or cancel a job that the service has accepted |
| Business operation ID | External identity such as a refund reference | Deduplicate an operation that may be requested from different Turns |

A native tool may have no `executionId`. A phased tool may create several child operations, each with its own execution identity. A tool name alone cannot establish that two records describe the same call.

## How a result reaches the model

The diagram shows the main commit boundaries for a call routed to an external executor. The Agent column can span several instances.

```mermaid
sequenceDiagram
    participant A as Agent
    participant D as Durable backend
    participant E as Executor or Hands
    A->>D: Save intent and recovery position
    D-->>A: Committed
    A->>E: Dispatch by executionId
    E->>D: Deliver terminal result via transport
    Note over D: SUCCEEDED, applied = false
    D-->>A: Reschedule Turn and read result
    A->>D: Save native state with result
    Note over D: applied = true
    A->>A: Continue inference
```

**Saved but still unapplied.** If a process exits between the two result commits, its replacement can use the existing result without running the tool again. The adapter constructs a result message for the original `callId`. It records application when native state includes the matching, non-suspended result. `origin` points to the initiating Step. `appliedAt` can point to a Step in another Run.

**Other calls still pending.** Calls in one batch can complete in any order. Results need to reach their corresponding calls. Other approvals or unresolved operations can still block the next inference round. A successful tool alone cannot establish that the whole Turn succeeded.

## When the dispatch receipt is lost

### Tools running inside Harness

A native `tool/dispatch` event records dispatch. Without a conclusive `action/end`, the tool may have just started or already changed an external system. The default replay policy `NEVER` prevents blind repetition. Choose `SAFE` explicitly only for operations that can safely run again. When the outcome is unclear, investigate the original call and have an authorized host submit the verified result.

### Operations routed to an Executor

The execution side records a dispatch attempt before it crosses the external call boundary. A crash can occur between those actions. An attempt therefore means the operation **may have run**. `ExecutionRecovery` considers the executor's declared capabilities and any original handle.

| Known facts | Next action |
| --- | --- |
| Start never attempted | Normally start the original operation. Effective cancellation can end an unstarted operation directly |
| Terminal result available | Reuse it and continue delivery or application |
| Attempted with a handle or support for query by execution ID | Resume prepared work or query the original operation first. With a handle, a single `NOT_FOUND` cannot justify starting another job |
| No handle and lookup finds nothing or is unsupported | Start again with the same identity only when the executor guarantees `idempotentStart`. Otherwise retain `UNKNOWN` |
| Cancellation requested | Check for a terminal result first where possible, then cancel according to executor capability. A missing cancellation receipt requires verification |

`UNKNOWN` means evidence is insufficient to decide the outcome. Reliable queries, idempotent start, and cancellation reduce the need for manual intervention. See [Tool execution and result delivery](/dev/en/docs/durable/features/interruption-recovery#tool-execution-and-result-delivery) for verification APIs.

### Observe a job after Hands replacement

The Hands ledger counts `UNKNOWN` observations per execution, including identical responses and observations from replacement Workers. By default, automatic checks pause after eight consecutive recorded observations. An authorized operator can reconcile the original execution with evidence. The first cancellation resets the counter for subsequent checks.

With `SandboxBindings`, Workers must share the execution ledger and binding records and have access to the same physical Sandbox. A replacement uses `SandboxClient.resume`, verifies the resource identity and workspace marker, and queries the job using the original handle. Read retained output by byte offset with `output(request, offset)`. Live previews can be lost.

The example uses `LocalSandboxClient` to run local processes. Copying the directory cannot migrate a running process. For remote deployments, verify provider reconnection, command survival, keepalive, and deletion policies. If the instance or operation journal is lost, verify the external outcome before repeating any side effects.

## How phased tools save progress

In the [refund example](/dev/en/docs/durable/features/tool-execution#define-a-resumable-tool), `defineTask` defines phase handlers. `defineTool` binds them to a tool schema and allowed child operations. `ToolPhaseRunner` advances phases under the original tool call. Each phase belongs to the same Turn without a separate workflow.

| Phase and decision | Committed next action | Recovery |
| --- | --- | --- |
| `start` returns `call("submitted", ...)` | Save the next phase, refund ID, and intent to submit to the bank | Check the child operation, then supply `ctx.execution()` to `submitted` |
| `submitted` returns `await("verify", ...)` | Record child result consumption, business state `WAITING_BANK`, signal key, and deadline | Wait for receipt or deadline. Leave the accepted bank submission intact |
| `verify` receives a receipt | Validate ID and status, write the business outcome, and return `complete` or `fail` | If the final tool response is committed, pass it directly to the Agent |
| `verify` times out without a receipt | Request a separate lookup and move to `report` | Check the original refund. A timeout alone does not establish failure |

Three rules matter when writing a handler.

1. **The phase selects the next entry point.** The initial phase is `start`. Use `next` for a direct transition. Developers define `phase`, while `status` reports progress observed by the framework. A tool's `fail` still returns an error result for the Agent to consider.
2. **Use stable, distinct child slots.** The framework derives child call IDs from the parent `callId` and `slot`. Use separate slots for `submit` and `query`. For repeated queries, allocate a fresh slot per new operation and store the sequence number in the phase checkpoint.
3. **A phase advances only on commit.** `ctx.write`, signal consumption, application of a child result, and the next phase take effect together. An exit before commit can reenter the handler. Delegate external writes to verifiable child operations to keep irreversible effects out of the handler.

A matching signal may arrive before the wait is registered. If a signal and deadline are both ready, the handler gets the signal first. `ctx.timedOut()` becomes true only after the deadline with no match. Keep compatible definitions during rollout. The framework validates schema, task name, version, and child bindings. Bump the version for incompatible handler code.

## Approvals and hooks during recovery

A tool policy hook can narrow a decision, edit arguments, or require confirmation. An allow decision still leaves Harness permission checks in force. Recovery can reuse recorded policy decisions and normalized results. A hook version mismatch prevents the adapter from silently applying changed logic. Hooks interrupted before commit may run again, so avoid effects that cannot be safely repeated.

An approval covers a specific interaction and call arguments. Acceptance of `respond` saves that decision. Check actual execution and business outcome separately. Send manual tool results with `respondTool` and bank callbacks to the waiting phase with `signal`.

## Locate a blocker in the task graph

```java
var graph = turn.taskGraph();
for (var tool : graph.tools()) {
    System.out.printf("%s parent=%s phase=%s status=%s applied=%s wait=%s%n",
            tool.callId(), tool.parentCallId(), tool.phase(), tool.status(),
            tool.applied(), tool.waiting());
}
System.out.println(graph.blockers());
```

The graph shows committed records for one Turn. `parentCallId` links a phased tool to child operations. `child` can reference a delegated Turn. A regular tool can have a null `phase`. Inspect `turn.getToolCall(callId)` or `turn.getToolExecution(executionId)` for origin, result application, and executor capabilities. The graph keeps a tool's private checkpoint contents hidden.
