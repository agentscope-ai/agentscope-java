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

Use a `BaseStore` to share files across replicas. By default, hybrid mode sends the paths
listed below to the store and keeps a local workspace. Enable `remoteOnly()` to store all
workspace paths remotely.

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
| `anonymousUserId(String)` | Hybrid fallback when `userId` is absent; remote-only `USER` and `SESSION` reject the fallback ID | `"_default"` |
| `addSharedPrefix(String)` | Route additional workspace-relative prefixes to the KV (e.g. `"prompts/"`, `"configs/"`) | none |
| `remoteOnly()` | Keep all workspace paths and the default Thread journal in the shared store, without a host workspace | off |

Use a trailing slash for directory prefixes. Existing extra prefixes without it still match
the named file and child paths, preserving their stored keys. Adding a built-in route again
does not replace its namespace or journal backend.

#### Built-in routing rules

The framework automatically routes the following paths to the shared KV, each in its own namespace segment to prevent key collisions:

| Path | KV namespace segment |
|------|---------------------|
| `AGENTS.md`, `MEMORY.md`, `tools.json` | `root` |
| `memory/` | `memory` |
| `skills/` | `skills` |
| `subagents/` | `subagents` |
| `knowledge/` | `knowledge` |
| `plans/` | `plans` |
| `agents/<agentId>/sessions/` | `sessions` |
| `agents/<agentId>/tasks/` | `tasks` |

In hybrid mode, unrouted paths stay local (without shell). In remote-only mode, they also
go to the shared store. The `tools.json` route is a file route, not a startup configuration
source in remote-only mode.

#### Run without a host workspace

Use `remoteOnly()` when a replica must be able to continue a conversation without mounting a
workspace. The example uses a shared PostgreSQL store:

```java
import io.agentscope.extensions.postgresql.store.PostgresBaseStore;

// Initialize the shared table and its prefix index once during deployment.
BaseStore store = PostgresBaseStore.builder(dataSource).build();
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
`USER` (the default) requires a user ID and keeps the existing user-scoped remote paths.
`SESSION` also requires a session ID and scopes it **within the user**. Import older
session-scoped data explicitly when moving from hybrid mode. `AGENT` and
`GLOBAL` deliberately share file data. The application must supply trusted IDs; use a user ID
that includes the tenant when IDs are not already globally unique. Use an adapter from the
[store matrix](#available-basestore-implementations) below.

Do not pass `.workspace(...)`: the builder rejects a local workspace, and there is no local
template fallback. Provision `AGENTS.md`, `knowledge/`, and `skills/` in the appropriate
remote scope before the call, for example with
`agent.workspaceFor(userId, sessionId).writeUtf8WorkspaceRelative(...)`. Import files that used
to be local, such as `notes/a.md`, explicitly. Register build-time subagents with `.subagent(...)`
and configure MCP servers and tool rules with `.toolsConfig(...)`.

The built-in general-purpose subagent and declarations with `WorkspaceMode.SHARED` see
the parent's workspace files. In `SESSION` scope this means the spawning parent's session,
even though the child has its own Thread journal and task route. `ISOLATED` declarations
continue to use their own remote workspace. If a Gateway exposes the shared child with a
distributed registry, a rebuilt child still locates the original parent files and resumes
its own journal. Re-expose older children from the parent to record that binding.

With `disableDynamicSkills()`, ordinary repositories are still snapshotted at build time.
In a remote-only `USER` or `SESSION` workspace, the workspace skill repository is loaded
with the caller's identity at invocation time. Use `disableDefaultWorkspaceSkills()`
to omit the default read-only source; an enabled `skill_manage` still supplies its writable source.

Keep the default Thread journal to continue **committed conversations** without a local state
store. If the journal is disabled, configure a shared `AgentStateStore`.

The workspace provides file tools. Use a sandbox for shell execution. For asynchronous tools or
takeover of an active task, use the [Durable runtime](../durable/index) with its own execution
and storage configuration. Remote-only Harness does not use the legacy inbox or Teams configuration.

For an existing PostgreSQL table, create the prefix index before rollout. Run this SQL outside a
transaction, using your actual table name:

```sql
CREATE INDEX CONCURRENTLY agentscope_store_key_prefix_idx
    ON agentscope_store (namespace_path, item_key COLLATE pg_catalog."C");
```

For a new test database, enable `initializeSchema(true)` on the `PostgresBaseStore` builder
to create the table and index. Use explicit migrations for tables serving live traffic.

Remote directory listings use the shared store. Remove calls to `workspaceIndex(...)` or
`withIndex(...)` when upgrading; they no longer attach a local index to remote file operations.

#### Example: hybrid multi-replica customer-service agent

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

#### Available `BaseStore` implementations

Remote-only workspaces require atomic conditional writes and native prefix key listing. The
following matrix applies to the workspace `BaseStore`, not to state stores or sandbox snapshots.

| Backend | Adapter or factory | Remote-only workspace |
|---------|--------------------|-----------------------|
| Redis | `io.agentscope.extensions.redis.store.RedisStore`, or `RedisDistributedStore.fromJedis(jedis).baseStore()` | Supported |
| MySQL | `io.agentscope.extensions.mysql.store.JdbcStore.builder(dataSource).build()` | Supported with the MySQL adapter's schema |
| PostgreSQL | `io.agentscope.extensions.postgresql.store.PostgresBaseStore.builder(dataSource).build()` | Supported with the prefix index above |
| Unified JDBC | `JdbcDistributedStore.create(dataSource).baseStore()` (`io.agentscope.extensions.jdbc.store.JdbcStore`) | Rejected, including for MySQL and PostgreSQL |
| In memory | `InMemoryStore` | Tests only; not shared across processes |
| MongoDB, OSS, COS | Their respective `BaseStore` adapters | Not supported for remote-only workspaces |

The unified JDBC store is still available in hybrid mode. Its MySQL and PostgreSQL paths
do not guarantee indexed prefix lookup, so `build()` throws `IllegalStateException` when
its workspace store is used with `.remoteOnly()`. Pass the dedicated adapter to
`new RemoteFilesystemSpec(store).remoteOnly()` even when using `JdbcDistributedStore` for
other components.

JDBC batch reads follow the same key matching rules as point reads, retaining request order,
key spelling, and repeated keys. This includes the dedicated PostgreSQL store when the
existing key column uses a case-insensitive collation. When customizing exact-namespace search, override
`storeSearchExact` in unified JDBC or `getSearchExactSql` in the dedicated JDBC extension.
These methods take the literal namespace, while the legacy search hooks take a `LIKE` pattern.
Unified JDBC dialects that customized `storeGetMany` should move their batch query to
`storeBatchSelect` and provide the matching `storeBatchResultKey` for a custom projection.

MongoDB compares workspace addresses using simple (binary) collation for reads, writes,
and deletes. A case alias no longer matches an existing entry in a collection with a
non-simple default collation. Existing non-simple unique indexes can still reject inserting an
alias. Initialization creates the regular namespace/key index and reads index metadata, so it
needs `createIndex` and `listIndexes`. An existing definition conflict on the regular index can
also require `dropIndex` for the existing migration path. Non-simple collections receive two
additional simple indexes for address lookup and key ordering, with storage and write costs.
A conflict on either auxiliary index fails initialization without replacing that index.

OSS and COS stores can opt into an exact namespace layout in hybrid mode. On the respective
`OssBaseStore` or `CosBaseStore` builder, set `keyLayoutVersion(KeyLayoutVersion.V1)` and
choose a fresh `keyPrefix` that does not overlap any V0 deployment. The default continues
to read and write the V0 layout. V1 keeps namespace components separate from the item
path and lists only matching keys. It cannot infer the owner of an ambiguous old key. If you
need to migrate, copy items using their known namespaces and check the result before switching
over. V1 does not provide atomic conditional writes and cannot be used for `remoteOnly()`.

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
| `releasePolicy(SandboxReleasePolicy)` | Post-call release policy (`DELETE` destroys after each call; `RETAIN` keeps live instances across calls on supported backends such as E2B and AgentRun) | `DELETE` |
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

Projection compares content by SHA-256; unchanged files skip hydration. Customize which paths are included via `workspaceProjectionRoots(List)`, or disable entirely with `workspaceProjectionEnabled(false)`.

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
| `SESSION` | Each session is independent | `agents/<agentId>/sessions/<sessionId>/...` (hybrid); remote-only scopes sessions within the user | Multi-user SaaS, each conversation fully isolated |
| `USER` (default) | Same `userId` shares across sessions | `agents/<agentId>/users/<userId>/...` | Same user's multiple sessions share long-term memory |
| `AGENT` | All users/sessions of this agent share | `agents/<agentId>/shared/...` | Public-knowledge-base type agent |
| `GLOBAL` | One shared slot for everything | `global/...` | Use with care |

### Fallback rules by mode

- In sandbox mode, `USER` falls back to `SESSION` when only `sessionId` is present. If no
  isolation key can be resolved, the sandbox starts fresh.
- In hybrid shared-store mode, `USER` uses `anonymousUserId(...)` for a missing user ID.
- In remote-only mode, `USER` and `SESSION` reject missing required IDs instead of falling back.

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

For a remote-only workspace, provide the IDs required by the
[selected scope](#run-without-a-host-workspace); there is no anonymous fallback for `USER`
or `SESSION`.

### Runtime data vs static assets

**Runtime data** (conversation logs, tasks, memory) follows `IsolationScope` / `userId` and is automatically isolated.

**Host templates**, such as `AGENTS.md` and `knowledge/` in a hybrid workspace, provide a
shared baseline. A local workspace can use per-user directories, for example for skill overrides:

```
workspace/
├── skills/code-reviewer/SKILL.md     ← shared (visible to everyone)
└── alice/
    └── skills/code-reviewer/SKILL.md ← only applies to Alice; overrides shared
```

In a remote-only workspace, files such as `AGENTS.md`, `knowledge/`, and `skills/` follow
the selected store scope too. For example, a `USER`-scoped asset written for Alice is not a
shared template for Bob.

---

## How skills and tools behave in each mode

### Skills

Harness renders the visible repository skills as a request-only `<available_skills>` block. Skill file loading goes through the `AbstractFilesystem` interface in all three modes:

| Mode | How skills load |
|------|----------------|
| Local | Read directly from `workspace/skills/` on local disk; `<userId>/skills/` for per-user overrides |
| Hybrid shared store | `skills/` routes to the store, with a local template fallback |
| Remote-only shared store | Workspace skills come from the remote `skills/` route for the current scope, with no local fallback |
| Sandbox | Host `skills/` are injected into the sandbox's `/workspace/skills/` via workspace projection at startup |

With a host workspace, skill priority runs from `projectGlobalSkillsDir` to
`skillRepository`, then `workspace/skills/` and `<userId>/skills/`. Remote-only mode does
not accept a host skill directory; use the remote workspace or a repository that does not
require a host skill directory.

### File tools (read_file / write_file / edit_file / ...)

All file tools call through the `AbstractFilesystem` interface, passing the current `RuntimeContext` on every operation. The filesystem implementation decides the actual read/write location. Agent code is completely unaware of the mode.

| Mode | Read/write behavior |
|------|-------------------|
| Local | `OverlayFilesystem`: writes land in workspace (upper); reads check workspace first, then project (lower). With `projectWritable(true)`, non-metadata writes are routed to the project directory |
| Hybrid shared store | Routed paths read from the store first and fall back to local templates; writes to unrouted paths stay local |
| Remote-only shared store | All workspace reads and writes use the store; local files are never used as a fallback |
| Sandbox | All file operations forwarded into the sandbox container |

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

With a host workspace, the builder reads `tools.json` once at `build()` to register MCP servers
and apply allow/deny rules, unless `.toolsConfig(...)` supplies the configuration explicitly
or `.disableToolsConfig()` disables it. In hybrid shared-store mode the lookup can fall back to
the local template. Rebuild the agent after changing the file to apply new settings.

With `.remoteOnly()`, use `.toolsConfig(...)` in the deployment code. The builder never reads
`tools.json`, even if the file exists in the remote store. Writing it through a file tool does
not register MCP servers or change tool rules.

---

## Local template fallback in hybrid mode

In hybrid mode, reads for routed files such as `AGENTS.md`, `MEMORY.md`, and
`knowledge/KNOWLEDGE.md` can fall back to local templates. Writes to routed files go to
the shared store, so later reads use the stored version. With `.remoteOnly()`, provision
these assets in the remote store instead; a file missing there has no local fallback.

## File operation boundaries

Remote file operations reject null or blank file paths and `..` path segments, including
backslash spellings. Batch uploads and downloads return one result per input in the same
order: an invalid path, null upload payload, missing file, or malformed downloaded data
fails that item while valid items continue. Historical Durable transfers keep their recorded
key spelling and operation sequence.

Large positive line limits do not overflow when reading local, remote, or sandbox files.
Local directory-open and recursive-delete I/O errors return failed results. A delete may
have removed some entries before an I/O failure; it does not roll back those changes.

Composite search results preserve the full routed path so they can be read directly.
Root glob patterns are checked against that full path, and relevant backend failures
are returned rather than hidden as empty search results.

## Move compatibility

With direct Harness, `CompositeFilesystem.move` calls must stay within one logical route; they use that
route's native move operation. A cross-route move returns a failed `WriteResult` before
changing either path, even when two exact-file routes share the same backend (for example,
`AGENTS.md` and `MEMORY.md`).
The filesystem cannot safely delete the source after a copy if another writer replaced or
recreated it in the meantime.

Keep renames within a route, or migrate files explicitly while coordinating writers. If you
customize skill draft or archive paths, keep them in the skill route. Filesystems that use
Durable workspace receipts retain the original move behavior so pending invocations can
replay their writes in order; the direct Harness restriction does not apply to that adapter.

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
