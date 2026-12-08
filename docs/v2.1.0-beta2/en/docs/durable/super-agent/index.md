---
title: "Super Agent"
sidebarTitle: "Overview"
description: "One router that users talk to, and worker agents that it delegates to. What the pattern is, which Durable parts it is built from, and how a delegated job moves between them."
zh_link: /v2.1.0-beta2/zh/docs/durable/super-agent/index
---

A Super Agent is an application pattern, not a class. Users talk to one agent, the router. The router hands work that needs its own context, permissions or time to named worker agents, and it stays available while they work. This page explains what the pattern consists of. The [support ticket walkthrough](/v2.1.0-beta2/en/docs/durable/examples/support-ticket) runs it.

New to Super Agent? [Build your first Super Agent](/v2.1.0-beta2/en/docs/durable/super-agent/tutorial) builds one Router and two Workers step by step with a real model.

## The parts

Every part of the pattern is one of the Durable objects described in [How Durable fits together](/v2.1.0-beta2/en/docs/durable/concepts). Nothing new is stored.

```mermaid
flowchart TB
    User["Users and business systems"] -->|"submit"| Main
    subgraph Session["Session: one ticket"]
        Main["Thread main<br/>router agent"]
        W1["Thread child-…<br/>worker: reproduce"]
        W2["Thread child-…<br/>worker: compatibility"]
        W3["Thread child-…<br/>worker: fix"]
        Main -->|"start_job"| W1
        Main -->|"start_job"| W2
        Main -->|"start_job"| W3
        W1 -.->|"completion notice"| Main
        W2 -.->|"completion notice"| Main
        W3 -.->|"completion notice"| Main
    end
```

| Part of the pattern | Durable object | Consequence |
| --- | --- | --- |
| The router | The agent definition of the Session's main Thread | Users submit Turns to it as to any other agent. It answers, delegates, and answers again |
| A worker | A subagent declared on the router's definition, with its own model, tools and workspace | Each worker has its own instructions and permissions. A reviewer can be read-only |
| A job | A child Thread in the same Session and a Turn on it. The job ID is the execution ID of the `start_job` call that created it | A job has a state, a history and events of its own, and it is recovered like any other Turn |
| Delegating | The tool `start_job`. Creating the child Thread, accepting its Turn and recording which parent call it belongs to happen in one transaction | A parent that is retried or taken over finds the job it started. It cannot start a second one for the same call |
| Getting the result | The child's final state is delivered to the parent Thread as a completion notice. The router reads the full output with `get_job` | The result reaches the router even if neither was running when the child finished |
| Waking the router | When a notice arrives and the router's queue is empty, the runtime can start a background Turn on the parent Thread | The router reacts to finished work without a user message |

The router does not hold its workers in memory, and the workers do not call back into the router's process. Both sides only read and write the Backend, which is why a job continues when the process that delegated it is gone.

## One job from delegation to result

```mermaid
sequenceDiagram
    participant U as User
    participant R as Router (Thread main)
    participant B as Backend
    participant W as Worker (child Thread)
    U->>R: Turn 1: investigate the export
    R->>B: start_job(agent, task)
    B-->>R: receipt: jobId, status ACCEPTED
    R-->>U: Turn 1 ends: investigation started
    U->>R: Turn 2: another question
    R-->>U: Turn 2 ends: answer
    Note over W: a Brain claims the child Turn
    W->>B: child Turn SUCCEEDED, result in its outbox
    B->>R: completion notice in the parent inbox
    Note over R: queue empty, wakeup allowed:<br/>a background Turn starts
    R->>B: get_job(jobId)
    B-->>R: full output
    R-->>U: Turn 3 (background): result
```

Three points in this sequence are worth knowing before you design a router.

**The receipt is not the result.** `start_job` returns as soon as the job is recorded. The router's Turn can end, and the user can keep talking to it. The alternative, `await_job`, keeps the parent Turn waiting for the child up to a deadline, and the queue behind that Turn waits with it.

**A notice is delivered once per child Turn, and the router decides what to do with it.** With wakeups enabled, the router processes the notice in its next reasoning step, or in a background Turn when nothing is queued. A user Turn that is already queued goes first. With wakeups disabled, the notice waits until the next user Turn.

**Stopping the parent does not stop the job.** Cancelling the router's Turn, or a wait that times out, leaves the job running. Stop a job with `cancel_job`. Pausing the parent does not pause its children either.

## Joined or detached

| The router needs | Use | The parent Turn | Page |
| --- | --- | --- | --- |
| The child's result before it can answer at all | Joined delegation | Waits for the child. Both can be recovered, and the result returns to the original call | [Router and durable subagents](/v2.1.0-beta2/en/docs/durable/super-agent/orchestration) |
| To answer now and follow up later | Detached jobs with `start_job` | Ends. Later Turns read the job, and a completion can wake the router | [Job tools](/v2.1.0-beta2/en/docs/durable/super-agent/jobs) |
| A worker that is an existing remote agent service | A remote subagent adapter | Same as a detached job. The local job keeps the remote identity for reconnection | [Remote workers](/v2.1.0-beta2/en/docs/durable/super-agent/remote-workers) |

## Declare a router

Workers are declared on the router's definition, and the definition is registered once. The factories return a fresh builder for every execution.

```java
Supplier<HarnessAgent.Builder> fixFactory = () -> HarnessAgent.builder()
        .name("csv-fix").model(codingModel);
var fix = SubagentDeclaration.async("csv-fix", "Repair CSV exports and report the PR", fixFactory);

Supplier<HarnessAgent.Builder> routerFactory = () -> HarnessAgent.builder()
        .name("orders-router").model(routerModel);
var router = HarnessAgent.definition("orders-router", "v1", routerFactory)
        .subagents(List.of(fix));

var runtime = DurableRuntime.builder().backend(backend)
        .harness(AgentScopeAdapter.forHarness(router)).build();
runtime.start();
```

Registering the definition installs six tools on the router: `start_job`, `get_job`, `list_jobs`, `await_job`, `update_job` and `cancel_job`. Under Durable these replace the local subagent tools of a plain `HarnessAgent`, whose background tasks live in the process that started them. [Job tools](/v2.1.0-beta2/en/docs/durable/super-agent/jobs) describes each tool, the wakeup switch and what a worker inherits from its parent.

## Related pages

- [Example: follow a support ticket](/v2.1.0-beta2/en/docs/durable/examples/support-ticket) runs a router and four workers across two processes.
- [Subagent](/v2.1.0-beta2/en/docs/harness/subagent#after-a-restart-three-different-guarantees) compares local background tasks with Durable jobs.
- [Interruptions and recovery](/v2.1.0-beta2/en/docs/durable/recovery) covers a parent or child that stops in the middle.
