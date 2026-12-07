---
title: "Background jobs and wakeups"
description: "Declare workers so a router can query, steer, wait for and cancel independent jobs."
zh_link: /dev/zh/docs/durable/super-agent/jobs
---

Use a detached job when the router should remain responsive while a worker runs. `start_job` returns an admission receipt, allowing the router to end its current Turn. Subsequent Turns on the originating parent Thread can look up the same job.

## Detached jobs

Declare the workers on a static root definition and register the root once. The factories below return a fresh Harness builder for each execution. Configure the model, tools and workspace on that builder.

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
var ticketNo = "CS-0317";
var ticket = runtime.createSession(new SessionKey("customer-service", ticketNo), "orders-router");
ticket.submit("support:ticket-created:" + ticketNo, "Fix the missing order in the CSV export.");
```

Each worker inherits the root definition version. The runtime installs the six Job tools and their executor, then pins the selected worker and state format when admitting a Job. A replacement host needs the same definition version to resume it. Keep the old root version available for outstanding Jobs when deploying a new version.

A worker receives its task and the applicable permission restrictions. Set `.includeParentContext(true)` on its declaration to include a bounded excerpt of the parent conversation. Declarative workers default to requesting an idle-parent wakeup. Use `.wakeOnCompletion(false)` to change the default for one worker. An explicit `wake_on_completion` on the tool call overrides that default. The host can disable automatic parent Turns for new Jobs with `DurableRuntime.builder().allowCompletionWakeups(false)`. Each Job saves its effective policy at admission. Completion notices still reach the parent inbox.

Hosts that supply their own schemas and child input can register `DelegatedJobExecutor` directly.
The start target uses `DelegationExecutor.childThread(request)` as its Thread key.

| Tool | Input and result |
| --- | --- |
| `start_job` | `agent`, `task`, and optional `wake_on_completion`. Returns a committed receipt with `jobId`, `child` and `status: ACCEPTED`. |
| `get_job` | `jobId` and optional `turnId`. Reads the latest admitted Turn by default. Includes available output, error, wait condition and interaction IDs. Submit a confirmation through the child's Turn. |
| `list_jobs` | Optional `status`, `cursor` and `limit`. Lists summaries owned by the parent Thread. A filtered page can be empty while its cursor still leads to more entries. |
| `cancel_job` | `jobId` and optional `turnId`. Defaults to the Job Turn at the head of the child queue, or its latest Turn if there is no such head. The receipt confirms admission of the command. |
| `update_job` | `jobId`, `message` and `mode`. `STEER` guides the active child Turn. `INTERRUPT` atomically requests cancellation and admits a replacement. Both require `turnId`. `ENQUEUE` appends a follow-up. |
| `await_job` | `jobId` and a positive `timeoutMillis`. Waits for the child Turn selected when the wait is registered or reports expiry. |

The Job ID remains valid for later Turns on the originating Thread, including after a follow-up
is enqueued. Each child Turn sends a separate completion notice. A replacement Brain uses the
original child Turn and wait deadline. Child completion commits the fact that makes the awaiting
Turn ready.
After an interrupt, the old Turn settles and its pending approvals close before the child Thread
advances its FIFO queue. Read separate results using the old and replacement Turn IDs.
The waiting tool's progress includes the Job ID and deadline in epoch milliseconds.
After admission, cancelling the caller or its wait leaves the Job running. Use `cancel_job` or
cancel the desired child Turn directly to stop its work.

When installing `DelegatedJobExecutor` directly, pass the host wakeup policy in its constructor and set the default on the delegation target.

The parent Thread receives an automated notice with the Job ID, child Thread and Turn, terminal
status, and a bounded preview. Read the full output with `get_job`. If an `await_job` call applies
that terminal outcome, the same commit acknowledges the notice. An expired wait leaves the notice
available. Other waits and approvals keep their original conditions.

With wakeup enabled, the parent processes the notice on its next reasoning step or starts a
background Turn when its queue becomes empty. A queued user Turn has priority. Cancelling that
user Turn preserves the wakeup. A background Turn has no user input and its `turn.queued` event
reports `data.source = "background"`. Cancelling the background Turn leaves any unconsumed results
available at the next user Turn.
A failed background reporting Turn can trigger one more wakeup for each unconsumed result.

At admission, the child inherits the parent's DENY rules and Plan Mode restrictions. The
child's own permission checks still apply. The inherited Plan Mode permits read-only tools.
Set `Child.includeParentContext` to include the most recent 12 user and assistant text messages,
up to 1,000 Unicode characters each. The host authorizes workspace, Sandbox and shared resources
through the child definition. A restricted delegated Thread retains its frozen policy.
Public checkpoint restore and fork return a conflict for those Threads.

Clients use `listJobs`, `getJob` and `commandJob` on the originating `DurableThread`.
Use the child Turn and interaction ID from `getJob` to respond to an approval. The AG-UI adapter
emits delegation, interaction, Turn status and remote command events as `agentscope.*` custom
events with their Durable Turn identities and cursors before the AG-UI terminal event.
To observe changes after a Run ends, use the Durable event stream or the Job query APIs.
The HTTP Server example serves
`/jobs.html` for viewing Jobs, selecting a child Turn and responding to approval. It reads Jobs
created by an Agent using the same Durable Backend.
