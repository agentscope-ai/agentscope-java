---
title: "Brain and Hands across instances"
description: "Trace two rounds of inference and an independent tool execution within one Turn. Learn what must be shared and when separate deployment helps."
zh_link: /dev/zh/docs/durable/internals/brain-and-hands
---

With Durable, several application replicas can take turns advancing one Turn. **An instance can take over whenever it can retrieve all state required for the next action.** This also works when all tools run inside the application process.

When tools need isolated permissions, access to specific networks, or separate scaling, you can split the deployment. **Brain** runs `DurableRuntime` and the Agent adapter to drive inference. **Hands** is a Worker that accepts and executes selected tools. Other tools can stay where they are.

## How one Turn can span three Brain instances

The first inference round of Turn `T1` proposes tool call `C1`, which requires approval. After confirmation, an independent environment runs the tool. The second round uses the result to answer the user. In this example, each Run begins after a new claim on `T1`. A single instance could also acquire all three claims.

```mermaid
sequenceDiagram
    participant B as Brain pool
    participant D as Shared backend
    participant H as Hands
    Note over B: Instance A · Run 1
    B->>D: Save C1 and approval after inference
    Note over D: Any API host records approval
    Note over B: Instance B · Run 2
    B->>D: Recover C1 and commit intent
    B->>H: Dispatch by execution identity
    Note over H: Execute independently
    H-->>D: Save result via transport
    Note over B: Instance C · Run 3
    D-->>B: Read the result of C1
    B->>D: End T1 after the second inference
```

- **A exits while waiting for approval.** The interaction, arguments, and native state are committed. When the user approves from another device, the application calls `respond` with the original `interactionId`. No call stack on A needs to survive the wait.
- **B goes offline after dispatch.** Hands stores and executes the job by `executionId`. The Brain-side result consumer can run separately from B and write updates to the shared backend. If the dispatch receipt is missing, [verify the original operation](/dev/en/docs/durable/internals/tool-recovery) first.
- **C continues inference.** C reads the original Thread journal and supplies the result to `C1`. The second model request includes the call and its result. The user still sees one task in the same Session.

This example has one Turn, two inference rounds, and three Agent invocations. Hands executes a tool operation. A claim used only to check a result can finish without starting a Run. Normal waits release execution rights. An abrupt exit with an active lease requires [expiry and a new claim](/dev/en/docs/durable/internals/turn-scheduling). Recovery works at committed boundaries. A partially generated reply or a running Java stack cannot migrate between hosts.

## What a stateless Brain needs to share

During execution a Brain holds an Agent, lease renewal tasks, connections, and caches in memory. To check whether a process is replaceable, ask what another replica could still access after removing that process and its local disk.

| Required material | How a replacement obtains it | Effect if unavailable |
| --- | --- | --- |
| Thread binding, queue head, native state, tool records, and business keys | Connect all Brain replicas to the same backend and object storage | The task cannot be found or the context cannot be rebuilt |
| Compatible Agent factory, tools, and hooks | Register matching definitions and versions on execution replicas | No matching executor, or recovery fails version checks |
| Workspace files, sandboxes, and external resources | Reopen using the saved version, reference, or environment binding with appropriate access | The restored message contains a path that later tools cannot read |
| Hands acceptance and result records | Share a persistent ledger within each Worker pool and reconnect to the job by handle | External effects may require manual verification |

Brain and Hands may share PostgreSQL or use separate databases connected through the tool channel. They own Turn progress and job progress independently. **Expiry of a Brain lease does not invalidate a Hands job.** If every Brain stops, an accepted job can still finish. Resuming the Turn requires a compatible running instance.

## Recover an SSE connection on another instance

`SseHandsWorker` opens the command stream at a configured endpoint, writes commands to its execution ledger, then posts receipts and execution events over HTTP. **Reconnection uses the same endpoint.** Route it through a service that removes unhealthy replicas. Share the mailbox and Session backend across receiving replicas.

| Failure | Conditions for takeover |
| --- | --- |
| Brain exits | Hands reconnects after stream loss or an idle timeout. The new connection can reach another replica. The Turn lease expires independently, allowing another Brain to take over from committed progress |
| Hands exits before the receipt | After the delivery lease expires, another connection can receive the same command. The ledger deduplicates by execution identity |
| Hands exits after the receipt | Another Worker recovers the operation or republishes pending events from the shared execution ledger. Sharing only the Brain database cannot recover acknowledged operations |

A fixed host address will keep retrying that host. Separate local directories also prevent a replacement Worker from reading the original ledger. Resuming an external job depends on the [tool execution environment](/dev/en/docs/durable/internals/tool-recovery).

## Choose deployment boundaries

| Deployment | Useful for | Trade-off |
| --- | --- | --- |
| Single process with a local directory | Development, desktop use, and restarts on one host | Depends on the original directory. Another machine cannot take over directly |
| Application replicas with a shared backend | Rolling updates and failover with short tools that share application permissions | Local tools use host resources and may be interrupted by process exit |
| Separate Hands over SSE/HTTP | Workers can initiate a private connection and you want fewer infrastructure dependencies | Manage long-lived connections, delivery leases, receipts, and reconnects |
| Separate Hands over RocketMQ | Burst buffering, multiple Worker pools, and independent scaling | Operate Broker, Proxy, and consumer groups. Monitor backlog, retries, and dead letters |

Choose tool placement based on lifecycle, then independently select [Turn scheduling](/dev/en/docs/durable/internals/turn-scheduling). RocketMQ tool transport can coexist with Brain scanning the database for Turns. The client's [Session event stream](/dev/en/docs/durable/features/session-events) is independent of both choices.

## Verify a handoff

```java
for (var run : turn.listRuns(null, 20).items()) {
    System.out.printf("run=%s previous=%s owner=%s epoch=%d status=%s%n",
            run.runId(), run.previousRunId(), run.owner(), run.epoch(), run.status());
}
```

For example, when A saves an approval wait, Run 1 can be `STOPPED` while the Turn remains `WAITING`. If B takes over and finishes the work, Run 2 is `COMPLETED` and the original Turn becomes `SUCCEEDED`. Read `turn.status()` to determine whether the user task has ended.

Follow `previousRunId` and compare the tool origin and application Steps in `turn.taskGraph()`. The `owner` includes a unique claim ID that changes even when the same instance claims again. Correlate Turn and Run IDs with instance logs to identify the hosts. For a planned shutdown, call `runtime.drain(timeout)` and check its return value. Closing the runtime stops local work and preserves durable tasks.

- [Deploy application replicas](/dev/en/docs/durable/deployment/in-process)
- [Set up separate Hands and verify handoff](/dev/en/docs/durable/deployment/brain-and-hands)
- [Understand RocketMQ and LiteTopic routing](/dev/en/docs/durable/internals/rocketmq-routing)
