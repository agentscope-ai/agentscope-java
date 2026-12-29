---
title: "Router and durable subagents"
description: "Design a router, choose a joined or detached delegation and retain parent and child identities."
zh_link: /v2.1.0-beta2/zh/docs/durable/super-agent/orchestration
---

A Super Agent is an application pattern. Users interact with one router, which delegates work requiring separate context, permissions or execution time to named workers. Each worker agent has its own Thread and Turn. Hands is the tool-execution role. A worker agent can itself use a Hands tool.

| What the parent needs | Choose | User-visible behavior |
| --- | --- | --- |
| A child result before it can answer | Joined durable delegation | The parent Turn waits for the mapped child. Either side can recover and the result returns to the original parent call. |
| An immediate reply with follow-up later | Declare `SubagentDeclaration.async(...)` and let the router use `start_job` | The parent Turn can end while the job runs. Users can add instructions to the parent Thread. Completion can wake an idle parent. |
| An existing remote Agent service | A remote subagent adapter and persistent record store | The local job retains the remote identity for reconnection, queries and pending interactions. |

Start with [declaring background workers](/v2.1.0-beta2/en/docs/durable/super-agent/jobs) or [connecting a remote worker](/v2.1.0-beta2/en/docs/durable/super-agent/remote-workers). The [support ticket walkthrough](/v2.1.0-beta2/en/docs/durable/examples/support-ticket) shows a complete application.

## Durable child delegation

Use delegation for child work that must survive restarts, be observed independently
or accept follow-ups in a continuing context. Ordinary Core/Harness subagent calls do
not automatically create Durable child Threads. Route the declared tool to
`DelegationExecutor` to obtain persistent child scheduling and result handoff.

`DelegationExecutor` defaults to an isolated child Thread in the same Session, derived from the parent's
executionId. To reuse a child Agent's context across tasks, explicitly select its Thread in the resolver;
the ThreadBinding must match:

```java
var children = new DelegationExecutor(backend, request ->
        new DelegationTarget(
                new ThreadSpec(
                        new ThreadKey(request.session(), "research"),
                        new ThreadBinding("research", "v1", AgentScopeCheckpointCodec.STATE_VERSION)),
                DurableJson.value("research request")));
```

Register this Executor with Runtime and route the parent's delegation tool to it; register the child Agent
as an ordinary Harness. Thread creation, child Turn admission and the mapping share one Backend transaction.
Retries and replacement hosts read the frozen mapping without resolving another target or admitting a second
task. `TurnView.parent` records the parent's Thread/Turn/executionId and original Run/Step. The parent's tool
projection `data.child` and internal `ToolExecution.delegation` identify the corresponding child Thread/Turn.

Pausing a parent does not pause its child. Cancellation affects only the mapped child Turn, preserving other
tasks in a reused Thread. Cancellation before admission stores a tombstone; a later start cannot create work.
The transaction rejects cross-Session targets, the parent Thread itself and Thread dependency cycles formed
by unfinished delegations. `turn.delegated`, `tool.delegated` and `tool.delegation.cancel_requested` are common
public events. The child commits a terminal outcome and its outbox record together. A later parent-only
transaction deduplicates the result by child Turn ID and persists it in the parent's inbox. The child
outbox is acknowledged after the parent transaction commits. RocketMQ sends a notification to the parent
Thread's LiteTopic. Repair reads the durable outbox if the notification was lost. The embedded backend
uses local notifications and repairs the same outbox after a restart.
