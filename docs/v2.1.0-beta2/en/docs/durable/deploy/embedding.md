---
title: "Host and adapter configuration"
description: "Select runtime modules and configure Agent factories, workspace access and custom infrastructure."
zh_link: /v2.1.0-beta2/zh/docs/durable/deploy/embedding
---

## Modules and deployment boundaries

Library JARs live in `durable-runtime`, `durable-worker` and `durable-adapters`. The adapter
aggregator contains the AgentScope Harness adapter plus Claude Managed Agents event and AG-UI
event adapters; `agentscope-examples/durable` is a separate example aggregator. Hosts assemble
the libraries; dependencies do not start services.
The AgentScope adapter depends on runtime, Core and Harness; worker depends only on
runtime (excluding test dependencies). There is no separate codec artifact.

- The `agentscope-durable-runtime` JAR implements the Durable protocol independently of Spring.
  A Spring Boot host selects a Web MVC or WebFlux starter to serve the public API or private Hands channel. Brain uses
  `AgentScopeAdapter` to invoke the native Agent and `DurableRuntime`
  to schedule and recover Turns.
- Backend-only checkpoint operations use
  `io.agentscope.durable.codec.agentscope.AgentScopeCheckpoints` and
  `AgentScopeCheckpointCodec.STATE_VERSION` from `agentscope-durable-adapter-harness-agentscope`.
  These codec operations do not construct or start an Agent, but the artifact brings
  in Harness dependencies. The codec prepares and validates native baselines;
  `SessionBackend` installs them transactionally and checks the target's idle state
  and expected position.
- `QueuedExecutor` from `agentscope-durable-runtime` runs in Brain or a backend service,
  persisting commands and delivering received results to the Backend.
  `WorkerRuntime` and `ExecutionStore` run on Hands, managing execution, recovery,
  cancellation and output. `BatchExecutor` composes child tool executions.
  Depending on the worker JAR does not start Hands.
- A host can embed Brain and Hands in the application process. Separate hosts can use the built-in HTTP
  transport or choose the optional RocketMQ extension, wiring `RocketMqRemoteExecutor` and
  `RocketMqWorker` on the corresponding sides.

## Protocol and backend selection

The SDK contracts are defined in `DurableTypes`, `DurableMessages` and
`DurableProtocol`. Backend and Executor HTTP calls validate the same versioned JSON
Schema shipped in the runtime JAR. Invalid requests are rejected before execution.
Malformed successful replies remain uncertain outcomes; recover using the original
request or commit receipt.

A private Frame includes checkpoint metadata: Harness, definition/state versions,
an independent string position and a canonical digest. The adapter verifies this
binding before native recovery. Public snapshots and events never include that state.
An existing native checkpoint cannot be discarded by sending null.

| Implementation | Persistence and use |
| --- | --- |
| `LocalBackend.open(directory)` | Local durable storage; compatible processes on one host |
| `PostgresBackend.builder().dataSource(dataSource).build()` | Shared PostgreSQL storage for compatible hosts; add the optional PostgreSQL driver |
| `HttpSessionBackend(endpoint)` | Remote access to the same Backend semantics; capabilities come from the server |
| `TransactionalSessionBackend(recordStore)` | Custom atomic storage via RecordStore; explicitly declare persistence and sharing |

`runtime.executionCapabilities()` reports Backend guarantees, Harness recovery/event boundaries
and Executor query/cancel/output support. AgentScope declares native TOOL_BOUNDARY
recovery and DELTA delivery. Recovery resumes at a recorded boundary. If a tool may already have changed external state, verify the original operation before retrying.

Submit text directly or use `DurableMessages.Input` to combine text and media.

```java
import io.agentscope.durable.DurableMessages;
import java.util.List;

var input = new DurableMessages.Input("1", List.of(
        new DurableMessages.Text("Describe this picture"),
        new DurableMessages.Image(
                new DurableMessages.Url("https://example.org/image.png", "image/png"))));
var receipt = runtime.getSession(session).submit("picture-1", input);
```

Text, image, audio and video content support URL/base64 media sources. Arbitrary native
objects are rejected. Final Turn output uses the public Message format; completed
events and snapshots retain its structured content. Native reasoning is excluded.
A Turn can contain multiple assistant messages. Replayed versions of the same message
replace provisional text rather than creating another message. Custom events use
`x.<namespace>.<name>`; reserved lifecycle, tool, message and artifact events have
constrained payloads.

## Agent and tool integration

Agent factories return a fresh `ReActAgent.Builder` or `HarnessAgent.Builder`; the adapter injects the invocation's Thread Journal and builds the Agent. The public `Binding` exposes only the definition, `RuntimeContext` and Durable workspace, not journal storage. The adapter also binds AgentExecutionHost in RuntimeContext for boundary checks, durable input application and finalization recovery; no extra input middleware is required. Tool mappings route native tools through external execution while preserving native permission checks. Use `DelegationExecutor` for declared child Agent tools; resolve targets from the parent's frozen definition version.

Register multiple definition versions under one Harness name or use `resolver` to resolve each `ThreadSpec`. Existing Threads keep their pinned versions. Runtime discovers work through ready indexes, limits admission with `parallelism`, and supports `drain`: stop admission, wait for active execution, then stop this host on timeout so another host can recover.

The Thread transaction commits incremental journal entries, checkpoint updates and any tool or input
facts related to the same boundary. Hosts can use `CommitPolicy` for transactional admission of
model and tool intents, and for terminal commits. Keep the callback local to storage.

`LocalBackend` assembles SQLite, filesystem objects and local notifications. PostgreSQL accepts an `ObjectStore`. The `agentscope-extensions-durable-objects` extension supplies S3/MinIO and OSS stores with immutable session-scoped digest references and verified reads. SDK dependencies are optional; applications select the SDK and own its client lifecycle. Configured external object stores hold large checkpoints, journal entries and private resources by reference. With the database-backed object store, checkpoint and journal payloads are stored with the owning Thread in the same transaction. HTTP provides bounded binary object IO; MQ endpoints can share an object store for large messages. Private bodies do not enter public events.

`binding.workspace()` implements Harness `BaseStore` using versioned Backend GET/SEARCH/PUT/CAS/DELETE calls, so Brain needs no database credentials. Wire `new RemoteFilesystem(binding.workspace(), List.of("workspace"))` into Harness. This store is already session-scoped; use stable relative namespaces. External shared files and Sandbox data belong to their mounts and are not automatically part of private checkpoints.

`AgentScopeCheckpoints.restore` accepts settled native baselines and copies the checkpoint's private resources. Fork rebinds native identities and requires the same namespace, Harness and definition/state versions. The target must be idle; an expected position prevents overwriting concurrent changes.

Completed model outcomes persist before state application and replay during recovery. Auxiliary model calls, Finalization and its workspace IO have stable receipts. Tool intents and result application still use native ThreadJournal boundaries. Arbitrary callbacks and unqueryable external effects are not promised exactly-once execution.

Hands numbers durable decisions for each execution. Brain deduplicates these decisions and applies them in order. Live tool output and progress use an independent channel.

`BatchExecutor` persists child manifests and identities, queries original operations during recovery and stops admitting children after cancellation. The `McpExecutor` in `agentscope-extensions-durable-mcp` preserves MCP content and structured results. Ordinary MCP has no reliable operation lookup or cancellation confirmation, so uncertain effects remain UNKNOWN; the Worker ledger prevents blind retries.
