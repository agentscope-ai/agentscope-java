---
title: "Deploy with RocketMQ"
description: "Configure Turn dispatch, tool commands, control messages and result consumers."
zh_link: /v2.1.0-beta2/zh/docs/durable/deploy/rocketmq
---

## Production with RocketMQ

![Agent API publishes Turn readiness to RocketMQ. Brain and Hands exchange commands and updates through RocketMQ. Redis carries previews to the API and PostgreSQL delivers committed events.](/v2.1.0-beta2/assets/imgs/durable-deployment/production-mq-en.svg)

**Turn scheduling.** The submitter writes the Turn to PostgreSQL. After the transaction commits, `RocketMqTurnScheduler` publishes a readiness message. Configure its publisher on API-only hosts as well. A Brain consumes the message, checks the Turn revision and dispatch generation, and acquires the lease in a database transaction. Durable dispatch records allow workers to recover missed publications and take over expired leases.

**Tool execution.** Brain uses `RocketMqRemoteExecutor` to publish a tool call to the command topic. Hands uses `RocketMqWorker` to record acceptance before acknowledging the command. It publishes progress and results to the updates topic. Brain deduplicates each update and commits it before acknowledging the message. The control topic carries cancellation and status requests. The execution ledger and the final update tell the caller when the tool has finished.

**Broker configuration.** Deploy a LiteTopic-capable broker and Cluster Proxy. Point both Brain and Hands at the gRPC Proxy endpoint. In the same deployment namespace, create a NORMAL topic for ready Turns, LITE parent topics for Turn signals and owner notifications, and LITE parent topics for Hands commands, controls, and updates. Configure their consumer groups. Replicas in one Hands pool share its command consumer group and execution ledger. Clients receive Session events through the public API. [Topics, consumer groups, and scheduler configuration](/v2.1.0-beta2/en/docs/durable/deploy/rocketmq#rocketmq-execution)

## RocketMQ execution

Brain sends one RocketMQ dispatch message for all approved tools from the same
model action going to the same Hands route. Hands records each tool under its
original `executionId` before acknowledging the message. Redelivery fills any
missing records and reuses admitted work. Cancellation, output and
results use individual execution IDs. Brain delivers the completed results to the
model in its original call order.

Use the MQ Worker's `authorize` callback to validate command identity and scope.
Use `authorizeStart` on RocketMqWorker or WorkerRuntime for current per-tool
business permissions. Return `Optional.empty()` to allow a new start, or a
display-safe reason to produce a durable `DENIED` result. Siblings use their own
permission decisions. Authorization errors use the Worker retry policy. Recovery
and cancellation of an already attempted execution keep the original identity.

Use `worker.statistics(limit)` to distinguish calls ready to start, leased
calls, calls awaiting provider evidence, and work deferred by retry. Compare
`oldestReadyAgeMillis` with the publication backlog age to locate delays before
start or after result commits. When `truncated` is true, the counts and ages
describe the inspected subset.

All Worker deployments reuse the same execution engine. Thread isolation does not
provide process or Sandbox isolation. Brain and Hands may use separate databases;
replicas of one pool share its ledger. Per-container SQLite files are not shared
cross-host storage.

### Wire Brain and Hands

Add the matching-version `agentscope-extensions-durable-rocketmq`. Wire Brain:

```java
var executor = RocketMqRemoteExecutor.builder()
        .clientConfiguration(clientConfiguration)
        .build();
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "v1", adapter)
        .executor("hands", executor).build();
runtime.start();
```

Map AgentScopeAdapter tool bindings to `"hands"`. In the Hands process:

```java
var worker = RocketMqWorker.builder()
        .executor("hands", toolExecutor).recordStore(handsRecords)
        .clientConfiguration(clientConfiguration)
        .authorize(command -> policy.check(command))
        .parallelism(4).build();
worker.start();
```

The Brain transport ledger and ObjectStore automatically reuse the SessionBackend's local storage;
Runtime binds, starts, and closes the remote Executor. Users do not repeat the store, backend, or
route name. The Worker host supplies its execution ledger, tool Executor, and authorization policy.
Committed commands, Worker admissions, and outbox events trigger delivery by execution.
RocketMQ Hands keeps a bounded FIFO on each worker. The first unpublished event and its publication
lease commit together. The worker sends the page after commit. An acknowledgement advances the
cursor and reserves any remaining events for the same worker. A healthy worker renews leases on
pages with a long queue or send time. Shared indexed recovery picks up abandoned or failed sends.
The receiver deduplicates redeliveries by execution and sequence.

`publicationSlots` controls concurrent sends through cursor confirmation (default 32).
`publicationQueueCapacity` adds waiting capacity (default 256 pages). Once this capacity and
all slots are reserved, producers wait before opening an event-writing transaction.
Indexed repair defaults to two seconds. After a tool command send fails, Brain schedules a
retry using `retryInterval` (two seconds by default). Once send confirmation is recorded,
MQ handles delivery.
On `RocketMqWorker`, configure ledger discovery with `discoveryInterval`, event outbox
repair with `publicationRepairInterval`, and provider retry delay with `providerPollInterval`.
Runtime and Worker close MQ clients created from ClientConfiguration. Stores, SessionBackend, and
tool providers remain host-owned.

On the Brain, `RocketMqRemoteExecutor.Builder.publicationLimit` bounds outstanding sends
through receipt persistence (default 2,048 each for EXECUTE and CANCEL). A caller obtains
capacity before staging its command. Receipt writes run independently of discovery. Hands
keeps up to 256 admitted tool IDs waiting locally for each of its start and recovery pools.
When a slot returns, the next queued tool can claim its execution immediately.

Turn dispatches keep their publication reservation while queued locally. A full publisher
queue backpressures the caller. A runner at capacity holds the original MQ delivery until
it can claim the Thread. RocketMQ renews visibility during the wait, and acknowledgement
follows the durable claim. Owner control signals and child result notifications have
separate send capacity from Turn dispatches and optional change notifications.

On the Brain, `RocketMqRemoteExecutor.Builder.receiveBatchSize` limits the number of cached
Hands result envelopes (default 128). Use `receiveCacheBytes` for the independent byte budget
(default 32 MiB) and `consumptionThreads` for concurrent result callbacks (default 32).
The consumer can run at most one callback per cached envelope.
Each Hands worker defaults to 32 command callbacks, a command cache of 256 messages or
16 MiB (whichever limit is reached first), and 32 concurrent result publications.

### Topics and consumer groups

Provision a NORMAL Topic for Turn dispatch and LITE parents for signals and tool traffic.
Use a LiteTopic-capable Broker and Cluster Proxy. The default MQ namespace is `durable`.

| Topic | Consumer group | Type or LiteTopic scope |
| --- | --- | --- |
| `durable-turn-ready` | `durable-turn-ready-runner` | NORMAL |
| `durable-turn-signal` | `durable-turn-signal` | Session + Thread |
| `durable-turn-owner` | `durable-turn-owner` | Brain instance, explicit subscription |
| `durable-hands-commands` | `durable-hands-worker` | Session |
| `durable-hands-controls` | `durable-hands-worker-controls` | Session |
| `durable-hands-updates` | `durable-hands-brain` | Session + execution |

Replace `durable` with your deployment namespace and `hands` with the execution route.
Create the Turn dispatch Topic with `-a '+message.type=NORMAL'` and create its consumer group
without LiteTopic attributes. For each LITE parent and group, set these attributes with the deployment's NameServer and cluster.
Use `SUBSCRIPTION_MODE=EXPLICIT` for the owner group and `WILDCARD` for the others.
In RocketMQ 5.5.1, omit `lite.sub.wildcard` entirely for explicit subscriptions.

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

On Apache RocketMQ 5.5.1, a wildcard group's Broker keeps a bounded set of ready
LiteTopics for each consumer. When these sets fill, the Broker schedules another
dispatch pass. For a Hands command group with many simultaneously ready Sessions,
set `LITE_CLIENT_EVENT_LIMIT` when provisioning the group (for example, `4096`).
Size it against the observed burst per consumer and Broker. The Broker log entry
`client event set is full` and the delay from send confirmation to first POP help
verify the setting.

Configure ACLs, authentication, TLS, and retention for those resources. Replicas of a
tool pool share its execution ledger. Brain replicas share its delivery and Session
records. Deployments with independent databases use separate MQ namespaces.
Worker authorization runs before ledger access.
Keep `enableProxyAutoRenew` enabled on the Cluster Proxy. The Lite push consumer uses
the Proxy's invisibility settings when receiving messages.

With [RocketMQ LiteTopic](https://rocketmq.apache.org/docs/domainModel/03litetopic/),
Hands acknowledges commands after durable admission. Brain retries unconfirmed sends from its
outbox. After the broker confirms a send, RocketMQ handles delivery and redelivery. Handle exhausted
retries through the consumer group's dead-letter queue. Cancellation before execution leaves a
tombstone. Cancellation commands and Hands result events likewise stay in their
outboxes until the broker confirms publication. Brain acknowledges results after
inbox persistence and SessionBackend acceptance.

ExecutionMessages and the Runtime-packaged schema define versions, request digests,
command/event IDs and source sequences. The inbox accepts a continuous prefix;
duplicate events are idempotent and out-of-order events wait for missing events from the broker.
Hands sends terminal outcomes and unresolved decisions to the owning Thread. To stream tool
output and progress, configure the Hands builder (`RocketMqWorker`, `SseHandsWorker` or
`WorkerRuntime`) with `.liveEvents(publisher)` and connect the API Runtime to the same preview
transport. Separate hosts can share `RedisLiveEvents` on the same channel. Subscribe with
`deltas=TOOL_OUTPUT,TOOL_PROGRESS` on the native SSE endpoint. Output previews carry Base64 byte
ranges. Both preview types have no SSE resume ID. A slow or disconnected client may miss previews.
Reconnecting with the last committed cursor recovers decisions and terminal results.
A provider can publish during its start call through `Executor.Preview`, or provide display
progress in a nonterminal result. For a complete log, store an artifact and return its reference
in the terminal result. Hands keeps the provider handle for recovery and keeps preview bytes out of
the execution ledger. A lost preview never delays application of the result.
Arbitrary external effects are not exactly-once; unqueryable outcomes remain UNKNOWN.

Wire envelopes are limited to 1 MiB. Brain uses the SessionBackend's ObjectStore. Configure
the Worker with `objects(...)` pointing to the same accessible store to externalize larger envelopes. Object references
are scoped and digest-checked; inaccessible or invalid payloads are not acknowledged.

### Schedule Turns

To enable the Turn channels, create a `RocketMqTurnScheduler` and pass it to
`PostgresBackend.builder().notifications(scheduler)`, or use `backend.withWakeups(scheduler)`
with a local backend. The execution Runtime starts the consumers. The host closes the
scheduler after its runtimes. The backend reports this setup through
`messageDrivenScheduling`. The database retains FIFO order and dispatch generations.
The submitting host publishes the due dispatch after commit, including on an API-only host.
The envelope records the Turn revision and the reason at dispatch creation. Dispatch consumers check
the Topic and message key. The backend validates the exact Turn and generation
when claiming. The successful claim captures the journal head and workspace version in the
same transaction. The runner loads the Frame after the lease commits. Renewing a Turn lease
reschedules recovery and preserves its dispatch identity. The AgentScope adapter reuses the
Frame and reads the immutable journal range bounded by its recovered branch and watermark.
At reasoning boundaries it reads current control and pending user inputs together. Ordinary
completion preserves the current checkpoint and the commit checks for newly accepted input.
Thread signals notify readers of a committed change. A Brain explicitly subscribes to its
own owner LiteTopic. Control notices carry the committed sequence, status, revision, and
lease epoch. The Brain ignores older notices and uses lease renewals to recover missed changes.
Hints and durable dispatch publications use independent bounded queues. The durable index
retries dispatches after overflow, a missing publication or a runner crash.
A cancellation can interrupt an active invocation immediately. Steer is applied at the
next native reasoning boundary. Queued Model Worker progress uses a tagged model hint with
the call identity, generation, sequence and terminal flag. Consumers repair missing hints
from the durable output ledger.

When Brain discovers runnable work in the database, `pollInterval` controls the polling interval. Session hints
scope that discovery to the changed Session. `releaseDelay` controls how long unsettled work
waits after its lease is released. The scheduler arms a local timer for deadlines returned by
committed state changes and attempts to reserve the captured dispatch when the timer fires.
The durable dispatch index tracks lease expiry and missed publications.
Use `RocketMqTopology.turns(namespace).subscriptions()` and
`RocketMqTopology.route(namespace, executor).subscriptions()` to read the Topic types,
consumer groups, and subscription modes used by the runtime. Provision those resources
with your deployment tooling.

Pass `RocketMqTurnScheduler.Options` to `create` to configure the Outbox repair interval,
the retry delay for unconfirmed dispatch publication, dispatch capacity, and the signal cache.
The defaults are 2 seconds, 5 seconds, and 64 slots or messages per consumer. The fifth
argument, `receiveWait`, defaults to 1 second and must fit the Proxy's long-poll limits.
The `SimpleConsumer` reserves available capacity before each bounded batch. It confirms
deliveries after ownership commits or the backend reports a conclusive outcome. The runner
loads the pinned recovery state after the claim commits. Broker confirmation clears
that dispatch from the publication backlog. Lease expiry schedules a separate dispatch,
and the indexed outbox retries unconfirmed publications in bounded batches. Hands can set
`RocketMqWorker.Builder.controlCacheSize` independently of its command consumer cache.

During a rolling restart, take the host out of service, then call `runtime.drain(timeout)`
for Brain and `worker.drain(timeout)` for Hands before closing their adapters and stores.
Drain stops admission. The AgentScope adapter hands off an in-flight call at its next durable
boundary without pausing the Turn. The replacement Brain can continue from the saved position
subject to its persisted retry schedule.
The Brain stops admitting new dispatches and keeps active Turn leases renewable while draining.
The signal consumer and Outbox remain available until shutdown.
Hands also waits for pending result publications. Allow time for both drain and SDK close in
the deployment termination window. A replacement can recover work left by an expired lease.

### Observe scheduling

Use `runtime.schedulingStatistics()` to export Turn scheduling metrics. Scan counts are
grouped by discovery source. Take the change in `total` over an interval to calculate scan
QPS. `emptyRatio()` divides empty scans by completed scans, excluding failures. Claim
counts distinguish acquired or recovered leases, empty queues, held leases, work that is
waiting or due later, and stale dispatches. Divide each outcome's change by the change
across all outcomes over the same interval to compute its rate. Claim errors have a
separate counter. The discovery latency histogram measures
milliseconds from a dispatch becoming eligible to a new lease being acquired, using the
storage clock. Its bucket counts are per bucket and the final bucket holds values above
the largest bound. Dispatches created before eligibility timestamps were recorded may
have no latency sample.

`activeDispatchDuplicates` counts exact duplicates of active or already queued dispatches
on that Runtime. `scheduler.statistics()` reports Turn outbox repair scans, confirmed repair
publications, publications skipped by the reservation check, and publication failures.
The counters are process-local and use a fixed set of labels without Session or Turn IDs.
Treat a source or outcome that has never occurred as zero.
