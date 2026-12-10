---
title: "Separate services with SSE/HTTP"
description: "Schedule Brains with PostgreSQL and let Hands receive commands over outbound SSE."
zh_link: /v2.1.0-beta2/zh/docs/durable/deploy/http
---

## Production with SSE and HTTP

![Brain claims ready Turns in PostgreSQL. Hands opens an SSE connection to the private Brain endpoint and posts receipts and results. Users receive committed events and previews through Agent API.](/v2.1.0-beta2/assets/imgs/durable-deployment/production-no-mq-en.svg)

**Turn scheduling.** Agent API commits the request and Turn to PostgreSQL. Brain replicas share a SessionBackend, discover due work in its ready index, and compete for leases. If a Brain fails, another replica can resume from durable state.

**Tool execution.** Register `SseHandsExecutor` from `agentscope-durable-runtime` and mount
`hands(...)` from the Durable WebFlux or Web MVC starter on Brain or on a private host that shares its SessionBackend.
Give the worker pool a stable address for that endpoint. Each `SseHandsWorker` from
`agentscope-durable-worker` opens one outbound command stream and can serve several Sessions
concurrently. The following paths are relative to the private endpoint.

| Request | Direction | Purpose |
| --- | --- | --- |
| `GET commands/stream` | Hands opens the connection. Brain sends commands to Hands | Deliver durable commands. If a worker connects late or loses its stream, a command that lacks a receipt can be redelivered after its delivery lease expires |
| `POST receipts` | Hands to Brain | Confirm durable acceptance. Hands deduplicates commands by execution ID |
| `POST events` | Hands to Brain | Report execution updates and results. Hands can resend recorded updates until Brain confirms them |

Authenticate the worker pool and authorize access to each Session. Disable proxy response buffering for SSE and reserve capacity for result POSTs alongside long-lived streams. Brain replicas share their ledger, and replicas in the same Hands pool share theirs. Both ledgers can use one PostgreSQL instance. The two-process repository example uses loopback HTTP and local storage to exercise this protocol. [Worker-initiated SSE configuration](/v2.1.0-beta2/en/docs/durable/deploy/http#worker-initiated-sse)

## Worker-initiated SSE

`agentscope-durable-runtime` provides `SseHandsExecutor`, and `agentscope-durable-worker` includes
`SseHandsWorker`. A Worker opens one
outbound command stream and can execute tools for several Sessions concurrently. The Brain
and the Hands pool each keep their own durable ledger. Replicas on either side share that
side's PostgreSQL records. Start the Brain without `RocketMqTurnScheduler` to use database
Turn discovery.

Register `new SseHandsExecutor()` as the Brain's `hands` Executor. Mount
`web.hands("/internal/hands/", remote, authorizer)` with the selected starter’s route builder on Brain or on a private
host that shares its SessionBackend. Start the Brain Runtime to dispatch persisted work. Configure
TLS, turn off proxy response buffering, and authorize the Worker pool on every request.
The authorizer receives a null Session to check pool identity first. For receipts and results,
the route also calls it with the target Session.

In a WebFlux host, Reactor Netty writes the command stream asynchronously. A bounded I/O scheduler runs mailbox
reads and receipt and result transactions. Register the public API and private Hands routes
independently. The Hands process only needs the outbound client in the Worker module.

On the Hands host, build `SseHandsWorker.builder(baseUri, "hands", handsRecords, resolver)`
and call `start()`. Include the trailing slash in `baseUri`. Use `transport(client, headers)`
to send credentials and `authorize` to verify each command before admission. Set
`parallelism(start, recovery)` to bound tool starts and recovery independently. The Worker
runs the resolver for each execution. Resolve sandbox tools by their Session binding so
each Session retains its own sandbox and workspace.

Under the prefix, the Worker opens `GET commands/stream` and sends `POST receipts` after
durable admission. Execution events use `POST events`. If a connection drops, commands
without receipts become eligible when their delivery leases expire. The original
execution IDs let Hands deduplicate redelivery. Hands retries events from its ledger until
Brain confirms them. This private stream is separate from the public Session event stream.
The HTTP transport supports inline commands and events up to 16 MiB each. Brain splits
a batch across deliveries when the encoded commands would exceed that limit. A single
command must fit in one delivery. If an event POST fails, Hands keeps the event in its
ledger and schedules a retry while other Sessions continue publishing.
