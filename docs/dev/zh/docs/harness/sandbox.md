---
title: 沙箱（Sandbox）
description: 隔离执行 + 跨调用恢复 + 多副本部署
en_link: /dev/en/docs/harness/sandbox
---

> 三种文件系统模式的对比见 [文件系统](/dev/zh/docs/harness/filesystem)。本文专门讲沙箱模式怎么用。

## 沙箱解决什么

把 agent 的**文件操作和命令执行**收到一个隔离环境里，宿主完全不参与。同时给你三个额外好处：

1. **执行边界** —— 不可信用户输入、奇怪的脚本、可能 `rm -rf` 的命令都关进沙箱，宿主无感。
2. **跨调用恢复** —— 不止恢复对话状态：连同 `pip install`、`npm install`、生成的临时文件这些可执行环境也会被快照保存，下次 `call()` 在同一沙箱里继续，不需要重装。
3. **多副本可用** —— 跨副本/跨进程对同一逻辑用户提供服务时，可以让沙箱状态共享同一个 slot，任意节点都能 resume 出同一份工作区。

## 一个最小例子

最简：本地 Docker，按用户隔离。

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

同一 `userId` 的多次 `call()` → 自动复用同一沙箱（或从快照恢复）；不同 `userId` → 各自独立。如果 `userId` 缺失，自动降级为按 `sessionId` 隔离。

## IsolationScope —— 谁和谁共享同一沙箱

所有沙箱配置都集中在 `SandboxFilesystemSpec`（如 `DockerFilesystemSpec`）上。核心参数是 `isolationScope`：

| Scope | 谁共享 | 典型场景 |
|-------|--------|---------|
| `USER`（默认） | 同 `userId` 的多个 session 共享；userId 缺失时自动降级为 `SESSION` | 多用户 SaaS，同一用户跨会话保持工作区 |
| `SESSION` | 每个 sessionId 独立 | 严格按对话隔离 |
| `AGENT` | 这个 agent 的所有用户 / 会话共享 | 公共工具型 agent、共享知识库 |
| `GLOBAL` | 一个 store 内全局共享 | 谨慎使用 |

```java
// 显式指定 SESSION（覆盖默认的 USER）
.filesystem(new DockerFilesystemSpec()
    .image("ubuntu:24.04")
    .isolationScope(IsolationScope.SESSION))
```

不同 `SESSION` 使用不同的状态槽，但同一隔离键的并发调用仍需要串行化。此要求适用于所有隔离范围，尤其是保留运行中的沙箱时；请使用 execution guard 或外部协调（见下面的“并发控制”）。

**USER 降级逻辑：** 当 `IsolationScope.USER` 生效（不管是默认还是显式设置），但 `RuntimeContext.userId` 缺失时，框架自动降级为按 `sessionId` 隔离。不需要额外处理 userId 为空的情况——沙箱会优雅降级。

## 跨调用保留沙箱

默认策略为 `SandboxReleasePolicy.DELETE`：每次框架管理的调用保存已配置的快照后销毁沙箱。Docker、Kubernetes、E2B、AgentRun 和 OpenSandbox 支持显式选择 `RETAIN`，跨调用复用仍在运行的远端实例。以 AgentRun 为例：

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

启用 `RETAIN` 后，每次调用结束仍会执行 `stop()` 并保存已配置的快照（在 AgentRun 挂载 NAS 工作区时执行 `sync` 刷盘），关闭本次调用建立的本地传输通道（例如 AgentRun 的 MCP 连接），仅跳过销毁远端实例。下一次调用使用持久化的沙箱 ID 重新连接；在 AgentRun 上，如果远端实例已过期（HTTP `404`），下次启动会按确定性沙箱 ID 和既有的 NAS/OSS 挂载配置重新创建，并从快照恢复工作区（或直接复用持久化 NAS/OSS 目录）。显式调用 `sandbox.close()`、`sandbox.shutdown()` 或 `client.delete(sandbox)` 仍会销毁自有实例。

Docker 只根据 `SandboxState` 中记录的容器 ID 恢复，容器已停止时负责重新启动，绝不会按名称发现或附着容器。创建响应丢失或结果不确定时，启动会失败，但不会附着或删除同名容器，而是保留现场，等待人工或外部流程处理；处理完成前，后续重试可能因名称冲突而失败。Docker 本身没有服务端空闲超时：保留的容器会一直占用资源，直到显式删除或由外部清理任务移除。Kubernetes 在释放时只关闭 SDK 本地连接，下次调用重新附着到同一个 `SandboxClaim`。可选的 `shutdownAfterSeconds(...)` 表示 claim 从创建时开始计算的绝对存活时间，不是空闲超时，resume 也不会续期。

复用 Kubernetes 客户端时，通过 `KubernetesFilesystemSpec` 或 `SandboxContext.clientOptions` 提供的连接选项（如 `namespace`、`apiUrl` 和 Gateway 配置）会同时用于创建和框架管理的恢复过程。定位既有 claim 仍使用持久化状态中的 `claimName` 和 namespace。连接选项须由应用在每次调用时提供，不会序列化到沙箱状态中。直接调用 `client.resume(state)` 或传入 `externalSandboxState` 时仍使用客户端默认配置；需要显式指定本次连接选项时，可自行调用 `client.resume(state, options)`。 框架在未提供调用级选项时仍调用原来的单参恢复方法；通过子类定制带调用级选项的恢复行为时，应覆盖双参方法。

- 同一隔离键只允许一个写入者，包括同一 `SESSION`；请配置 `executionGuard(...)` 或在外部串行化。
- 使用持久化状态存储，并配置外部清理或后端支持的有限生命周期（如 AgentRun 的 `sandboxIdleTimeoutSeconds`、Kubernetes 的 `shutdownAfterSeconds`）。状态记录丢失或隔离键变更时，SDK 不会自动发现或回收遗留实例；请在移除状态记录前显式删除不再使用的沙箱。
- 实例过期后的文件恢复仍依赖快照（除非工作区位于持久化 NAS/OSS 挂载目录），`NoopSnapshotSpec` 无法恢复临时工作区文件。
- 启动失败只清理本轮新分配的资源并关闭本地传输通道；既有已保留实例会保留以供重试。如果 Kubernetes claim 已确认分配，但后续创建流程失败且清理也失败，`start()` 会报告创建失败，随后由失败启动清理流程重试删除；若删除仍然失败，claim 标识会保留在持久化状态中。启动过程已经部分修改工作区时，框架会使工作区元数据失效；但对既有实例的只读探测失败时会保留元数据，因为原工作区可能仍然完好。
- 在 `RETAIN` 策略下，Kubernetes resume 或重新附着失败会直接抛出，而不会盲目创建替代 claim。请先检查并重试既有 claim；确认 claim 丢失后，按[显式恢复步骤](#恢复已丢失的-kubernetes-claim)操作，清理状态前先保留旧快照 ID。如果首次启动失败并成功删除本次新建的自有 claim，同一隔离范围的下次调用会按当前配置创建新沙箱，并沿用保存的快照 ID 恢复工作区。删除失败时保留 claim 标识，下次调用仍重试该 claim。能否恢复工作区取决于快照或 PVC。
- 显式传入 `externalSandboxState` 且没有隔离键时，调用方必须自行串行化调用、保存更新后的状态并负责显式删除。

## 跨调用恢复 = 快照

沙箱在每次 `call()` 结束时把工作区状态打包成快照存起来；下次 `call()` 开始时按情况恢复：

- 容器还在 + 工作区还在 → 直接接着用（最快）
- 容器没了 → 拿快照重新起一个，恢复工作区
- 没快照 → 按 `WorkspaceSpec` 全量初始化（冷启动）

冷启动会重新注入宿主工作区投影（`AGENTS.md`、技能及其他配置的静态资产），即使内容 hash 没变。默认 `NoopSnapshotSpec` 不保留已删除容器内生成的文件；若要恢复这些运行时文件，需要配置持久化快照。

快照存到哪里取决于你配的 `snapshotSpec`：

| 选项 | 适合 |
|------|------|
| `NoopSnapshotSpec`（默认） | 不持久化；容器没了就走冷启动 |
| `LocalSnapshotSpec` | 宿主本地文件（单机长期运行） |
| `OssSnapshotSpec` | OSS / S3 兼容存储（多副本） |
| `RedisSnapshotSpec` | Redis（低延迟、小工作区） |
| `JdbcSnapshotSpec` | JDBC BLOB（已有关系型数据库） |

```java
.filesystem(new DockerFilesystemSpec()
    .image("ubuntu:24.04")
    .snapshotSpec(new OssSnapshotSpec(ossClient, "my-bucket", "agentscope/")))
```

`AGENTS.md` / `skills/` / `subagents/` / `knowledge/` 等宿主侧的工作区文件会在每次沙箱启动时同步进沙箱（按内容哈希增量）。你改了 `skills/` 里的脚本，下次 `call()` 沙箱里就是新版。

**单机 DataAgent 示例。** 设置 `dataagent.sandbox.snapshot-dir=snapshots` 后，快照会保存在 `dataagent.workspace` 下的 `snapshots/` 目录。请选择 `shared/` 以外的私有持久化目录。DataAgent 在多次调用间复用沙箱，在沙箱空闲回收或应用正常关闭时保存工作区。即使 Docker 会话 ID 改变，新沙箱也会按用户和 Agent 恢复对应的快照。默认留空，禁用快照。

### 恢复已丢失的 Kubernetes claim

对于 SDK 自有的已保留 claim，可以使用现有状态和快照 API 恢复工作区：

1. 恢复期间，在所有副本上串行化原隔离键的调用。先确认旧 claim 在原集群、原 namespace 中确实已不存在；单次查询或连接失败不能作为 claim 丢失的依据。
2. 清理或替换状态记录前，将完整序列化 JSON 和旧 `state.getSnapshot().getId()` 持久备份到该记录之外，同时保留匹配的 `snapshotSpec`、存储位置和访问配置。删除完整状态记录也会丢失快照指针：新沙箱会使用新的快照 ID，仅配置 OSS 或 Redis 不会自动找到旧归档。`NoopSnapshotSpec` 或归档已不存在时，无法恢复旧文件。
3. 从备份重建恢复状态，清除失效的 claim 引用，并显式绑定旧快照 ID，然后写回原隔离槽位；即使原槽位已被清空，也应写回这份恢复状态。以下示例中的 `savedStateJson` 和 `oldSnapshotId` 来自第 2 步的备份；`client`、`snapshotSpec`、`sandboxStateStore` 和 `isolationKey` 分别为应用已有的 Kubernetes 客户端、快照配置、沙箱状态存储和原槽位键。备份状态须满足 `claimOwned == true`，不要通过修改归属来恢复调用方自管的 claim。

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

4. 使用同一隔离键、匹配的 `snapshotSpec` 和当前 Kubernetes 连接选项，通过框架正常调用 Agent。框架会为尚无分配资源的自有状态创建新 claim，沿用旧快照 ID，并在 `start()` 时恢复该归档。确认文件已恢复且新 claim 状态已持久化后，再移除备份。恢复失败时，保留备份和框架写回的状态，用于排查和重试。

## 分布式部署

多副本部署同一个 agent，要让任意副本都能接住同一用户的对话，需要：

1. 一个分布式 `AgentStateStore`（例如基于 Redis 的实现）—— 通过 builder 的 `.stateStore(...)` 传入
2. 一个非 `NoopSnapshotSpec` 的快照（OSS / Redis 等远端存储）—— 直接配在 filesystem spec 上的 `.snapshotSpec(...)`
3. `IsolationScope` 选合适的（默认 `USER` 通常就够用）

所有配置集中在一处：

```java
HarnessAgent.builder()
    .name("assistant")
    .model(model)
    .workspace(workspace)
    .stateStore(redisStateStore)                    // 分布式状态
    .filesystem(new DockerFilesystemSpec()
        .image("ubuntu:24.04")
        .snapshotSpec(ossSnapshotSpec)              // 跨副本快照
        .isolationScope(IsolationScope.USER))       // 默认值，可省略
    .build();
```

框架把沙箱元数据（容器 ID、快照指针、workspace-ready 标记）和 agent 的运行时状态存在同一个 `AgentStateStore` 里。只要你配了分布式 store，沙箱跨副本 resume 就自动可用——不需要额外声明。

如果你使用的是本地 `AgentStateStore`（默认的 `JsonFileAgentStateStore`），开启沙箱模式时框架会在构建阶段打一条 warn 日志提醒你：沙箱状态不能跨 JVM 恢复、也不能跨实例共享。

## 并发控制（多副本场景）

`USER` / `AGENT` / `GLOBAL` 模式在多副本下，两个副本同时处理同一个用户的请求会都把状态写到同一个 slot，最后写入的为准。如果你不想这样，需要一把分布式锁。

**推荐方式**：使用 `distributedStore(...)`，快照和执行锁都会自动注入：

```java
DistributedStore store = RedisDistributedStore.fromJedis(jedis);

HarnessAgent.builder()
    .distributedStore(store)    // 自动注入 stateStore + snapshotSpec + executionGuard
    .filesystem(new DockerFilesystemSpec()
        .image("ubuntu:24.04")
        .isolationScope(IsolationScope.USER))
    .build();
```

如需自定义锁参数，可在 `SandboxFilesystemSpec` 上显式设置来覆盖 store 的默认值：

```java
.filesystem(new DockerFilesystemSpec()
    .image("ubuntu:24.04")
    .isolationScope(IsolationScope.USER)
    .executionGuard(RedisSandboxExecutionGuard.builder(jedis)
        .leaseTtl(Duration.ofMinutes(30)).build()))
```

内置实现：`RedisSandboxExecutionGuard`（Redis `SET NX PX`）、`JdbcSandboxExecutionGuard`（MySQL `GET_LOCK()`）。也可以实现 `SandboxExecutionGuard` 接口接其他锁后端（Zookeeper / etcd 等）。

## 消息总线和异步工具记录

沙箱模式下，默认消息总线和异步工具注册表使用宿主工作区的 `.agentscope/bus` 目录。工具文件仍使用沙箱文件系统，因此释放本轮沙箱后仍可检查收件箱和投递异步结果。为 `.agentscope/bus` 或其子路径配置的 `filesystemRoute(...)` 优先于宿主工作区默认位置。

显式设置的 `messageBus(...)` 和 `asyncToolRegistry(...)` 优先，其次是 `distributedStore(...)` 提供的组件。启用 `executionHostHandlesAsyncWork()` 时，Harness 不会创建这些默认组件；请向执行宿主注册异步工具和子智能体。调用可能分配到不同副本时，请使用共享实现。旧沙箱快照中的待处理消息和工具记录不会自动迁移到宿主。

## 自管沙箱实例（高级）

默认沙箱的整个生命周期由框架托管。三种"我自己管"的场景：

**1. 我已经启动好一个容器，想让 agent 用它**

```java
Sandbox mySandbox = dockerClient.create(workspaceSpec, snapshotSpec, options);
mySandbox.start();

SandboxContext callCtx = SandboxContext.builder()
    .client(dockerClient)
    .externalSandbox(mySandbox)       // stop/快照保存与 shutdown 均由调用方负责
    .build();

agent.call(msgs, RuntimeContext.builder()
    .sessionId("my-session")
    .put(SandboxContext.class, callCtx)
    .build()).block();

mySandbox.shutdown();
```

**2. 我有一个具体的快照串，想恢复到那个时刻**

```java
SandboxState savedState = dockerClient.deserializeState(savedStateJson);
SandboxContext callCtx = SandboxContext.builder()
    .client(dockerClient)
    .externalSandboxState(savedState)  // 框架按这个 state 恢复，但生命周期仍由框架管
    .build();
```

**3. 多个 agent 共享同一个沙箱**

把同一个 `externalSandbox` 透传给多个 agent 的 `call()`，最后由你自己 `shutdown()`。

## 沙箱后端怎么选

| 后端 | 适合 |
|------|------|
| **Docker** | 本地开发 / 单机 / 信任 shell |
| **Kubernetes** | 自建 K8s 集群；完全基于 [agent-sandbox](https://github.com/kubernetes-sigs/agent-sandbox)（SandboxClaim / WarmPool），工作区持久化靠 PVC（见下文） |
| **Daytona** | 通用托管沙箱 HTTP API；维护模式（见下方说明） |
| **E2B** | 通用托管沙箱 + 平台原生快照 |
| **OpenSandbox** | 自建或托管的沙箱服务 |
| **AgentRun** | 阿里云托管沙箱（函数计算 FC 3.0），实例级 NAS / OSS 动态挂载，中国大陆区域低延迟。模板配置 / RAM 权限 / NAS-first 等接入细节归在 integration 文档下 |

所有后端实现同一组接口，agent 代码、工具集、`AGENTS.md` 都不用变。

> **Daytona 维护状态：** [Daytona 官方项目](https://github.com/daytonaio/daytona)已停止维护。AgentScope 的 Daytona sandbox 模块仍可使用，但后续不再接受更新。

## 运行时镜像约束

沙箱镜像（Docker 的 `image`、Kubernetes agent-sandbox 的运行时镜像等）由你指定，但**不是任意镜像都能用**。Harness 的文件工具（`read_file` / `write_file` / `edit_file` / `grep_files` / `glob_files` / `list_files`）和快照机制全部通过在沙箱内执行 POSIX shell 命令实现，镜像必须满足下面的契约，否则工具会以难以排查的方式失败。

### 基线约束（所有后端通用）

镜像内必须可用：

| 类别 | 要求 | 谁在用 |
|------|------|--------|
| Shell | POSIX 兼容 `sh`（支持 `[ ]`、`&&`、管道、重定向、heredoc） | 所有文件工具、`execute` 工具 |
| 核心工具 | `mkdir` `dirname` `rm` `mv` `test` `printf` `sort` | 各文件操作 |
| 文本/查找 | `sed`、`grep`（支持 `-rHnF`、`-e`、`--`）、`find`（支持 `-H`、`-name`、`-exec ... {} +`） | `read_file` 分页、`grep_files`、`glob_files` |
| 元数据 | GNU 风格 `stat -c`（非 BSD `stat -f`） | `list_files`、`glob_files` |
| 归档/编码 | `tar`、`base64`（编码 + `-d` 解码） | 快照持久化/恢复、文件上传下载 |
| 解释器 | 可选 `python3`；缺少时下载文件、在 Java 中替换并重新上传 | `edit_file`（精确字符串替换） |
| 文件系统 | 工作区根目录（默认 `/workspace`）可写 | 全部 |

Ubuntu/Debian 和 Alpine BusyBox 都可以提供这些工具。带 glob 过滤的搜索使用
`find -H`，不依赖 GNU 专用的 `grep --include`；它会跟随搜索根路径本身的符号链接，
但不会跟随遍历中遇到的符号链接。应检查实际镜像；distroless 镜像通常缺少所需的 shell 和工具。

快速自检（在镜像内执行，全部成功即基本达标）：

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

沙箱文件工具会区分搜索为空与 `grep`、`find` 命令失败。
文本读取要求每次命令返回对应的完成帧，即使后端只返回文本、不提供退出码。
读取被中断或输出不完整时会返回失败，而不是部分内容；JSON 和类似标记的文件内容仍作为普通文本。
路径缺失与路径指向目录等非普通文件会分别报错；空文件与超出末行的空分页也会分别处理。`list_files` 包括隐藏项，
但排除 `.` 和 `..`。执行后端截断了文件读取、目录列举或搜索所需的输出时，
这些文件操作会明确返回失败；请缩小目录范围或减少读取行数后重试。
普通 `execute` 仍分别提供输出和截断标记。
Docker 每路输出最多保留 512 KiB，按 UTF-8 字节计量；达到上限后仍持续排空输出，
避免大输出堵住命令。只有确实丢弃额外字节时才标记截断，命令以非零状态退出时也保留该标记。
行偏移必须小于 `Integer.MAX_VALUE`，因为沙箱 `sed` 命令采用从 1 开始的有符号 32 位行地址。

### Kubernetes（agent-sandbox）附加约束

agent-sandbox 后端不通过 `kubectl exec` 进容器，而是访问运行时容器暴露的 HTTP API（默认端口 8888）。镜像里的运行时服务必须实现：

| 端点 | 语义 |
|------|------|
| `POST /execute`（body `{"command": "..."}`） | **必须以 POSIX shell 语义解释 command**（等价 `sh -c`），返回 `{"stdout", "stderr", "exit_code"}`。Harness 发出的命令包含 `cd ... && (...)`、管道等 shell 结构 |
| `POST /upload`（multipart，`filename` 为相对路径） | 写文件到文件 API 根目录下 |
| `GET /download/{path}` | 按相对路径下载文件字节 |
| `GET /list/{path}`、`GET /exists/{path}` | 目录列表 / 存在性检查 |

**文件 API 根目录必须与工作区根一致**（推荐都用 `/workspace`）。Harness 通过 `/upload` / `/download` 传输两类内容：工作区快照 tar 包（临时文件放在根目录下的 `.agentscope-tmp/`），以及 `write_file` / 文件下载涉及的单文件字节（路径在根目录之下时；Linux 对单个命令行参数有约 128 KiB 上限，走文件 API 的原生传输不受此限制）。根目录通过 `KubernetesSandboxClientOptions.fileApiBaseDir` 配置（默认 `/workspace`）；置空则退回 base64-over-exec 传输。

> 注意：agent-sandbox 上游仓库的示例运行时（`examples/python-runtime-sandbox`）用 `shlex.split` 直接 `subprocess.run`、不经过 shell，且文件 API 根目录是 `/app`——**不满足本契约**，只能作为端点形状的参考。上游 KEP-539.2 正在推进运行时接口的正式标准化（REST/gRPC 规范 + 一致性测试），未来可对齐官方规范。

### 为什么这样设计

`Sandbox` 抽象的主数据面入口是 `exec(command)`。这是刻意的——`edit_file` / `grep_files` 这类工具的语义（正则、字符串替换、glob）不可能靠有限的文件 API 端点表达，靠镜像内的标准工具链执行 shell 脚本是唯一通用解。文件 API（upload/download）只承担"纯字节搬运"：工作区快照和单文件上传下载走它（后端通过实现 `SandboxFileTransfer` 可选接口声明该能力），其余一切走 `execute`。这也意味着：**镜像契约本身就是沙箱接口的一部分**，换镜像前先跑上面的自检。

**从模型视角跨越边界。** 上面的文件 API（upload/download）是内部机制——对 LLM 不可见，`FilesystemTool` 不暴露任何传输工具。沙箱中的 agent 把自己产出的产物交给沙箱外目标的受支持方式是通用 **`deliver_artifact`** 工具。只有当你通过 `HarnessAgent.builder().artifactDeliveryTarget(...)` 配置了 `ArtifactDeliveryTarget` 时它才会被注册。该 SPI 保持业务无关——`deliver(RuntimeContext, ArtifactDeliveryRequest) -> ArtifactDeliveryResult`——目标逻辑（例如 WebDAV 上传）由你的应用实现。工具会从沙箱工作区下载文件字节，并把传输委托给 target。未配置 target 时，沙箱工作区提示语不会指明任何交付工具，只说明：除非工具列表中包含交付或上传工具（例如宿主应用自行注册的工具），否则文件仍留在执行后端。

## Kubernetes 后端的状态保存：PVC 是第一层

Kubernetes 后端完全基于 agent-sandbox：沙箱 pod 由 agent-sandbox 控制器管理，镜像、资源、存储都声明在集群侧的 `SandboxTemplate` / `SandboxWarmPool` 里，Java 侧只负责领取（`SandboxClaim`）和连接。这带来一个和其他后端不同的点——**工作区数据的持久化主要靠 PVC，而不是 Harness 快照**，两层机制各管一事：

| 层 | 保存什么 | 恢复场景 |
|----|---------|---------|
| **PVC**（`SandboxTemplate.volumeClaimTemplates`） | 工作区文件本身 | pod 重启 / 驱逐 / 休眠唤醒——claim 还活着，文件随 PVC 原样回来，零传输 |
| **SandboxState + snapshotSpec**（Harness 层） | 身份指针（claimName / namespace）+ 工作区 tar 快照 | resume 时定位沙箱（始终需要）；claim 已删除 / PVC 丢失 / 跨集群时的冷恢复 |

框架不需要为 PVC 做任何特殊适配：resume 后启动时会探测 `test -d /workspace`，PVC 在的话直接命中"工作区仍存活"分支，快照恢复整个跳过。

### 安装 CRD 和控制器

AgentScope 通过 `agents.x-k8s.io/v1beta1` 访问 Sandbox，通过 `extensions.agents.x-k8s.io/v1beta1` 访问 SandboxTemplate、SandboxWarmPool 和 SandboxClaim。使用 [agent-sandbox v1.0.15 的合并清单](https://github.com/kubernetes-sigs/agent-sandbox/releases/tag/v1.0.15) 可以一次安装这两组资源定义。该版本要求 Kubernetes 1.25 或更高版本，并启用 CRD 的 CEL 校验。上游推荐使用 Kubernetes 1.29 或更高版本。

请集群管理员先确认当前上下文指向目标集群，再应用清单。每个集群只需安装一次。清单会在 `agent-sandbox-system` 命名空间部署控制器，并为它配置服务账号、集群角色和角色绑定。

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

### 验证沙箱分配和存储

将下面的清单保存为 `sandbox-check.yaml`。预热池不保留空闲沙箱，控制器收到 claim 后才创建实例。Pod 会先在挂载的工作区写入文件，再进入休眠。集群需要有能动态提供 1 GiB 存储卷的默认 StorageClass，或已有满足要求的可用卷。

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

为本次验证新建一个专用命名空间。模板、预热池和 claim 必须在同一命名空间中。

```bash
kubectl create namespace agentscope-check
kubectl -n agentscope-check create -f sandbox-check.yaml
kubectl -n agentscope-check wait --for=condition=Ready --timeout=180s \
  sandboxclaims.extensions.agents.x-k8s.io/workspace-check
kubectl -n agentscope-check get sandboxes.agents.x-k8s.io,pods,pvc
```

验证成功时，Sandbox 已就绪，Pod 正在运行，PVC 状态为 `Bound`。如果等待超时，运行 `kubectl -n agentscope-check describe sandboxclaim workspace-check` 查看原因，再检查 Pod 和 PVC 事件，确认镜像拉取和存储卷分配是否成功。验证结束后，用 `kubectl delete namespace agentscope-check` 删除本次新建的临时命名空间。

### 接入 Harness

Alpine 容器仅用于验证沙箱分配和存储。接入应用时，在应用的命名空间里部署模板和预热池。将 Alpine 换成满足[运行时 API 约束](#kubernetesagent-sandbox附加约束)的镜像，并移除验证用的 `command` 和 `readinessProbe`。按实际部署设置 `KubernetesFilesystemSpec.namespace(...)` 和 `warmPoolName("agent-pool")`。Harness 会自行创建 claim。

在该命名空间内，给应用的服务账号授予 SandboxClaim 的 `create/get/list/watch/delete` 权限和 Sandbox 的 `get/watch` 权限。默认的本地隧道还需要 Endpoints 的 `get` 权限和 `pods/portforward` 的 `get/create` 权限。它会在沙箱所在的命名空间寻找 `sandbox-router-svc`。

路由器需要[单独部署](https://github.com/kubernetes-sigs/agent-sandbox/blob/v1.0.15/examples/quickstart/README.md#step-6-deploy-router)。如果路由器部署在 `agent-sandbox-system`，请用 `apiUrl(...)` 配置应用能访问的路由器地址。上游示例默认允许未认证的请求，仅适用于本地测试。

### 配置工作区恢复

1. **将 PVC 挂载到 `workspaceRoot`**（默认 `/workspace`）。挂载卷名要与 PVC 模板名称一致。把 PVC 挂载到其他位置或使用 `emptyDir`，都会在替换 Pod 时丢失工作区。

2. **注意 claim 的生命周期边界**。`shutdownTime` / `shutdownPolicy: Delete` 到期删除 Sandbox 后，PVC 模式的热恢复就失效了。默认 `DELETE` 策略下，resume 失败会回退为创建新沙箱（新 PVC 是空的）；`RETAIN` 策略下则会直接抛出 resume 失败，避免悄悄替换仍然存活的 claim。确认 claim 丢失后能不能找回工作区，取决于第 3 条。设置 `shutdownAfterSeconds(...)` 可写入此生命周期，让集群在进程异常退出后回收 claim；默认不设。设置后从创建时计时，resume 不续期，因此须覆盖整个沙箱会话的时长。

3. **按需选 snapshotSpec**。PVC + `NoopSnapshotSpec`（默认）：省掉每次 call 结束的 tar 打包传输，代价是 claim 没了就冷启动；PVC + OSS / Redis 快照：双保险，claim 过期、PVC 丢失、跨集群迁移都能从快照冷恢复，代价是每次 call 结束多一次全量打包。

另外提醒：`SandboxState`（身份指针）这层永远绕不开——多副本部署时要配分布式 `AgentStateStore`，否则别的副本拿不到 claimName，PVC 里的数据再完整也 resume 不回来。

## 工作区怎么映射进沙箱

宿主侧 `workspace/` 下的关键文件（`AGENTS.md`、`skills/`、`subagents/`、`knowledge/`）在每次沙箱启动时同步进去；按内容哈希增量，不变就跳过传输。

需要把宿主的某个目录 bind 进沙箱（例如代码仓库），用 `BindMountEntry`（仅 Docker 支持；Kubernetes 后端的挂载在集群侧 `SandboxTemplate` 的 podTemplate 里声明，Daytona / E2B / OpenSandbox 等远端沙箱不能挂宿主目录）。

Sandbox 内对文件的修改不会反向同步回宿主——你想取沙箱里的产物，让 agent 自己 `read_file`。

## 实现自己的沙箱后端

需要接入 Docker 以外的隔离环境（自建远端执行器、商用沙箱 API、本地 mock 等），不需要改 Harness 源码——实现几个契约接口然后传给 `filesystem(...)` 就行。参考 `agentscope-harness` 测试里的 `InMemorySandbox` 系列，是最小可改造骨架。

## 相关文档

- [文件系统](/dev/zh/docs/harness/filesystem) — 三种声明式模式对比
- [工作区](/dev/zh/docs/harness/workspace) — `workspace/` 下哪些文件会同步进沙箱
- [架构](/dev/zh/docs/harness/architecture) — 沙箱 acquire / release 在 call() 时序中的位置


外部 Sandbox 协调器可设置 `E2bSandboxClientOptions.setRecreateOnConnectFailure(false)`，防止连接已有实例失败时创建另一台供应商实例；standalone 默认仍允许该恢复行为。`setEnvdBaseUrl(...)` 可选用 envd 代理替代供应商 DNS，`setMaxCapturedBytes(...)` 限制每路输出流的捕获大小；超限会使调用失败，避免把截断的 Workspace 归档当作完整文件。零值保留原有捕获行为。
