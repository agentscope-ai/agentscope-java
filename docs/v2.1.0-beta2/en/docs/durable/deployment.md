---
title: "Deployment topologies and Brain–Hands"
description: "Choose embedded deployment, worker-initiated SSE/HTTP or RocketMQ to suit your isolation and capacity needs."
zh_link: /v2.1.0-beta2/zh/docs/durable/deployment
---

**Brain** claims the Turn, invokes the native Agent with its permission checks and applies tool results to its context. **Hands** accepts an identified tool command, executes it in its own environment and reports state and results. **Agent API** admits user operations and serves public events. The roles can share a process or be deployed separately. Split out Hands for isolated credentials, network access or compute. Separate the API and Brain when client connections and Agent execution need independent capacity.

[Embedded deployment](/v2.1.0-beta2/en/docs/durable/deploy/local) · [Separate services with SSE/HTTP](/v2.1.0-beta2/en/docs/durable/deploy/http) · [Deploy with RocketMQ](/v2.1.0-beta2/en/docs/durable/deploy/rocketmq) · [Production storage and cross-instance events](/v2.1.0-beta2/en/docs/durable/deploy/storage)

| Deployment | Turn scheduling | Tool execution | User events |
| --- | --- | --- | --- |
| Embedded | Brain schedules Turns from `LocalBackend` | Tools run in the application process, directly or through an embedded Hands worker | The application subscribes through the Session API |
| Production with RocketMQ | The submitter publishes a readiness message. A Brain consumes it and claims the Turn in PostgreSQL | RocketMQ topics carry commands, controls, and execution updates | Agent API streams committed events from PostgreSQL and live previews from Redis |
| Production with SSE and HTTP | Brain discovers due work in PostgreSQL and claims the Turn | Hands opens a command stream and posts receipts and results over HTTP | Agent API uses the same public SSE endpoint and event sources |

## Hands Workers and distributed execution

Hands requests retain the original tool-generating Run/Step in `call.origin` across redelivery,
host replacement and result delivery. `ToolExecution.appliedAt` and the public tool view's
`data.appliedAt` identify where the result entered Agent state, possibly a new Run/Step after recovery;
this position commits with the checkpoint. Host settlement outside an invocation uses a null position
without creating another Run. `data.origin` retains the initial position.
Batch children and Sandbox routing preserve the parent origin. AgentScope Hands tools can read
`RunStepRef` from RuntimeContext's `durable.origin`; `getRunId()` identifies the original Brain Run.

Hands is an embeddable component, not a mandatory separate service:

`WorkerRuntime` owns Hands scheduling, recovery and lifecycle; it is not an `Executor`. When Brain
and Hands share a process, register the borrowed `worker.localExecutor()` endpoint with
`DurableRuntime`. The endpoint delegates execution protocol calls to its owning WorkerRuntime.
The default local assembly accepts the Hands `RecordStore` directly and creates its transactional
execution ledger internally:

```java
var worker = WorkerRuntime.builder()
        .recordStore(handsRecords)
        .executor("hands", toolExecutor)
        .build();
```

Use `executionStore(customStore)` only for a custom Hands ledger. Brain continues to receive a
`SessionBackend`; the low-level JDBC RecordStore does not create that domain object.

| Deployment | Wiring and storage |
| --- | --- |
| Direct execution | Register an Executor directly, without Worker or MQ |
| Embedded Worker | Register `worker.localExecutor()`; SQLite can hold WorkerRuntime's ledger |
| HTTP sidecar / service | HttpExecutor → `DurableWebFlux.executor(...)` → `worker.localExecutor()` |
| MQ Worker service | RocketMqRemoteExecutor → command queue → RocketMqWorker → execution updates |
| Worker-initiated HTTP | SseHandsExecutor → persistent commands → SseHandsWorker → HTTP results |
