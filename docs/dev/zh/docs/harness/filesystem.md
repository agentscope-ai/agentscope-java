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

适合"多副本，但用户的长期记忆要一致"。把一个 `BaseStore` 实现（Redis / JDBC / 内存）传进去，框架自动按路径前缀把工作区文件路由到这个 KV 存储：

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
| `anonymousUserId(String)` | `userId` 为空时使用的兜底标识 | `"_default"` |
| `addSharedPrefix(String)` | 额外的工作区相对路径前缀也路由到 KV（例如 `"prompts/"` / `"configs/"`） | 无 |

#### 内置路由规则

框架自动把以下路径路由到共享 KV，每个路径段各自独立命名空间，不会互相污染：

| 路径 | KV 命名空间段 |
|------|-------------|
| `AGENTS.md`、`MEMORY.md`、`tools.json` | `root` |
| `memory/` | `memory` |
| `skills/` | `skills` |
| `subagents/` | `subagents` |
| `knowledge/` | `knowledge` |
| `agents/<agentId>/sessions/` | `sessions` |
| `agents/<agentId>/tasks/` | `tasks` |

其余不在上表的路径落到本地 `LocalFilesystem`（无 shell）。

#### 不挂载宿主工作区

如果任意副本都需要在没有工作区挂载的情况下继续会话，使用 `remoteOnly()`。下面以共享
PostgreSQL 为例：

```java
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.store.JdbcStore;

// 部署时初始化共享表和前缀索引。
var dialect = AbstractJdbcDialect.from(dataSource).build();
var store = JdbcStore.builder(dataSource).dialect(dialect).build();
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

显式设置稳定的 `agentId`，各副本使用同一个存储和隔离范围。默认 `USER` 要求用户 ID，
同一用户的不同会话共享文件。`SESSION` 要求用户 ID 和会话 ID；不同用户使用相同会话 ID 也不共享文件。
已有混合模式会话的地址保持不变。将已有会话切到全远程 `SESSION` 时，命名空间会改变；
接续前要将旧日志和文件显式导入已确认归属的用户范围。`AGENT` 在同一 Agent 内共享文件，`GLOBAL` 在使用
同一存储的 Agent 之间共享文件；这两种范围访问工作区文件时不要求调用方 ID。缺失或空白的必填 ID 会被拒绝。
这些设置控制文件访问；Thread 日志和任务记录仍按 Agent、用户和会话隔离。纯远端模式不会自动导入旧快照，
也不会读取旧 Hybrid `AGENT` 或 `GLOBAL` 共享命名空间中的任务记录。应用必须传入可信 ID；如果用户 ID 并非全局唯一，
请在其中包含租户信息。存储必须支持原子比较并写入，以及在单个指定命名空间内原生按前缀列键，
例如 PostgreSQL。参见下方[存储支持矩阵](#basestore-可用实现)；内存存储无法跨进程接续会话。

使用能放入后端的稳定 ID，无需采用 UUID。SQL 会检查编码后的命名空间和含后缀的完整日志键；
上述通用 JDBC 的 PostgreSQL 默认表使用 2048 字符列。MySQL 和专用 PostgreSQL Store 的默认列更窄；
也要检查框架生成的子 Agent 地址。放不下时，请选容量更大的 Store，或调整表结构并满足数据库的索引限制。
已有 PostgreSQL 表请使用普通的
`TEXT`、`VARCHAR` 或 `CHAR` 地址列。表与索引就绪后，可以设置 `autoCreateTable(false)`。
修改列宽后请重建存储适配器和数据源。

不要传 `.workspace(...)`：构建时会拒绝宿主工作区，读取也不会回退到本机模板。在调用前将
`AGENTS.md`、`knowledge/`、`skills/` 写入对应的远端作用域，例如通过
`agent.workspaceFor(userId, sessionId).writeUtf8WorkspaceRelative(...)`。`notes/a.md` 这类原本
落在本机的文件需要显式导入。构建时需要注册的子 Agent 通过 `.subagent(...)` 声明，MCP 服务和
工具规则通过 `.toolsConfig(...)` 配置。

通过 `workspaceFor(userId, sessionId)` 更新任务时，条件写入和维护登记均使用绑定身份。
重启后，共享工作区管理器首次维护扫描就能发现这些任务。

远端文件搜索区分大小写，以 `/` 分隔路径。例如，即使宿主机是 Windows，
`glob_files` 也能找到 `knowledge/runbook:api.md`。

内置通用子 Agent 和声明为 `WorkspaceMode.SHARED` 的子 Agent 共享父 Agent 的工作区文件。
在 `SESSION` 模式下，共享的是发起调用的父会话；子 Agent 的 Thread 日志和任务路由仍独立。
`ISOLATED` 子 Agent 继续使用自己的远端工作区。如果父 Agent 使用 `GLOBAL`，独立子 Agent 的工作区文件使用
`AGENT` 范围。用相同声明和身份重建时，两种子 Agent 都接续自己的日志。
全远程工作区不支持通过 `expose_to_user` 公开子 Agent。

`disableDynamicSkills()` 仍会在构建时为普通仓库生成快照。全远程工作区采用 `USER` 或
`SESSION` 隔离时，工作区 Skill 仓库在每次调用时按调用者身份读取。要省略默认工作区 Skill
只读来源，请使用 `disableDefaultWorkspaceSkills()`；显式启用的 `skill_manage` 仍会提供可写来源。

保留默认 Thread 日志即可接续**已提交会话**，无需本机状态存储。全远程模式不支持 `journalEnabled(false)`。
工作区文件和记忆的写入独立于 Thread 日志提交。进程退出后，另一副本可能从较早的日志检查点恢复，
同时读到已确认写入的新文件。恢复日志不会恢复整套工作区快照，也不会撤销这些写入。
进程的当前工作目录可以是只读的。JVM 或依赖仍可能需要单独的可写临时目录；
可用 `-Djava.io.tmpdir` 指定 JVM 临时文件目录。

工作区提供文件工具，执行 shell 请使用沙箱。可以用 `wait_async_results(task_ids=...)` 或
`wait_async_results(wait_all=true)` 收集本地子 Agent 的任务结果。异步工具或运行中任务的接管由
[Durable Runtime](../durable/index) 负责，需单独配置执行和存储。全远程 Harness 不接入旧版收件箱或 Teams 配置。

#### 示例场景：多副本客服 agent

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

#### Store 查询与 PostgreSQL 前缀索引

远端目录工具直接从共享 Store 列键，并分批读取匹配的文件值。请移除对
`workspaceIndex(...)` 或 `withIndex(...)` 的调用；这两个已弃用的方法不再挂接本地索引。

即使本地没有父目录，混合模式也会在目录列表里显示已挂载的子路径。移动或递归删除目录时，
受影响的子路径必须在同一个逻辑路由内；如果任一子树跨越挂载边界，操作会在修改文件前失败。
Durable 工作区适配器重放旧收据时仍保留原来的变更顺序。

在全远程模式的同一路由内，常规移动会在复制前校验每个目标地址。
使用事务表时，统一 JDBC Store 在同一事务内写入所有目标键。数据库拒绝其中一项时，原有目标内容会保留。
独立运行的 JDBC Store 需要从 DataSource 借用独占连接。即使连接池默认 `autoCommit=false`，写操作也会在返回前提交。
调用者管理的外部事务句柄不在此接口的支持范围内。
默认的 `BaseStore.putMany` 按迭代顺序逐键写入。后端失败时可能留下已写入的目标。
所有复制成功后才开始清理源键。
多键移动期间，并发写者仍可修改文件。

Overlay 搜索会调用自定义层覆写的 `grep`。普通工作区中任一层的沙箱报告输出截断时，`ls`、`grep` 和 `glob` 都会返回该错误。
历史回放沿用原有的列举和搜索行为。普通目录列表保留远端名称中的字面反斜杠，因此文件 `notes\` 和目录 `notes/` 均可见。

`BaseStore.listKeys(namespace, prefix, limit, offset)` 列出一个命名空间内的匹配键。
`getMany(namespace, keys)` 按请求顺序返回存在的条目。默认列键通过 `search`
读取文件值；遇到非空短页会继续，直到取够匹配项或遇到空页。列键的偏移量只计算前缀匹配项，
不能直接用作 `search` 的偏移量。如果自定义 Store 的搜索偏移量会计入未返回的条目，
需要自行实现列键。OSS 和 COS 默认直接按对象键的存储拼写匹配前缀，无需下载文件值，并沿用现有以斜杠分隔的
命名空间布局和列举顺序。两者读完并排序所有匹配对象名后，才应用偏移量和条数限制。
旧布局不声明按精确命名空间原生列键的能力。

如果 OSS 或 COS 需要精确隔离命名空间，可通过
`keyLayoutVersion(OssBaseStore.KeyLayoutVersion.V1)` 或
`keyLayoutVersion(CosBaseStore.KeyLayoutVersion.V1)` 开启 V1，并配置一个与桶内所有 V0 配置均不重叠的
`keyPrefix`。在 V1 中，命名空间 `["a"]` 下的键 `b/k` 和
`["a", "b"]` 下的键 `k` 指向不同对象。列键只查询指定命名空间和字面键前缀，不下载文件值。
存储键没有前导斜杠，查询前缀也应省略它。
十六进制编码会拉长对象名，编码后的名称仍须符合服务端长度限制。V1 不读取或迁移 V0 对象；
已有数据可以继续使用 V0，也可以按原命名空间和键显式复制。仅凭 V0 对象名不一定能还原原命名空间。
两种布局都不提供跨写入方的原子条件写入。

原先会搜索子命名空间的内置数据库 Store，现在只查询指定命名空间。覆盖过旧 `storeSearch`
SQL 的自定义 JDBC 方言，如需定制精确命名空间查询，请改为覆盖 `storeSearchExact`；
新方法接收的是命名空间原值，而非 `LIKE` 匹配模式。

专用 JDBC 扩展（`agentscope-extensions-mysql`）应覆盖 `getSearchExactSql`，
而非旧 `getSearchSql`；它同样接收命名空间原值。JDBC 批读沿用键列的相等比较规则，
返回请求中的键拼写，并保留重复项。专用 `PostgresBaseStore` 也遵循该规则，包括存量键列使用
大小写不敏感排序规则时。
使用通用 JDBC 存储移动远程文件时，所有目标键都按请求的拼写保存后才会提交。
例如在 SQLite 默认的 `BINARY` 排序规则下，可以把 `Draft.md` 改为 `draft.md`。
已有键列如果使用 `NOCASE`，此次移动可能失败并回滚。原文件会保留。
内置 SQL 方言在分页前按字面前缀匹配，保留键列的排序顺序。两个 MySQL JDBC 入口的
`listKeys` 和 `getMany` 不会因连接字符集较窄而丢失键字符；单条读取沿用原有编码行为。

MongoDB 的单条读取、批读、搜索、写入和删除统一使用 simple（二进制）排序规则比较地址。
即使集合默认使用其他排序规则，大小写别名也不再匹配已有地址。
存量非 simple 唯一索引仍可能拒绝别名插入；明确返回重复键错误时，原条目保持不变。
即使旧版 CAS 改写过元数据中的地址拼写，读取仍以不可变地址为准。初始化需要 `listIndexes`；
非 simple 集合还需要一个 simple 地址索引（`createIndex` 权限及额外空间和写入成本）。
该辅助索引冲突时初始化失败；原命名空间/键索引沿用既有迁移策略。

Redis 沿用 `[]` 与 `[""]` 共享地址的历史布局。列键每页只发一次有序集合范围请求，
较大的偏移量仍需服务端遍历。若条目哈希被独立过期或淘汰，`getMany` 会跳过它。
页面含有格式无效的索引成员时会明确报错；读取不会修复索引。

专用 `PostgresBaseStore` 按前缀范围查询。存量表没有前缀索引时仍可打开，
但数据库可能扫描更多记录。请使用实际的 schema 和表名，在事务外添加索引：

```sql
CREATE INDEX CONCURRENTLY agentscope_store_key_prefix_idx
    ON agentscope_store (namespace_path, item_key COLLATE pg_catalog."C");
```

`initializeSchema(true)` 创建新存储表时会同时创建前缀索引。关闭初始化时，构造专用 Store 不会连接
PostgreSQL，而在首次非空批读时检查键列类型。PostgreSQL 存储对 `varchar` 和 `text` 键使用批读，
其他类型回退到逐条读，保留键列原有的比较规则。更改键列类型或切换到另一张表后，请重新创建 Store 实例。
存量表的索引请通过显式迁移管理。
PostgreSQL JDBC 方言（`PostgresDialect` 与 legacy 的 `PostgresJdbcStoreDialect`）的 JDBC 存储表
使用相同的键范围条件和等价的表达式索引（`(namespace_path, (item_key::text) COLLATE pg_catalog."C")`），
索引语句见 JDBC 集成文档。

#### `BaseStore` 可用实现

| 实现 | 模块 | 支持原子写日志 | 在指定命名空间按前缀列键 | 跨进程 |
|---|---|---|---|---|
| `RedisStore` | `agentscope-extensions-redis` | 是 | 是 | 共享 Redis |
| `JdbcStore` | `agentscope-extensions-jdbc` | 是 | 是 | 共享数据库 |
| `PostgresBaseStore` | `agentscope-extensions-postgresql` | 是 | 是 | 共享 PostgreSQL |
| `JdbcStore`（旧版） | `agentscope-extensions-mysql` | 是 | 是 | 共享数据库 |
| `MongoBaseStore` | `agentscope-extensions-mongodb` | 是 | 是 | 共享 MongoDB |
| `CosBaseStore` / `OssBaseStore` | COS / OSS 扩展 | 否 | 不保证精确命名空间 | 仅用于混合模式文件 |
| `InMemoryStore` | `agentscope-harness` | 是 | 是 | 否，用于测试 |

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

> **Daytona 维护状态：** [Daytona 官方项目](https://github.com/daytonaio/daytona)已停止维护。AgentScope 的 Daytona sandbox 模块仍可使用，但后续不再接受更新。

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
| `releasePolicy(SandboxReleasePolicy)` | 调用结束后的释放策略（`DELETE` 每次调用后销毁；`RETAIN` 在 Docker、Kubernetes、E2B、AgentRun 上跨调用复用运行中实例） | `DELETE` |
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

投影按内容 SHA-256 比对；工作区保留时，投影未变可跳过 hydrate。新建且未从快照恢复的工作区始终重新注入投影，即使宿主文件没有变化。可通过 `workspaceProjectionRoots(List)` 自定义包含哪些路径，或用 `workspaceProjectionEnabled(false)` 完全关闭。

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
| `SESSION` | 每个 sessionId 独立 | `agents/<agentId>/sessions/<sessionId>/...` | 多用户 SaaS，每段对话完全隔离 |
| `USER`（默认） | 同一 `userId` 跨会话共享 | `agents/<agentId>/users/<userId>/...` | 同一用户的多个会话共享长期记忆 |
| `AGENT` | 该 agent 的所有用户/会话共享 | `agents/<agentId>/shared/...` | 公共知识库型 agent |
| `GLOBAL` | 全局共享一份 | `global/...` | 谨慎使用 |

### 各 Scope 的降级规则

- `USER` scope 下，如果 `RuntimeContext.userId` 为空，降级为 `SESSION`（按 sessionId 隔离）。
- `SESSION` scope 下，如果 `RuntimeContext.sessionId` 为空，跳过状态查找，创建全新环境。
- `AGENT` scope 的命名空间键由 agent name（build 时固定）决定，不会因缺少上下文字段而降级。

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

`userId` 不传的情况下走单租户默认，所有人共享一个根。

### 运行时数据 vs 静态资产

**运行时数据**（对话日志、tasks、memory）跟着 `IsolationScope` / `userId` 走，自动隔离。

**静态资产**（`AGENTS.md`、`tools.json`、`knowledge/`）对所有用户共享，**不**按 userId 自动分区。差异化只能通过「用户覆盖目录」实现：

```
workspace/
├── skills/code-reviewer/SKILL.md     ← 共用版（所有人可见）
└── alice/
    └── skills/code-reviewer/SKILL.md ← 只对 alice 生效，覆盖共用版
```

---

## 技能和工具在各模式下的行为

### 技能（Skills）

Harness 把仓库中当前可见的技能渲染成仅供本轮请求使用的 `<available_skills>` 块。三种模式均通过 `AbstractFilesystem` 接口加载技能文件：

| 模式 | 技能加载方式 |
|------|------------|
| 本机 | 从 `workspace/skills/` 直接读本地磁盘；`<userId>/skills/` 做用户覆盖 |
| 共享存储 | `skills/` 路由到 KV，先查远端再退回本地模板。管理台编辑技能后所有副本下次推理生效 |
| 沙箱 | 宿主 `skills/` 在启动时通过 workspace projection 注入沙箱的 `/workspace/skills/` |

四层优先级不变（低 → 高）：`projectGlobalSkillsDir` → `skillRepository` → `workspace/skills/` → `<userId>/skills/`。

### 文件工具（read_file / write_file / edit_file / ...）

所有文件工具都通过 `AbstractFilesystem` 接口调用，每次操作传入当前 `RuntimeContext`，由文件系统后端决定实际读写位置。agent 代码完全感知不到模式差异。

| 模式 | 读写行为 |
|------|---------|
| 本机 | `OverlayFilesystem`：写落 workspace（上层），读先 workspace 后 project（下层）。开启 `projectWritable(true)` 后，非元数据写入路由到项目目录 |
| 共享存储 | `CompositeFilesystem`：命中路由的路径走 KV overlay（远端上层 + 本地模板下层），其余走本地 |
| 沙箱 | 所有文件操作转发到沙箱容器内 |

同一 JVM 内，共用同一个沙箱对象的 `edit_file` 调用按路径串行编辑，包括传输回退。不同路径可并行。每次编辑都匹配最新内容。原生 Python 编辑还使用跨进程文件锁，加锁失败时直接报错，停止写入。传输回退和 Shell 命令不参与跨进程加锁。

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

本地或混合工作区在 `build()` 时读取一次 `tools.json`，注册 MCP server 和 allow/deny 过滤。全远程工作区改用构建参数 `.toolsConfig(...)`。

在共享存储模式下，`tools.json` 也走"远端为上层、本地模板为下层"的 overlay：通过管理台修改 `tools.json` 后，**需要重新 build agent 才能生效**（MCP server 注册是一次性的）。

---

## 工作区里的两层读取

`AGENTS.md`、`MEMORY.md`、`KNOWLEDGE.md` 等关键文件在读取时有"两层兜底"：先看你配的文件系统后端，没有再退回本地磁盘。这对**模式 1（共享存储）下的"模板文件"** 很有用：第一个副本启动时本地有 `AGENTS.md` 模板，立刻可用；后续副本会从共享存储读出最新版本。

写入永远走配置的文件系统后端。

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
