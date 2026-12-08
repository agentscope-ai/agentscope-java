---
title: Going to Production
description: 'From single-node prototype to multi-replica deployment: where conversations,
  files and sandboxes must be stored, how to order requests for one session, and how
  to troubleshoot missing history, mixed sessions and lost sandboxes'
zh_link: /v2.1.0-beta2/zh/docs/others/going-to-production
---

> Running a `HarnessAgent` on your laptop is easy. Shipping it to production is another story — replicas must share sessions, users must stay isolated, untrusted code must be sandboxed, and pods must be able to resume mid-conversation after a restart. This page only covers what **changes between single-node and distributed production**: which components must be swapped, what to swap them with, and why the builder throws `IllegalStateException` when you miss something.

**Fastest path to production**: use `DistributedStore` to configure all distributed components at once:

```java
DistributedStore store = RedisDistributedStore.fromJedis(jedis);
// or JdbcDistributedStore.create(dataSource);
// or OssDistributedStore.create(ossClient, bucket, prefix);

HarnessAgent.builder()
    .distributedStore(store)
    .filesystem(...)  // choose your workspace mode
    .build();
```

`distributedStore(...)` supplies storage components. It does not choose the filesystem mode, and the conversation journal follows the filesystem. Without a `.filesystem(...)` call the workspace stays on each replica's local disk, and so does the journal. Start with the decision table below.

## Decide what to share

A deployment moves from one machine to several replicas by sharing three things, one after the other. Each row adds a requirement to the row above it.

| Deployment | Conversations (Thread journal) | Files and long-term memory | Commands | Configuration |
| --- | --- | --- | --- | --- |
| One machine, development | Local disk, in the workspace | Local disk | Host shell | Defaults. `.workspace(path)` only |
| One machine, restarts must keep conversations | Local disk on a persistent volume | Same volume | Host shell, or disable it | Mount the workspace directory on storage that survives the restart |
| Several replicas, no command execution | Shared store | Shared store | Not available | `.distributedStore(store)` and `.filesystem(new RemoteFilesystemSpec())` |
| Several replicas with command execution | Shared store, set explicitly | Inside the sandbox, restored from snapshots | Sandbox | `.distributedStore(store)`, a sandbox filesystem spec, and `.threadJournalStore(...)` |

Two details decide whether the last two rows work.

The store that holds the journal must support atomic writes. The Redis, JDBC, MySQL, PostgreSQL and MongoDB stores do. The OSS store does not, so an `OssDistributedStore` can hold files and sandbox snapshots but not the journal. Combine it with Redis or JDBC through `DistributedStore.builder()`.

A sandbox filesystem cannot hold the journal either, and with a sandbox spec alone the first call fails with `Filesystem does not support durable session storage`. Give the journal its own store:

```java
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.journal.WorkspaceThreadJournalStore;

HarnessAgent.builder()
    .distributedStore(store)
    .filesystem(new DockerFilesystemSpec().image("python:3.12-slim"))
    .threadJournalStore(new WorkspaceThreadJournalStore(
            new RemoteFilesystem(store.baseStore(), IsolationScope.USER.toNamespaceFactory())))
    .build();
```

[State and recovery](/v2.1.0-beta2/en/docs/harness/state) lists every kind of state with its location and scope.

Mixed stores (e.g. JDBC for state + Redis for sandbox locks) are also supported:

```java
DistributedStore store = DistributedStore.builder()
    .agentStateStore(JdbcDistributedStore.create(ds).agentStateStore())
    .baseStore(JdbcDistributedStore.create(ds).baseStore())
    .sandboxSnapshotSpec(RedisDistributedStore.fromJedis(jedis).sandboxSnapshotSpec())
    .sandboxExecutionGuard(RedisDistributedStore.fromJedis(jedis).sandboxExecutionGuard())
    .build();
```

## At a glance: single-node defaults vs. distributed production

| Dimension | Single-node default (dev / demo) | Distributed production swap |
|-----------|----------------------------------|-----------------------------|
| **One-line config** | not needed | **`.distributedStore(RedisDistributedStore.fromJedis(jedis))`** |
| Thread journal (conversations, checkpoints) | Local disk under `<workspace>/<userId>/.agentscope-runtime/` | The shared store, through `RemoteFilesystemSpec` or an explicit `.threadJournalStore(...)` |
| `AgentStateStore` (end-of-call state copy, sandbox bookkeeping) | `JsonFileAgentStateStore` (local JSON) | auto-wired by `distributedStore` |
| Filesystem | `LocalFilesystemSpec` (no call) | `RemoteFilesystemSpec` or `SandboxFilesystemSpec` (`baseStore` auto-injected from store) |
| Sandbox snapshots | `NoopSnapshotSpec` / `LocalSnapshotSpec` | auto-wired by `distributedStore` |
| Sandbox exec serialization | none needed in-process | auto-wired by `distributedStore` |
| Skill source | `workspace/skills/` | `GitSkillRepository` / `MysqlSkillRepository` / `NacosSkillRepository` |
| Observability | no tracing by default | `OtelTracingMiddleware` + OpenTelemetry SDK |

### DistributedStore capability matrix

| Capability | Redis (`agentscope-extensions-redis`) | OSS (`agentscope-extensions-oss`) | JDBC (`agentscope-extensions-jdbc`) |
|------------|:-----:|:---:|:-----:|
| `AgentStateStore` | `RedisAgentStateStore` | `OssAgentStateStore` | `JdbcAgentStateStore` |
| `BaseStore` | `RedisStore` | `OssBaseStore` | `JdbcStore` |
| `SandboxSnapshotSpec` | `RedisSnapshotSpec` | `OssSnapshotSpec` | `JdbcSnapshotSpec` |
| `SandboxExecutionGuard` | `RedisSandboxExecutionGuard` | — (object storage can't do locks) | `JdbcSandboxExecutionGuard` |

Each component solves a different production problem:

- `AgentStateStore`: holds a copy of the latest working state, written at the end of each call, and the record of which sandbox belongs to which user or session. With the journal enabled, which is the default, it is not what another replica continues a conversation from. It is the only carrier of the conversation when you turn the journal off with `.journalEnabled(false)`.
- `BaseStore`: provides shared KV-backed workspace storage for `RemoteFilesystemSpec`, carrying the Thread journal and paths such as `MEMORY.md`, `memory/`, `skills/`, and task records. In multi-replica deployments, it is what lets another pod, or a restarted one, continue the same conversation and see the same long-term memory and files.
- `SandboxSnapshotSpec`: persists sandbox workspace snapshots. When a sandbox container is destroyed, a pod restarts, or the next request lands on a new node, it restores the previous workspace instead of losing `pip install` output, generated files, or temporary project state.
- `SandboxExecutionGuard`: serializes command execution for the same sandbox slot across nodes. With shared scopes such as `AGENT` or `GLOBAL`, multiple replicas may try to execute against the same sandbox at once; the guard uses Redis/JDBC locking to avoid concurrent workspace writes and sandbox start/stop races.

> OSS does not provide a `SandboxExecutionGuard` — object storage is unsuitable for distributed locking. OSS users who need sandbox concurrency control can mix in a Redis guard via `DistributedStore.builder()`.

**What `build()` checks, and what it does not:**
- `filesystem(SandboxFilesystemSpec)` with a local `AgentStateStore` → `build()` logs a **warning**, because the sandbox record would not survive a restart. In production always supply a `distributedStore`.
- `.journalEnabled(false)` with `filesystem(RemoteFilesystemSpec)` and a local `AgentStateStore` → `build()` throws `IllegalStateException`, because the state store would be the only carrier of the conversation.
- A shared state store combined with the default local filesystem builds without a warning, and replicas then keep separate journals. `build()` cannot detect this. See [History is missing after switching replicas](#history-is-missing-after-switching-replicas).

## 1. State store: the end-of-call copy and sandbox bookkeeping

> **Recommended**: use `distributedStore(...)` for one-line setup. The detailed table below is for advanced users who need individual control over `AgentStateStore`.

With the journal enabled, `AgentState` (conversation context, compaction summary, permission rules, Plan Mode state, tool state) is restored from the Thread journal, and the journal is what must be shared for another process to continue a conversation. The [`AgentStateStore`](/v2.1.0-beta2/en/integration/session/index) still has three jobs. It receives a copy of the working state at the end of each call. A `main` Thread that has no journal yet starts from that copy, which is how conversations saved by earlier versions are picked up. And sandbox mode records in it which sandbox belongs to which user or session, so a sandbox deployment needs it shared.

With `.journalEnabled(false)` the state store is the only place the conversation is kept, and the choice below decides whether it survives a restart or reaches another replica.

| Implementation | Module | When to use |
|----------------|--------|-------------|
| `InMemoryAgentStateStore` | `agentscope-core` | unit tests; everything dies on process exit |
| `JsonFileAgentStateStore` | `agentscope-core` | single-machine dev; one directory per `(userId, sessionId)`. **HarnessAgent default**, rooted at `~/.agentscope/state/<agentId>/`; **single-machine** |
| `RedisAgentStateStore` | `agentscope-extensions-redis` | **multi-replica production default**; supports Jedis / Lettuce / Redisson (Standalone / Cluster / Sentinel) |
| `JdbcAgentStateStore` | `agentscope-extensions-jdbc` | when state must live in a relational store (audit / reporting / joins) |

**Redis with any of the three client adapters** through `RedisAgentStateStore.builder()`:

```java
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
import redis.clients.jedis.JedisPooled;

// Jedis Standalone
AgentStateStore stateStore = RedisAgentStateStore.builder()
        .jedisClient(new JedisPooled("redis://localhost:6379"))
        .keyPrefix("myapp:session:")
        .build();

// Lettuce Cluster (better for write-heavy)
// .lettuceClusterClient(RedisClusterClient.create(...))

// Redisson (if you already use Redisson elsewhere)
// .redissonClient(redisson)
```

**Per-tenant isolation.** A bare `sessionId` only covers single-tenant. In production, set both `userId` and `sessionId` on each call's `RuntimeContext` so multi-tenant calls can't cross-read — the store addresses each slot by the `(userId, sessionId)` pair (`RedisAgentStateStore` folds `userId` into the Redis key; `JdbcAgentStateStore` folds it into the slot id). Compose any other dimensions (tenant, agent) into the `sessionId` string yourself:

```java
agent.call(msg, RuntimeContext.builder()
        .userId(tenantId + ":" + userId)
        .sessionId(agentId + ":" + sessionId)
        .build()).block();
```

Full mechanics in [Context & AgentState](/v2.1.0-beta2/en/docs/building-blocks/context).

## 2. Filesystem mode & `IsolationScope`: deciding "who shares files with whom"

Three modes recap (details in [Filesystem](/v2.1.0-beta2/en/docs/harness/filesystem)):

| Mode | Config | Shell? | Use it when |
|------|--------|--------|-------------|
| **Local + shell** | `filesystem(new LocalFilesystemSpec()...)` or omit | ✅ host `sh -c` | single process / trusted environment |
| **Shared store** | `filesystem(new RemoteFilesystemSpec(store))` | ❌ (use sandbox if you need shell) | multi-replica / multi-pod sharing long-term memory |
| **Sandbox** | `filesystem(new DockerFilesystemSpec()...)` and four siblings | ✅ inside the sandbox | untrusted code / cross-call recovery / hard user isolation |

**`IsolationScope` is the multi-user isolation key.** Both shared-store and sandbox modes use the same scope to decide how namespaces are bucketed:

| Scope | Meaning | Typical use |
|-------|---------|-------------|
| `SESSION` (sandbox default) | one slot per sessionId | multi-user SaaS, each conversation independent |
| `USER` (Remote default) | same `userId` shares across sessions | one user on multiple devices sharing long-term memory |
| `AGENT` | all users/sessions of the agent share | public-knowledge-base agents |
| `GLOBAL` | one shared slot for everything | use with care |

```java
// distributedStore auto-injects baseStore into RemoteFilesystemSpec
DistributedStore store = RedisDistributedStore.fromJedis(jedis);

HarnessAgent.builder()
    .distributedStore(store)
    .filesystem(new RemoteFilesystemSpec()
            .isolationScope(IsolationScope.USER)
            .anonymousUserId("_default"))   // fallback when userId is absent
    .build();
```

`anonymousUserId` is a production detail — `RuntimeContext.userId` is often null (system tasks, scheduler triggers, admin operations). Don't fall back to the empty string, or every anonymous caller ends up in one shared bucket.

## 3. Remote-mode `BaseStore` stores: KV choice — and why OSS is the wrong fit

`RemoteFilesystemSpec` sits on top of a `BaseStore` interface. Two built-in implementations:

| Implementation | Dependency | Concurrency safety | Use it when |
|----------------|------------|--------------------|-------------|
| `RedisStore` | `agentscope-extensions-redis` | Lua-based CAS `putIfVersion`, `ZRANGEBYLEX` for prefix search | the default; multi-replica sharing |
| `JdbcStore` | `agentscope-extensions-jdbc`; auto-detects MySQL / PostgreSQL / SQLite / H2 dialect | single-statement CAS UPDATE | existing relational infra / need joins |
| `InMemoryStore` | — | — | tests |

```java
// Recommended: one-line configuration via DistributedStore
DistributedStore store = RedisDistributedStore.fromJedis(
        new JedisPooled("redis://prod-redis:6379"));

HarnessAgent agent = HarnessAgent.builder()
        .name("multi-tenant-agent")
        .model(model)
        .workspace(workspace)
        .distributedStore(store)           // auto-wires stateStore + baseStore
        .filesystem(new RemoteFilesystemSpec() // baseStore injected from store
                .isolationScope(IsolationScope.USER)
                .workspaceIndex(WorkspaceIndex.open(workspace)))  // speeds up ls/glob
        .build();

// Or with JDBC:
DistributedStore jdbcStore = JdbcDistributedStore.create(dataSource);
```

### What about OSS / NAS / S3?

**Do not implement a `BaseStore` against OSS** — `MEMORY.md` / `memory/YYYY-MM-DD.md` / `agents/<id>/context/<sid>/` get written several times a second; OSS latency and per-request cost will blow up immediately. The correct division of labour:

| Data shape | Store | Owner |
|------------|---------|-------|
| High-frequency small KV (memory, session snapshots, task records) | Redis / MySQL (`BaseStore`) | `RemoteFilesystemSpec` |
| Large objects (whole sandbox workspace tar, tens of MB) | OSS / S3 | `OssSnapshotSpec` / custom `RemoteSnapshotSpec` |
| Cross-node shared volume (multiple sandbox instances mounting the same dir) | NAS / EFS | `AgentRunFilesystemSpec.nasConfig(...)` (only AgentRun natively supports this) |

### `RemoteFilesystemSpec` routing table

To prevent key collisions across subsystems, the spec slices the workspace into independent namespace segments:

| Workspace path | Namespace segment |
|----------------|-------------------|
| `AGENTS.md` / `MEMORY.md` / `tools.json` | `root` |
| `memory/` | `memory` |
| `skills/` | `skills` |
| `subagents/` | `subagents` |
| `knowledge/` | `knowledge` |
| `agents/<agentId>/sessions/` | `sessions` |
| `agents/<agentId>/tasks/` | `tasks` |
| Extra: `.addSharedPrefix("prompts/")` | derived automatically |

Each segment is then bucketed by `IsolationScope` (`USER` → `agents/<agentId>/users/<userId>/`). A Redis key ends up looking like `agentscope:store:item:agents\0X\0users\0alice\0memory\0memory/2026-06-02.md`.

### `CompositeFilesystem`: two-layer reads + write-through

`RemoteFilesystemSpec.toFilesystem(...)` actually produces a `CompositeFilesystem`: a base `LocalFilesystem` without shell (fallback for local templates) plus one `OverlayFilesystem` per route (upper = `RemoteFilesystem`, lower = read-only `LocalFilesystem` template).

Effect: **writes always go to Remote; reads check Remote first, fall back to the local template**. That is the "two-layer read architecture" described in [Workspace](/v2.1.0-beta2/en/docs/harness/workspace) instantiated for Remote mode — the local `<workspace>/AGENTS.md` is a seed (synced via team git), and Remote takes over as soon as it has been written to.

### `WorkspaceIndex`: optional SQLite index

```java
.filesystem(new RemoteFilesystemSpec(store).workspaceIndex(WorkspaceIndex.open(workspace)))
```

Speeds up `ls` / `glob` / `exists` / `grep` under Remote mode — without it every call scans the full KV. `WorkspaceIndex` is a best-effort SQLite file (under `<workspace>/.index/`), failures degrade silently without affecting correctness.

## 4. Skill marketplaces: which `SkillRepository` to pick

Skills compose from low to high priority (details in [Skill](/v2.1.0-beta2/en/docs/harness/skill)):

| Layer | Source | Configured by | Use it for |
|-------|--------|---------------|------------|
| 1 | Project global | `.projectGlobalSkillsDir(Path)` | personal dev box; `~/.agentscope/skills/` |
| 2 | Marketplace | `.skillRepository(...)` | cross-project sharing |
| 3 | Workspace shared | `workspace/skills/` | project-specific; checked into git |
| 4 | Per-user | `<userId>/skills/` | user-level override |

### Marketplace stores

| Repository | Module | Notes | Best for |
|-----------|--------|-------|----------|
| `GitSkillRepository` | `agentscope-extensions-skill-git-repository` | team git repo; pulls only when HEAD changes; read-only distribution | early stage / small teams; review skill changes via PR |
| `MysqlSkillRepository` | `agentscope-extensions-skill-mysql-repository` | `DataSource`-driven; `writeable(true/false)` toggle; agent can write back | platform-side central governance; multi-team multi-agent |
| `NacosSkillRepository` | `agentscope-extensions-nacos-skill` | online distribution + config-center change subscription; `AutoCloseable` | Aliyun ecosystem; "change once, take effect fleet-wide" |
| `ClasspathSkillRepository` | `agentscope-core` | shipped with the JAR; Spring Boot fat-JAR compatible | hard-bound capabilities baked into the product |

```java
HarnessAgent agent = HarnessAgent.builder()
        // ...
        .skillRepository(new GitSkillRepository("https://github.com/your-org/team-skills.git"))
        .skillRepository(MysqlSkillRepository.builder(dataSource)
                .databaseName("agentscope")
                .skillsTableName("skills")
                .createIfNotExist(true)
                .writeable(false)                  // read-only distribution; recommended for production
                .build())
        .build();
```

`skillRepository(...)` is additive; later registrations win on name collisions.

### Production checklist

- **Prefer `MysqlSkillRepository(writeable=false)` or `NacosSkillRepository`** — platform-side central governance, agents read-only; write-backs go through an admin console + review flow.
- Don't want the agent to see `workspace/skills/`? `.disableDefaultWorkspaceSkills()`.
- When `enableSkillManageTool` lets the agent draft new skills, **always** pair it with `enableSkillPromotionGate(...)`; never `autoPromote=true` in production.
- `NacosSkillRepository` is `AutoCloseable` — close it from Spring `@PreDestroy` or a `try-with-resources`, otherwise subscriptions leak.

## 5. When you need shell: pick a Sandbox + mandatory Snapshot

When you must use a sandbox:

- the model might run untrusted code (Python / shell / `npm install` / compilation)
- you need to recover the **entire working directory** across calls (`node_modules`, generated files, post-`pip install` environment)
- you need hard user isolation (no peeking into another user's processes)

### Five sandbox stores

| Spec | Module | Use it for |
|------|--------|------------|
| `DockerFilesystemSpec` | `io.agentscope.harness.agent.sandbox.impl.docker` | single-machine / local cluster; container from an image; most familiar |
| `KubernetesFilesystemSpec` | `...impl.kubernetes` | already running K8s; pods / Jobs |
| `DaytonaFilesystemSpec` | `...impl.daytona` | Daytona (dev-env-as-a-service) |
| `E2bFilesystemSpec` | `...impl.e2b` | E2B cloud sandboxes; fastest to ship, no self-managed infra |
| `AgentRunFilesystemSpec` | `...impl.agentrun` | **Aliyun AgentRun**; native NAS / OSS mounts; enterprise-grade |

```java
.filesystem(new DockerFilesystemSpec()
        .image("ubuntu:24.04")
        .isolationScope(IsolationScope.SESSION))
```

### Snapshots are the sandbox's distributed lifeline

Sandboxes are ephemeral by default — the next `call()` may land on a different node in a fresh container, losing every `pip install` and generated file. `SandboxSnapshotSpec` archives the workspace as tar so the next `call()` hydrates it back into a new container.

| Spec | Store | Module | When to use |
|------|-------|--------|-------------|
| `NoopSnapshotSpec` | — | `agentscope-harness` | not for production; sandbox cold-starts every time the container is lost |
| `LocalSnapshotSpec(Path)` | local directory `tar` files | `agentscope-harness` | single-node debugging |
| `OssSnapshotSpec` | Alibaba Cloud OSS | `agentscope-extensions-oss` | **large objects first choice**; natural fit for object storage |
| `RedisSnapshotSpec` | Redis | `agentscope-extensions-redis` | small workspaces + short TTL (watch Redis memory cost) |
| `JdbcSnapshotSpec` | JDBC BLOB | `agentscope-extensions-jdbc` | existing relational DB, no extra middleware |
| Custom `RemoteSnapshotClient` → `RemoteSnapshotSpec` | S3 / GCS / MinIO | — | anything not in the built-in list |

```java
DistributedStore redisStore = RedisDistributedStore.fromJedis(jedis);
DistributedStore ossStore = OssDistributedStore.create(
        ossClient,
        "agentscope-sandbox-snapshots",
        "prod/");                         // key prefix for environment isolation

DistributedStore store = DistributedStore.builder()
        .agentStateStore(redisStore.agentStateStore())
        .baseStore(redisStore.baseStore())
        .sandboxSnapshotSpec(ossStore.sandboxSnapshotSpec())
        .sandboxExecutionGuard(redisStore.sandboxExecutionGuard())
        .build();

HarnessAgent agent = HarnessAgent.builder()
        .name("coding-agent")
        .model(model)
        .workspace(workspace)
        .distributedStore(store)
        .filesystem(new DockerFilesystemSpec()
                .image("python:3.12-slim")
                .isolationScope(IsolationScope.USER))
        .build();
```

With `distributedStore(...)`, the snapshot spec and execution guard are auto-injected — no manual configuration needed. To customize the OSS bucket or prefix, prefer configuring `OssDistributedStore` when you create it; only set `SandboxSnapshotSpec` explicitly on `SandboxFilesystemSpec` when you need a fully custom snapshot implementation.

### Sandbox exec serialization: `SandboxExecutionGuard`

Under `SESSION` / `USER` scope, buckets are already partitioned by session/user and concurrent `exec`s don't collide. Under `AGENT` / `GLOBAL` scope with multiple replicas, N nodes can race to `exec` on the same sandbox slot. `distributedStore(...)` auto-injects the appropriate execution guard:

| Implementation | Module | Mechanism |
|---------------|--------|-----------|
| `RedisSandboxExecutionGuard` | `agentscope-extensions-redis` | Redis `SET NX PX` lease |
| `JdbcSandboxExecutionGuard` | `agentscope-extensions-jdbc` | dialect-based: MySQL `GET_LOCK()`, portable table lock otherwise |

The recommended path is still to inject the guard through `DistributedStore`:

```java
DistributedStore store = RedisDistributedStore.fromJedis(jedis);

HarnessAgent.builder()
        .distributedStore(store)
        .filesystem(new DockerFilesystemSpec()
                .image("ubuntu:24.04")
                .isolationScope(IsolationScope.GLOBAL))
        .build();
```

Only override the guard explicitly when you need custom lock parameters, such as a lease TTL:

```java
HarnessAgent.builder()
        .distributedStore(store)
        .filesystem(new DockerFilesystemSpec()
                .image("ubuntu:24.04")
                .isolationScope(IsolationScope.GLOBAL)
                .executionGuard(RedisSandboxExecutionGuard.builder(jedis)
                        .leaseTtl(Duration.ofMinutes(30))
                        .build()))
        .build();
```

You can also implement `SandboxExecutionGuard` yourself to plug in Zookeeper, etcd, or any other lock mechanism.

### Workspace projection: pushing seed files into the sandbox

`SandboxFilesystemSpec` projects `AGENTS.md, skills, subagents, knowledge, .skills-cache` (five roots) into the sandbox at start time by hydrating a content-hashed tar archive (incremental rewrites). Tweak it:

```java
.filesystem(new DockerFilesystemSpec()
        .image("...")
        .workspaceProjectionRoots(List.of("AGENTS.md", "skills", "knowledge"))   // drop subagents/.skills-cache
        // .workspaceProjectionEnabled(false)   // fully disable
)
```

### AgentRun-specific: NAS / OSS mounts

`AgentRunFilesystemSpec` is the only sandbox filesystem that natively supports **multiple sandbox instances mounting the same directory** (via NAS). When the business case is "one user sees the same workspace across different sessions", AgentRun + NAS is more efficient than re-hydrating snapshots every time:

```java
.filesystem(new AgentRunFilesystemSpec()
        .apiKey(System.getenv("AGENTRUN_API_KEY"))
        .accountId(System.getenv("ALI_ACCOUNT_ID"))
        .region("cn-hangzhou")
        .templateName("python-3.12")
        .nasConfig(new AgentRunNasMountConfig().fileSystemId("...").mountTargetDomain("...").mountDir("/workspace"))
        .addOssMount(new AgentRunOssMountConfig().bucketName("data").mountDir("/mnt/oss")))
```

Full fields in the `AgentRunNasMountConfig` / `AgentRunOssMountConfig` source.

## 6. Multi-replica deployment checklist (combined)

Pulling the single-component picks above into one table:

| Concern | Recommended combo |
|---------|-------------------|
| Conversations (Thread journal) | `RemoteFilesystemSpec` over a `BaseStore` with atomic writes (Redis, JDBC, MySQL, PostgreSQL, MongoDB), or an explicit `.threadJournalStore(...)` in sandbox mode; stable `agentId`, and `(userId, sessionId)` carrying tenant and user dimensions |
| State copy and sandbox bookkeeping | `RedisDistributedStore` or a mixed `DistributedStore` injecting `AgentStateStore` |
| Requests for the same session | Ordered by the application or a Channel; a second concurrent call on one Thread is rejected, see [Concurrency within one session](#concurrency-within-one-session) |
| Workspace files | `BaseStore` injected by `distributedStore(...)` + `RemoteFilesystemSpec` + `WorkspaceIndex` + `IsolationScope.USER` |
| Large objects / snapshots | Use `OssDistributedStore.sandboxSnapshotSpec()` in a mixed `DistributedStore` (do not write large snapshots to Redis) |
| Cross-node sandbox sharing | AgentRun + NAS mount, or self-managed K8s + `SandboxExecutionGuard` injected by `distributedStore(...)` |
| Skill governance | `MysqlSkillRepository(writeable=false)` or `NacosSkillRepository`; disable agent-side autoPromote |
| Subagent task records | automatic via `WorkspaceTaskRepository` over Remote / Sandbox; no extra config |
| Exposed subagents (user talks to a subagent directly) | registry auto-wired by `distributedStore` — the `subagentId` resolves and the subagent recovers on any replica / after restart; route a `subagentId`'s messages back to the same node (sticky) so recovery is only the failover path. For `GatewayBootstrap`, pass `.distributedStore(...)` |
| Graceful shutdown | `GracefulShutdownManager` (auto-registers JVM hook); handle SIGTERM; tune in-flight wait via `setConfig(...)` |
| Observability | `OtelTracingMiddleware` + OpenTelemetry SDK + OTLP exporter |
| Rate limiting | custom `MiddlewareBase` (onModelCall); see [Middleware — Rate-limit middleware](/v2.1.0-beta2/en/docs/building-blocks/middleware#rate-limit-middleware) |

## 7. A complete production builder template

Configure a shared Builder and external dependencies at startup. Build a new instance for each request and close it after execution. Keep request identity in `RuntimeContext`, not in the Builder. See [Agent lifecycle](/v2.1.0-beta2/en/docs/building-blocks/agent#instance-lifecycle).

```java
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.skill.repository.mysql.MysqlSkillRepository;
import io.agentscope.extensions.redis.RedisDistributedStore;
import io.agentscope.core.tracing.OtelTracingMiddleware;
import io.agentscope.harness.agent.DistributedStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerFilesystemSpec;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.journal.WorkspaceThreadJournalStore;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import redis.clients.jedis.JedisPooled;

// --- Dependencies (create once at startup) ---
Path workspace = Paths.get("/var/agentscope/workspace");
JedisPooled jedis = new JedisPooled(System.getenv("REDIS_URI"));
DistributedStore store = RedisDistributedStore.fromJedis(jedis);

// --- Shared Builder (configure once at startup) ---
HarnessAgent.Builder agentBuilder = HarnessAgent.builder()
        .name("coding-assistant")
        .agentId("coding-assistant")
        .model("dashscope:qwen-plus")
        .workspace(workspace)
        .distributedStore(store)  // auto-wires stateStore + snapshotSpec + executionGuard
        .filesystem(new DockerFilesystemSpec()
                .image("python:3.12-slim")
                .isolationScope(IsolationScope.USER))
        // A sandbox cannot hold the Thread journal; keep it in the shared store.
        .threadJournalStore(new WorkspaceThreadJournalStore(
                new RemoteFilesystem(store.baseStore(), IsolationScope.USER.toNamespaceFactory())))
        .compaction(CompactionConfig.builder()
                .triggerMessages(50)
                .keepMessages(20)
                .build())
        .toolResultEviction(ToolResultEvictionConfig.defaults())
        .skillRepository(MysqlSkillRepository
                .builder(skillsDataSource())
                .createIfNotExist(false)
                .writeable(false)
                .build())
        .middlewares(List.of(new OtelTracingMiddleware()));
```

Each request builds its own Agent and passes its identity through `RuntimeContext`. Different sessions can run concurrently; sequence requests for the same session in your application:

```java
// In your HTTP handler
try (HarnessAgent agent = agentBuilder.build()) {
    agent.call(msg, RuntimeContext.builder()
            .userId(httpRequest.tenantUserId())
            .sessionId(httpRequest.sessionId())
            .build()).block();
}
```

## 8. Common pitfalls

- **Forgetting to pass `RuntimeContext`** — without a `sessionId`, all requests share the `defaultSessionId` state, causing cross-talk. In multi-user scenarios, **always pass `RuntimeContext.builder().userId(...).sessionId(...).build()` to every `call()`** to ensure state isolation. See [Agent — Multi-user Concurrency](/v2.1.0-beta2/en/docs/building-blocks/agent#multi-user--multi-session-concurrency).
- **`java.nio.Files` for workspace writes** — under sandbox / Remote mode this lands in the wrong place. Always go through `agent.getWorkspaceManager()`. **Exception**: builder-time seed files (`initWorkspaceIfAbsent`-style code) — no runtime context yet, `java.nio.Files` is correct because you're seeding the local template.
- **`tools.json`'s `allow` filters built-in tools too** — when whitelisting, keep `read_file` / `memory_search` / `agent_spawn` and friends in the list, or every built-in gets stripped.
- **`IsolationScope` changes do not migrate existing data** — pin it before launch. Changing it post-launch is equivalent to switching to a new namespace.
- **A shared state store alone does not share conversations** — `.distributedStore(redis)` with the default local filesystem builds and runs, and each replica keeps its own journal. Choose `RemoteFilesystemSpec`, or set `.threadJournalStore(...)`, so that the journal is in the shared store.
- **Local `AgentStateStore` with the journal turned off**: `.journalEnabled(false)` together with `RemoteFilesystemSpec` and a local `JsonFileAgentStateStore` throws `IllegalStateException` at `build()`. In that mode the state store is the only copy of the conversation, and it cannot live on one pod's local disk.
- **Sandbox mode without a journal store** — the first call fails with `Filesystem does not support durable session storage`. Set `.threadJournalStore(...)` as in the template above.
- **`NacosSkillRepository` not closed** — subscriptions leak; at fleet scale Nacos complains. Use Spring `@PreDestroy` or `destroyMethod="close"`.
- **OSS / NAS without IAM** — `OssSnapshotSpec` takes platform AK/SK; RAM Role + STS temporary credentials is more robust.
- **Local `AgentStateStore` with sandbox mode is dev-only** — the build-time warning is intentional; don't ignore it in production.

## Concurrency within one session

One conversation accepts one running call at a time. A call holds a writer lease on its Thread journal, valid for two minutes and renewed every 30 seconds while the call runs. A second call for the same `agentId`, `userId`, `sessionId` and `threadId` fails with `Thread already has an active writer`, whether it comes from the same replica or another one that shares the journal. It is not queued, and it is not merged into the running call.

| Requirement | Approach |
| --- | --- |
| Users may send a second message while the first is running | Queue per session in the application, or use a [Channel](/v2.1.0-beta2/en/docs/harness/channel), which orders messages per session |
| Several replicas receive requests for the same session | Route a session to one replica, or use a distributed per-session lock or queue in front of the agent |
| The second message should steer the running work, or wait in a queue that survives a restart | [Durable](/v2.1.0-beta2/en/docs/durable/index), which keeps a persistent queue per Thread and accepts guidance for a running task |
| A replica died in the middle of a call | Its lease expires within two minutes. A call made earlier gets the active-writer error; retry after the lease has expired. What the next call continues is described in [State and recovery](/v2.1.0-beta2/en/docs/harness/state#continue-a-call-that-did-not-finish) |

Different sessions run in parallel without coordination. Sessions of the same user share files under the default `USER` scope, so two of them can overwrite each other's files even though their conversations are separate.

## Troubleshooting

### Two users see each other's conversation

A conversation is selected by `agentId`, `userId`, `sessionId` and `threadId`. Mixed conversations mean two requests resolved to the same four values.

1. Check that every call passes a `RuntimeContext` with both `userId` and `sessionId`. Without a `sessionId`, the agent name is used and all such calls share one conversation.
2. Check that `userId` comes from the authenticated identity and not from a request parameter that a client can set to another user's value.
3. Check that the `RuntimeContext` is built per request. A context stored in a field of a shared object is reused by concurrent requests.
4. If only files are shared and conversations are separate, look at the isolation scope. `AGENT` and `GLOBAL` share files across users by design, and `USER` shares them across one user's sessions. See [Filesystem](/v2.1.0-beta2/en/docs/harness/filesystem#two-users-two-sessions).

### History is missing after switching replicas

The second replica is not reading the journal that the first one wrote.

1. Find where the journal actually is. With the default local filesystem it is on each replica's disk under `<workspace>/<userId>/.agentscope-runtime/`, whatever state store is configured. A Redis or JDBC state store alone does not move it.
2. If the agent still seemed to know recent context but `threadTranscript` on the second replica is nearly empty, that is the state store copy being imported into a fresh local journal. It confirms that the journals are separate.
3. Configure `.filesystem(new RemoteFilesystemSpec())` with the shared store, or an explicit `.threadJournalStore(...)`, and check that the store supports atomic writes. The OSS store does not.
4. Compare the identity between replicas: the same `agentId`, the same isolation scope, and the same `userId`, `sessionId` and `threadId`. A different agent name on one replica, without an explicit `agentId`, is a different conversation.
5. Conversations written before the change stay in the old location. They are not migrated.

### The sandbox starts empty

Files written in a sandbox are restored on the next call only from a snapshot.

1. Check the snapshot spec. The default keeps no snapshot, so every new container starts from the workspace projection only. Configure a shared `SandboxSnapshotSpec`, directly or through `distributedStore(...)`.
2. Check the state store. It records which snapshot belongs to which user or session. A local state store loses that record on restart and does not share it between replicas, and `build()` warns about this combination.
3. Check the isolation scope and the identity. A snapshot saved under `USER` scope for `alice` is not restored for a request without a `userId`, which falls back to the session.
4. With concurrent calls on one scope key, the last snapshot written wins. Use a `SandboxExecutionGuard` where callers share a key.

[Sandbox](/v2.1.0-beta2/en/docs/harness/sandbox) describes the lifecycle in detail.

### A background result does not show up

1. Ask where the result is. `task_list` and `task_output` read the task records, and a `COMPLETED` task there means the work is done and waiting to be delivered.
2. A finished result is attached to the parent's next reasoning step in the same session. If nobody sends another message, nothing triggers that step. Starting a turn without a request needs a `WakeupDispatcher` wired by the application, see [Subagent](/v2.1.0-beta2/en/docs/harness/subagent#what-the-application-has-to-provide).
3. Check that the next request uses the same `agentId`, `sessionId` and file isolation directory as the one that started the task. Records are stored per parent agent and session.
4. A task that stays `RUNNING` after the replica that ran it was restarted has lost its executor. It is marked `FAILED` after about ten minutes without a heartbeat and is not restarted. Work that must continue through restarts belongs in a [Durable Job](/v2.1.0-beta2/en/docs/durable/super-agent/jobs#detached-jobs).

## Related pages

- [State and recovery](/v2.1.0-beta2/en/docs/harness/state) — every kind of state, its location and scope, and what continues after a restart

- [Quickstart](/v2.1.0-beta2/en/docs/quickstart) — end-to-end first `HarnessAgent`
- [Harness Architecture](/v2.1.0-beta2/en/docs/harness/architecture) — how capabilities cooperate
- [Context & AgentState](/v2.1.0-beta2/en/docs/building-blocks/context) — `AgentState` / `AgentStateStore` / cross-node recovery
- [Context management](/v2.1.0-beta2/en/docs/harness/context) — conversation summarization, tool-result eviction, overflow recovery
- [Workspace](/v2.1.0-beta2/en/docs/harness/workspace) — directory layout, two-layer reads, `tools.json`
- [Filesystem](/v2.1.0-beta2/en/docs/harness/filesystem) — three deployment modes, `IsolationScope`
- [Sandbox](/v2.1.0-beta2/en/docs/harness/sandbox) — sandbox details, five implementations, snapshot mechanics
- [Skill](/v2.1.0-beta2/en/docs/harness/skill) — four-layer composition, marketplace stores, self-learning loop
- [Middleware](/v2.1.0-beta2/en/docs/building-blocks/middleware) — custom observability / rate-limit / fallback middleware
