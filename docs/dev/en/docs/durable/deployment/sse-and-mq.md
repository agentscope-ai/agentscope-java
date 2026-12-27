---
title: "Deployment configuration reference"
sidebarTitle: "Deployment configuration"
description: "Configure shared storage, Session events, Hands transport, and Turn scheduling. Check handoff during rolling updates."
zh_link: /dev/zh/docs/durable/deployment/sse-and-mq
---

First decide [whether tools can run in the application process](/dev/en/docs/durable/deployment/in-process). If you [deploy Hands separately](/dev/en/docs/durable/deployment/brain-and-hands), choose a transport for the tools.

| Deployment goal | What to configure |
| --- | --- |
| Let multiple application replicas take over the same work | [Shared PostgreSQL](/dev/en/docs/durable/deployment/in-process#deploy-multiple-replicas), compatible agent definitions, and accessible workspaces. The Runtime scans for work by default. |
| Show progress to clients | [Public Session SSE](#session-events-and-live-previews). Add shared `LiveEvents` for cross-process model and tool previews. |
| Let tool hosts connect to a private HTTP endpoint | [SSE/HTTP tool transport](#worker-initiated-sse). |
| Queue tool commands and results | [RocketMQ tool transport](#rocketmq-execution). |
| Notify Brain of ready Turns through messages | Configure [`RocketMqTurnScheduler`](#schedule-turns) separately. |

## Shared storage and execution replicas

**Application replicas share Session records.** API and execution hosts use a `SessionBackend` to access the same Sessions, Turns, checkpoints, and events. Execution hosts register the agent and call `runtime.start()`. An API host that only submits requests, serves queries, and streams events can skip starting the execution loop. The two roles can share one process.

| Backend | Use and limitations |
| --- | --- |
| `LocalBackend.open(directory)` | SQLite and object files in a local directory support restarts on the same machine. Separate local directories on different containers cannot support cross-machine takeover. |
| `PostgresBackend.builder().dataSource(dataSource).build()` | Replicas share a database and schema. The application manages the driver, connection pool, and schema permissions. |
| `new HttpSessionBackend(endpoint)` | Access a backend through a trusted internal service. `SseHandsExecutor` and `RocketMqRemoteExecutor` require direct storage access and cannot run with just this HTTP client. |

**Replicas in one Hands pool share an execution ledger.** Workers use a `RecordStore` to save accepted commands, external job IDs, and results pending delivery. Use the Session database or a dedicated one. After [initializing the target schema](/dev/en/docs/durable/deployment/in-process#deploy-multiple-replicas), have each Worker open the same ledger through its own connection pool.

```java
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;

var handsRecords = new JdbcRecordStore(
        handsDataSource::getConnection, JdbcRecordStore.Dialect.POSTGRESQL, false);
```

The last argument, `false`, skips table creation on startup. The ledger records execution progress. Each tool environment manages the lifetime and recovery of sandbox workspaces, external jobs, and artifacts. See [persistent sandbox bindings](/dev/en/docs/durable/features/tool-execution#persistent-sandbox-bindings).

<Accordion title="Object storage, custom backends, and embedded Workers">

PostgreSQL stores objects in the database by default. Use `PostgresBackend.builder().objects(objectStore)` for large checkpoints and journals. The `agentscope-extensions-durable-objects` module supports S3, MinIO, and OSS. Add the relevant SDK and manage its client. Replacement replicas must be able to read existing object references.

For custom storage, compose a backend with `new TransactionalSessionBackend(recordStore)` or implement `SessionBackend`. Commit checkpoints with tool intents and results with their wake conditions atomically. Ordinary `Wakeups` prompt hosts to look for work after a commit. Scans recover missed hints. Use `backend.capabilities()` to check durability, sharing across hosts, and scheduling support.

For a separate tool ledger within one process, use `WorkerRuntime.builder().recordStore(handsRecords).executor("hands", toolExecutor).build()`. Call `worker.start()` and register `worker.localExecutor()` with the Runtime. If Brain can reach an existing HTTP service directly, an `HttpExecutor` can call an endpoint mounted with `DurableWebFlux.executor(...)`.

</Accordion>

## Session events and live previews

Users connect to the application's public API. Browsers can subscribe via SSE even when tools use RocketMQ. See [Session events](/dev/en/docs/durable/features/session-events) for subscription and reconnection.

### Push committed events over PostgreSQL

API replicas can read committed events from the shared backend by cursor. To reduce polling, enable `sessionEventPush` on every reader and writer in the deployment. Give each listener a dedicated direct or session-pooled PostgreSQL connection. Use the same 32-byte `deploymentKey` across replicas to authenticate and encrypt notification payloads.

```java
var backend = PostgresBackend.builder()
        .dataSource(dataSource)
        .sessionEventPush(listenerDataSource, deploymentKey)
        .build();
```

After a transaction commits, PostgreSQL notifies the API through `LISTEN/NOTIFY`. The API distributes events by Session and reads from the durable cursor on reconnect, a sequence gap, or an oversized notification. Configure all writers consistently before creating new Sessions. Existing Sessions continue to use polling.

### Preview transport for separate hosts

The default `LiveEvents.local()` delivers previews locally. When the model and the client connection run on different instances, use `RedisLiveEvents` from `agentscope-extensions-redis` with a shared application channel. On a replica that both executes and subscribes, pass both connections to one `RedisLiveEvents` instance.

| Role | Configuration |
| --- | --- |
| Brain or Hands publishes previews | Create a publisher with `new RedisLiveEvents(channel, redisConnection.sync(), null)`. Call `.liveEvents(publisher)` on the Runtime or Worker builder. |
| API hosts subscribe to previews | Create a subscriber with `new RedisLiveEvents(channel, null, redisPubSubConnection)` and pass it to `.liveEvents(subscriber)` on the Runtime builder. Use a dedicated subscription connection. |

Previews have no replay cursor. Disconnects, full buffers, or payloads exceeding 64 KiB can cause gaps. Read complete messages and tool results from durable events. For full tool logs, save an artifact and include its reference in the result.

## Worker-initiated SSE

Use the same [tool declaration and route](/dev/en/docs/durable/features/tool-execution#deploy-a-sandbox-tool-on-independent-hands) on Brain and Hands. The following configuration uses the `hands` route.

<Accordion title="Full deployment with a public API, private SSE endpoint, and sandboxes">

![Brain discovers Turns through PostgreSQL. Hands exchanges commands and results over private HTTP. The public API sends Session events to users.](/imgs/durable-deployment/production-no-mq-en.svg)

Redis carries cross-process previews only. Add sandboxes, a prewarming service, or external object storage as needed.

</Accordion>

1. **Register the executor on Brain.** Create `remote = new SseHandsExecutor()`, call `.executor("hands", remote)` on the Runtime builder, then build and start the Runtime. Use a backend with direct access to durable storage, such as `PostgresBackend`.
2. **Mount the private endpoint.** Add the Durable WebFlux or Web MVC starter. Pass the same executor to `web.hands("/internal/hands/", remote, authorizer)` and register the returned routes. Configure TLS and Worker authentication. Disable SSE response buffering at the proxy. The Session is null when a stream opens, so authenticate the Worker pool first. Also check the target Session for receipts and results.
3. **Connect Hands.** Add `agentscope-durable-worker`. Supply a tool `resolver`, HTTP client, authentication headers, and permission checks. The `baseUri` includes the full private path and must end with `/`.

```java
import io.agentscope.durable.worker.SseHandsWorker;

var worker = SseHandsWorker.builder(baseUri, "hands", handsRecords, resolver)
        .transport(client, headers)
        .authorize(checkCommand)
        .authorizeStart(checkStart)
        .build();
worker.start();
```

Supply two permission checks. Before admission, `checkCommand` validates the tenant, scope, and tool contract. Before starting each tool, `checkStart` checks current business permissions. Return `Optional.empty()` to allow the call or a reason to record a `DENIED` result. Set separate start and recovery concurrency limits with `.parallelism(start, recovery)`.

| Path relative to the private endpoint | Purpose |
| --- | --- |
| `GET commands/stream` | Hands opens an outbound connection to receive commands. Unacknowledged commands can be redelivered after the delivery lease expires. |
| `POST receipts` | Hands confirms durable admission. The tool may still be running. |
| `POST events` | Hands returns execution updates and results and resends unconfirmed events from its ledger. |

Each encoded inline command or event must fit in 16 MiB. Reserve capacity for both POST routes so long-lived connections cannot exhaust the pool. The [two-process example](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/brain-hands/sse-sandbox-tests) verifies connections and result delivery using loopback HTTP and separate SQLite stores on a single machine.

## RocketMQ execution

Add `io.agentscope:agentscope-extensions-durable-rocketmq`. Deploy a LiteTopic-capable broker and Cluster Proxy. Point the `ClientConfiguration` on both sides at the gRPC Proxy endpoint and configure credentials and TLS for each side.

<Accordion title="Full deployment using RocketMQ for both Turn scheduling and tool traffic">

![The API publishes a readiness message after committing a Turn. Brain and Hands exchange commands and execution updates over RocketMQ.](/imgs/durable-deployment/production-mq-en.svg)

This deployment separates the public API and Brain. Clients continue to receive events over public SSE. You can keep database scans for Turn scheduling when only tool commands and results use queues.

</Accordion>

### Topics and consumer groups

See [RocketMQ and LiteTopic routing](/dev/en/docs/durable/internals/rocketmq-routing) for recipient selection, acknowledgment boundaries, and recovery from missing or out-of-order messages.

Provision resources for the channels you enable. The default MQ namespace is `durable` and the example tool route is `hands`. **Tool transport alone requires only the first three rows.** For multiple Worker pools, provision a separate set of tool topics and groups per route.

| Topic | Consumer group | Type and purpose |
| --- | --- | --- |
| `durable-hands-commands` | `durable-hands-worker` | LITE, dispatch tool calls |
| `durable-hands-controls` | `durable-hands-worker-controls` | LITE, cancel tool calls |
| `durable-hands-updates` | `durable-hands-brain` | LITE, return updates and results |
| `durable-turn-ready` | `durable-turn-ready-runner` | NORMAL, dispatch ready Turns |
| `durable-turn-signal` | `durable-turn-signal` | LITE, notify Thread changes |
| `durable-turn-owner` | `durable-turn-owner` | LITE, direct hints to the current Brain owner or a separate model Worker |

Use `RocketMqTopology.route(namespace, "hands").subscriptions()` and `RocketMqTopology.turns(namespace).subscriptions()` to obtain actual names, types, and subscription modes. Replicas in a Worker pool share the consumer group and execution ledger. Deployments with independent databases need different MQ namespaces so they cannot consume each other's messages.

<Accordion title="Create RocketMQ topics and consumer groups">

Use `-a '+message.type=NORMAL'` when creating the topic for ready Turns and create an ordinary consumer group. All other rows use LITE parent topics. Set `PARENT` and `GROUP` to the topic and consumer group from the table. Set `NAMESRV` and `CLUSTER` to the NameServer address and cluster name. Run the commands for each LITE group with `SUBSCRIPTION_MODE=EXPLICIT` for the owner group and `WILDCARD` for the other LITE groups.

```sh
mqadmin updateTopic -n "$NAMESRV" -c "$CLUSTER" -t "$PARENT" -a '+message.type=LITE'
attributes="+lite.bind.topic=$PARENT,+lite.sub.model=Shared"
if [ "$SUBSCRIPTION_MODE" = WILDCARD ]; then
  attributes="$attributes,+lite.sub.wildcard=true"
fi
if [ "$SUBSCRIPTION_MODE" = WILDCARD ] && [ -n "${LITE_CLIENT_EVENT_LIMIT:-}" ]; then
  attributes="$attributes,+lite.sub.client.max.event.cnt=$LITE_CLIENT_EVENT_LIMIT"
fi
mqadmin updateSubGroup -n "$NAMESRV" -c "$CLUSTER" -g "$GROUP" -o true -m true \
  --attributes "$attributes"
```

If many Sessions become ready at once and the broker logs `client event set is full`, tune `LITE_CLIENT_EVENT_LIMIT` to the burst size per consumer.

Configure access permissions and retention. Keep `enableProxyAutoRenew` enabled on the Cluster Proxy. Once the broker confirms a send, it handles delivery and redelivery. If retries run out, inspect the consumer group's dead-letter queue and verify the original execution ID before redelivery.

</Accordion>

### Wire Brain and Hands

On Brain, the `adapter` binds tools to the `hands` route. Use a PostgreSQL `backend`. The Runtime binds, starts, and closes the remote executor.

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.extensions.durable.rocketmq.RocketMqRemoteExecutor;

var remote = RocketMqRemoteExecutor.builder()
        .namespace("durable")
        .clientConfiguration(clientConfiguration)
        .build();
var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("assistant", "v1", adapter)
        .executor("hands", remote)
        .build();
runtime.start();
```

Hands uses the same tool contract and route in its own process. Supply `handsRecords`, a `resolver`, command validation, and per-call permission checks as in the SSE configuration.

```java
import io.agentscope.extensions.durable.rocketmq.RocketMqWorker;

var worker = RocketMqWorker.builder()
        .namespace("durable")
        .resolver("hands", resolver)
        .recordStore(handsRecords)
        .clientConfiguration(clientConfiguration)
        .authorize(checkCommand)
        .authorizeStart(checkStart)
        .build();
worker.start();
```

Calls to the same route in one model step may arrive in a batch. Hands records each `executionId` separately. Brain applies results in the model's original call order. For messages over 1 MiB, both sides need access to the same object store. Brain uses the backend's `ObjectStore`. Configure `.objects(objectStore)` on the Hands Worker builder.

### Schedule Turns

By default, `pollInterval` controls how often the Runtime scans for ready work. To switch to message-driven scheduling, construct the `backend` as follows **before building the Runtime**. The API replicas submitting requests and the execution replicas must use the same scheduling namespace.

```java
import io.agentscope.extensions.durable.jdbc.PostgresBackend;
import io.agentscope.extensions.durable.rocketmq.RocketMqTurnScheduler;

var scheduler = RocketMqTurnScheduler.create(clientConfiguration, "durable");
var backend = PostgresBackend.builder()
        .dataSource(dataSource)
        .notifications(scheduler)
        .build();
```

The submitter publishes due dispatches after the transaction commits. Execution replicas call `runtime.start()` to begin consuming messages. They verify the dispatch generation and acquire a database lease. With this setup, `backend.capabilities().messageDrivenScheduling()` returns `true` and the Runtime stops routine readiness scans. The scheduler still checks for due and missed publications and can dispatch work again after a lost owner's lease expires.

<Accordion title="Capacity settings for scheduling, consumption, and result publication">

| Configuration | Defaults | When to adjust |
| --- | --- | --- |
| `RocketMqTurnScheduler.Options` | `publicationRepairInterval` 2 seconds, `republishAfter` 5 seconds | Control repair scans and the retry delay for unconfirmed publications. |
| Scheduler consumption | `dispatchCacheSize` 64, `signalCacheSize` 64, `receiveWait` 1 second | Match caches to execution capacity and long polling to Proxy limits. |
| `RocketMqRemoteExecutor` | `publicationLimit` 2,048 each for execution and cancellation, `retryInterval` 2 seconds | Bound outstanding sends until confirmation is saved and control retry delays on failed sends. |
| Brain result consumption | `receiveBatchSize` 128, `receiveCacheBytes` 32 MiB, `consumptionThreads` 32 | Monitor envelope counts, bytes, and the time it takes to commit results. |
| `RocketMqWorker` command consumption | `commandCacheMessages` 256, `commandCacheBytes` 16 MiB, `commandConsumptionThreads` 32 | Both message count and byte limits apply. Cancellations have a separate `controlCacheSize`. |
| Hands result publication | `publicationSlots` 32, `publicationQueueCapacity` 256 pages | When both limits are reached, producers wait before writing execution events. |
| Hands execution and delivery | `discoveryInterval` 2 seconds, `publicationRepairInterval` 2 seconds, `providerPollInterval` 1 second | Set intervals for discovering outstanding executions, repairing result delivery, and polling tool providers. |

</Accordion>

## Rolling updates and troubleshooting

Start compatible replicas that can read existing state before removing the old instance from service. Shut components down as described below. Close application-owned stores, connection pools, and clients last.

| Component | Shutdown procedure |
| --- | --- |
| Application or Brain | Stop incoming traffic and call `runtime.drain(timeout)`. This stops new claims and waits for current calls to reach a recoverable boundary. Check the return value, then close subscriptions and the Runtime. If you use MQ scheduling, close the `scheduler` next. Close the backend last. |
| `SseHandsWorker` | Connect a replacement to the same ledger and private endpoint. Call `drain(timeout)` on the old Worker to stop command intake and new claims, then wait for current admission, provider calls and result acknowledgements. Call `close()` afterwards. |
| `RocketMqWorker` | Call `drain(timeout)` to stop admission and wait for current calls and pending publications, then call `close()`. |
| Embedded `WorkerRuntime` | Use `drain(timeout)` to wait for current calls to return, then call `close()`. Detached external jobs may keep running. |

A timeout returns `false`. Until closed, an SSE Worker keeps retrying result delivery, including POSTs in backoff. You can call `drain` again to wait longer. A draining Worker cannot restart. Retain the ledger and workspace for its replacement if shutdown is necessary. Drain waits for local provider calls and result acknowledgements. Detached external jobs can keep running.

### Upgrading Java interaction handling

A Session can contain an older pending projection with a literal `interaction:` key. Supplementary characters can put that key over 256 UTF-16 code units even when it fits the JSON limit of 256 code points. The upgraded runtime accepts a response at the original public interaction ID and uses a bounded internal key. A Turn that already reached a terminal state stays terminal.

For native manual interactions the provider call ID (the interaction's `requestId`) can contain up to 256 Unicode code points. Java session IDs and submission/response idempotency keys allow up to 256 UTF-16 code units. For example, 129 supplementary characters use 258 code units. A manual interaction can preserve that provider ID, while a Java response needs a separate request key within its own limit.

If the old writer already parked at `external_execution` using the approval's interaction ID and key, refresh the pending interaction after upgrade. Submit the actual output under that ID with a fresh response request ID. The persisted `confirmation.applied` identifies the earlier decision. Retrying the original approval request returns its original receipt. New two-stage requests have separate public interaction IDs.

For an old shared ID, a bare boolean could be a delayed approval. To return a boolean result, send an explicit `tool_response` with a text block containing `true` or `false`.

Drain old Java Brain and API/backend replicas before enabling long IDs or manual tool results that follow approval. For example, an older adapter can reopen a Turn with an accepted manual result under `interaction-ref:…` and park again on `interaction:call-1` for provider call `call-1`. The result remains unapplied. An older backend can also fail when it derives an event ID from a long response request ID. After approval, respond to the current `external_execution` interaction ID with the tool output. The provider call ID stays the same in both phases.

Before a downgrade, finish affected Turns on the upgraded replicas or restore a consistent pre-upgrade backup. A drain can leave Turns parked for a response. Check pending interactions before handing the store back to an older binary.

### Observe scheduling

| Symptom | Check first |
| --- | --- |
| A Turn stays queued | Inspect scans, claim outcomes, and discovery latency in `runtime.schedulingStatistics()`. Check the head of the queue, available capacity, and compatible definition versions. |
| Brain receives no work with MQ scheduling | Check repair and failure counts in `scheduler.statistics()`, then verify topics, consumer groups, namespace, and leases. |
| Hands admitted a call but has yet to start it | Inspect `readyToStart`, `leased`, and `oldestReadyAgeMillis` in `worker.statistics(limit)`. If `truncated` is true, the figures only cover inspected records. |
| The tool finished but the Turn still waits | Check `pendingPublications` and `oldestPublicationBacklogAgeMillis` and verify the return channel. Use `turn.getToolExecution(executionId)` to check whether the result was applied. Look for other pending conditions on the Turn. |

See [diagnose a Turn that has stopped advancing](/dev/en/docs/durable/features/interruption-recovery#diagnose-a-turn-that-has-stopped-advancing).
