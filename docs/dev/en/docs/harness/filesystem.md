---
title: Filesystem
description: 'Three deployment modes: local + shell / shared store / sandbox; IsolationScope
  dimensions; multi-user isolation; how skills and tools behave in each mode'
zh_link: /dev/zh/docs/harness/filesystem
---

## Role

`HarnessAgent` abstracts the agent's view of the **workspace** away from "must be local disk" into a uniform interface. All file tools (`read_file` / `write_file` / `edit_file` / `grep_files` / `glob_files` / `list_files`) and the optional `execute` (shell) go through this abstraction.

The payoff: you can switch between three deployment modes **without changing agent code**:

- Local + shell — single process, local, trusted env;
- Shared store — multiple replicas / pods share the same long-term memory;
- Sandbox — files and commands run in an isolated container; the same workspace state is restored across calls.

## Three declarative modes

Pick one with `filesystem(...)` on `HarnessAgent.Builder` (no call = mode 3 by default):

| Mode | Config | Shell? | When to use |
|------|--------|--------|-------------|
| **1 · Shared store** | `filesystem(new RemoteFilesystemSpec(store))` | No | Multiple replicas share `MEMORY.md` / conversation logs / subtask records via KV; **no shell on the host** |
| **2 · Sandbox** | `filesystem(new DockerFilesystemSpec()...)`, or K8s / Daytona / E2B / AgentRun | Yes (inside sandbox) | Isolated execution, cross-call workspace recovery, optional snapshots + distributed |
| **3 · Local + shell** (default) | `filesystem(new LocalFilesystemSpec()...)` or **omit it** | Yes (host `sh -c`) | Single process / local / trusted env / scripts and tests |

> `filesystem(...)` is mutually exclusive with `abstractFilesystem(...)`; the latter is an escape hatch for fully self-managed filesystems and rarely needed.

---

### Mode 1: shared store (`RemoteFilesystemSpec`)

For "multi-replica, but the user's long-term memory must stay in sync". Pass a `BaseStore` implementation (Redis / JDBC / in-memory) and the framework automatically routes workspace files into the KV store by path prefix:

```java
// minimal config (recommended: use DistributedStore for one-line setup)
DistributedStore store = RedisDistributedStore.fromJedis(jedis);

HarnessAgent agent = HarnessAgent.builder()
    .name("store-agent")
    .model(model)
    .workspace(workspace)
    .distributedStore(store)
    .filesystem(new RemoteFilesystemSpec()   // baseStore auto-injected from store
        .isolationScope(IsolationScope.USER))
    .build();
```

#### All configuration options

| Method | Description | Default |
|--------|-------------|---------|
| `isolationScope(IsolationScope)` | Namespace isolation dimension (see [IsolationScope](#isolationscope--bucketing-across-users-and-replicas) below) | `USER` |
| `anonymousUserId(String)` | Fallback identifier when `userId` is absent | `"_default"` |
| `addSharedPrefix(String)` | Route additional workspace-relative prefixes to the KV (e.g. `"prompts/"`, `"configs/"`) | none |

#### Built-in routing rules

The framework automatically routes the following paths to the shared KV, each in its own namespace segment to prevent key collisions:

| Path | KV namespace segment |
|------|---------------------|
| `AGENTS.md`, `MEMORY.md`, `tools.json` | `root` |
| `memory/` | `memory` |
| `skills/` | `skills` |
| `subagents/` | `subagents` |
| `knowledge/` | `knowledge` |
| `agents/<agentId>/sessions/` | `sessions` |
| `agents/<agentId>/tasks/` | `tasks` |

Paths not in the table above fall through to a local `LocalFilesystem` (no shell).

#### Run without a host workspace

Use `remoteOnly()` when a replica must be able to continue a conversation without mounting a
workspace. The example uses a shared PostgreSQL store:

```java
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.store.JdbcStore;

// Initialize the shared table and its prefix index once during deployment.
var dialect = AbstractJdbcDialect.from(dataSource).build();
var store = JdbcStore.builder(dataSource).dialect(dialect).build();
try (HarnessAgent agent = HarnessAgent.builder()
        .name("customer-service")
        .agentId("customer-service")
        .model(model)
        .filesystem(new RemoteFilesystemSpec(store).remoteOnly())
        .build()) {
    // IDs come from the authenticated application and remain the same on each replica.
    RuntimeContext context = RuntimeContext.builder()
            .userId(tenantScopedUserId)
            .sessionId(sessionId)
            .build();
    agent.call("Continue my conversation", context).block();
}
```

Set an explicit, stable `agentId` and use the same store and isolation scope on each replica.
`USER` (the default) requires a user ID and shares files across sessions of that user.
`SESSION` requires both IDs and keeps files separate when two users use the same session ID.
Existing hybrid sessions retain their addresses. Moving one to remote-only `SESSION`
changes its storage namespace; explicitly import the old journal and files into the
verified owner's scope before continuing it there.
`AGENT` shares files within an agent; `GLOBAL` shares files across agents that use the same
store. Neither requires a caller ID for workspace file access. Missing or blank required IDs
are rejected. These settings govern file access; Thread journals and task records
remain separate by agent, user, and session. Remote-only mode does not import legacy
snapshots or read old Hybrid task records from the shared `AGENT` or `GLOBAL` namespaces.
Supply trusted IDs and include the tenant in the user ID if it is not already globally unique.
Use a shared adapter with atomic compare-and-set writes and native prefix listing within an
exact namespace, such as PostgreSQL. Check the
[store matrix](#available-basestore-implementations) below; an in-memory store cannot resume
across processes.

Use stable IDs that fit the configured store; they do not have to be UUIDs. On SQL
stores, the encoded namespace and the full journal key (including its suffix) must
fit the actual columns. The default PostgreSQL table created by the JDBC example
uses 2048-character columns. MySQL and the dedicated PostgreSQL store have narrower
default columns; check the IDs generated for subagents too. If the addresses do not fit,
choose a wider-capacity store or a schema that fits within the database's index limits.
For existing PostgreSQL tables, use plain `TEXT`, `VARCHAR`, or
`CHAR` address columns and set `autoCreateTable(false)` after provisioning tables and indexes.
Recreate store adapters and their data sources after changing column widths.

Do not pass `.workspace(...)`: the builder rejects a local workspace, and there is no local
template fallback. Provision `AGENTS.md`, `knowledge/`, and `skills/` in the appropriate
remote scope before the call, for example with
`agent.workspaceFor(userId, sessionId).writeUtf8WorkspaceRelative(...)`. Import files that used
to be local, such as `notes/a.md`, explicitly. Register build-time subagents with `.subagent(...)`
and configure MCP servers and tool rules with `.toolsConfig(...)`.

Task updates through `workspaceFor(userId, sessionId)` use the bound identity for both
conditional writes and maintenance registration. After a restart the shared workspace manager
can discover those tasks on its first maintenance scan.

Remote file search matches keys case-sensitively with `/` as the separator. For example,
`glob_files` can find `knowledge/runbook:api.md` even on a Windows host.

The built-in general-purpose subagent and declarations with `WorkspaceMode.SHARED` see
the parent's workspace files. In `SESSION` scope this means the spawning parent's session,
even though the child has its own Thread journal and task route. `ISOLATED` declarations
continue to use their own remote workspace. If the parent uses `GLOBAL`, an `ISOLATED`
child uses `AGENT` scope for its workspace files. Both kinds of child resume their own
journal when recreated with the same declaration and identity. Publishing a child through
`expose_to_user` is not supported in remote-only workspaces.

With `disableDynamicSkills()`, ordinary repositories are still snapshotted at build time.
In a remote-only `USER` or `SESSION` workspace, the workspace skill repository is loaded
with the caller's identity at invocation time. Use `disableDefaultWorkspaceSkills()`
to omit the default read-only source; an enabled `skill_manage` still supplies its writable source.

Keep the default Thread journal to continue **committed conversations** without a local state
store. Remote-only mode does not support `journalEnabled(false)`.
Workspace file and memory writes commit separately from the journal. After a process exits,
another replica can see an acknowledged file write even if it recovers an earlier journal
checkpoint. Journal recovery does not restore a workspace snapshot or undo those writes.
The working directory can be read-only. The JVM and dependencies may still need a separate
writable temporary directory, configured with `-Djava.io.tmpdir` for JVM temporary files.

The workspace provides file tools. Use a sandbox for shell execution. Local subagent tasks
can be collected with `wait_async_results(task_ids=...)` or `wait_async_results(wait_all=true)`.
For asynchronous tools or takeover of an active task, use the [Durable runtime](../durable/index)
with its own execution and storage configuration. Remote-only Harness does not use the legacy
inbox or Teams configuration.

#### Example: multi-replica customer-service agent

Three pods each running a `HarnessAgent`, sharing one Redis as the `BaseStore`:

```java
DistributedStore store = RedisDistributedStore.fromJedis(
        new JedisPooled("redis://shared-redis:6379"));

HarnessAgent agent = HarnessAgent.builder()
    .name("customer-service")
    .model(model)
    .workspace(Paths.get("/opt/agent/workspace"))
    .distributedStore(store)                  // stateStore + baseStore in one call
    .filesystem(new RemoteFilesystemSpec()
        .isolationScope(IsolationScope.USER)      // one namespace per user
        .anonymousUserId("anonymous"))            // fallback for unauthenticated callers
    .build();
```

- Each pod's local `AGENTS.md` / `knowledge/` / `skills/` serve as read-only templates (git-synced);
- Runtime outputs (`MEMORY.md`, `memory/`, conversation logs) are stored in Redis automatically — any pod reads the latest state;
- Alice's memory lives under KV key `agents/customer-service/users/alice/memory/...`.

This mode **does not provide shell** — on purpose: for shell, use mode 2 (sandbox) or 3 (local).

#### Store queries and PostgreSQL prefix index

Remote directory tools list keys from the shared store and process matching values in bounded
batches. Remove calls to `workspaceIndex(...)` or `withIndex(...)`; these deprecated methods
no longer attach a local index.

Hybrid directory listings expose registered child mounts even when there is no local parent
directory. A directory move or recursive delete must stay within one logical route, including
all affected descendants. If a tree crosses a mount boundary, the operation fails before changing
files. Durable workspace adapters retain historical mutation order when replaying receipts.

For ordinary moves within a remote-only route, the filesystem validates every destination address
before copying. On a transactional table, the unified JDBC store writes all destinations in one
transaction. A constraint failure preserves existing targets. Supply a DataSource that lends the
standalone store independent connections. The store commits its writes before returning, including
when the pool defaults to `autoCommit=false`. Caller-managed transaction handles are unsupported. The default `BaseStore.putMany` writes keys in
iteration order and may leave earlier destination writes visible on a backend failure.
Source cleanup starts after all copies succeed. A multi-key move does not isolate concurrent writers.

An overlay calls a custom layer's `grep` implementation. During normal workspace use,
`ls`, `grep`, and `glob` return an error if either layer reports truncated sandbox output.
Historical replay retains the original listing and search behavior. Ordinary directory listings preserve literal backslashes
in remote names, so the file `notes\` and the directory `notes/` are both visible.

`BaseStore.listKeys(namespace, prefix, limit, offset)` lists keys in one namespace.
`getMany(namespace, keys)` returns existing items in the requested order. The default
key listing reads values through `search` and continues through short pages until it has
enough matches or receives an empty page. A key listing offset counts prefix matches, so it
cannot be reused as a `search` offset. Custom stores whose search offsets count omitted
entries must implement their own key listing.
By default, OSS and COS list object names directly without downloading values and keep their existing
slash-delimited layout and listing order. Prefixes match the stored key spelling. They read
and sort all matching object names before applying the requested offset and limit.
That legacy layout does not advertise native listing
scoped to an exact namespace.

For exact namespace isolation in OSS or COS, opt in with
`keyLayoutVersion(OssBaseStore.KeyLayoutVersion.V1)` or
`keyLayoutVersion(CosBaseStore.KeyLayoutVersion.V1)` and set a dedicated `keyPrefix`
that does not overlap any V0 store in the bucket. V1 addresses each namespace separately:
`["a"]` with key `b/k` no longer shares an object with `["a", "b"]` and key `k`.
V1 lists only the selected namespace and literal key prefix, without downloading values.
Use prefixes without a leading slash, as keys are stored without one.
Its hexadecimal encoding expands object names; they must still fit the provider's key length limit.
V1 does not read or migrate V0 objects. Keep V0 for existing data, or copy it explicitly
using the original namespace and key, which cannot always be inferred from V0 object names.
Conditional writes still are not atomic across writers.

Built-in database stores that previously searched descendant namespaces now search the requested
namespace. Custom JDBC dialects that override the old `storeSearch` SQL should override
`storeSearchExact` to customize the new exact-namespace query. The new hook takes a literal
namespace, not a `LIKE` pattern.

For the dedicated JDBC extension (`agentscope-extensions-mysql`), override
`getSearchExactSql` instead of the legacy `getSearchSql`; it also takes a literal namespace.
JDBC batch reads preserve the key column's equality rules and return the requested
key spelling, including repeated keys. This also applies to the dedicated `PostgresBaseStore`
when the existing key column uses a case-insensitive collation.
With the generic JDBC store, a remote filesystem move commits only if every destination key
can be stored with the requested spelling. For example, renaming `Draft.md` to `draft.md`
succeeds with SQLite’s default `BINARY` collation. An existing `NOCASE` key column can
cause the move to fail and roll back, preserving the original file.
The built-in SQL dialects match literal key prefixes before pagination, preserving the
column's sort order. On MySQL both JDBC stores bypass loss of key characters in narrower
connection character sets for `listKeys` and `getMany`; point reads retain their existing
encoding behavior.

MongoDB uses simple (binary) collation for address comparisons in point reads, batch reads,
searches, writes and deletes. Case aliases no longer match an existing address in a collection
with a non-simple default collation. Existing non-simple unique indexes can still reject an
alias insert. Reads use the immutable address even if an older CAS changed its spelling in
the metadata. Initialization needs `listIndexes`; non-simple collections also need a simple
address index (`createIndex`, extra storage and write cost). Conflicts on this auxiliary
index fail initialization; migration of the original namespace/key index is unchanged.

Redis retains its historical shared address for `[]` and `[""]`. Listing reads the sorted-set
index in one range request per page. A deep offset still costs server-side traversal.
If a hash is independently expired or evicted, `getMany` skips it. A page containing a
malformed index member fails explicitly; reads do not repair the index.

The dedicated `PostgresBaseStore` uses a prefix range query. An existing table can still
open without the prefix index, but the database may scan more rows. Add the index using
your actual schema and table name, outside a transaction:

```sql
CREATE INDEX CONCURRENTLY agentscope_store_key_prefix_idx
    ON agentscope_store (namespace_path, item_key COLLATE pg_catalog."C");
```

`initializeSchema(true)` creates the prefix index when it creates a fresh store table.
With initialization disabled, building the dedicated store does not connect to PostgreSQL;
it checks the key column type on the first nonempty batch read. PostgreSQL stores batch
`varchar` and `text` keys and use point reads for other types so matching follows the column's
own equality rules. Rebuild the store after changing the key type or pointing it at a different table.
Manage indexes on existing tables through explicit migrations. The PostgreSQL JDBC dialects
(`PostgresDialect` and the legacy `PostgresJdbcStoreDialect`) use the same key range with an
equivalent expression index (`(namespace_path, (item_key::text) COLLATE pg_catalog."C")`); see the
JDBC guide for the index statement.

#### Available `BaseStore` implementations

| Implementation | Module | Atomic journal writes | Exact namespace prefix listing | Across processes |
|---|---|---|---|---|
| `RedisStore` | `agentscope-extensions-redis` | Yes | Yes | Shared Redis |
| `JdbcStore` | `agentscope-extensions-jdbc` | Yes | Yes | Shared database |
| `PostgresBaseStore` | `agentscope-extensions-postgresql` | Yes | Yes | Shared PostgreSQL |
| `JdbcStore` (legacy) | `agentscope-extensions-mysql` | Yes | Yes | Shared database |
| `MongoBaseStore` | `agentscope-extensions-mongodb` | Yes | Yes | Shared MongoDB |
| `CosBaseStore` / `OssBaseStore` | COS / OSS extensions | No | No exact namespace guarantee | Hybrid file storage only |
| `InMemoryStore` | `agentscope-harness` | Yes | Yes | No; for tests |

---

### Mode 2: sandbox (`SandboxFilesystemSpec` family)

For "code may run untrusted operations" or "isolate from the production host". Every file op and shell command goes to the sandbox; the host is untouched.

#### Docker sandbox

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("sandbox-agent")
    .model(model)
    .workspace(workspace)
    .filesystem(new DockerFilesystemSpec()
        .image("ubuntu:24.04")
        .isolationScope(IsolationScope.SESSION)
        .memorySizeBytes(512 * 1024 * 1024L)   // 512 MB memory limit
        .cpuCount(2L)
        .network("host")
        .exposedPorts(8080, 3000)
        .environment(Map.of("NODE_ENV", "development"))
        .snapshotSpec(new LocalSnapshotSpec("/data/snapshots")))
    .build();
```

`DockerFilesystemSpec` — all options:

| Method | Description | Default |
|--------|-------------|---------|
| `image(String)` | Docker image | required |
| `isolationScope(IsolationScope)` | Isolation dimension | `USER` |
| `memorySizeBytes(Long)` | Container memory limit | Docker default |
| `cpuCount(Long)` | CPU limit | Docker default |
| `network(String)` | Docker network | Docker default |
| `exposedPorts(int...)` | Exposed ports | none |
| `environment(Map)` | Container environment variables | none |
| `workspaceRoot(String)` | Workspace mount point inside the container | `/workspace` |
| `additionalRunArgs(String...)` | Extra `docker run` arguments | none |
| `snapshotSpec(SandboxSnapshotSpec)` | Snapshot strategy | `NoopSnapshotSpec` (no snapshots) |
| `workspaceSpec(WorkspaceSpec)` | Workspace mount rules | default |
| `executionGuard(SandboxExecutionGuard)` | Concurrency guard for AGENT / GLOBAL scope | none |
| `workspaceProjectionEnabled(boolean)` | Enable host → sandbox static asset projection | `true` |
| `workspaceProjectionRoots(List)` | Root paths included in projection | `AGENTS.md`, `skills`, `subagents`, `knowledge`, `.skills-cache` |

#### Kubernetes sandbox (agent-sandbox)

The Kubernetes store is fully based on [agent-sandbox](https://github.com/kubernetes-sigs/agent-sandbox): sandbox pods are managed by the agent-sandbox controller in your cluster, and image, resources, and PVCs are all declared cluster-side in a `SandboxTemplate` / `SandboxWarmPool` (not configured from Java). The Java side claims instances from the warm pool via `SandboxClaim`. Install the agent-sandbox controller and create the template and warm pool before use.

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("k8s-agent")
    .model(model)
    .workspace(workspace)
    .filesystem(new KubernetesFilesystemSpec()
        .namespace("agents")
        .warmPoolName("agent-pool")        // SandboxWarmPool name
        .isolationScope(IsolationScope.USER))
    .build();
```

Main `KubernetesFilesystemSpec` options:

| Method | Description | Default |
|--------|-------------|---------|
| `namespace(String)` | namespace of the SandboxClaim | `default` |
| `warmPoolName(String)` | `SandboxWarmPool` name | required |
| `workspaceRoot(String)` | workspace root inside the sandbox; **must be on the PVC mount declared in the template** | `/workspace` |
| `fileApiBaseDir(String)` | runtime file API base directory; must match `workspaceRoot`; blank falls back to base64-over-exec transfer | `/workspace` |
| `apiUrl(String)` | direct runtime API URL (takes precedence when set) | none |
| `gatewayName(String)` / `gatewayNamespace(String)` / `gatewayScheme(String)` | reach the sandbox through the Gateway API | none |
| `serverPort(int)` | runtime HTTP API port | `8888` |
| `kubernetesClient(KubernetesClient)` | custom fabric8 client | kubeconfig auto-loaded |
| `snapshotSpec(SandboxSnapshotSpec)` | snapshot strategy (see the sandbox page for the PVC trade-off) | `NoopSnapshotSpec` |
| `shutdownAfterSeconds(Long)` | Positive lifetime in seconds for new SandboxClaims; `null` inherits client defaults. Resume does not renew it. | `null` (no lifecycle by default) |

When neither `apiUrl` nor `gateway*` is set, a local tunnel via `kubectl port-forward` is used (good for development). The runtime image must satisfy the [runtime image contract](/dev/en/docs/harness/sandbox#runtime-image-contract); **workspace persistence depends on the PVC configured in the template** — see [Sandbox - Kubernetes state persistence](/dev/en/docs/harness/sandbox#kubernetes-state-persistence-pvc-is-the-first-layer).

#### E2B sandbox

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("e2b-agent")
    .model(model)
    .workspace(workspace)
    .filesystem(new E2bFilesystemSpec()
        .apiKey("${E2B_API_KEY}")
        .templateId("my-template")
        .sandboxTimeoutSeconds(300)
        .isolationScope(IsolationScope.SESSION))
    .build();
```

#### Daytona sandbox

> **Daytona maintenance mode:** The upstream [Daytona project](https://github.com/daytonaio/daytona) is no longer maintained. The AgentScope Daytona sandbox module remains available, but it will not receive further updates.

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("daytona-agent")
    .model(model)
    .workspace(workspace)
    .filesystem(new DaytonaFilesystemSpec()
        .apiKey("${DAYTONA_API_KEY}")
        .controlPlaneBaseUrl("https://api.daytona.io")
        .image("python:3.12-slim")
        .cpu(2)
        .memory(4)        // GiB
        .disk(10)         // GiB
        .isolationScope(IsolationScope.USER))
    .build();
```

#### AgentRun sandbox (Alibaba Cloud)

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("agentrun-agent")
    .model(model)
    .workspace(workspace)
    .filesystem(new AgentRunFilesystemSpec()
        .apiKey("${AGENTRUN_API_KEY}")
        .accountId("your-account-id")
        .region("cn-hangzhou")
        .templateName("python3.12")
        .sandboxIdleTimeoutSeconds(600)
        .isolationScope(IsolationScope.USER))
    .build();
```

#### Common options inherited from `SandboxFilesystemSpec`

| Method | Description | Default |
|--------|-------------|---------|
| `isolationScope(IsolationScope)` | Isolation dimension | store-specific (defaults to `USER`) |
| `releasePolicy(SandboxReleasePolicy)` | Post-call release policy (`DELETE` destroys after each call; `RETAIN` keeps live instances across calls on Docker, Kubernetes, E2B, and AgentRun) | `DELETE` |
| `snapshotSpec(SandboxSnapshotSpec)` | Snapshot strategy | `NoopSnapshotSpec` |
| `executionGuard(SandboxExecutionGuard)` | Concurrency serialization guard for shared isolation keys, including same-key `RETAIN` calls | none |
| `workspaceProjectionEnabled(boolean)` | Project static assets from host to sandbox | `true` |
| `workspaceProjectionRoots(List)` | Root paths to include in projection | `AGENTS.md`, `skills`, `subagents`, `knowledge`, `.skills-cache` |

#### Snapshot strategies

Snapshots let the next `call()` restore the previous sandbox state (installed deps, generated files, etc.):

| Implementation | Description |
|---------------|-------------|
| `NoopSnapshotSpec` | No snapshots (default) |
| `LocalSnapshotSpec(Path)` | Snapshots stored on host local disk |
| `RedisSnapshotSpec` | Snapshots stored in Redis |
| `OssSnapshotSpec` | Snapshots stored in object storage (Alibaba Cloud OSS) |
| `RemoteSnapshotSpec` | Snapshots stored in a `BaseStore` |

#### Example: coding assistant (Docker + local snapshots)

```java
HarnessAgent codingAgent = HarnessAgent.builder()
    .name("coder")
    .model(model)
    .workspace(Paths.get(".agentscope/workspace"))
    .filesystem(new DockerFilesystemSpec()
        .image("node:20-slim")
        .isolationScope(IsolationScope.USER)
        .memorySizeBytes(1024 * 1024 * 1024L)
        .snapshotSpec(new LocalSnapshotSpec("/data/sandbox-snapshots")))
    .distributedStore(store)
    .build();

// Alice's first call: npm install inside sandbox, snapshot saved afterward
RuntimeContext rc = RuntimeContext.builder()
    .userId("alice")
    .sessionId("dev-session-1")
    .build();
agent.call(Msg.user("npm install && npm test"), rc).block();

// Alice's second call: snapshot restored, node_modules still present
agent.call(Msg.user("npm run build"), rc).block();
```

#### Workspace projection

When a sandbox starts, the framework tars the workspace's "static assets" and hydrates them into `/workspace` inside the container. These include:

- `AGENTS.md` (persona file)
- `skills/` (skill directory)
- `subagents/` (subagent declarations)
- `knowledge/` (knowledge base)
- `.skills-cache/` (skill cache)

Projection compares content by SHA-256; a preserved workspace can skip hydration when the projection is unchanged. A fresh workspace without a restored snapshot always receives the projection, even when the host files have not changed. Customize which paths are included via `workspaceProjectionRoots(List)`, or disable entirely with `workspaceProjectionEnabled(false)`.

---

### Mode 3: local + shell (default)

What you get with no `filesystem(...)` call: workspace lives at `${cwd}/.agentscope/workspace/`, shell runs on the host:

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("local-agent")
    .model(model)
    .workspace(workspace)
    // .filesystem(...) omitted = local + shell
    .build();
```

#### All configuration options

```java
.filesystem(new LocalFilesystemSpec()
    .executeTimeoutSeconds(120)       // shell command timeout
    .maxOutputBytes(100_000)          // retained output preview budget
    .env("MY_VAR", "value")          // extra environment variables
    .inheritEnv(true)                // inherit parent process env
    .mode(LocalFsMode.ROOTED)        // path policy
    .project(Paths.get("/my/project")) // project root (shell cwd + overlay lower)
    .addRoot(Paths.get("/extra/dir"))) // extra allowed directory
```

| Method | Description | Default |
|--------|-------------|---------|
| `executeTimeoutSeconds(int)` | Shell command timeout (seconds) | 120 |
| `maxOutputBytes(int)` | Retained output preview byte budget per command | 100,000 |
| `env(String, String)` | Add a shell environment variable | none |
| `inheritEnv(boolean)` | Inherit parent process environment | `false` |
| `mode(LocalFsMode)` | Path resolution policy | `ROOTED` |
| `project(Path)` | Project root directory (overlay lower layer + shell cwd) | `System.getProperty("user.dir")` |
| `addRoot(Path)` | Extra host directory the agent may access | none |
| `additionalRoots(Collection)` | Batch-set extra directories | none |
| `projectWritable(boolean)` | Route non-workspace writes to the project directory instead of workspace | `false` |

#### Path resolution policy (`LocalFsMode`)

| Mode | Behavior |
|------|----------|
| `ROOTED` (default) | Absolute paths accepted only under `workspace` + `project` + `additionalRoots`; `..` traversal rejected |
| `SANDBOXED` | All paths anchored to the workspace root; absolute paths and `..` both rejected |
| `UNRESTRICTED` | Absolute paths pass through unchanged. Only for tests or fully trusted environments |

#### Overlay filesystem

Local mode actually produces an `OverlayFilesystem`:

- **Upper** (read-write): `LocalFilesystemWithShell`, rooted at `workspace`, provides shell;
- **Lower** (read-only): `LocalFilesystem`, rooted at `project`.

Reads check workspace first, then fall back to project (copy-on-write semantics). With namespaces enabled and the workspace nested inside the project, the project layer cannot see the workspace subtree: `ls`, `grep` and `glob` skip it, and spelling its physical path reads nothing. Shell `pwd` is the project directory, so `ls` shows project files; the shell and hard links are not bound by this boundary.

#### Project-writable mode (`projectWritable`)

By default all writes land in the workspace — fine for read/analyze scenarios, but if the agent's job is to **generate code** (e.g. scaffold a microservice), files end up in `.agentscope/workspace/` instead of the project directory.

Enable `projectWritable(true)` and the framework routes writes by path:

| Path type | Written to | Examples |
|-----------|-----------|----------|
| Workspace metadata | workspace | `MEMORY.md`, `memory/`, `agents/`, `skills/`, `knowledge/`, `plans/`, `subagents/`, `rules/`, `tools.json` |
| Everything else | project directory | `src/main/java/App.java`, `pom.xml`, `README.md`, `docker-compose.yml` |

```java
.filesystem(new LocalFilesystemSpec()
    .projectWritable(true)      // code files go to the project directory
    .inheritEnv(true))
```

Reads go workspace, then the project write layer, then the shared project. A workspace copy of the same key shadows the project write, so `write`/`edit`/`upload`/`move` refuse and report its timestamp and size.

#### Example: local development assistant

```java
HarnessAgent devHelper = HarnessAgent.builder()
    .name("dev-helper")
    .model(model)
    .workspace(Paths.get(".agentscope/workspace"))
    .filesystem(new LocalFilesystemSpec()
        .project(Paths.get("/Users/alice/my-project"))
        .addRoot(Paths.get("/Users/alice/.config"))
        .mode(LocalFsMode.ROOTED)
        .inheritEnv(true)
        .executeTimeoutSeconds(300))
    .build();
```

The agent can read/write files under `/Users/alice/my-project` and `/Users/alice/.config`, run shell commands with cwd at `/Users/alice/my-project`, but cannot access other host directories.

---

## IsolationScope — bucketing across users and replicas

Both mode 1 (shared store) and mode 2 (sandbox) use the same `IsolationScope` concept to decide **who shares state with whom**:

| Scope | Meaning | Namespace key | Typical use |
|-------|---------|--------------|-------------|
| `SESSION` | Each sessionId is independent | `agents/<agentId>/sessions/<sessionId>/...` | Multi-user SaaS, each conversation fully isolated |
| `USER` (default) | Same `userId` shares across sessions | `agents/<agentId>/users/<userId>/...` | Same user's multiple sessions share long-term memory |
| `AGENT` | All users/sessions of this agent share | `agents/<agentId>/shared/...` | Public-knowledge-base type agent |
| `GLOBAL` | One shared slot for everything | `global/...` | Use with care |

### Fallback rules per scope

- Under `USER` scope, if `RuntimeContext.userId` is absent, falls back to `SESSION` (isolates by sessionId).
- Under `SESSION` scope, if `RuntimeContext.sessionId` is absent, state lookup is skipped and a fresh environment is created.
- `AGENT` scope uses the agent name (fixed at build time) as the namespace key — it never degrades due to missing context fields.

### Concurrency in sandbox mode

`IsolationScope` in sandbox mode is **sequential-reuse** sharing, not live-instance sharing. Concurrent calls at the same scope key each get their own running container; at call end, the last-written snapshot wins. Use `executionGuard(SandboxExecutionGuard)` whenever concurrent callers can share a scope key: it is required for same-key `RETAIN`, and useful for `AGENT` / `GLOBAL` state shared across calls.

### Example: scope combinations for different business needs

**Scenario 1: per-user coding sandbox, preserving installed deps across sessions**

```java
.filesystem(new DockerFilesystemSpec()
    .image("python:3.12")
    .isolationScope(IsolationScope.USER)       // all of Alice's sessions share one snapshot
    .snapshotSpec(new LocalSnapshotSpec("/snapshots")))
```

**Scenario 2: per-conversation disposable sandbox**

```java
.filesystem(new DockerFilesystemSpec()
    .image("ubuntu:24.04")
    .isolationScope(IsolationScope.SESSION))   // each sessionId independent
```

**Scenario 3: shared-knowledge customer-service agent (shared store)**

```java
.distributedStore(store)
    .filesystem(new RemoteFilesystemSpec()
    .isolationScope(IsolationScope.AGENT))     // all users and sessions share memory / skills
```

---

## How multi-user isolation works

`RuntimeContext.userId` is the key to multi-user splitting:

| Mode | What userId does | Physical manifestation |
|------|-----------------|----------------------|
| Local | User-level files land in `workspace/<userId>/...`, e.g. `workspace/alice/skills/code-reviewer/SKILL.md` only applies to Alice | path prefix |
| Shared store | Used as KV namespace prefix `agents/<agentId>/users/<userId>/...` | KV key prefix |
| Sandbox | Used as sandbox snapshot slot key (paired with `IsolationScope.USER`) | sandbox instance isolation |

Without `userId`, single-tenant default applies and everyone shares one root.

### Runtime data vs static assets

**Runtime data** (conversation logs, tasks, memory) follows `IsolationScope` / `userId` and is automatically isolated.

**Static assets** (`AGENTS.md`, `tools.json`, `knowledge/`) are shared across all users and are **not** auto-partitioned by userId. Differentiation is only possible through per-user override directories:

```
workspace/
├── skills/code-reviewer/SKILL.md     ← shared (visible to everyone)
└── alice/
    └── skills/code-reviewer/SKILL.md ← only applies to Alice; overrides shared
```

---

## How skills and tools behave in each mode

### Skills

Harness renders the visible repository skills as a request-only `<available_skills>` block. Skill file loading goes through the `AbstractFilesystem` interface in all three modes:

| Mode | How skills load |
|------|----------------|
| Local | Read directly from `workspace/skills/` on local disk; `<userId>/skills/` for per-user overrides |
| Shared store | `skills/` routes to KV — checks remote first, falls back to local template. Admin edits take effect on the next reasoning turn across all replicas |
| Sandbox | Host `skills/` are injected into the sandbox's `/workspace/skills/` via workspace projection at startup |

The four-layer priority is unchanged (low → high): `projectGlobalSkillsDir` → `skillRepository` → `workspace/skills/` → `<userId>/skills/`.

### File tools (read_file / write_file / edit_file / ...)

All file tools call through the `AbstractFilesystem` interface, passing the current `RuntimeContext` on every operation. The filesystem implementation decides the actual read/write location. Agent code is completely unaware of the mode.

| Mode | Read/write behavior |
|------|-------------------|
| Local | `OverlayFilesystem`: writes land in workspace (upper); reads check workspace first, then project (lower). With `projectWritable(true)`, non-metadata writes are routed to the project directory |
| Shared store | `CompositeFilesystem`: routed paths go through KV overlay (remote upper + local template lower); others go local |
| Sandbox | All file operations forwarded into the sandbox container |

Within one JVM, `edit_file` calls sharing the same sandbox object and path run one at a time, including during transfer fallback. Different paths can proceed in parallel. Each edit matches the latest content. Native Python edits also take an advisory file lock across processes. If the lock is unavailable, the edit fails without uploading. Transfer fallback and shell commands do not share that cross-process lock.

### Shell execution (execute)

| Mode | Shell available? | Where it runs |
|------|-----------------|--------------|
| Local | Yes | Host `sh -c`, cwd = `project` directory |
| Shared store | No | Shell not provided |
| Sandbox | Yes | Inside the sandbox container |

Local shell output exceeding `maxOutputBytes` retains a UTF-8-safe head and tail, with an explicit omitted-byte marker. The byte budget applies to retained output, not the omission and recovery notices. Capture uses bounded memory and streams output to an archive instead of accumulating the full output in memory. The complete captured output is saved through the local filesystem's existing path policy and namespace, under the tool-result eviction directory, and a `read_file` reference is returned only after a successful save. Use that returned path to inspect omitted diagnostics. Saving failures are reported without changing the command's exit code or rerunning it. Timeout results retain available output and label it partial.

`ExecuteResponse.outputDigest` is an optional SHA-256 fingerprint of the captured raw stdout/stderr streams. Shell tool results expose an available digest as `agentscope_output_sha256` metadata; it excludes display notices and archive paths, so it can identify repeated captured output even when the saved path changes. A missing digest means it is unavailable, not that output was empty.

On cancellation or timeout, local execution makes a best-effort attempt to clean up parent and child processes, streams and temporary files. Escaped processes may remain, and the preview budget is not a disk quota; use a sandbox and deployment-level resource controls when stronger isolation or storage limits are needed.

For other execution backends, already-truncated content cannot be reconstructed without a backend-provided reference; the tool does not invent one. Exit 0 remains successful even when output contains business-error text. Failure scope identifies the executable behind simple `cd`, environment-assignment and launcher prefixes, without arguments; ambiguous shell syntax has no scope. This best-effort classification is not a shell parser or a permission boundary.

### tools.json / MCP servers

`tools.json` is read once from a local or hybrid workspace at `build()` time, registering MCP servers and applying allow/deny filters. In a remote-only workspace, use `.toolsConfig(...)` at build time instead.

Under shared-store mode, `tools.json` also follows the "remote upper, local template lower" overlay: modifying `tools.json` via an admin console requires **re-building the agent to take effect** (MCP server registration is a one-time operation).

---

## Two-layer reading in the workspace

Key files like `AGENTS.md`, `MEMORY.md`, `KNOWLEDGE.md` have a "two-layer fallback" on reads: look in your configured filesystem first, fall back to local disk if not found. This is useful for **"template files" in mode 1 (shared store)**: the first replica's local has the template `AGENTS.md` so it works immediately; later replicas read the up-to-date version from the shared store.

Writes always go through the configured filesystem store.

## Fully self-managed: `abstractFilesystem(...)`

If none of the three modes fits, pass a fully self-implemented filesystem:

```java
HarnessAgent.builder()
    ...
    .abstractFilesystem(myCustomFilesystem)   // mutually exclusive with filesystem(...)
    .build();
```

Usually not needed — the three modes cover ~95% of use cases.

## Related Pages

- [Sandbox](/dev/en/docs/harness/sandbox) — runtime details of mode 2 (container lifecycle, snapshot recovery chain)
- [Workspace](/dev/en/docs/harness/workspace) — directory layout, loading mechanics, the "lower layer" of two-layer reads
- [Context](/dev/en/docs/building-blocks/context) — `AgentState` and `AgentStateStore`, `(userId, sessionId)` addressing
- [Skills](/dev/en/docs/harness/skill) — four-layer composition, self-learning loop, the `<available_skills>` block
- [Tools](/dev/en/docs/building-blocks/tool) — `read_file` / `write_file` / `execute` parameters
- [Architecture](/dev/en/docs/harness/architecture) — how filesystem and runtime context cooperate
