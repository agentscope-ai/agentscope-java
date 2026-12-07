---
title: "Storage and cross-instance events"
description: "Choose a backend and configure committed events and previews across service replicas."
zh_link: /dev/zh/docs/durable/deploy/storage
---

## Choose a deployment adapter

Applications select a complete backend. Storage-provider SPIs are only needed for
custom integrations.

`LocalBackend.open(directory)` creates `directory/durable.db`, initializes SQLite
and wires process-local change notifications. Reopen the same directory to recover
the original sessions. No database server or broker is required.

Use `LocalBackend.file(directory)` for an all-file local backend. Each transaction
stores the scopes it touches in a single atomic file snapshot. Large native
journal entries and checkpoints reference shared immutable chunks.

For PostgreSQL, provide your existing DataSource:

```java
import io.agentscope.extensions.durable.jdbc.PostgresBackend;

// Deployment-time setup with a DDL-capable identity, before application startup:
PostgresBackend.initializeSchema(dataSource);

// Ordinary startup checks the existing schema; no DDL is issued by default.
var backend = PostgresBackend.builder()
        .dataSource(dataSource)
        .notifications(rocketMqWakeups) // Optional; defaults to process-local hints.
        .build();
```

Development deployments may instead opt into `initializeSchema(true)` on the builder.
The DataSource selects the database/schema and owns pooling. Both adapters return
`SessionBackend` and support the same Runtime, AgentScope factory and event callbacks.
Changing deployment adapters does not migrate existing data automatically.

Close subscriptions and Runtime before closing the backend, for example with
try-with-resources in that order of declaration: backend, Runtime, subscription.
A backend closes its own record-store access. PostgreSQL never closes a supplied
DataSource or notification transport. The host closes `RocketMqWakeups` and its SDK
clients after all runtimes/observers using them have stopped.

## User SSE and infrastructure in production

Users connect to Agent API. For example, API A may hold a user's connection while Brain B runs inference. A delivers both kinds of events on that one SSE connection. An authorized client can reconnect through another API replica.

| Content | From Brain B to API A | Recovery |
| --- | --- | --- |
| Model text deltas | Brain publishes through `RedisLiveEvents`. API subscribes to the deployment's Redis Pub/Sub channel, filters by Session, and forwards previews to connections that requested them | Delivery is best effort. Preview frames have no resume cursor. The committed message replaces the partial preview |
| Complete messages, tool results, and status changes | Brain commits the event and its Session commit index. PostgreSQL sends the event and commit watermark through `NOTIFY`. API receives them on its `LISTEN` connection and fans out in memory by Session | A durable cursor lets clients catch up. A watermark can reveal a missing final event. When the database listener reconnects, the API checks the tail of each active Session |

Give each API instance a dedicated PostgreSQL listener connection, either direct or through a session-mode pool. Configure every reader and writer with `sessionEventPush` and the same deployment-specific 32-byte key. Healthy connections consume notifications in memory. Initial cursor setup, reconnections, sequence gaps, and oversized notification payloads trigger reads from storage. Sessions created before push was enabled continue to use polling. In both diagrams, Redis carries live previews across processes. [Preview transport configuration](/dev/en/docs/durable/deploy/storage#preview-transport-for-separate-hosts) · [PostgreSQL event push](/dev/en/docs/durable/deploy/storage#push-committed-events-over-postgresql)

**Inference, sandboxes, and storage.** Brain calls a model gateway or inference provider. Hands resolves a Session workspace for sandbox operations. MCP tools use the configured server connection. Custom tools use an implementation deployed in the worker. Brain registers the matching contracts for its Agent. The sandbox provider supplies the execution environment and workspace storage. To prewarm a sandbox when a Session is created, connect Session admission to the preparation task. The host can run the dispatcher in-process or separately. Workspace volume or snapshot recovery and idle reclamation depend on the platform and provider. External object storage is optional for large checkpoints and artifacts. The Hands SSE transport uses bounded inline payloads. [Persistent sandbox bindings](/dev/en/docs/durable/core/tool-bindings#persistent-sandbox-bindings)

## Preview transport for separate hosts

The default `LiveEvents.local()` bus connects producers and observers only inside one Runtime
assembly. A split Brain/API deployment must provide the same shared `LiveEvents` transport to both
sides when live previews are required. Durable execution, history and final results remain correct
when that transport is absent or loses an event.

With Redis Pub/Sub, use `RedisLiveEvents` from `agentscope-extensions-redis`. Configure both
Runtimes through `DurableRuntime.builder().liveEvents(...)` with the same application-specific
channel. Pass `new RedisLiveEvents(channel, redisConnection.sync(), null)` on Brain and
`new RedisLiveEvents(channel, null, redisPubSubConnection)` on each API host. Use a dedicated
Pub/Sub connection and restrict channel access to trusted application roles. The transport
drops previews when its buffers fill or a payload exceeds 64 KiB. Close the Runtime and
transport before closing the application-owned connections.

## Push committed events over PostgreSQL

For deployments without an event broker, enable a PostgreSQL push feed on the backends
used by the API and Brain. Use the same 32-byte deployment key on every writer and reader
for these Sessions. The key authenticates and encrypts notification payloads. Use a
separate key per database deployment, including deployments sharing one database.

```java
var backend = PostgresBackend.builder()
        .dataSource(records)
        .sessionEventPush(listenerDataSource, deploymentKey)
        .build();
```

Give each API instance a direct or session-pooled PostgreSQL listener connection. The
Durable WebFlux and Claude event endpoints subscribe before
reading the initial cursor and fans out committed events by Session in memory. The
committed Session index fixes the order of writes from different Threads. A Thread
filter keeps its original Thread cursor. Writes persist the events and their commit
watermark together, and PostgreSQL sends the notifications after commit.

While the feed is healthy, SSE connections receive committed payloads without querying
event history. Initial history, a reconnect, or a gap uses the persisted cursor for
repair. Every commit sends a separate watermark. If the last event frame is missing,
that watermark triggers repair without waiting for the next event. Reconnecting the
PostgreSQL listener repairs the tail for active Sessions. Frames through 256 KiB are
split into bounded encrypted notifications. Larger frames use the same watermark-driven
repair. The dedicated listener also checks database connection liveness.

This mode applies to Sessions created with push enabled. Existing Sessions keep their
original polling stream. Configure all writer replicas before creating push Sessions.
Live deltas continue through the configured `LiveEvents` transport. They are previews
and do not advance the committed cursor.

## Extend infrastructure

| Extension point | Contract |
| --- | --- |
| `SessionBackend` | State, commands, atomic checkpoints/intents/results, public snapshots and event replay |
| `RecordStore` | Storage-provider SPI for an atomic session record and authoritative storage time |
| `Wakeups` | Optional session-change hints; notifications never replace committed state or event replay |

Complete adapters assemble these pieces. Advanced hosts can still use
`TransactionalSessionBackend(recordStore)` and `backend.withWakeups(transport)`,
or implement the full `SessionBackend` for a different physical layout.
Preserve atomic checkpoints/intents and result/wake eligibility when changing storage.

All writers, Runtime and HTTP handlers must use the assembled backend. Remote writers
need the authoritative server configured too: attaching notifications to one HTTP client
does not observe other clients' writes. `wakeups()` is local wiring, not an HTTP operation.

Notifications follow successful commits. Notification/reporting failure cannot undo an
acknowledged write. Polling repairs hints lost between commit and publication or routed
to another consumer group member. Wakeup callbacks only schedule or signal work.
RocketMQ acknowledges after its local listeners return successfully; listener failure
allows redelivery, including to listeners that previously succeeded.
