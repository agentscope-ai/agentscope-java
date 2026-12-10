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

## Start small and move when you have a reason

The deployments form a path. Each step keeps the code of the previous one and adds one piece of infrastructure for one reason. Start at the first step that meets your requirements, and move on when the reason for the next step applies.

```mermaid
flowchart LR
    A["1 One process<br/>SQLite"] --> B["2 Several instances<br/>shared PostgreSQL"]
    B --> C["3 Hands separated<br/>from the Brain"]
    C --> D["4 Many Brains and Hands<br/>RocketMQ"]
    B --> E["5 API hosts apart<br/>from Brains"]
    D --> E
```

| Step | Move here when | What you add | What it does not give you |
| --- | --- | --- | --- |
| **1 One process, SQLite**<br/>API, Brain and tools in one JVM, `LocalBackend` | You are developing, or one node is enough | Nothing | Takeover by another host. The database file belongs to one host, and work continues when a process starts on it again |
| **2 Several instances, PostgreSQL**<br/>The same application on several nodes, `PostgresBackend` | A node failure must not stop running tasks, or one node cannot carry the load | PostgreSQL. Create the schema once with `PostgresBackend.initializeSchema(dataSource)` | Isolation for tools. Every instance still runs every tool |
| **3 Hands separated**<br/>Brains run the agent, Hands run tools in their own environment | Tools need credentials, a network zone or compute that the agent service must not have | A `WorkerRuntime` service and a transport to it: SSE and HTTP, or RocketMQ | A different queue for Turns. Brains still find work in PostgreSQL |
| **4 Many Brains and Hands, RocketMQ**<br/>Brains and Hands scale separately and exchange messages | Polling the database for ready Turns and holding a stream per Hands no longer scales, or you already operate RocketMQ | RocketMQ 5 and its topics | A second source of truth. A Turn is still claimed in PostgreSQL |
| **5 API hosts apart from Brains**<br/>API hosts accept requests and serve event streams. They run no agent | Client connections and agent execution need independent capacity | Redis, if clients should see live text from a Brain on another host | A benefit when every host is also a Brain and clients need only committed events |

Steps 3 and 4 concern tools, and step 5 concerns clients. They are independent of each other, and many services need only step 2.

### What each piece of infrastructure carries

| Piece | Carries | Is the record of truth | Without it |
| --- | --- | --- | --- |
| **PostgreSQL** | Sessions, Turns, leases, events, checkpoints, tool intents | Yes. A Turn belongs to the Brain whose claim is committed here | There is no shared deployment. SQLite serves one host |
| **Public HTTP and SSE** | Client operations in, committed events and live previews out | No. It reads and writes the backend | Clients use the Java API in the same process |
| **Private SSE and HTTP between Brain and Hands** | Tool commands to Hands over a stream that Hands opens, receipts and results back by POST | No. Lost messages are delivered again and matched by execution ID | Tools run in the Brain's process, or commands travel over RocketMQ |
| **RocketMQ** | Hints that a Turn is ready, and tool commands, controls and updates | No. A lost or repeated message delays work or is recognized as a duplicate | Brains poll PostgreSQL every 100 ms by default, and Hands use the SSE and HTTP transport |
| **Redis** | Live preview fragments such as text deltas, from the Brain that produces them to the API host that serves the client | No. Previews are best effort and never part of the history | Previews reach only clients connected to the same process as the Brain. Committed events are unaffected |
| **PostgreSQL LISTEN/NOTIFY**, optional | A push when an event is committed, so API hosts need not poll | No | Event streams poll the database |

Two rules follow from the table. A component other than PostgreSQL can fail without losing an accepted task, and the task waits until the component is back. And adding RocketMQ or Redis changes how fast work is found and how live the stream looks, not what is recoverable.

What each deployment recovers after a failure is listed in [Interruptions and recovery](/v2.1.0-beta2/en/docs/durable/recovery#what-each-deployment-can-recover). [Failover lab](/v2.1.0-beta2/en/docs/durable/failover) makes a running Brain exit abnormally and lets another process take over.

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
