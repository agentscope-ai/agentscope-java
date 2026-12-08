---
title: "Tool bindings for custom tools, MCP and sandboxes"
description: "Pin tool contracts, choose execution environments and configure recovery capabilities."
zh_link: /v2.1.0-beta2/zh/docs/durable/core/tool-bindings
---

## Frozen tools on Brain and Hands

Configure tool contracts at deployment. Brain registers the subset an Agent may call. Hands installs the matching contracts and their executors. The call carries the arguments and a digest covering the tool name, version, schema, route and private target. Independent applications can read the same versioned contract as data.

```java
var agent = AgentScopeAdapter.forReAct(ctx -> agentBuilder(ctx), List.of(runTests, getDiff));
```

On Hands, install each binding once and pass the resolver to the SSE or RocketMQ worker. Here `runTests` is a `SandboxOperation.EXEC` binding. `getDiff` is an MCP binding frozen from the Git server's tool descriptor with `McpExecutor.binding(...)`. The host supplies a Session workspace and borrows an authorized Git server connection from `McpConnections`.

```java
var mcp = McpExecutor.pooled(getDiff, request -> gitConnectionFor(request.session()),
        Duration.ofSeconds(30));
var resolver = new HandsToolResolver(Map.of(
        runTests, request -> sandboxes.executor(sandboxFor(request.session()), runTests),
        getDiff, request -> mcp));
```

The resolver checks the name, route and digest before selecting a resource. Authorize the namespace and permitted operations on admission. Hands forwards the bound MCP tool name and arguments to the selected server and checks its live descriptor. Only sandbox calls select a workspace. Exposing an already authorized binding to another Agent changes Brain configuration. Operators install new bindings, permissions and provider connections on Hands before enabling them on Brain.

For a custom tool, deploy the implementation on Hands. Register it in the Hands `Toolkit`, use `AgentScopeToolExecutor.onHands(toolkit, name, version, route)` to produce its contract, and bind it with `new AgentScopeToolExecutor(toolkit, List.of(binding), timeout)`. Distribute the frozen contract to Brain and include it in the Agent's bindings. Hands checks the deployed implementation's schema at startup. Ordinary tools registered only on the Brain Toolkit execute locally.

Native content, metadata and explicit result states survive the handoff. Normal completed
returns use AgentScope's terminal-state interpretation. Invocation exceptions and empty or
suspended returns remain unconfirmed. `ToolCallParam.propagateErrors(true)` preserves
exceptions through Toolkit and annotated tools without enabling retries; default Toolkit
behavior is unchanged. A tool implemented as an in-process method stops when its worker exits. For operation lookup, confirmed cancellation or durable progress, use an executor that provides those capabilities.

`BatchExecutor` supports ORDERED and bounded PARALLEL modes. Its admitted mode, limit and
child identities survive replacement. The final result identifies each child call and execution in manifest order. Hosts authorize each child in the frozen manifest.

## MCP connections and explicit recovery

`McpConnections` owns a bounded pool of clients, including initializing and retiring
connections. Borrow a Lease for the entire discovery or call. Configuration rotation
retires the old client after its last borrower returns; idle clients are evicted. Closing
the pool rejects new borrowers while active leases can finish. Scope connection identities
by tenant and server. Credential resolution remains with the host.

Freeze discovery with `McpExecutor.binding(alias, version, route, server, tool, catalog)`.
Use `new McpExecutor(binding, resolver, timeout)`; the resolver may return
`McpExecutor.Target.leased(pool.borrow(identity, resolvedConfiguration), remoteTool, arguments)`.
Connection configuration supports streamable_http or sse transport, headers/queryParams,
ISO-8601 timeout and initializationTimeout, and propagateMeta. Do not persist resolved
credentials in bindings.

Ordinary MCP has no guaranteed operation lookup or cancellation confirmation. An optional
Durable extension is advertised in tool `_meta["io.agentscope.durable/execution"]`, with
version 1, queryTool, optional cancelTool and an explicit idempotentStart flag. The query
descriptor must declare readOnlyHint. Discovery freezes the main and control descriptors.
Calls carry a stable execution identity and request digest; control results must match
that identity and the shared JSON Schema. Invalid observations remain UNKNOWN. Cancellation
admission is distinct from confirmed termination. Existing operations can use unchanged
control descriptors after the main tool changes. The complete wire contract is in the
source repository's `agentscope-durable/protocol/README.md`.

## Persistent Sandbox bindings

The optional `SandboxBindings` component in `agentscope-extensions-durable-sandbox`
manages existing `SandboxClient` / `Sandbox` providers. A binding contains a namespace,
stable resource key, definition version and frozen configuration references. Sessions in
the same namespace can share a host-authorized binding; calls retain independent execution
identities and frozen `ToolBinding` digests.

```java
var local = new LocalSandboxClient(Path.of("./data/sandboxes"));
var workspace = new WorkspaceSpec();
workspace.getEntries().put("README.txt", new FileEntry("Durable workspace"));
var environment = new SandboxBindings.Binding(
        "demo", "workspace-1", "v1", DurableJson.value(Map.of("provider", "local")));
var sandboxes = SandboxBindings.builder()
        .stateStore(records)
        .resolver(binding -> local.target(workspace))
        .canDelete(binding -> allRelatedExecutionsSettled(binding))
        .build();
sandboxes.start();
Executor executor = sandboxes.executor(environment, shellBinding);
```

`records` is the host's RecordStore; `shellBinding` is a frozen tool whose private target
contains `operation: "sandbox.exec"`. Other operations are `fs.upload`, `fs.download` and
`artifact.publish`. Register the Executor directly or behind WorkerRuntime/RocketMqWorker.
The resolver only resolves configuration/credentials and constructs a Target, without
creating a resource. Cloud providers can use `Target.using(client, workspace, options,
physicalIdentity)` with `withKeepAlive` and `withDestroy`. Resume must attach to the original
instance without reconstructing its workspace. Destroy must be idempotent and confirm absence.

Creation identity is persisted before provider creation. Lost responses never cause automatic
replacement. Known connection state survives initialization failures; reattachment verifies
physical identity and a workspace marker. Unresolved creation requires host-authorized
`reconcileCreation` with original state and independently verified evidence; it neither creates
a resource nor writes a replacement marker. Use `protect(encrypt, decrypt)` to encrypt connection
state; the default stores it directly. Keep plaintext secrets out of binding configuration.

`requestDeletion(binding)` persists intent and rejects new starts. Cleanup waits for the host's
barrier covering **all executions and sessions sharing the binding**, then retries idempotent
destruction under a lease. The default barrier refuses deletion. Query/cancel remain available
while executions settle. `close()` stops maintenance and drops cached handles without destroying
resources. Persistent keepalive discovery survives cache eviction and host replacement.

For an environment that needs early Sandbox preparation, call
`requestPreparation(binding)` during Session admission or replay the request from the
host's admission outbox. The request persists across restart. `start()` processes the
queue, and a host-managed dispatcher can instead call `tickPreparation()`. An execution
using this binding waits in the Worker retry path while preparation is pending. The Worker
records its first tool dispatch only after the sandbox is ready. An
unconfirmed creation retains its original identity for reconciliation.

LocalSandboxClient is an explicit development option requiring POSIX shell and Python 3.
Commands run with host permissions. Inline FileEntry/DirEntry and environment variables are
staged once; replica processes must share the original filesystem. Snapshot restoration,
unsupported entries and recreation of missing directories are rejected. Use a cloud Sandbox
for isolation and independent resource lifetime.

Worker `drain` stops admission and waits for active control calls, not detached tool lifetimes.
RocketMqWorker additionally drains admitted MQ callbacks and the event outbox. Drain before
close, then close borrowed SDK clients and stores. Forced close interrupts owned threads,
releases queued capacity and waits up to five seconds; it does not cancel external effects.
Host callbacks must honor interruption or use bounded IO. A callback closing its own host
cannot wait for itself.
