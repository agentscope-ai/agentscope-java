# Share storage configuration between Harness and Durable

**Proposal for [#4840](https://github.com/agentscope-ai/agentscope-java/issues/4840).** This document asks for a decision on resource ownership and workspace defaults. Only the isolation test uses current APIs. The proposed factory is not available in a release.

A service runs a regular Harness assistant and a recoverable Durable job. Both can use the same JDBC pool. The job must still commit its checkpoint and execution intent atomically, and a replacement host must reject writes from a stale lease. Sharing credentials alone cannot provide either guarantee.

## What can be shared

| Harness surface | Durable counterpart | Boundary |
| --- | --- | --- |
| `AgentStateStore` | `SessionBackend`, checkpoint and `BackendThreadJournal` | Keep ordinary snapshots separate. Only Durable commits its checkpoint with the work it schedules. |
| `BaseStore` | `DurableWorkspaceStore` over session resources | Reuse the filesystem API. Resolve the store for the active binding so reads and writes follow its version and lease. |
| `SandboxSnapshotSpec` | `ObjectStore` for opaque payloads | A bucket may be shared. Use separate prefixes and retention policies. A sandbox snapshot needs its own restore metadata. |
| `SandboxExecutionGuard` and `SessionTurnGate` | Record transactions, ownership and fencing | Keep guards for ordinary agents. Neither guard grants a Durable lease. |
| `MessageBus` | `Wakeups`, `SessionEventPush` and `LiveEvents` | Notifications may share infrastructure. After a missed notification, read authoritative state from the backend. |
| `TaskRepository` and `AsyncToolRegistry` | Persisted executions and work queues | Retain separate task identities and cancellation rules. Never enqueue the same work through both stacks. |
| `TeamClient` | No general equivalent | Keep application configuration explicit. |

`DistributedStore` is a bundle of capabilities. An arbitrary instance need not expose a data source, transactions, ordered scans, conditional writes or a database clock. Do not infer a `RecordStore` from it. The common input for JDBC is the original `DataSource`.

The OSS and COS Harness extensions supply distributed-store components. The Durable objects extension provides `OssObjectStore` and `S3ObjectStore`. Reuse supported clients or credentials only when ownership is explicit. Never infer COS compatibility from a bucket name. Put objects under disjoint application and tenant prefixes. Publish a reference only after the upload succeeds and reclaim unreferenced objects separately from record rollback.

## Proposed assembly

Put a small opt-in assembly helper in the JDBC extension after [#4819](https://github.com/agentscope-ai/agentscope-java/issues/4819). Keep `agentscope-durable-runtime` independent of Core and Harness. Keep optional classes behind the integration entry point so a Harness-only consumer can load the ordinary JDBC path without Durable. The adapter continues to own agent construction. `DurableRuntime` remains the business API.

```java
// Proposed shape, not a current API. The application owns pool.
try (var stores = JdbcStorage.builder(pool).harness().durable().build()) {
    var ordinary = HarnessAgent.builder().distributedStore(stores.harness());
    var backend = stores.backend();  // pass into DurableRuntime assembly
    // Stop and close the runtime and ordinary agent before leaving this scope.
}
```

1. Resolve the dialect provider once from the pool or explicit provider. Build separate configurations for the requested groups. Never mutate a dialect already bound to another consumer. Reuse the existing provider registry.
2. Harness-only delegates to `JdbcDistributedStore.create`. Durable-only uses the backend entry from #4819 with Durable tables enabled and base and skill tables disabled. Combined mode initializes the union, once per group. Skill tables remain independently selectable.
3. Honor create-disabled mode. Validate every requested schema before exposing either handle. Report the failing group and table. Fail on missing capabilities or ambiguous providers. Never silently fall back to a local database.
4. On construction failure, unwind owned resources in reverse order. Do not drop existing tables or close a supplied pool, shared object client or executor. DDL may have committed, so retry initialization idempotently. On normal shutdown, drain execution, close consumers, then close owned backend resources exactly once.
5. A later Spring starter can bind the same options when explicitly enabled. Back off for existing beans. Require a qualifier for multiple pools and reject conflicting ownership declarations at startup.

## Workspace selection at invocation time

Today an adapter factory can use the following expression.

```java
new RemoteFilesystem(binding.workspace(), List.of("workspace"))
```

Propose an opt-in `BIND_IF_UNSET` policy on the Harness integration. Keep the existing explicit policy as the default. After the factory returns a builder, resolve the policy before materializing builder defaults and before the adapter installs its invocation journal.

| Factory configuration | Action under `BIND_IF_UNSET` |
| --- | --- |
| No primary filesystem | Install the expression above for this invocation. |
| Explicit local, remote, sandbox or custom filesystem | Preserve it. Do not call the mutually exclusive filesystem setter. |
| Explicit mounts or workspace settings incompatible with the binding | Fail with a configuration error identifying the setting. Never discard a mount. |
| Shared `DistributedStore` with no explicit filesystem | Use the bound workspace for the primary files. Preserve unrelated store capabilities. |

Expose that decision through a builder operation with access to its existing filesystem settings. Avoid reflection. Apply the same rule to root and child factories. Do not cache a workspace by agent name, route or session alone. A takeover rebuilds the binding and journal even if the pool survives. A fork follows Durable's resource-copy policy. Enabling the option does not copy ordinary Harness files or import old sessions.

## Review and delivery

The regression `DurableWorkspaceStoreTest.workspaceBindingSurvivesReconstructionAndIsolatesSessionsOnOneBackend` checks the current primitive. Two sessions use the same backend, namespace and filename. One cannot read the other's file, and reconstructing the first filesystem still yields its own content. This does not establish cross-host recovery or JDBC portability.

After approval, split implementation into these independently reviewable changes.

1. **JDBC assembly after #4819.** Verify the three modes, absent optional dependencies, schema validation with DDL disabled, concurrent initialization, partial startup and borrowed pool lifetime. Run backend contracts on SQLite, H2, PostgreSQL and MySQL.
2. **Adapter policy.** Test the table above, including both setter orders, explicit overrides, a stale host after takeover and independent child workspaces. Confirm the journal and workspace use the same binding.
3. **Object storage and lifecycle.** Test namespace separation, failed upload, orphan cleanup and shutdown with a shared client. Keep local storage available without a cloud SDK.
4. **Optional starter and migration guide.** Verify existing applications with manual assembly remain unchanged. Switching back to explicit wiring must read the same records without a migration. No schema conversion or dual writes.

The first decision is whether to accept an opt-in factory plus an independent adapter policy. They can ship separately. A single global store switch would make the lifetime of a database pool indistinguishable from the lifetime of a leased workspace.
