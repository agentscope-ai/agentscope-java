---
title: 文件系统（Filesystem）
description: 三种部署模式：本机 + shell / 共享存储 / 沙箱；IsolationScope 隔离维度；多用户隔离；技能与工具在各模式下的行为
en_link: /dev/en/docs/harness/filesystem
---

## 作用

`HarnessAgent` 把 agent 对**工作区**的访问从"一定是本机磁盘"抽象成统一接口。所有文件工具（`read_file` / `write_file` / `edit_file` / `grep_files` / `glob_files` / `list_files`）和可选的 `execute`（shell）都从这个抽象走。

这样做让你能在三种部署模式之间切换，而**不改 agent 代码**：

- 本机 + shell —— 单进程、本地、信任环境；
- 共享存储 —— 多副本 / 多 pod 共享同一份长期记忆；
- 沙箱 —— 文件与命令都在隔离容器里执行，跨调用恢复同一份工作区。

## 三种声明式模式

在 `HarnessAgent.Builder` 上用 `filesystem(...)` 三选一（不调就是默认模式 3）：

| 模式 | 配置 | 提供 shell？ | 适用场景 |
|------|------|-------------|---------|
| **1 · 共享存储** | `filesystem(new RemoteFilesystemSpec(store))` | ❌ | 多副本要共享 `MEMORY.md` / 对话日志 / 子任务到 KV；**不希望在宿主上跑 shell** |
| **2 · 沙箱** | `filesystem(new DockerFilesystemSpec()...)` 或 K8s / Daytona / E2B / AgentRun | ✅（在沙箱内） | 隔离执行、跨调用恢复同一份工作区、可选快照 + 分布式 |
| **3 · 本机 + shell**（默认） | `filesystem(new LocalFilesystemSpec()...)` 或**不写** | ✅（宿主 `sh -c`） | 单进程 / 本机 / 信任环境 / 简单脚本与测试 |

> `filesystem(...)` 与 `abstractFilesystem(...)` 互斥；后者是给完全自管文件系统的逃生口，正常用法不需要。

---

### 模式 1：共享存储（`RemoteFilesystemSpec`）

通过 `BaseStore` 在副本之间共享文件。默认使用混合模式，下表中的路径进入共享存储，其他路径仍使用本机工作区。
开启 `remoteOnly()` 后，所有工作区路径都使用共享存储。

```java
// 最小配置（推荐通过 DistributedStore 一键配置）
DistributedStore store = RedisDistributedStore.fromJedis(jedis);

HarnessAgent agent = HarnessAgent.builder()
    .name("store-agent")
    .model(model)
    .workspace(workspace)
    .distributedStore(store)
    .filesystem(new RemoteFilesystemSpec()   // baseStore 由 store 自动注入
        .isolationScope(IsolationScope.USER))
    .build();
```

#### 所有配置项

| 方法 | 说明 | 默认值 |
|------|------|-------|
| `isolationScope(IsolationScope)` | 命名空间隔离维度（详见下文 [IsolationScope](#isolationscope--多用户与多副本怎么分桶)） | `USER` |
| `anonymousUserId(String)` | 混合模式中 `userId` 缺失时的兜底标识；全远程 `USER` 和 `SESSION` 不接受该标识 | `"_default"` |
| `addSharedPrefix(String)` | 额外的工作区相对路径前缀也路由到 KV（例如 `"prompts/"` / `"configs/"`） | 无 |
| `remoteOnly()` | 所有文件路径和默认 Thread 日志均使用共享存储，无需宿主工作区 | 关闭 |

目录前缀请使用结尾斜杠。已有的不带斜杠的额外前缀仍匹配同名文件及其子路径，保留原有存储键。
重复添加内置路由不会替换其命名空间或日志后端。

#### 内置路由规则

框架自动把以下路径路由到共享 KV，每个路径段各自独立命名空间，不会互相污染：

| 路径 | KV 命名空间段 |
|------|-------------|
| `AGENTS.md`、`MEMORY.md`、`tools.json` | `root` |
| `memory/` | `memory` |
| `skills/` | `skills` |
| `subagents/` | `subagents` |
| `knowledge/` | `knowledge` |
| `plans/` | `plans` |
| `agents/<agentId>/sessions/` | `sessions` |
| `agents/<agentId>/tasks/` | `tasks` |

混合模式下，未命中路由的路径保存在本机（不提供 shell）。全远程模式下，这些路径也使用共享存储。
`tools.json` 在全远程模式下仍是文件路径，但不会作为启动配置加载。

#### 不挂载宿主工作区

如果任意副本都需要在没有工作区挂载的情况下继续会话，使用 `remoteOnly()`。下面以共享
PostgreSQL 为例：

```java
import io.agentscope.extensions.postgresql.store.PostgresBaseStore;

// 部署时初始化共享表和前缀索引。
BaseStore store = PostgresBaseStore.builder(dataSource).build();
try (HarnessAgent agent = HarnessAgent.builder()
        .name("customer-service")
        .agentId("customer-service")
        .model(model)
        .filesystem(new RemoteFilesystemSpec(store).remoteOnly())
        .build()) {
    // ID 由应用在鉴权后提供，各副本使用相同的值。
    RuntimeContext context = RuntimeContext.builder()
            .userId(tenantScopedUserId)
            .sessionId(sessionId)
            .build();
    agent.call("继续我的会话", context).block();
}
```

显式设置稳定的 `agentId`，各副本使用同一个存储和隔离范围。默认 `USER` 要求提供用户 ID，
并保留现有按用户划分的数据位置。`SESSION` 还要求提供会话 ID，在用户内按会话隔离。从混合模式
切换时，需要显式导入旧的会话级数据。`AGENT` 和 `GLOBAL` 会共享文件。应用必须传入可信 ID；
如果不同租户可能有相同的用户 ID，需要在 ID 中包含租户信息。请使用下方[存储支持矩阵](#basestore-可用实现)中的适配器。

不要传 `.workspace(...)`：构建时会拒绝宿主工作区，读取也不会回退到本机模板。在调用前将
`AGENTS.md`、`knowledge/`、`skills/` 写入对应的远端作用域，例如通过
`agent.workspaceFor(userId, sessionId).writeUtf8WorkspaceRelative(...)`。`notes/a.md` 这类原本
落在本机的文件需要显式导入。构建时需要注册的子 Agent 通过 `.subagent(...)` 声明，MCP 服务和
工具规则通过 `.toolsConfig(...)` 配置。

内置通用子 Agent 和声明为 `WorkspaceMode.SHARED` 的子 Agent 共享父 Agent 的工作区文件。
在 `SESSION` 模式下，共享的是发起调用的父会话；子 Agent 的 Thread 日志和任务路由仍独立。
`ISOLATED` 子 Agent 继续使用自己的远端工作区。Gateway 使用分布式注册表暴露共享子 Agent 时，
重建后仍能定位原父工作区并接续子 Agent 自己的日志。更早暴露的子 Agent 需由父 Agent 重新暴露以记录此绑定。

`disableDynamicSkills()` 仍会在构建时为普通仓库生成快照。全远程工作区采用 `USER` 或
`SESSION` 隔离时，工作区 Skill 仓库在每次调用时按调用者身份读取。要省略默认工作区 Skill
只读来源，请使用 `disableDefaultWorkspaceSkills()`；显式启用的 `skill_manage` 仍会提供可写来源。

保留默认 Thread 日志即可接续**已提交会话**，无需本机状态存储；关闭日志时请配置共享 `AgentStateStore`。

工作区提供文件工具，执行 shell 请使用沙箱。异步工具或运行中任务的接管由
[Durable Runtime](../durable/index) 负责，需单独配置执行和存储。全远程 Harness 不接入旧版收件箱或 Teams 配置。

存量 PostgreSQL 表应在切换前创建前缀索引。请使用实际表名，在事务外执行：

```sql
CREATE INDEX CONCURRENTLY agentscope_store_key_prefix_idx
    ON agentscope_store (namespace_path, item_key COLLATE pg_catalog."C");
```

对于新测试库，可在 `PostgresBaseStore` 构建器上启用 `initializeSchema(true)` 创建表和索引。
对仍在提供服务的表，请通过显式迁移添加索引。

远程目录统一向共享存储查询。升级时可移除 `workspaceIndex(...)` 或 `withIndex(...)` 调用；
它们不再为远程文件操作挂载本机索引。

#### 示例场景：混合模式的多副本客服 agent

三个 pod 各跑一个 `HarnessAgent`，用同一个 Redis 做 `BaseStore`：

```java
DistributedStore store = RedisDistributedStore.fromJedis(
        new JedisPooled("redis://shared-redis:6379"));

HarnessAgent agent = HarnessAgent.builder()
    .name("customer-service")
    .model(model)
    .workspace(Paths.get("/opt/agent/workspace"))
    .distributedStore(store)                  // stateStore + baseStore 一键配置
    .filesystem(new RemoteFilesystemSpec()
        .isolationScope(IsolationScope.USER)      // 每个用户独立命名空间
        .anonymousUserId("anonymous"))            // 未登录用户的兜底
    .build();
```

- 三个 pod 上本地磁盘的 `AGENTS.md` / `knowledge/` / `skills/` 作为只读模板（git 同步）；
- 运行时产物（`MEMORY.md`、`memory/`、对话日志）自动存到 Redis，任意 pod 都能读到最新状态；
- 用户 alice 的记忆在 KV 键 `agents/customer-service/users/alice/memory/...` 下。

这种模式**不提供 shell**——故意的：要 shell 请用模式 2（沙箱）或 3（本机）。

#### `BaseStore` 可用实现

全远程工作区需要原子条件写入和原生前缀列键。下表仅适用于工作区 `BaseStore`，不限制会话状态或沙箱快照的存储选型。

| 后端 | 适配器或工厂方法 | 全远程工作区 |
|------|------------------|--------------|
| Redis | `io.agentscope.extensions.redis.store.RedisStore`，或 `RedisDistributedStore.fromJedis(jedis).baseStore()` | 支持 |
| MySQL | `io.agentscope.extensions.mysql.store.JdbcStore.builder(dataSource).build()` | 支持，使用 MySQL 专用适配器的表结构 |
| PostgreSQL | `io.agentscope.extensions.postgresql.store.PostgresBaseStore.builder(dataSource).build()` | 支持，需创建上文所述的前缀索引 |
| 统一 JDBC | `JdbcDistributedStore.create(dataSource).baseStore()`（`io.agentscope.extensions.jdbc.store.JdbcStore`） | 不支持，包括连接 MySQL 或 PostgreSQL 时 |
| 内存 | `InMemoryStore` | 仅供测试，无法跨进程共享 |
| MongoDB、OSS、COS | 各自的 `BaseStore` 适配器 | 不支持全远程工作区 |

统一 JDBC 存储仍可用于混合模式。其 MySQL 和 PostgreSQL 查询不保证使用索引缩小前缀扫描范围，
因此用作全远程工作区的存储时，`build()` 会抛出 `IllegalStateException`。即使其他组件仍使用
`JdbcDistributedStore`，也应把专用适配器传给 `new RemoteFilesystemSpec(store).remoteOnly()`。

JDBC 批量读取沿用单条读取的键匹配规则，保留请求顺序、键拼写及重复项。专用 PostgreSQL 适配器
也遵循该规则，包括存量键列使用大小写不敏感排序规则时。需要自定义精确命名空间
查询时，统一 JDBC 请覆盖 `storeSearchExact`，专用 JDBC 扩展请覆盖 `getSearchExactSql`。
这些方法接收命名空间原值，旧搜索方法仍接收 `LIKE` 匹配模式。
统一 JDBC 方言如果曾自定义 `storeGetMany`，请将批读查询迁到 `storeBatchSelect`；
自定义结果列时同时提供对应的 `storeBatchResultKey`。

MongoDB 在读、写、删除时统一使用 simple（二进制）排序规则比较工作区地址。即使集合默认使用
非 simple 排序规则，大小写别名也不会匹配已有条目；现有非 simple 唯一索引仍可能拒绝别名插入。
初始化会创建常规的命名空间与键组合索引并读取索引元数据，需要 `createIndex` 和 `listIndexes` 权限。
常规索引定义冲突时，原有迁移流程还可能需要 `dropIndex`。非 simple 集合额外创建两个 simple
辅助索引，用于地址查找和键排序，会增加空间和写入成本。辅助索引定义冲突时会阻止初始化，不会替换该索引。

混合模式下，OSS 和 COS 可选择精确隔离命名空间的新布局。在对应的 `OssBaseStore` 或
`CosBaseStore` 构建器上设置 `keyLayoutVersion(KeyLayoutVersion.V1)`，并指定一个与所有
V0 部署均不重叠的 `keyPrefix`。默认继续读写 V0 布局。V1 分开编码命名空间与文件路径，
只列出匹配的键。旧对象名有歧义，程序无法据此推断原命名空间；迁移时按已知归属复制文件，
核对后再切换。V1 不支持原子条件写入，不能用作 `remoteOnly()` 的存储。

---

### 模式 2：沙箱（`SandboxFilesystemSpec` 系列）

适合"代码会执行不可信操作、或要隔离生产环境"。所有文件操作和 shell 命令都发到沙箱里执行，宿主完全不受影响。

#### Docker 沙箱

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("sandbox-agent")
    .model(model)
    .workspace(workspace)
    .filesystem(new DockerFilesystemSpec()
        .image("ubuntu:24.04")
        .isolationScope(IsolationScope.SESSION)
        .memorySizeBytes(512 * 1024 * 1024L)   // 512 MB 内存限制
        .cpuCount(2L)
        .network("host")
        .exposedPorts(8080, 3000)
        .environment(Map.of("NODE_ENV", "development"))
        .snapshotSpec(new LocalSnapshotSpec("/data/snapshots")))
    .build();
```

`DockerFilesystemSpec` 所有配置项：

| 方法 | 说明 | 默认值 |
|------|------|-------|
| `image(String)` | Docker 镜像 | 必填 |
| `isolationScope(IsolationScope)` | 隔离维度 | `USER` |
| `memorySizeBytes(Long)` | 容器内存限制 | Docker 默认 |
| `cpuCount(Long)` | CPU 限制 | Docker 默认 |
| `network(String)` | Docker network | Docker 默认 |
| `exposedPorts(int...)` | 暴露端口 | 无 |
| `environment(Map)` | 容器环境变量 | 无 |
| `workspaceRoot(String)` | 容器内工作区挂载点 | `/workspace` |
| `additionalRunArgs(String...)` | 额外的 `docker run` 参数 | 无 |
| `snapshotSpec(SandboxSnapshotSpec)` | 快照策略 | `NoopSnapshotSpec`（不快照） |
| `workspaceSpec(WorkspaceSpec)` | 工作区挂载规则 | 默认 |
| `executionGuard(SandboxExecutionGuard)` | 并发执行守卫（用于 AGENT / GLOBAL scope） | 无 |
| `workspaceProjectionEnabled(boolean)` | 是否启用宿主→沙箱的静态资产投影 | `true` |
| `workspaceProjectionRoots(List)` | 投影包含的根路径列表 | `AGENTS.md`, `skills`, `subagents`, `knowledge`, `.skills-cache` |

#### Kubernetes 沙箱（agent-sandbox）

Kubernetes 后端完全基于 [agent-sandbox](https://github.com/kubernetes-sigs/agent-sandbox)：沙箱 pod 由集群里的 agent-sandbox 控制器管理，镜像、资源、PVC 都声明在集群侧的 `SandboxTemplate` / `SandboxWarmPool` 里（不在 Java 侧配置），Java 侧通过 `SandboxClaim` 从预热池领取实例。使用前需要先安装 agent-sandbox 控制器并创建好模板和预热池。

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("k8s-agent")
    .model(model)
    .workspace(workspace)
    .filesystem(new KubernetesFilesystemSpec()
        .namespace("agents")
        .warmPoolName("agent-pool")        // SandboxWarmPool 名称
        .isolationScope(IsolationScope.USER))
    .build();
```

`KubernetesFilesystemSpec` 主要配置项：

| 方法 | 说明 | 默认值 |
|------|------|-------|
| `namespace(String)` | SandboxClaim 所在 namespace | `default` |
| `warmPoolName(String)` | `SandboxWarmPool` 名称 | 必填 |
| `workspaceRoot(String)` | 沙箱内工作区根目录，**必须落在模板声明的 PVC 挂载点上** | `/workspace` |
| `fileApiBaseDir(String)` | 运行时文件 API 根目录，须与 `workspaceRoot` 一致；置空则退回 base64-over-exec 传输 | `/workspace` |
| `apiUrl(String)` | 直连运行时 API 的 URL（配置后优先生效） | 无 |
| `gatewayName(String)` / `gatewayNamespace(String)` / `gatewayScheme(String)` | 经 Gateway API 访问沙箱 | 无 |
| `serverPort(int)` | 运行时 HTTP API 端口 | `8888` |
| `kubernetesClient(KubernetesClient)` | 自定义 fabric8 客户端 | 自动加载 kubeconfig |
| `snapshotSpec(SandboxSnapshotSpec)` | 快照策略（与 PVC 的取舍见沙箱文档） | `NoopSnapshotSpec` |
| `shutdownAfterSeconds(Long)` | 新建 SandboxClaim 的存活秒数，必须为正数；`null` 继承客户端默认值。resume 不续期。 | `null`（默认不写 lifecycle） |

`apiUrl` / `gateway*` 都不配时，默认用 `kubectl port-forward` 方式建立本地隧道（适合开发环境）。运行时镜像必须满足[运行时镜像约束](/dev/zh/docs/harness/sandbox#运行时镜像约束)；**工作区持久化依赖模板里的 PVC 配置**，详见[沙箱 - Kubernetes 后端的状态保存](/dev/zh/docs/harness/sandbox#kubernetes-后端的状态保存pvc-是第一层)。

#### E2B 沙箱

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

#### Daytona 沙箱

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

#### AgentRun 沙箱（阿里云）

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

#### 所有沙箱后端的公共配置（继承自 `SandboxFilesystemSpec`）

| 方法 | 说明 | 默认值 |
|------|------|-------|
| `isolationScope(IsolationScope)` | 隔离维度 | 后端默认（默认 `USER`） |
| `releasePolicy(SandboxReleasePolicy)` | 调用结束后的释放策略（`DELETE` 每次调用后销毁；`RETAIN` 在 E2B、AgentRun 等支持保留的后端上跨调用复用运行中实例） | `DELETE` |
| `snapshotSpec(SandboxSnapshotSpec)` | 快照策略 | `NoopSnapshotSpec` |
| `executionGuard(SandboxExecutionGuard)` | 共享隔离键的并发串行化守卫，包括同键 `RETAIN` 调用 | 无 |
| `workspaceProjectionEnabled(boolean)` | 是否从宿主投影静态资产到沙箱 | `true` |
| `workspaceProjectionRoots(List)` | 投影的根路径列表 | `AGENTS.md`, `skills`, `subagents`, `knowledge`, `.skills-cache` |

#### 快照策略

沙箱可以做快照，使下一次 `call()` 恢复之前的环境状态（安装的依赖、生成的文件等）：

| 实现 | 说明 |
|------|------|
| `NoopSnapshotSpec` | 不快照（默认） |
| `LocalSnapshotSpec(Path)` | 快照存宿主本地磁盘 |
| `RedisSnapshotSpec` | 快照存 Redis |
| `OssSnapshotSpec` | 快照存对象存储（阿里云 OSS） |
| `RemoteSnapshotSpec` | 快照存 `BaseStore` |

#### 示例场景：编程助手（Docker + 本地快照）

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

// alice 第一次调用：沙箱里 npm install，装好后快照保存
RuntimeContext rc = RuntimeContext.builder()
    .userId("alice")
    .sessionId("dev-session-1")
    .build();
agent.call(Msg.user("npm install && npm test"), rc).block();

// alice 第二次调用：恢复快照，node_modules 还在，无需重新安装
agent.call(Msg.user("npm run build"), rc).block();
```

#### 工作区投影（Workspace Projection）

沙箱启动时，框架自动把宿主工作区里的"静态资产"打成 tar，注入（hydrate）到沙箱的 `/workspace`。这些静态资产包括：

- `AGENTS.md`（人格文件）
- `skills/`（技能目录）
- `subagents/`（子 agent 声明）
- `knowledge/`（知识库）
- `.skills-cache/`（技能缓存）

投影按内容 SHA-256 做增量比对，没变的文件跳过 hydrate。可通过 `workspaceProjectionRoots(List)` 自定义包含哪些路径，或用 `workspaceProjectionEnabled(false)` 完全关闭。

---

### 模式 3：本机 + shell（默认）

什么都不写就是这个：工作区落到 `${cwd}/.agentscope/workspace/`，shell 在宿主上跑：

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("local-agent")
    .model(model)
    .workspace(workspace)
    // .filesystem(...) 不写 = 本机 + shell
    .build();
```

#### 所有配置项

```java
.filesystem(new LocalFilesystemSpec()
    .executeTimeoutSeconds(120)       // shell 命令超时
    .maxOutputBytes(100_000)          // 保留的输出预览预算
    .env("MY_VAR", "value")          // 额外环境变量
    .inheritEnv(true)                // 是否继承父进程环境
    .mode(LocalFsMode.ROOTED)        // 路径策略
    .project(Paths.get("/my/project")) // 项目根（shell 的 cwd + overlay 下层）
    .addRoot(Paths.get("/extra/dir"))) // 额外可访问目录
```

| 方法 | 说明 | 默认值 |
|------|------|-------|
| `executeTimeoutSeconds(int)` | 单条 shell 命令超时（秒） | 120 |
| `maxOutputBytes(int)` | 单条命令保留的输出预览字节预算 | 100,000 |
| `env(String, String)` | 添加 shell 环境变量 | 无 |
| `inheritEnv(boolean)` | 是否继承父进程环境 | `false` |
| `mode(LocalFsMode)` | 路径解析策略 | `ROOTED` |
| `project(Path)` | 项目根目录（overlay 下层 + shell cwd） | `System.getProperty("user.dir")` |
| `addRoot(Path)` | 额外允许访问的宿主目录 | 无 |
| `additionalRoots(Collection)` | 批量设置额外目录 | 无 |
| `projectWritable(boolean)` | 文件工具写项目文件时直接落到项目目录，而非 workspace | `false` |

#### 路径解析策略（`LocalFsMode`）

| 模式 | 行为 |
|------|------|
| `ROOTED`（默认） | 绝对路径只允许 `workspace` + `project` + `additionalRoots` 范围内；`..` 穿越被拒绝 |
| `SANDBOXED` | 所有路径强制锚定到 workspace 根，绝对路径和 `..` 全部拒绝 |
| `UNRESTRICTED` | 绝对路径原样透传，不做限制。仅用于测试或完全信任的环境 |

#### Overlay 文件系统

本机模式实际产出的是一个 `OverlayFilesystem`：

- **上层**（读写）：`LocalFilesystemWithShell`，根在 `workspace`，提供 shell；
- **下层**（只读）：`LocalFilesystem`，根在 `project`。

读取时先看 workspace，没有再退到 project（copy-on-write 语义）。多用户且 workspace 是 project 的子目录时，project 层看不到 workspace 子树：`ls`/`grep`/`glob` 不列出它，直接拼物理路径也读不到。shell 的 `pwd` 是 project 目录，所以 agent 执行 `ls` 看到的是项目文件；shell 与硬链接不受这层边界约束。

#### 项目可写模式（`projectWritable`）

默认情况下，所有写入都落到 workspace——这对阅读/分析类场景足够，但如果 agent 的核心任务是**生成代码**（如写一个微服务），你会发现文件全写到了 `.agentscope/workspace/` 而不是项目目录。

开启 `projectWritable(true)` 后，框架会根据路径自动路由写入目标：

| 路径类型 | 写入位置 | 示例 |
|----------|---------|------|
| 工作区元数据 | workspace | `MEMORY.md`、`memory/`、`agents/`、`skills/`、`knowledge/`、`plans/`、`subagents/`、`rules/`、`tools.json` |
| 其他所有文件 | 项目目录 | `src/main/java/App.java`、`pom.xml`、`README.md`、`docker-compose.yml` |

```java
.filesystem(new LocalFilesystemSpec()
    .projectWritable(true)      // 代码文件写到项目目录
    .inheritEnv(true))
```

读链是 workspace → 项目写层 → 共享项目。上层已有同名副本时它会遮蔽项目写层，所以 `write`/`edit`/`upload`/`move` 会拒绝并报出该副本的时间戳与大小。

#### 示例场景：本地开发助手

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

agent 可以读写 `/Users/alice/my-project` 和 `/Users/alice/.config` 下的文件，在 `/Users/alice/my-project` 下执行 shell 命令，但无法访问其他宿主目录。

---

## IsolationScope —— 多用户与多副本怎么分桶

模式 1（共享存储）和模式 2（沙箱）都用同一个 `IsolationScope` 概念，决定**谁和谁共享同一份状态**：

| Scope | 含义 | 命名空间键 | 典型场景 |
|-------|------|-----------|---------|
| `SESSION` | 每个会话独立 | `agents/<agentId>/sessions/<sessionId>/...`（混合模式）；全远程模式在用户内隔离会话 | 多用户 SaaS，每段对话完全隔离 |
| `USER`（默认） | 同一 `userId` 跨会话共享 | `agents/<agentId>/users/<userId>/...` | 同一用户的多个会话共享长期记忆 |
| `AGENT` | 该 agent 的所有用户/会话共享 | `agents/<agentId>/shared/...` | 公共知识库型 agent |
| `GLOBAL` | 全局共享一份 | `global/...` | 谨慎使用 |

### 各模式的兜底规则

- 沙箱模式下，如果 `USER` 只收到 `sessionId`，则回退到 `SESSION`。如果无法解析隔离键，则启动新的沙箱。
- 混合共享存储模式下，如果 `USER` 缺少用户 ID，则使用 `anonymousUserId(...)` 的值。
- 全远程模式下，`USER` 和 `SESSION` 缺少必需的标识时会拒绝操作，不会兜底。

### 沙箱模式下的并发行为

`IsolationScope` 在沙箱模式下是**顺序复用**的共享，不是实时的实例共享。同一 scope key 的并发调用各自启动独立容器；每次调用结束时，最后写入的快照胜出。只要并发调用可能共享同一个 scope key，就应使用 `executionGuard(SandboxExecutionGuard)`：同键 `RETAIN` 必须配置；`AGENT` / `GLOBAL` 的跨调用共享状态也通常需要配置。

### 示例：用 Scope 组合实现不同业务需求

**场景 1：每个用户独立的编程沙箱，跨会话保留安装的依赖**

```java
.filesystem(new DockerFilesystemSpec()
    .image("python:3.12")
    .isolationScope(IsolationScope.USER)       // alice 的所有会话共享同一沙箱快照
    .snapshotSpec(new LocalSnapshotSpec("/snapshots")))
```

**场景 2：每个对话独立的一次性沙箱**

```java
.filesystem(new DockerFilesystemSpec()
    .image("ubuntu:24.04")
    .isolationScope(IsolationScope.SESSION))   // 每个 sessionId 独立，互不影响
```

**场景 3：共享知识库的客服 agent（共享存储）**

```java
.distributedStore(store)
    .filesystem(new RemoteFilesystemSpec()
    .isolationScope(IsolationScope.AGENT))     // 所有用户和会话共享同一份 memory / skills
```

---

## 多用户隔离怎么实现

`RuntimeContext.userId` 是切多用户的钥匙：

| 模式 | userId 的作用 | 物理表现 |
|------|-------------|---------|
| 本机 | 用户级文件落在 `workspace/<userId>/...`，例如 `workspace/alice/skills/code-reviewer/SKILL.md` 只对 alice 生效 | 路径前缀 |
| 共享存储 | 作为 KV 命名空间前缀 `agents/<agentId>/users/<userId>/...` | KV 键前缀 |
| 沙箱 | 作为沙箱快照 slot key（搭配 `IsolationScope.USER`） | 沙箱实例隔离 |

全远程工作区必须提供[所选隔离范围](#不挂载宿主工作区)要求的标识，`USER` 和 `SESSION` 不支持匿名兜底。

### 运行时数据 vs 静态资产

**运行时数据**（对话日志、tasks、memory）跟着 `IsolationScope` / `userId` 走，自动隔离。

**宿主模板**（例如混合模式中的 `AGENTS.md` 和 `knowledge/`）可提供公共初始内容。本机工作区
也可以使用用户目录，例如用来覆盖共用技能：

```
workspace/
├── skills/code-reviewer/SKILL.md     ← 共用版（所有人可见）
└── alice/
    └── skills/code-reviewer/SKILL.md ← 只对 alice 生效，覆盖共用版
```

在全远程工作区，`AGENTS.md`、`knowledge/`、`skills/` 等文件也遵循所选存储隔离范围。例如，
在 `USER` 模式下为 Alice 写入的文件不会作为 Bob 的共用模板。

---

## 技能和工具在各模式下的行为

### 技能（Skills）

Harness 把仓库中当前可见的技能渲染成仅供本轮请求使用的 `<available_skills>` 块。三种模式均通过 `AbstractFilesystem` 接口加载技能文件：

| 模式 | 技能加载方式 |
|------|------------|
| 本机 | 从 `workspace/skills/` 直接读本地磁盘；`<userId>/skills/` 做用户覆盖 |
| 混合共享存储 | `skills/` 路由到共享存储，读取可回退到本机模板 |
| 全远程共享存储 | 从当前作用域的远端 `skills/` 路由读取工作区技能，不回退到本机 |
| 沙箱 | 宿主 `skills/` 在启动时通过 workspace projection 注入沙箱的 `/workspace/skills/` |

使用宿主工作区时，优先级从低到高依次为 `projectGlobalSkillsDir`、`skillRepository`、
`workspace/skills/`、`<userId>/skills/`。全远程模式不接受宿主技能目录，请使用远端工作区或
不依赖宿主技能目录的技能仓库。

### 文件工具（read_file / write_file / edit_file / ...）

所有文件工具都通过 `AbstractFilesystem` 接口调用，每次操作传入当前 `RuntimeContext`，由文件系统后端决定实际读写位置。agent 代码完全感知不到模式差异。

| 模式 | 读写行为 |
|------|---------|
| 本机 | `OverlayFilesystem`：写落 workspace（上层），读先 workspace 后 project（下层）。开启 `projectWritable(true)` 后，非元数据写入路由到项目目录 |
| 混合共享存储 | 命中路由的路径先读共享存储，未找到时回退到本机模板；未命中路由的路径仍写在本机 |
| 全远程共享存储 | 所有工作区读写都使用共享存储，不回退到本机 |
| 沙箱 | 所有文件操作转发到沙箱容器内 |

### Shell 执行（execute）

| 模式 | Shell 可用？ | 执行位置 |
|------|------------|---------|
| 本机 | ✅ | 宿主 `sh -c`，cwd 为 `project` 目录 |
| 共享存储 | ❌ | 不提供 shell |
| 沙箱 | ✅ | 沙箱容器内 |

本地 Shell 输出超过 `maxOutputBytes` 时，保留 UTF-8 字符完整的头部和尾部，明确标注省略字节数。字节预算只约束保留的正文，不含省略和读取提示。捕获使用有界内存，并将输出流式写入归档，不再把全文累积在内存中。完整已捕获输出通过本地文件系统既有路径策略和 namespace 保存到工具结果卸载目录，只有保存成功后才返回 `read_file` 引用。需要查看省略的诊断内容时，应读取返回的真实路径。保存失败会说明限制，不改变命令退出码，也不重跑命令。超时结果保留已有输出并标明是部分内容。

`ExecuteResponse.outputDigest` 是已捕获原始 stdout/stderr 流的可选 SHA-256 指纹。摘要可用时，Shell 工具结果通过 `agentscope_output_sha256` 元数据提供它；摘要不包含展示提示和归档路径，因此保存路径变化时仍可识别相同的已捕获输出。缺少摘要表示不可用，不表示输出为空。

取消或超时时，本地执行会尽力清理父子进程、流和临时文件，但逃逸进程仍可能存活，预览预算也不是磁盘配额。需要更强隔离或存储限制时，应使用沙箱和部署层资源控制。

其他执行后端若已丢失被截内容且未提供引用，工具无法重建，也不会编造读取路径。退出码 0 即使正文包含业务错误文本，仍然表示执行成功。失败 scope 跳过简单 `cd`、环境变量赋值及启动器前缀，只保留可执行文件名，不含参数；歧义 Shell 语法不提供 scope。这是尽力分类，不是完整 Shell 解析器或权限边界。

### tools.json / MCP 服务器

使用宿主工作区时，构建器在 `build()` 时读取一次 `tools.json`，注册 MCP 服务并应用允许和拒绝规则。
可用 `.toolsConfig(...)` 显式传入配置，或用 `.disableToolsConfig()` 关闭配置。混合共享存储模式
可以回退到本机模板；修改文件后需重新构建 Agent 才能使配置生效。

使用 `.remoteOnly()` 时，请在部署代码中调用 `.toolsConfig(...)`。构建器不会读取 `tools.json`，
即使远端存储中存在该文件。通过文件工具写入它不会注册 MCP 服务，也不会更改工具规则。

---

## 混合模式的本机模板回退

在混合模式下，读取 `AGENTS.md`、`MEMORY.md`、`knowledge/KNOWLEDGE.md` 等命中路由的文件时，
可以回退到本机模板。对这些文件的写入会进入共享存储，后续读取优先使用存储中的版本。使用
`.remoteOnly()` 时，应将这些资产放入远端存储；远端没有该文件时不会回退到本机。

## 文件操作的边界

远端文件操作拒绝空文件路径，以及包含 `..` 路径段的写法，反斜线形式也会检查。
批量上传和下载按输入顺序逐项返回结果：非法路径、空上传内容（`null`）、缺失文件或损坏的下载数据
只使对应项失败，其他有效项继续处理。历史 Durable 传输保留原有键名和操作顺序。

本机、远端及沙箱读取的大正数行数限制不会因整数溢出而丢失结果。
本机目录打开和递归删除的 I/O 错误会返回失败。递归删除遇到错误前可能已删除部分项，
不会回滚这些变更。

Composite 搜索结果保留完整路由路径，可直接用于读取。根目录 glob 按完整路径匹配，
相关后端失败会返回错误，不会被隐藏为空搜索结果。

## 移动操作的兼容性

直接使用 Harness 时，`CompositeFilesystem.move` 必须在同一条逻辑路由内进行，由该路由的后端执行原生移动。
跨路由移动会在更改任一路径前返回失败的 `WriteResult`。即使两条精确文件路由共用后端
（例如 `AGENTS.md` 和 `MEMORY.md`），也不能跨路由移动。因为复制后，如果其他写入方替换或重建了源文件，
文件系统就无法保证安全删除原文件。

请在同一路由内重命名，或协调写入方后显式迁移文件。自定义技能草稿或归档目录时，仍应放在技能路由内。
使用 Durable 工作区回执的文件系统保留原有移动行为，以便未完成的调用按原顺序回放写入；
直接 Harness 的跨路由限制不适用于该适配器。

## 完全自管：`abstractFilesystem(...)`

如果三种模式都不合适，可以传一个完全自己实现的文件系统：

```java
HarnessAgent.builder()
    ...
    .abstractFilesystem(myCustomFilesystem)   // 与上面的 filesystem(...) 互斥
    .build();
```

通常不需要——三种模式覆盖了 95% 的场景。

## 相关文档

- [沙箱](/dev/zh/docs/harness/sandbox) — 模式 2 的运行时细节（容器生命周期、快照恢复链路）
- [工作区](/dev/zh/docs/harness/workspace) — 目录布局、加载机制、两层读取的"下层"来源
- [Context](/dev/zh/docs/building-blocks/context) — `AgentState` 与 `AgentStateStore`、`(userId, sessionId)` 寻址
- [技能](/dev/zh/docs/harness/skill) — 四层合成、自学习闭环、`<available_skills>` 块
- [工具](/dev/zh/docs/building-blocks/tool) — `read_file` / `write_file` / `execute` 等参数
- [架构](/dev/zh/docs/harness/architecture) — 文件系统与运行时上下文如何协作
