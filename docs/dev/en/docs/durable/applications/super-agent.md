---
title: "Super Agent"
description: "Delegate work from one conversation, take follow-up instructions and collect results across restarts."
zh_link: /dev/zh/docs/durable/applications/super-agent
---

**A Super Agent gives users one point of contact while several agents work toward the same goal.** The main agent (router) keeps the objective, constraints and acceptance criteria on the main Thread. Subagents (workers) use their own Threads and return findings, evidence and artifact references. The Harness decides how to divide the work and combine results. Durable records delegations, progress and where results belong.

![The main agent delegates to two child Threads in one Session. Durable tracks parent and child Turns and delivers results or completion notices to the main Thread.](/imgs/durable-applications/super-agent-en.svg)

The diagram shows delegation within a Session. The main agent can wait for child results in the current Turn or reply first and receive a notification when background work finishes. Each Thread has its own context and Turn queue. Multiple reasoning rounds and ordinary tool calls in a Turn remain on its Thread. A worker here is a subagent that can reason independently and use [Hands](/dev/en/docs/durable/deployment/brain-and-hands) to run tools.

## Choose where to run multiple agents

| Environment | How to delegate | How to follow up |
| --- | --- | --- |
| [Local Personal Agent](/dev/en/docs/durable/applications/personal-agent/local) | Define roles in `workers`. Use `/delegate` with the offline model | Follow child Threads with `tasks` and check outstanding work across sessions with `inbox --pending` |
| [Managed Agents](/dev/en/docs/durable/applications/managed-agents) | Publish team roles. The main agent can call role tools in parallel or launch background work with `start_job` | View the task tree in Web Chat or the CLI. The platform uses child Sessions for roles and queues a reporting Turn in the original session when a background job finishes |
| Embedded Durable SDK | The application creates child Threads and chooses whether to wait for results or receive a notification | Use parent-child links to query, cancel and combine work as in the example below |

On the platform, cancelling a parent Turn propagates to active role calls that the parent is waiting for. Cancel independent background jobs separately.

## Run the ticket example

A merchant opens ticket **CS-0317**. The order system shows 1,001 orders, but the exported CSV has only 1,000 rows. Support wants an investigation right away. Finance later adds a requirement to preserve the header and column order. The user wants to track one ticket, even though investigation, repair and review require different tools, context and permissions.

Run the following command from the repository root with JDK 17+ and Maven. The example uses an offline model and local SQLite.

```sh
bash agentscope-examples/super-agent/run.sh
```

The script runs two JVMs in sequence against the same data directory. Watch how the ticket progresses across the restart.

1. **Reply while work is pending.** In `dispatch`, the router calls `start_job` twice for reproduction and compatibility checks. Once the jobs are accepted, it finishes its Turn and answers finance in a second Turn. To make the handoff reproducible, this phase drives only the parent Thread. Both jobs are still queued when the process exits.
2. **Collect evidence after restart.** In `resume`, the second JVM opens the Session and calls `runtime.start()`. Completion notices wake the router. It reads both reports with `get_job`, delegates the fix and passes the candidate file's SHA-256 to the reviewer. This phase requires no new user message.

| Worker | Assignment | Evidence for the router |
| --- | --- | --- |
| `reproduce` | Export 1,001 orders using the original query | Only 1,000 rows were exported |
| `compatibility` | Read an earlier finance export in parallel | The header is `order_id,total_cents` |
| `fix` | Correct the query using both reports and the finance constraint | A digest identifying the exact file to review |
| `review` | Check the digest, rerun the export and inspect every row | `1001/1001` orders, correct amounts and the original header |

The final `Awaiting maintainer approval` is the router's report. The example ends there. In a ticketing application, send the result to the original channel and connect your approval, release and ticket closure processes. See the [complete example and source](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/super-agent).

## Decide when the parent should continue

| Requirement | Delegation | Result destination | Cancellation |
| --- | --- | --- | --- |
| The answer depends on a check completing now | Use `DelegationExecutor` for durable child delegation | Wake the original parent Turn and return the result to the original tool call | Cancelling the parent requests cancellation of that child Turn |
| The investigation can take hours while the conversation continues | Declare a worker with `SubagentDeclaration.async` and let the router call `start_job` | The parent Turn can finish. A notice goes to the parent Thread and can trigger a new reporting Turn when idle | An accepted job runs independently. Cancel it separately |

**Decide whether the current Turn needs the result before choosing where to run the worker.** The ticket example uses detached jobs. A review team whose application embeds `DurableRuntime` can run the reviewer as a [remote subagent](#remote-subagent-jobs). The main conversation still tracks a job.

## Detached jobs

This excerpt registers just the `fix` role. Supply `routerModel`, `codingModel` and `backend`. Provide a `Toolkit` named `fixTools` containing the tools needed for repairs. Each factory returns a fresh Harness builder. Prepare separate workspaces for the roles. The full example also configures role-specific tool permissions.

```java
var fix = SubagentDeclaration.async("fix", "Repair the export query",
        () -> HarnessAgent.builder().name("fix").model(codingModel)
                .workspace(fixWorkspace).toolkit(fixTools));
Supplier<HarnessAgent.Builder> routerFactory = () -> HarnessAgent.builder()
        .name("orders-router").workspace(routerWorkspace).model(routerModel);

var router = HarnessAgent.definition("orders-router", "v1", routerFactory)
        .subagents(List.of(fix));
var runtime = DurableRuntime.builder().backend(backend)
        .harness(AgentScopeAdapter.forHarness(router)).build();
runtime.start();

var ticket = runtime.createSession(
        new SessionKey("customer-service", "CS-0317"), "orders-router");
ticket.submit("support:msg-17", "Fix the missing order in the CSV export.");
```

Register the root definition once. The adapter installs the job tools and their executor. Local workers inherit the root version. Admission pins the chosen worker and state format, so keep hosts for existing versions during a rollout.

### Recover a delegation

The `start_job` receipt includes a `jobId` and references to the child Thread and Turn. Creating the child task and recording the delegation commit together. If the host exits after commit but before receiving the receipt, the next host uses the original tool execution ID to find the delegation. The model can continue without dispatching it again.

Durable saves a terminal result and a pending notification together. Delivery to the parent inbox deduplicates by child Turn. The router sees the status and a bounded preview, then uses `get_job` for the full evidence. **The parent's next action depends on what it was waiting for.**

- Queued user Turns take precedence. When the queue is idle and wakeup is enabled, a new background Turn can report the result. Its `turn.queued` event has `data.source = "background"`.
- If the parent is in `await_job` for this child Turn, the result satisfies that wait. A timeout leaves the job running and a later notice can still arrive.
- If the parent is waiting for a separate approval, the inbox retains the notice. Only the matching decision can resolve the approval.

### Follow up, revise and approve

The router can use `update_job` to steer an active child Turn or add a follow-up on the same child Thread. Each Turn has its own `turnId` and completion notice under the same `jobId`. A ticket UI can also query the parent `DurableThread` directly.

```java
var session = runtime.getSession(new SessionKey("customer-service", "CS-0317"));
var job = session.mainThread().getJob(jobId, null);
var child = job.child();
var childTurn = session.getThread(child.thread().threadId()).getTurn(child.turnId());
var progress = childTurn.progress();
```

Use the `jobId` from the receipt. `getJob(jobId, null)` selects the latest admitted child Turn. For an earlier approval, pass that interaction's child `turnId` instead. Verify `job.interactionIds()`, arguments and the caller's permissions before calling `respond(...)` on the matching `childTurn`. Use `listJobs` and `commandJob` on the parent Thread to list and control jobs.

<Accordion title="Six job tools available to the router">

| Tool | Input and result |
| --- | --- |
| `start_job` | `agent`, `task`, and optional `wake_on_completion`. Returns a committed receipt with `jobId`, `child` and `status: ACCEPTED`. |
| `get_job` | `jobId` and optional `turnId`. Reads the latest admitted Turn by default. Includes available output, error, wait condition and interaction IDs. Submit a confirmation through the child's Turn. |
| `list_jobs` | Optional `status`, `cursor` and `limit`. Lists summaries owned by the parent Thread. A filtered page can be empty while its cursor still leads to more entries. |
| `cancel_job` | `jobId` and optional `turnId`. Defaults to the Job Turn at the head of the child queue, or its latest Turn if there is no such head. The receipt confirms admission of the command. |
| `update_job` | `jobId`, `message` and `mode`. `STEER` guides the active child Turn. `INTERRUPT` atomically requests cancellation and admits a replacement. Both require `turnId`. `ENQUEUE` appends a follow-up. |
| `await_job` | `jobId` and a positive `timeoutMillis`. Waits for the child Turn selected when the wait is registered or reports expiry. |

An interrupt settles the old Turn and closes its pending approvals before the child Thread advances its queue. A replacement host keeps the selected child Turn and wait deadline. Cancelling the wait or the caller's Turn leaves an accepted job running.

Use `/jobs.html` in the [HTTP Server example](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/integrated/http-server) to inspect existing jobs in the same backend, select a child Turn and submit approvals. The AG-UI adapter uses `agentscope.*` custom events for delegation, approval, Turn status and remote receipts. These events carry Durable Turn IDs and cursors and precede the AG-UI terminal event. After the Run ends, follow the Durable event stream or query the Job for later changes.

</Accordion>

<Accordion title="Control wakeups, context and permissions">

Declarative workers request idle-parent wakeup by default. Set `.wakeOnCompletion(false)` to change a worker's default. A tool call can override that default with `wake_on_completion`. Hosts can disable automatic wakeups for new jobs with `DurableRuntime.builder().allowCompletionWakeups(false)`. Each job saves its effective policy at admission. Notices still arrive with wakeups disabled.

Workers receive the delegated task. `.includeParentContext(true)` adds up to 12 recent user and assistant texts, with up to 1,000 Unicode characters each. Workers inherit the parent’s DENY rules and Plan Mode restrictions at delegation and apply their own permission checks. The host authorizes workspaces, sandboxes and shared resources. Threads with a delegation policy reject public checkpoint restore and fork.

Hosts providing custom schemas and child input can register `DelegatedJobExecutor` directly. Use `DelegationExecutor.childThread(request)` as the fixed Thread for the start target.

</Accordion>

## Durable child delegation

When the answer requires the check to finish, declare a tool on the parent and route it to `DelegationExecutor`. Ordinary Harness subagent calls do not automatically create Durable child Threads. Here `parentFactory` returns a Harness builder with `check_export` registered and a required nonempty `task` string. `childAdapter` runs the verification agent.

```java
var parent = AgentScopeAdapter.forHarness(parentFactory, Map.of("check_export", "checks"));
var binding = new ThreadBinding("verify", "v1", AgentScopeCheckpointCodec.STATE_VERSION);
var checks = AgentScopeAdapter.isolatedChild(backend, binding, 1);

var runtime = DurableRuntime.builder().backend(backend)
        .harness("support", "v1", parent)
        .harness("verify", "v1", childAdapter)
        .executor("checks", checks)
        .build();
runtime.start();
```

`isolatedChild` converts `{"task":"Check the export"}` into a text message for the child. It also accepts nonblank text or a complete `DurableMessages.Input`. The third argument limits delegation depth. A value of `1` permits one level. Invalid input fails the tool before creating a child Thread. Retries reuse the admitted child Turn.

If the tool takes additional business fields, use `DelegationExecutor.isolated(backend, binding, maxDepth, mapper)` to convert the frozen `ExecutionRequest` to the JSON expected by the child. Keep this mapping deterministic and free of side effects. The three-argument `DelegationExecutor.isolated` passes through the original arguments for adapters that consume business objects directly.

`childThread(request)` derives a child Thread from the parent tool's `executionId`. To reuse context, select an existing child Thread with a matching binding in the target resolver. Durable rejects cross-Session, self-referential and cyclic targets.

The parent Turn can release execution resources while it waits. `TurnView.parent` points to the parent call and `data.child` on the parent tool event identifies the child. A persisted delivery record allows redelivery after a restart. Pausing the parent leaves the child running. Cancelling the parent targets only the delegated child Turn.

## Remote subagent jobs

When another deployment handles review, the parent tracks both a local job and a remote task. `start_job` confirms local admission. The adapter creates a dedicated remote Session for the job and reuses its main Thread for follow-ups. Inspect `remote` on the result of `getJob`. A replacement parent can reconcile the outcome using the saved association.

![The orders and review applications each embed DurableRuntime. The orders application submits the review and polls for progress over HTTP. It links the local job to the remote Turn.](/imgs/durable-applications/remote-subagent-en.svg)

<Accordion title="Delegate the review to a separately deployed application">

In the review application, mount `DurableWebFlux.operations(...)`, register `code-review` and start
the embedded `DurableRuntime`. Assign each calling deployment its own delegated
Session namespace and configure access in the authorizer. Mount `DurableWebFlux.events(...)` if
clients also need SSE. On the parent
side, configure the remote connection with `RemoteSubagentAdapter` from
`agentscope-durable-runtime`. The router can then reference the remote worker by name alongside
the local `fix` worker. Reuse `fix` and `routerFactory` from [Detached jobs](#detached-jobs) and replace the original `router` and `runtime` setup.

```java
var remote = DurableRuntime.builder()
        .transport(new DurableHttp(remoteApiUri, httpClient, Duration.ofSeconds(5),
                request -> request.header("Authorization", serviceAuthorization)))
        .build();
var engineering = new AgentScopeAdapter.Deployment(name ->
        new RemoteSubagentAdapter(remote, "engineering", "orders-delegation", name, Duration.ofSeconds(1)));
var review = SubagentDeclaration.async("review", "Review a specific commit",
        engineering.agent("code-review"));
var router = HarnessAgent.definition("orders-router", "v1", routerFactory)
        .subagents(List.of(fix, review));
var runtime = DurableRuntime.builder().backend(backend)
        .harness(AgentScopeAdapter.forHarness(router)).build();
runtime.start();
```

The remote server resolves the published definition when it creates the Job Session. The proxy records the admitted Thread binding in its checkpoint. Use the same endpoint ID and namespace on replacement hosts and close the remote client after the parent stops. Lost HTTP replies are retried with the original
request identity. The child pages committed events from its saved cursor and loads a snapshot
on expiry. Durable schedules each read, so a replacement parent worker can finish reconciliation
and deliver the result even while the parent Thread is idle.

Submit manual approvals through the local child Turn's mirrored interaction. A local control
receipt acknowledges admission to the parent deployment. Watch `x.remote-subagent.control`
for remote acceptance or rejection of a relayed instruction or response, and
`x.remote-subagent.admitted` for the remote IDs. Cancellation waits for an observed remote
terminal state. If remote completion beats cancellation, `x.remote-subagent.outcome` retains the
remote status separately from the local cancellation.

Hosts using explicit registration can load `RemoteSubagentAdapter.Config` and call
`config.register(builder, httpClient, authenticate, recordStore)`. Use the returned
`ThreadBinding` in `DurableSubagentTools.Child`. The host supplies service credentials through
`authenticate`. The Job view's `remote.confirmed` indicates whether the latest remote status
has been confirmed.

To enable webhooks, pass the shared `RecordStore` as the last argument to the `RemoteSubagentAdapter` constructor above. Mount a `RemoteSubagentWebhookHandler` with `DurableWebFlux.webhook(...)` on the parent and configure
the adapter and receiver with the same endpoint ID and store. The remote deployment uses
`CommittedEventOutbox` and `DurableWebhookPublisher` to deliver signed event references.
The receiver verifies the signature and idempotently signals reconciliation. The remote public
API confirms the results, approvals and states. Durable polling repairs missed notifications.

</Accordion>
