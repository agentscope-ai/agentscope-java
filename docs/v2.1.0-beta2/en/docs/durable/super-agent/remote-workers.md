---
title: "Remote subagent jobs"
description: "Connect a remote worker over the Durable public HTTP API and reconcile progress, approvals and outcomes."
zh_link: /v2.1.0-beta2/zh/docs/durable/super-agent/remote-workers
---

An independently hosted Agent service exposing the Durable public HTTP API can serve as a remote router worker. The router retains a local child Turn and a persistent mapping to the remote task so control and result delivery can resume after restarts.

## Remote subagent jobs

For a child hosted by a separate Durable deployment, mount `DurableWebFlux.operations(...)` on
the remote server and start its execution Runtime. Assign each calling deployment its own delegated
Session namespace and configure access in the authorizer. Mount `DurableWebFlux.events(...)` if
clients also need SSE. Register and run `code-review` on the remote deployment. On the parent
side, configure the remote connection with `RemoteSubagentAdapter` from
`agentscope-durable-runtime`. The router can then reference the remote worker by name alongside
the local `fix` worker. The snippet reuses `fix` and `routerFactory` from [Background jobs](/v2.1.0-beta2/en/docs/durable/super-agent/jobs).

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

The remote server resolves the published definition when it creates the Job Session. The proxy records the admitted Thread binding in its checkpoint. Use the same endpoint ID and namespace on replacement hosts and close the remote client after the parent stops. `start_job` acknowledges local admission. The child creates a dedicated remote Session for the
Job, and each follow-up reuses its primary Thread. Lost HTTP replies are retried with the original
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
