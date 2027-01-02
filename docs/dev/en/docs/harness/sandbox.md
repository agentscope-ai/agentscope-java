---
title: Sandbox
description: Isolated execution + cross-call recovery + multi-replica deployment
zh_link: /dev/zh/docs/harness/sandbox
---

> For the three filesystem-mode comparison see [Filesystem](/dev/en/docs/harness/filesystem). This page focuses on sandbox mode usage.

## What sandbox solves

Confines the agent's **file operations and command execution** to an isolated environment; the host stays untouched. Plus three extra wins:

1. **Execution boundary** — untrusted input, suspicious scripts, `rm -rf`-shaped commands all stay inside the sandbox.
2. **Cross-call recovery** — not just conversation state: `pip install`, `npm install`, generated temp files (the executable environment itself) are snapshotted, so the next `call()` resumes in the same sandbox without reinstalling.
3. **Multi-replica friendly** — when multiple replicas serve the same logical user, sandbox state can share a single slot so any node can resume the same workspace.

## A minimal example

Local Docker, isolated per user:

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("code-agent")
    .model(model)
    .workspace(workspace)
    .filesystem(new DockerFilesystemSpec()
        .image("ubuntu:24.04"))
    .build();

agent.call(msg, RuntimeContext.builder()
    .userId("alice")
    .sessionId("conv-1")
    .build()).block();
```

Same `userId` across `call()` → automatically reuses the same sandbox (or restores from snapshot). Different `userId` → separate sandbox. When `userId` is absent, falls back to `sessionId` as the isolation key.

## IsolationScope — who shares a sandbox

All sandbox configuration lives on the `SandboxFilesystemSpec` (e.g. `DockerFilesystemSpec`). The key parameter is `isolationScope`:

| Scope | Sharing | Typical use |
|-------|---------|-------------|
| `USER` (default) | Same `userId`'s sessions share; falls back to `SESSION` when userId is absent | Multi-user SaaS — each user keeps one workspace across conversations |
| `SESSION` | Each sessionId independent | Strict per-conversation isolation |
| `AGENT` | All users / sessions of this agent share | Public-tool-type agent, shared knowledge base |
| `GLOBAL` | One shared slot per store | Use with care |

```java
// Explicit SESSION scope (overrides default USER)
.filesystem(new DockerFilesystemSpec()
    .image("ubuntu:24.04")
    .isolationScope(IsolationScope.SESSION))
```

Distinct `SESSION` keys use separate slots, but concurrent calls with the same key still need serialization. This applies to all isolation scopes, especially when retaining a live sandbox; use an execution guard or external coordination (see "Concurrency control" below).

**USER-scope fallback:** when `IsolationScope.USER` is active (either explicitly or by default) but `RuntimeContext.userId` is absent, the framework automatically falls back to `SESSION` scope using `sessionId`. This means you don't need to guard against missing userId — the sandbox degrades gracefully.

## Retaining a sandbox between calls

`SandboxReleasePolicy.DELETE` is the default: each framework-managed call saves its configured snapshot and destroys the sandbox. Docker, Kubernetes, E2B, AgentRun, and OpenSandbox support explicitly selecting `RETAIN` to reuse a live remote instance across calls. Using AgentRun as an example:

```java
AgentRunFilesystemSpec spec = new AgentRunFilesystemSpec()
    .apiKey(System.getenv("AGENTRUN_API_KEY"))
    .accountId("your-account-id")
    .region("cn-hangzhou")
    .templateName("python3.12")
    .sandboxIdleTimeoutSeconds(600)
    .releasePolicy(SandboxReleasePolicy.RETAIN)
    .snapshotSpec(new LocalSnapshotSpec("./sandbox-snapshots"));
spec.isolationScope(IsolationScope.SESSION);
```

When `RETAIN` is enabled, release still runs `stop()` and persists the configured snapshot (or runs `sync` for NAS-backed AgentRun workspaces), closes per-call local transport channels such as AgentRun's MCP connection, and skips destroying the remote instance. The next call reconnects using the persisted sandbox ID. On AgentRun, if the provider has already expired the instance (HTTP `404`), the next start recreates it using the deterministic sandbox ID and configured NAS/OSS mounts and restores workspace files from the snapshot (or reuses persistent NAS/OSS data directly). Explicit `sandbox.close()`, `sandbox.shutdown()`, or `client.delete(sandbox)` still destroys owned instances.

Docker resumes only the container ID recorded in `SandboxState`, restarting it when it is stopped; it never discovers or attaches a container by name. If a create response is lost or ambiguous, start fails without attaching or deleting the same-name container, leaving it for manual or external reconciliation. A later retry may fail with a name conflict until that container is resolved. Docker provides no provider-side idle timeout: a retained container remains allocated until you explicitly delete it or an external cleanup process removes it. Kubernetes closes only the SDK connection and reattaches to the same `SandboxClaim` on the next call. Its optional `shutdownAfterSeconds(...)` is an absolute claim lifetime, not an idle timeout, and resume does not renew it.

When sharing a Kubernetes client, connection options supplied through `KubernetesFilesystemSpec` or `SandboxContext.clientOptions` (such as `namespace`, `apiUrl`, and gateway settings) apply to both creation and framework-managed resume. The existing claim is still located using the `claimName` and namespace in persisted state. Supply connection options on each call; they are not serialized into sandbox state. Direct `client.resume(state)` and `externalSandboxState` continue to use client defaults; call `client.resume(state, options)` yourself when explicitly resuming with call-specific options. Framework-managed resume without call options keeps the original single-argument entry point. Subclasses customizing resume with call options should override the two-argument method.

- Allow one writer per isolation key, including the same `SESSION`; configure `executionGuard(...)` or serialize calls externally.
- Use durable state storage and configure external cleanup or a finite backend lifetime where available (such as `sandboxIdleTimeoutSeconds` on AgentRun or `shutdownAfterSeconds` on Kubernetes). If a state record is lost or the isolation key changes, the SDK does not discover or reconcile abandoned instances; explicitly delete sandboxes before removing their state records.
- Recovery after provider expiry still depends on snapshots unless the workspace lives on a persistent NAS/OSS mount; `NoopSnapshotSpec` cannot restore ephemeral files.
- A failed start cleans up only resources allocated by that start and closes local transport channels. Pre-existing retained instances remain retryable. If creation fails after a confirmed Kubernetes claim allocation and cleanup also fails, `start()` reports the creation failure and failed-start cleanup retries deletion. If deletion still fails, the claim identity remains in persisted state. Workspace metadata is invalidated after a partially modified start, but a failed read-only probe of a pre-existing instance preserves it because the workspace may still be intact.
- Under `RETAIN`, a Kubernetes resume or reattach failure is propagated instead of blindly creating a replacement claim. Inspect and retry the existing claim first. After confirming claim loss, follow the [explicit snapshot recovery steps](#recovering-a-lost-kubernetes-claim), preserving the old snapshot ID before clearing state. If a failed first start successfully deletes its newly created owned claim, the next call in the same isolation scope creates a new sandbox using the current configuration and carries over the saved snapshot ID for restoration. Failed deletion keeps the claim identity so the next call retries that claim. Snapshot or PVC recovery determines whether the workspace can be restored.
- With explicit `externalSandboxState` and no isolation key, the caller is responsible for serializing calls, saving the updated state, and performing explicit deletion.

## Cross-call recovery = snapshots

The sandbox snapshots its workspace at each `call()` end and restores at the next start:

- Container still alive + workspace still there → just continue (fastest)
- Container gone → reboot from snapshot, restore workspace
- No snapshot → full init from `WorkspaceSpec` (cold start)

Cold starts reapply the host workspace projection (`AGENTS.md`, skills, and other configured static assets), even when its content hash is unchanged. The default `NoopSnapshotSpec` does not preserve files generated inside a deleted container; use a persistent snapshot to recover those runtime files.

Where snapshots land is decided by `snapshotSpec`:

| Option | When |
|--------|------|
| `NoopSnapshotSpec` (default) | No persistence; cold start when the container is gone |
| `LocalSnapshotSpec` | Host local file (single-machine long-running) |
| `OssSnapshotSpec` | OSS / S3-compatible (multi-replica) |
| `RedisSnapshotSpec` | Redis (low latency, small workspaces) |
| `JdbcSnapshotSpec` | JDBC BLOB (existing relational DB) |

```java
.filesystem(new DockerFilesystemSpec()
    .image("ubuntu:24.04")
    .snapshotSpec(new OssSnapshotSpec(ossClient, "my-bucket", "agentscope/")))
```

Host-side workspace files (`AGENTS.md` / `skills/` / `subagents/` / `knowledge/`) are synced into the sandbox at each start, content-hash-gated. So if you edit a script under `skills/`, the next `call()` has the new version inside the sandbox.

**Single-node DataAgent example.** Set `dataagent.sandbox.snapshot-dir=snapshots` to store local archives in `snapshots/` under `dataagent.workspace`. Choose a private, persistent directory outside `shared/`. DataAgent keeps a sandbox across calls and saves its workspace on idle eviction or graceful shutdown. A new sandbox restores the archive for the same user and agent even when the Docker session ID changes. Leave the setting empty to disable snapshots (the default).

### Recovering a lost Kubernetes claim

For an SDK-owned retained claim, use the existing state and snapshot APIs to recover its workspace:

1. Serialize calls for the original isolation key across all replicas while recovering. Confirm that the old claim no longer exists in its original cluster and namespace; a failed lookup or connection alone does not establish claim loss.
2. Before clearing or replacing the state record, durably back up its complete serialized JSON and the old `state.getSnapshot().getId()`. Keep the matching `snapshotSpec`, storage location, and access configuration. Deleting the entire record loses the snapshot pointer: a fresh sandbox uses a new snapshot ID, and configuring OSS or Redis alone does not discover the old archive. `NoopSnapshotSpec` and a missing archive cannot restore the old files.
3. Rebuild the recovery state from the backup, clear the obsolete claim reference, and explicitly bind the old snapshot ID. Save this state in the original isolation slot, even if that slot was already cleared. In the example below, `savedStateJson` and `oldSnapshotId` are the backups from step 2; `client`, `snapshotSpec`, `sandboxStateStore`, and `isolationKey` are the application's existing Kubernetes client, snapshot configuration, sandbox state store, and original slot key. The backed-up state must have `claimOwned == true`; do not change ownership to recover a caller-owned claim.

```java
KubernetesSandboxState recoveryState = (KubernetesSandboxState)
    client.deserializeState(savedStateJson, snapshotSpec);
SandboxSnapshot oldSnapshot = snapshotSpec.build(oldSnapshotId);
if (!oldSnapshot.isRestorable()) {
    throw new IllegalStateException("Saved workspace snapshot is unavailable");
}
recoveryState.setClaimName(null);
recoveryState.setWorkspaceRootReady(false);
recoveryState.setWorkspaceProjectionHash(null);
recoveryState.setSnapshot(oldSnapshot);
sandboxStateStore.save(isolationKey, client.serializeState(recoveryState));
```

4. Invoke the agent through its normal framework-managed path with the same isolation key, matching `snapshotSpec`, and current Kubernetes connection options. The framework creates a new claim for the owned state without an allocation, carries over the old snapshot ID, and restores that archive during `start()`. Keep the backup until the recovered files are verified and the new claim state is persisted. If recovery fails, retain the backup and the state written by the framework for diagnosis and retry.

## Distributed deployment

When multiple replicas run the same agent and any replica must be able to pick up the same user's conversation, you need:

1. A distributed `AgentStateStore` (e.g. Redis-backed) — passed via `.stateStore(...)` on the builder
2. A non-`Noop` snapshot (OSS / Redis / remote store) — configured directly on the filesystem spec via `.snapshotSpec(...)`
3. An appropriate `IsolationScope` (default `USER` is usually correct)

Everything is configured in one place:

```java
HarnessAgent.builder()
    .name("assistant")
    .model(model)
    .workspace(workspace)
    .stateStore(redisStateStore)                    // distributed state
    .filesystem(new DockerFilesystemSpec()
        .image("ubuntu:24.04")
        .snapshotSpec(ossSnapshotSpec)              // cross-replica snapshot
        .isolationScope(IsolationScope.USER))       // default, can omit
    .build();
```

The framework stores sandbox metadata (container ID, snapshot pointers, workspace-ready flag) in the same `AgentStateStore` that holds agent runtime state. Providing a distributed store automatically enables cross-replica sandbox resume — no extra configuration needed.

If you're using a local `AgentStateStore` (the default `JsonFileAgentStateStore`) with sandbox mode, the framework logs a warning at build time reminding you that sandbox state won't survive JVM restarts and can't be shared across instances.

## Concurrency control (multi-replica)

In `USER` / `AGENT` / `GLOBAL` modes across replicas, two replicas serving the same user concurrently both write to the same slot — last writer wins. If that's not OK, you need a distributed lock.

**Recommended**: use `distributedStore(...)` — snapshot and execution guard are auto-injected:

```java
DistributedStore store = RedisDistributedStore.fromJedis(jedis);

HarnessAgent.builder()
    .distributedStore(store)    // auto-wires stateStore + snapshotSpec + executionGuard
    .filesystem(new DockerFilesystemSpec()
        .image("ubuntu:24.04")
        .isolationScope(IsolationScope.USER))
    .build();
```

To customize lock parameters, set the guard explicitly on the `SandboxFilesystemSpec`:

```java
.filesystem(new DockerFilesystemSpec()
    .image("ubuntu:24.04")
    .isolationScope(IsolationScope.USER)
    .executionGuard(RedisSandboxExecutionGuard.builder(jedis)
        .leaseTtl(Duration.ofMinutes(30)).build()))
```

Built-in implementations: `RedisSandboxExecutionGuard` (Redis `SET NX PX`), `JdbcSandboxExecutionGuard` (MySQL `GET_LOCK()`). You can also implement `SandboxExecutionGuard` to plug in Zookeeper, etcd, or other lock stores.

## Message bus and async tool records

In sandbox mode, the default message bus and async tool registry use the host workspace directory `.agentscope/bus`. Tool files still use the sandbox filesystem. This lets inbox checks and async results continue after a call releases its sandbox. A `filesystemRoute(...)` for `.agentscope/bus` or a path beneath it takes precedence over the host workspace default.

Explicit `messageBus(...)` and `asyncToolRegistry(...)` settings take priority, followed by the components provided by `distributedStore(...)`. When `executionHostHandlesAsyncWork()` is enabled, Harness does not create these defaults; register asynchronous tools and subagents with the execution host instead. Use shared implementations when calls can run on different replicas. Pending messages and tool records in old sandbox snapshots are not moved to the host automatically.

## Self-managed sandbox instances (advanced)

By default the framework owns the whole sandbox lifecycle. Three "I'll manage it myself" scenarios:

**1. I already have a running container; I want the agent to use it**

```java
Sandbox mySandbox = dockerClient.create(workspaceSpec, snapshotSpec, options);
mySandbox.start();

SandboxContext callCtx = SandboxContext.builder()
    .client(dockerClient)
    .externalSandbox(mySandbox)       // stop/snapshot persistence and shutdown are owned by the caller
    .build();

agent.call(msgs, RuntimeContext.builder()
    .sessionId("my-session")
    .put(SandboxContext.class, callCtx)
    .build()).block();

// shut it down yourself when done
mySandbox.shutdown();
```

**2. I have a specific snapshot string; restore to that moment**

```java
SandboxState savedState = dockerClient.deserializeState(savedStateJson);
SandboxContext callCtx = SandboxContext.builder()
    .client(dockerClient)
    .externalSandboxState(savedState)  // framework restores from this state but owns the lifecycle
    .build();
```

**3. Multiple agents share one sandbox**

Pass the same `externalSandbox` to each agent's `call()`, then `shutdown()` it yourself when done.

## Choosing a sandbox store

| Store | Best for |
|---------|----------|
| **Docker** | Local dev / single machine / trusted shell |
| **Kubernetes** | Self-hosted K8s; fully based on [agent-sandbox](https://github.com/kubernetes-sigs/agent-sandbox) (SandboxClaim / WarmPool), workspace persistence via PVC (see below) |
| **Daytona** | Generic managed sandbox HTTP API; maintenance mode (see below) |
| **E2B** | Generic managed sandbox + native platform snapshots |
| **OpenSandbox** | Self-hosted or managed sandbox service |
| **AgentRun** | Aliyun-managed sandbox (Function Compute FC 3.0); per-instance NAS / OSS auto-mount; mainland-China low latency. Treated as a regular `SandboxFilesystemSpec` — full setup details (templates, RAM permissions, NAS-first config) live in the integration docs |

All stores implement the same interface; agent code, toolkit, and `AGENTS.md` don't change.

> **Daytona maintenance mode:** The upstream [Daytona project](https://github.com/daytonaio/daytona) is no longer maintained. The AgentScope Daytona sandbox module remains available, but it will not receive further updates.

## Runtime image contract

You choose the sandbox image (Docker `image`, the Kubernetes agent-sandbox runtime image, etc.), but **not every image works**. Harness file tools (`read_file` / `write_file` / `edit_file` / `grep_files` / `glob_files` / `list_files`) and the snapshot machinery are all implemented by running POSIX shell commands inside the sandbox. The image must satisfy the contract below, or tools will fail in hard-to-diagnose ways.

### Baseline contract (all backends)

The image must provide:

| Category | Requirement | Used by |
|----------|-------------|---------|
| Shell | POSIX-compatible `sh` (`[ ]`, `&&`, pipes, redirection, heredocs) | every file tool, the `execute` tool |
| Core utils | `mkdir` `dirname` `rm` `mv` `test` `printf` `sort` | individual file operations |
| Text/search | `sed`, `grep` (with `-rHnF`, `-e`, `--`), `find` (with `-H`, `-name`, `-exec ... {} +`) | `read_file` pagination, `grep_files`, `glob_files` |
| Metadata | GNU-style `stat -c` (not BSD `stat -f`) | `list_files`, `glob_files` |
| Archive/encoding | `tar`, `base64` (encode + `-d` decode) | snapshot persist/hydrate, file upload/download |
| Interpreter | Optional `python3`; otherwise edit downloads, replaces in Java, and re-uploads | `edit_file` (exact string replacement) |
| Filesystem | writable workspace root (default `/workspace`) | everything |

Ubuntu/Debian and Alpine BusyBox can provide these utilities. Glob-filtered searches use
`find -H` rather than GNU-only `grep --include`, following a symlink at the search root but
not links encountered below it. Check the actual image; distroless images generally lack
the required shell and utilities.

Quick conformance check (run inside the image; all must succeed):

```bash
set -eu
probe=$(mktemp -d)
trap 'rm -rf "$probe"' EXIT
printf 'x\n' > "$probe/sample.txt"
base64 "$probe/sample.txt" > "$probe/encoded"
decoded=$(base64 -d "$probe/encoded")
[ "$decoded" = x ]
stat -c %Y "$probe"
sed -n '1p' "$probe/sample.txt"
grep -rHnF -e x -- "$probe/sample.txt"
find -H "$probe" -type f -name '*.txt' -exec grep -HnF -e x -- {} +
tar -cf "$probe/check.tar" -C "$probe" sample.txt
tar -tf "$probe/check.tar"
```

Sandbox file tools distinguish an empty search from a failed `grep` or `find` command.
Text reads require a per-command completion frame, even when the backend returns only
text without an exit code. An interrupted or incomplete read fails instead of returning
partial content; JSON and marker-like file contents remain ordinary text. A missing path
is distinct from a directory or other non-regular file. An empty file is also distinct
from an empty page beyond the last line.
`list_files` includes hidden entries, excluding `.` and `..`. If the execution backend
truncates the output used by file reads, listings, or searches, those file operations fail
explicitly; narrow the directory or read fewer lines before retrying. Plain `execute`
continues to expose its output and truncation flag separately.
Docker retains at most 512 KiB per output stream, measured in UTF-8 bytes, and continues
draining output after the limit so a large response cannot block the command. The flag
is set only when additional bytes are discarded, including when a command exits nonzero.
Line offsets must be less than `Integer.MAX_VALUE`, since sandbox `sed` commands use
one-based signed 32-bit addresses.

### Additional contract for Kubernetes (agent-sandbox)

The agent-sandbox backend does not `kubectl exec` into the container; it talks to an HTTP API exposed by the runtime container (default port 8888). The runtime service in your image must implement:

| Endpoint | Semantics |
|----------|-----------|
| `POST /execute` (body `{"command": "..."}`) | **Must interpret the command with POSIX shell semantics** (equivalent to `sh -c`) and return `{"stdout", "stderr", "exit_code"}`. Harness sends commands containing `cd ... && (...)`, pipes, and other shell constructs |
| `POST /upload` (multipart; `filename` is a relative path) | writes a file under the file-API base directory |
| `GET /download/{path}` | downloads file bytes by relative path |
| `GET /list/{path}`, `GET /exists/{path}` | directory listing / existence check |

**The file-API base directory must match the workspace root** (recommended: `/workspace` for both). Harness transfers two kinds of content through `/upload` / `/download`: workspace snapshot tarballs (temp files under `.agentscope-tmp/` inside that directory), and single-file bytes for `write_file` / file downloads when the path lies under the base directory (Linux caps a single command-line argument at about 128 KiB; native file-API transfer has no such limit). The base directory is configured via `KubernetesSandboxClientOptions.fileApiBaseDir` (default `/workspace`); setting it blank falls back to base64-over-exec transfer.

> Note: the example runtime in the upstream agent-sandbox repo (`examples/python-runtime-sandbox`) runs commands via `shlex.split` + `subprocess.run` without a shell, and roots its file API at `/app` — it does **not** conform to this contract and should only be used as a reference for endpoint shapes. Upstream KEP-539.2 is standardizing the runtime interface (REST/gRPC spec + conformance tests); this contract can converge on the official spec once it lands.

### Why it works this way

The `Sandbox` abstraction's primary data-plane entry point is `exec(command)`. This is deliberate — tool semantics like `edit_file` / `grep_files` (regex, string replacement, globbing) cannot be expressed through a small set of file-API endpoints; running shell scripts against a standard toolchain inside the image is the only portable answer. The file API (upload/download) handles pure byte transfer only: workspace snapshots and single-file upload/download go through it (backends declare the capability by implementing the optional `SandboxFileTransfer` interface); everything else goes through `execute`. Which also means: **the image contract is part of the sandbox interface** — run the conformance check above before switching images.

**Crossing the boundary from the model's point of view.** The file API (upload/download) above is an internal mechanism — invisible to the LLM, and `FilesystemTool` exposes no transfer tools. The supported way for a sandboxed agent to hand an artifact it produced to a destination outside the sandbox is the generic **`deliver_artifact`** tool. It is registered only when you configure an `ArtifactDeliveryTarget` via `HarnessAgent.builder().artifactDeliveryTarget(...)`. The SPI stays business-agnostic — `deliver(RuntimeContext, ArtifactDeliveryRequest) -> ArtifactDeliveryResult` — so destination logic (e.g. WebDAV upload) lives in your application. The tool downloads the file bytes from the sandbox workspace and delegates the transport to the target. Without a configured target, the sandbox workspace prompt names no delivery tool; it tells the model that files remain in the execution backend unless its tool list includes a delivery or upload tool, such as one registered by the host application.

## Kubernetes state persistence: PVC is the first layer

The Kubernetes store is fully based on agent-sandbox: sandbox pods are managed by the agent-sandbox controller, and image, resources, and storage are all declared cluster-side in a `SandboxTemplate` / `SandboxWarmPool` — the Java side only claims instances (`SandboxClaim`) and connects. This makes it different from other stores in one important way: **workspace data persistence is primarily the PVC's job, not the Harness snapshot's**. The two layers each own one thing:

| Layer | What it preserves | Recovery scenario |
|-------|-------------------|-------------------|
| **PVC** (`SandboxTemplate.volumeClaimTemplates`) | the workspace files themselves | pod restart / eviction / hibernate-and-wake — the claim is still alive, files come back with the volume, zero transfer |
| **SandboxState + snapshotSpec** (Harness layer) | identity pointer (claimName / namespace) + workspace tarball snapshot | locating the sandbox on resume (always required); cold recovery when the claim was deleted / PVC lost / cross-cluster |

The framework needs no special handling for PVCs: on resume, startup probes `test -d /workspace`; when the PVC is there, the "workspace preserved" branch is taken and snapshot restore is skipped entirely.

### Install the CRDs and controller

AgentScope uses `agents.x-k8s.io/v1beta1` for Sandbox and `extensions.agents.x-k8s.io/v1beta1` for SandboxTemplate, SandboxWarmPool and SandboxClaim. Install both groups with the [agent-sandbox v1.0.15 bundle](https://github.com/kubernetes-sigs/agent-sandbox/releases/tag/v1.0.15). This release requires Kubernetes 1.25 or later with CRD CEL validation enabled. Upstream recommends 1.29 or later.

Have a cluster administrator check the target context and apply the bundle once. It installs the controller in `agent-sandbox-system` with its service account, cluster roles and bindings.

```bash
kubectl config current-context
kubectl apply -f https://github.com/kubernetes-sigs/agent-sandbox/releases/download/v1.0.15/sandbox-with-extensions.yaml
kubectl wait --for=condition=Established --timeout=90s \
  crd/sandboxes.agents.x-k8s.io \
  crd/sandboxtemplates.extensions.agents.x-k8s.io \
  crd/sandboxwarmpools.extensions.agents.x-k8s.io \
  crd/sandboxclaims.extensions.agents.x-k8s.io
kubectl -n agent-sandbox-system rollout status deployment/agent-sandbox-controller --timeout=120s
```

### Verify claim allocation and storage

Save the following as `sandbox-check.yaml`. The pool keeps zero idle sandboxes, so the controller creates one on demand when the claim arrives. The pod writes to the mounted workspace before sleeping. This check requires a default StorageClass that can provision a 1 GiB volume, or a suitable available volume.

```yaml
apiVersion: extensions.agents.x-k8s.io/v1beta1
kind: SandboxTemplate
metadata:
  name: agent-runtime
spec:
  podTemplate:
    spec:
      automountServiceAccountToken: false
      containers:
      - name: runtime
        image: alpine:3.22
        command: ["sh", "-c", "touch /workspace/ready && sleep 600"]
        readinessProbe:
          exec:
            command: ["test", "-f", "/workspace/ready"]
        volumeMounts:
        - name: workspace
          mountPath: /workspace
  volumeClaimTemplates:
  - metadata:
      name: workspace
    spec:
      accessModes: ["ReadWriteOnce"]
      resources:
        requests:
          storage: 1Gi
---
apiVersion: extensions.agents.x-k8s.io/v1beta1
kind: SandboxWarmPool
metadata:
  name: agent-pool
spec:
  replicas: 0
  sandboxTemplateRef:
    name: agent-runtime
---
apiVersion: extensions.agents.x-k8s.io/v1beta1
kind: SandboxClaim
metadata:
  name: workspace-check
spec:
  warmPoolRef:
    name: agent-pool
```

Create a fresh namespace for this check. Keep the template, pool and claim in the same namespace.

```bash
kubectl create namespace agentscope-check
kubectl -n agentscope-check create -f sandbox-check.yaml
kubectl -n agentscope-check wait --for=condition=Ready --timeout=180s \
  sandboxclaims.extensions.agents.x-k8s.io/workspace-check
kubectl -n agentscope-check get sandboxes.agents.x-k8s.io,pods,pvc
```

Expect a ready Sandbox, a running pod and a `Bound` PVC. If the wait times out, run `kubectl -n agentscope-check describe sandboxclaim workspace-check` and check pod and PVC events for image pull or provisioning failures. After the check, remove the disposable namespace with `kubectl delete namespace agentscope-check`.

### Connect Harness

The Alpine container only tests allocation and storage. For the application, deploy the template and pool in your application namespace. Replace Alpine with an image that implements the [runtime API](#additional-contract-for-kubernetes-agent-sandbox) and remove the test `command` and `readinessProbe`. Set `KubernetesFilesystemSpec.namespace(...)` and `warmPoolName("agent-pool")` to match the deployment. Harness creates its own claims.

Grant the application service account `create/get/list/watch/delete` on SandboxClaims and `get/watch` on Sandboxes in that namespace. The default local tunnel also needs `get` on Endpoints and `get/create` on `pods/portforward`. It looks for `sandbox-router-svc` in the sandbox namespace.

[Deploy the router](https://github.com/kubernetes-sigs/agent-sandbox/blob/v1.0.15/examples/quickstart/README.md#step-6-deploy-router) separately. If it runs in `agent-sandbox-system`, configure `apiUrl(...)` with a router address reachable from the application. The upstream example accepts unauthenticated requests by default. Use that configuration only for local testing.

### Plan workspace recovery

1. **Mount the PVC at `workspaceRoot`** (default `/workspace`). Keep the volume mount name and the claim template name identical. Mounting the PVC elsewhere or using `emptyDir` loses the workspace on pod replacement.

2. **Mind the claim lifecycle boundary.** Once `shutdownTime` / `shutdownPolicy: Delete` removes the Sandbox, PVC-based warm recovery is over. With the default `DELETE` policy, a failed resume falls back to a fresh sandbox with an empty new PVC; with `RETAIN`, the resume failure is propagated so a live claim cannot be silently replaced. Whether the workspace comes back after confirmed claim loss depends on point 3. Set `shutdownAfterSeconds(...)` to write this lifecycle so the cluster can reclaim claims after an abnormal exit. It defaults to unset; when set, the lifetime starts at creation and resume does not renew it, so allow enough time for the whole sandbox session.

3. **Pick `snapshotSpec` accordingly.** PVC + `NoopSnapshotSpec` (default): skips the tar-and-upload at the end of every call, at the cost of a cold start once the claim is gone. PVC + OSS / Redis snapshot: belt and suspenders — claim expiry, PVC loss, and cross-cluster migration all recover from the snapshot, at the cost of a full archive per call.

One more reminder: the `SandboxState` identity layer is never optional — in multi-replica deployments configure a distributed `AgentStateStore`, otherwise other replicas can't learn the claimName and the data on the PVC is unreachable no matter how intact it is.

## How the workspace maps into the sandbox

Host-side key files under `workspace/` (`AGENTS.md`, `skills/`, `subagents/`, `knowledge/`) are synced into the sandbox at each start, content-hash-gated — unchanged content is skipped.

To bind a host directory into the sandbox (e.g. a code repo), use `BindMountEntry` (Docker only; for Kubernetes, declare mounts in the cluster-side `SandboxTemplate` pod template instead; remote sandboxes such as Daytona, E2B, and OpenSandbox cannot mount host paths).

File changes inside the sandbox don't sync back to the host — to retrieve sandbox-produced artifacts, have the agent `read_file` them.

## Implementing your own sandbox store

To integrate a non-Docker isolation environment (self-hosted remote executor, commercial sandbox API, local mock, etc.), no Harness source changes needed — implement a few contract interfaces and pass them to `filesystem(...)`. The `InMemorySandbox` family under `agentscope-harness` tests is the minimal skeleton to copy.

## Related pages

- [Filesystem](/dev/en/docs/harness/filesystem) — three declarative modes compared
- [Workspace](/dev/en/docs/harness/workspace) — which files under `workspace/` sync into the sandbox
- [Architecture](/dev/en/docs/harness/architecture) — where sandbox acquire / release sits in the call() timeline


An external Sandbox coordinator can set `E2bSandboxClientOptions.setRecreateOnConnectFailure(false)` to prevent an unsuccessful reconnect from creating another provider instance. The standalone default remains enabled. `setEnvdBaseUrl(...)` optionally selects an envd proxy instead of provider DNS. `setMaxCapturedBytes(...)` bounds each captured output stream; exceeding the limit fails the call so a partial Workspace archive is never treated as complete. Zero retains the existing capture behavior.
