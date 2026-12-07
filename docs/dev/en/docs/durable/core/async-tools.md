---
title: "Long-running tools and async results"
description: "Route a tool to Hands and return its durable result to the Turn that requested it."
zh_link: /dev/zh/docs/durable/core/async-tools
---

Route a tool to Hands when it takes minutes to run, needs access to a private environment, or should continue through a Brain restart. The Agent requests the tool through its usual schema. Brain persists the execution identity and native recovery point. Hands executes the operation and returns the result. A Turn that needs the result for its next reasoning step waits for it.

## Bind a tool to an execution route

This example embeds Brain and Hands in the same process. `handsRecords` is the persistent Hands ledger, `sandboxes` is a configured `SandboxBindings`, and `sandboxBinding` identifies the example workspace. The tool contract, Worker and Runtime use the same route name, `"hands"`. In a multi-session host, resolve an authorized sandbox for each Session. [Sandbox tool configuration](/dev/en/docs/durable/core/tool-bindings)

```java
var tests = SandboxOperation.EXEC.bind(
        "sandbox.exec", "v1", "hands", "Run tests in the session sandbox");
var adapter = AgentScopeAdapter.forReAct(
        binding -> ReActAgent.builder().name("tester").model(model), List.of(tests));
var worker = WorkerRuntime.builder().recordStore(handsRecords)
        .executor("hands", sandboxes.executor(sandboxBinding, tests)).build();
var runtime = DurableRuntime.builder().backend(backend)
        .harness("tester", "v1", adapter).executor("hands", worker.localExecutor()).build();
worker.start();
runtime.start();
```

At host shutdown, close the Runtime, the Worker and then their stores. To deploy the roles separately, replace `worker.localExecutor()` on Brain with the SSE or MQ executor. The Agent retains the same tool contract. [Deployment topologies](/dev/en/docs/durable/deployment)

## Run a Durable tool in the background

Configure an allowlist through
`AgentScopeAdapter.forHarness(factory, toolBindings, Set.of("report_lookup"), true)`.
The final argument allows background completions to wake an idle parent Thread.
Use a durable queued executor for each selected binding, such as
`RocketMqRemoteExecutor`. The option requires atomic queue admission and
independent result delivery. A route without this support returns a tool denial.

The model passes `background: true` on an allowed call. Once the queued request
is committed, the original Turn receives `{"status":"accepted","task_id":"…"}`.
The task ID is the Durable execution ID. The original Turn can continue after
any attached calls in the batch finish, and the execution query still reports
the actual operation status. The final result or error is delivered to the
next reasoning boundary on the parent Thread. An allowed wakeup may queue a
Turn when the Thread is idle. `wake_on_completion: false` suppresses the
additional Turn. A completion never resolves an unrelated wait or approval.

Keep the Brain, execution transport and Hands workers on a release that
recognizes background requests before enabling this allowlist across a mixed
deployment. Recovery follows the executor's normal guarantees, including
unconfirmed outcomes for an external side effect whose result could not be
verified.

## Recover tools and waits

Register external tools as schema-only native tools and map their names to Executors
registered on the Runtime. Native permissions run before the adapter commits a tool
intent. Native checkpoint and intent are saved together. A completed external result
wakes the original Turn; application is recorded with the native checkpoint containing it.

When a model asks for several tools in one step, approved Hands calls keep separate
execution IDs and may finish in any order. Once the batch is complete, the next model
call receives the results in the original tool-call order, including denials and failures.

Use `turn.getToolCall(callId)` for native calls and `turn.getToolExecution(executionId)`
for routed executions. A routed call can be looked up by either ID. The view reports
the last committed status and result application. `DISPATCHED` records a handoff
attempt. `RUNNING` reflects a running observation. The original Run/Step and application
Run/Step can differ after a takeover.

The view includes the registered executor's capabilities once dispatch begins. For queued
executors, these describe the transport's controls. An outcome can stay `UNKNOWN` when the
provider cannot confirm it. Hands streams display output and progress via the live subscription.
For retained output, the tool can return an artifact reference in its final result.

`agentscope-extensions-durable-sandbox` supplies `DirectSandboxExecutor` for an existing,
pinned `HarnessSandbox` connection. Its POSIX/Python operation journal keeps detached
commands discoverable after the Agent process exits. `agentscope-durable-worker`
provides an independent execution ledger and Worker for separate capacity or isolation.
`DelegationExecutor` uses the same boundary for durable asynchronous child Agents.

An unverifiable remote outcome or cancellation remains `UNKNOWN`. Ordinary local
tools retain their native recovery limits. Credentials, environment provisioning and
retention remain application responsibilities.

Use [approvals and external input](/dev/en/docs/durable/core/interactions) when an external client supplies the decision or result.

## Tool policies and result hooks

Use `AgentScopeAdapter.withToolHooks(new AgentScopeToolHooks(version, timeout, policies,
normalizers))` to configure ordered policies and result normalizers for an adapter. Keep the hook
version and configuration consistent across hosts that can run the same pinned Agent definition.
Policies can replace input arguments, deny a call or require approval. The adapter freezes the
decision and effective arguments in the native checkpoint before approval or execution. Native
permissions still apply. A policy error or timeout denies the call.

Normalizers process completed local, Hands and manually supplied tool results before they enter
model context. The receipt stores the normalized content against the execution and raw result
digest, so recovery can reuse it. Hands keeps the original result in its execution ledger.
Normalizer failures use the Runtime's invocation recovery policy. Run policy and normalization
callbacks without external side effects.

For external delivery, create a `CommittedEventOutbox` with a Session handle, a stable
subscription ID, an event filter and a persistent `RecordStore`. Call `capture(limit)` to save an
event page and its cursor atomically. Call `deliver(receiver)` on an application worker. A failure
schedules a retry with the original event ID. Use that ID for receiver deduplication and keep the
delivery timeout within its configured lease. If the uncaptured history has expired, capture
reports cursor expiry so the application can choose its resynchronization policy.
To send HTTP webhooks, pass a `DurableWebhookPublisher` from the Runtime module to
`deliver`. It sends the event ID, type, resource IDs, sequence, cursor and commit time
with Standard Webhooks headers and an HMAC-SHA256 signature. Fetch the current
resource through the authorized API, or read event history after the receiver's
last applied cursor to catch up. Verify the signature and timestamp before
deduplicating by `webhook-id`, which stays stable across retries.
[Standard Webhooks verification](https://www.standardwebhooks.com/verify)
