---
title: 沙箱（Sandbox）
description: 隔离执行 + 跨调用恢复 + 多副本部署
en_link: /v2/en/docs/harness/sandbox
---

> 三种文件系统模式的对比见 [文件系统](/v2/zh/docs/harness/filesystem)。本文专门讲沙箱模式怎么用。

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

## 跨调用保留沙箱（以 E2B 为例）

默认策略为 `SandboxReleasePolicy.DELETE`：每次框架管理的调用保存已配置的快照后销毁沙箱。
支持保留的后端可以显式选择 `RETAIN`，跨调用复用仍在运行的实例。以 E2B 为例：

```java
E2bFilesystemSpec spec = new E2bFilesystemSpec()
    .apiKey(System.getenv("E2B_API_KEY"))
    .sandboxTimeoutSeconds(300)
    .releasePolicy(SandboxReleasePolicy.RETAIN)
    .snapshotSpec(new LocalSnapshotSpec("./sandbox-snapshots"));
spec.isolationScope(IsolationScope.SESSION);
```

`RETAIN` 仍执行 `stop()` 并保存已配置的快照，只跳过每次调用后的销毁。下一次调用使用持久化的
沙箱 ID 重新连接；显式 `sandbox.close()`、`sandbox.shutdown()` 或 `client.delete(sandbox)` 仍会销毁资源。

- 同一隔离键只允许一个写入者，包括同一 `SESSION`；请配置 `executionGuard(...)` 或在外部串行化。
- 使用持久化状态存储，并为后端配置有限的实例超时。状态记录丢失或隔离键改变时，SDK 不会自动发现
  或回收实例；请在移除记录前显式删除不再使用的沙箱。
- 实例过期后仍依赖快照恢复，`NoopSnapshotSpec` 无法恢复文件。
- 启动失败只清理本轮新分配的资源；已保留实例留待重试，框架会持久化失效后的工作区元数据。
- 显式传入 `externalSandboxState` 且没有隔离键时，调用方必须自行串行化调用、保存更新后的状态并负责删除。

## 跨调用恢复 = 快照

沙箱在每次 `call()` 结束时把工作区状态打包成快照存起来；下次 `call()` 开始时按情况恢复：

- 容器还在 + 工作区还在 → 直接接着用（最快）
- 容器没了 → 拿快照重新起一个，恢复工作区
- 没快照 → 按 `WorkspaceSpec` 全量初始化（冷启动）
- 快照读取或恢复失败 → 本次 `call()` 报错，可重试；不会静默丢弃快照状态

恢复时已经打开的快照归档流，即使工作区初始化失败也会关闭。

快照存到哪里取决于你配的 `snapshotSpec`：

| 选项 | 适合 |
|------|------|
| `NoopSnapshotSpec`（默认） | 不持久化；容器没了就走冷启动 |
| `LocalSnapshotSpec` | 宿主本地文件（单机长期运行） |
| `OssSnapshotSpec` | OSS / S3 兼容存储（多副本） |
| `RedisSnapshotSpec` | Redis（低延迟、小工作区） |
| `JdbcSnapshotSpec` | MySQL / JDBC BLOB（已有关系型数据库） |

```java
.filesystem(new DockerFilesystemSpec()
    .image("ubuntu:24.04")
    .snapshotSpec(new OssSnapshotSpec(ossClient, "my-bucket", "agentscope/")))
```

`AGENTS.md` / `skills/` / `subagents/` / `knowledge/` 等宿主侧的工作区文件会在每次沙箱启动时同步进沙箱（按内容哈希增量）。你改了 `skills/` 里的脚本，下次 `call()` 沙箱里就是新版。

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

`USER` / `AGENT` / `GLOBAL` 模式在多副本下，两个副本同时处理同一「用户 + agent」的请求会都把状态写到同一个 slot，最后写入的为准。如果你不想这样，需要一把分布式锁。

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
| **Daytona** | 通用托管沙箱 HTTP API |
| **E2B** | 通用托管沙箱 + 平台原生快照 |
| **OpenSandbox** | 自建或托管的 OpenSandbox 服务；支持生命周期、命令执行、原生文件传输和 Harness 快照 |
| **AgentRun** | 阿里云托管沙箱（函数计算 FC 3.0），实例级 NAS / OSS 动态挂载，中国大陆区域低延迟。在 Harness 里和 Docker / K8s / Daytona / E2B 等后端等价对待，模板配置 / RAM 权限 / NAS-first 等接入细节归在 integration 文档下 |

所有后端实现同一组接口，agent 代码、工具集、`AGENTS.md` 都不用变。

### OpenSandbox

引入独立扩展模块：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-sandbox-opensandbox</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

```java
new OpenSandboxFilesystemSpec()
        .endpoint("http://localhost:8080")
        .apiKey(System.getenv("OPEN_SANDBOX_API_KEY"))
        .image("ubuntu:22.04")
        .workspaceRoot("/workspace");
```

API Key 应从环境变量或外部配置注入，不会写入可序列化的沙箱状态。OpenSandbox 适配器只接管沙箱生命周期、Shell 和文件传输；MCP 进程与连接仍运行在宿主侧。

### 工作区根目录

系统提示词中的沙箱目录说明和文件工具的路径归一化使用当前调用绑定的沙箱工作区根目录。恢复旧会话时保留已保存的目录，不改用 Agent 的新配置。根目录内的绝对路径会转换为工作区相对路径，其他路径继续受现有文件系统策略约束。

E2B 默认根目录是 `/home/user`，可通过 `new E2bFilesystemSpec().workspaceRoot("/home/user/project")` 修改，也可以提供设置了根目录的 `WorkspaceSpec`。如果显式提供两者，根目录必须一致（忽略末尾斜杠），否则构建沙箱上下文时报错。有效工作区配置通过复制生成，不修改调用者提供的对象，并保留其中的 entries 和 environment。恢复根目录字段不一致的旧 E2B 状态时，以已保存的实际执行目录为准，只对齐 manifest，不移动文件。Docker 默认目录仍为 `/workspace`。

如果提供 `WorkspaceSpec` 只是为了配置 entries 或 environment，没有调用 `setRoot(...)`，其默认的 `/workspace` 不算显式配置，会沿用 E2B 的执行根目录。但是，主动调用 `setRoot("/workspace")` 属于显式选择，会与另一个不同的显式 `workspaceRoot(...)` 配置产生冲突。

## 运行时镜像约束

沙箱镜像（Docker 的 `image`、Kubernetes agent-sandbox 的运行时镜像等）由你指定，但**不是任意镜像都能用**。Harness 的文件工具（`read_file` / `write_file` / `edit_file` / `grep_files` / `glob_files` / `list_files`）和快照机制全部通过在沙箱内执行 POSIX shell 命令实现，镜像必须满足下面的契约，否则工具会以难以排查的方式失败。

### 基线约束（所有后端通用）

镜像内必须可用：

| 类别 | 要求 | 谁在用 |
|------|------|--------|
| Shell | POSIX 兼容 `sh`（支持 `[ ]`、`&&`、管道、重定向、heredoc） | 所有文件工具、`execute` 工具 |
| 核心工具 | `mkdir` `dirname` `rm` `mv` `test` `printf` `sort` | 各文件操作 |
| 文本/查找 | `sed` `grep`（支持 `-rHnF` `--include`）`find` | `read_file` 分页、`grep_files`、`glob_files` |
| 元数据 | GNU 风格 `stat -c`（非 BSD `stat -f`） | `list_files`、`glob_files` |
| 归档/编码 | `tar`、`base64`（编码 + `-d` 解码） | 快照持久化/恢复、文件上传下载 |
| 解释器 | 可选：`python3` | `edit_file` 原生快速路径；缺少时 `edit_file` 会回退到下载/替换/上传 |
| 文件系统 | 工作区根目录（默认 `/workspace`）可写 | 全部 |

以 `ubuntu:24.04`、`debian` 为基础的镜像天然满足；`python3` 是可选项，仅用于启用 `edit_file` 原生快速路径。没有可执行的 `python3` 时，编辑仍会通过文件传输回退路径工作，但由于需要经由宿主机传输文件，速度可能较慢。`alpine`（BusyBox `stat` / `grep` 行为不同）和 distroless 镜像不满足其他基线要求。

快速自检（在镜像内执行，全部成功即基本达标）：

```bash
sh -c 'echo ok' && { python3 --version 2>/dev/null || echo 'python3 缺失；edit_file 将使用传输回退路径'; } && tar --version \
  && printf x | base64 | base64 -d && stat -c %Y /tmp && grep -rHnF --include='*.txt' x /tmp; true
```

`edit_file` 会拒绝完整命令（包括编码后的参数与脚本）超过 112 KiB 的请求；异常大的编辑应拆成多次调用。该限制针对整条命令，而不是分别限制 `oldString` 和 `newString`。

### Kubernetes（agent-sandbox）附加约束

agent-sandbox 后端不通过 `kubectl exec` 进容器，而是访问运行时容器暴露的 HTTP API（默认端口 8888）。镜像里的运行时服务必须实现：

| 端点 | 语义 |
|------|------|
| `GET /capabilities` | 返回 `{"execute":{"timeout_seconds":true,"max_timeout_seconds":900,"cleanup_timeout_seconds":6}}`。执行上限为正整数秒，清理预算为非负整数秒。返回 404 时使用旧执行协议；其他错误或无效能力声明会拒绝执行 |
| `POST /execute`（body `{"command": "...", "timeout_seconds": 30}`） | **必须以 POSIX shell 语义解释 command**（等价 `sh -c`），返回 `{"stdout", "stderr", "exit_code"}`。Harness 发出的命令包含 `cd ... && (...)`、管道等 shell 结构 |
| `POST /upload`（multipart，`filename` 为相对路径） | 写文件到文件 API 根目录下 |
| `GET /download/{path}` | 按相对路径下载文件字节 |
| `GET /list/{path}`、`GET /exists/{path}` | 目录列表 / 存在性检查 |

`timeout_seconds` 是正整数秒，期限覆盖排队、进程创建与执行和 stdout/stderr 排空。无效或不支持的值必须在进程启动前拒绝。到期后终止命令进程组，在声明的 `cleanup_timeout_seconds` 内完成清理，以退出码 `124` 返回此前收集到的输出。父 shell 退出后被子进程继承的输出管道也受同一期限约束；取消时同样清理进程组。自行创建新 session 的脱离进程不在进程组终止保证内。

`execute` 工具默认 30 秒，直接调用 SDK `commands().run(command)` 默认 60 秒，在运行时支持时都会显式发送生效时长。此时每次命令 POST 的 HTTP 等待预算为 **执行时长 + 运行时清理预算 + 连接器 `perAttemptTimeout`**，并发调用互不修改预算。命令 POST 之前的能力预检另用连接器 `perAttemptTimeout` 预算，上述公式不包含预检。各层 gateway/router 的请求与空闲时限须覆盖最大支持预算，或明确关闭相应限制；路由仍固定 180 秒时，300 秒命令仍无法通过该路由完成。

能力接口返回 404 时，SDK 记录警告并使用旧请求 `{"command":"..."}`，HTTP 等待时间为请求超时加 30 秒，再加连接器 `perAttemptTimeout`（与现代预算中的传输余量一致）。该期限仅约束客户端等待，不能保证远端命令终止；404 也可能来自路由错误。其他能力检查错误或无效响应会拒绝执行。只有实际实现超时控制后才能声明支持。提交命令后的 HTTP 错误、等待超时或无效响应表示 **执行结果未知**（Harness 退出码 `null` / outcome `UNKNOWN`）；命令 POST 不自动重试或跟随重定向，重试前应检查命令状态。工作区建目录失败后不能继续初始化、恢复或上传。

**文件 API 根目录必须与工作区根一致**（推荐都用 `/workspace`）。Harness 通过 `/upload` / `/download` 传输两类内容：工作区快照 tar 包（临时文件放在根目录下的 `.agentscope-tmp/`），以及 `write_file` / 文件下载涉及的单文件字节（路径在根目录之下时；Linux 对单个命令行参数有约 128 KiB 上限，走文件 API 的原生传输不受此限制）。根目录通过 `KubernetesSandboxClientOptions.fileApiBaseDir` 配置（默认 `/workspace`）；置空则退回 base64-over-exec 传输。

> 注意：agent-sandbox 上游仓库的示例运行时（`examples/python-runtime-sandbox`）用 `shlex.split` 直接 `subprocess.run`、不经过 shell，且文件 API 根目录是 `/app`——**不满足本契约**，只能作为端点形状的参考。上游 KEP-539.2 正在推进运行时接口的正式标准化（REST/gRPC 规范 + 一致性测试），未来可对齐官方规范。

### 为什么这样设计

`Sandbox` 抽象的主数据面入口是 `exec(command)`。这是刻意的——`edit_file` / `grep_files` 这类工具的语义（正则、字符串替换、glob）不可能靠有限的文件 API 端点表达，靠镜像内的标准工具链执行 shell 脚本是唯一通用解。文件 API（upload/download）只承担"纯字节搬运"：工作区快照和单文件上传下载走它（后端通过实现 `SandboxFileTransfer` 可选接口声明该能力），其余一切走 `execute`。这也意味着：**镜像契约本身就是沙箱接口的一部分**，换镜像前先跑上面的自检。

**从模型视角跨越边界。** 上面的文件 API（upload/download）是内部机制——对 LLM 不可见，`FilesystemTool` 不暴露任何传输工具。沙箱中的 agent 把自己产出的产物交给沙箱外目标的受支持方式是通用 **`deliver_artifact`** 工具。只有当你通过 `HarnessAgent.builder().artifactDeliveryTarget(...)` 配置了 `ArtifactDeliveryTarget` 时它才会被注册。该 SPI 保持业务无关——`deliver(RuntimeContext, ArtifactDeliveryRequest) -> ArtifactDeliveryResult`——目标逻辑（例如 WebDAV 上传）由你的应用实现。工具会从沙箱工作区下载文件字节，并把传输委托给 target。未配置 target 时，沙箱工作区提示语会明确说明文件无法离开容器。

## Kubernetes HTTP 交换超时

Kubernetes 沙箱请求同时限制响应头和完整响应体的等待时间。即使服务端发送响应头后停止发送响应体，调用方也能超时返回。命令请求使用上文说明的执行时长、运行时清理预算与连接器 `perAttemptTimeout` 之和。命令交换超时表示执行结果未知；只有有效的运行时响应才能确认退出码。

运行时返回 `timed_out: true` 表示进程已被执行时限终止，同时保留部分输出。HTTP 交换超时表示执行结果未知；仅凭退出码 124 不能确认运行时超时。

文件上传和下载默认使用 10 分钟交换预算；目录列表和存在性检查默认使用 60 秒。接受 `Duration` 的客户端方法使用传入值作为交换预算，重试和退避共享这份预算。

这些期限限制 HTTP 等待。连接发现和 pod IP 查询仍使用各自的超时机制。取消客户端交换不保证远程命令已经停止；需要终止远程进程时，应在运行时侧设置进程执行限制。

## Kubernetes 后端的状态保存：PVC 是第一层

Kubernetes 后端完全基于 agent-sandbox：沙箱 pod 由 agent-sandbox 控制器管理，镜像、资源、存储都声明在集群侧的 `SandboxTemplate` / `SandboxWarmPool` 里，Java 侧只负责领取（`SandboxClaim`）和连接。这带来一个和其他后端不同的点——**工作区数据的持久化主要靠 PVC，而不是 Harness 快照**，两层机制各管一事：

| 层 | 保存什么 | 恢复场景 |
|----|---------|---------|
| **PVC**（`SandboxTemplate.volumeClaimTemplates`） | 工作区文件本身 | pod 重启 / 驱逐 / 休眠唤醒——claim 还活着，文件随 PVC 原样回来，零传输 |
| **SandboxState + snapshotSpec**（Harness 层） | 身份指针（claimName / namespace）+ 工作区 tar 快照 | resume 时定位沙箱（始终需要）；claim 已删除 / PVC 丢失 / 跨集群时的冷恢复 |

框架不需要为 PVC 做任何特殊适配：resume 后启动时会探测 `test -d /workspace`，PVC 在的话直接命中"工作区仍存活"分支，快照恢复整个跳过。

**必须配置对的三件事：**

1. **PVC 必须挂载在 `workspaceRoot` 上**（默认 `/workspace`）。挂错位置或用 `emptyDir`，pod 一重启工作区就丢，每次 call 都退化成快照恢复甚至冷启动。参考模板（来自 agent-sandbox 官方示例）：

```yaml
apiVersion: extensions.agents.x-k8s.io/v1beta1
kind: SandboxTemplate
spec:
  podTemplate:
    spec:
      containers:
      - name: runtime
        image: your-conformant-runtime:latest   # 须满足上面的运行时镜像约束
        ports:
        - containerPort: 8888
        volumeMounts:
        - name: workspace
          mountPath: /workspace                 # = workspaceRoot = fileApiBaseDir
  volumeClaimTemplates:
  - metadata:
      name: workspace
    spec:
      accessModes: ["ReadWriteOnce"]
      resources:
        requests:
          storage: 1Gi
```

2. **注意 claim 的生命周期边界**。`shutdownTime` / `shutdownPolicy: Delete` 到期删除 Sandbox 后，PVC 模式的热恢复就失效了——下次 resume 找不到 claim，框架会新建沙箱（新 PVC 是空的）。能不能找回工作区，取决于第 3 条。

3. **按需选 snapshotSpec**。PVC + `NoopSnapshotSpec`（默认）：省掉每次 call 结束的 tar 打包传输，代价是 claim 没了就冷启动；PVC + OSS / Redis 快照：双保险，claim 过期、PVC 丢失、跨集群迁移都能从快照冷恢复，代价是每次 call 结束多一次全量打包。

另外提醒：`SandboxState`（身份指针）这层永远绕不开——多副本部署时要配分布式 `AgentStateStore`，否则别的副本拿不到 claimName，PVC 里的数据再完整也 resume 不回来。

## 工作区怎么映射进沙箱

使用 Kubernetes 共享 PVC 时，在创建 Claim 时传入由认证身份派生的固定目录：

```java
.claimEnv(List.of(new SandboxClaimSpec.EnvVar(
    "WORKSPACE_SUBPATH", "users/1001/2001", "python-runtime")))
```

`KubernetesFilesystemSpec.claimEnv` 将条目透传到 `SandboxClaim.spec.env`。集群模板须允许 env 注入，并通过 `subPathExpr: $(WORKSPACE_SUBPATH)` 将外部 PVC 的子目录挂到 `/workspace`，存储权限在集群侧配置。agent-sandbox v0.5.4 对带 env 的 Claim 跳过预热实例；新沙箱可在保留的 PVC 上续用同一目录。单次调用的 env 为 `null` 时沿用客户端默认值，空列表清除默认值。

宿主侧 `workspace/` 下的关键文件（`AGENTS.md`、`skills/`、`subagents/`、`knowledge/`）在每次沙箱启动时同步进去；按内容哈希增量，不变就跳过传输。

需要把宿主的某个目录 bind 进沙箱（例如代码仓库），用 `BindMountEntry`（仅 Docker 支持；Kubernetes 后端的挂载在集群侧 `SandboxTemplate` 的 podTemplate 里声明，Daytona / E2B 等托管沙箱在云上跑，自然不能挂宿主目录）。

Sandbox 内对文件的修改不会反向同步回宿主——你想取沙箱里的产物，让 agent 自己 `read_file`。

## 实现自己的沙箱后端

需要接入 Docker 以外的隔离环境（自建远端执行器、商用沙箱 API、本地 mock 等），不需要改 Harness 源码——实现几个契约接口然后传给 `filesystem(...)` 就行。参考 `agentscope-harness` 测试里的 `InMemorySandbox` 系列，是最小可改造骨架。

## 相关文档

- [文件系统](/v2/zh/docs/harness/filesystem) — 三种声明式模式对比
- [工作区](/v2/zh/docs/harness/workspace) — `workspace/` 下哪些文件会同步进沙箱
- [架构](/v2/zh/docs/harness/architecture) — 沙箱 acquire / release 在 call() 时序中的位置
