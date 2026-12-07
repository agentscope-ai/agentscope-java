---
title: "自定义工具、MCP 与沙箱绑定"
description: "冻结工具契约、选择执行环境并配置查询、取消与恢复能力。"
en_link: /v2.1.0-beta2/en/docs/durable/core/tool-bindings
---

## Brain 与 Hands 共用冻结工具

部署时配置工具契约。Brain 给每个 Agent 注册允许使用的工具子集，Hands 安装对应的契约和执行器。请求携带参数和绑定摘要，摘要涵盖工具名、版本、schema、路由和私有目标。独立开发的两个应用可以读取同一份版本化的契约数据。

```java
var agent = AgentScopeAdapter.forReAct(ctx -> agentBuilder(ctx), List.of(runTests, getDiff));
```

在 Hands 安装每个绑定，将解析器交给 SSE 或 RocketMQ Worker。这里的 `runTests` 是 `SandboxOperation.EXEC` 绑定，`getDiff` 由 `McpExecutor.binding(...)` 从 Git MCP Server 的工具描述生成。宿主负责为 Session 选择工作区并从 `McpConnections` 借出已授权的 Git 服务连接。

```java
var mcp = McpExecutor.pooled(getDiff, request -> gitConnectionFor(request.session()),
        Duration.ofSeconds(30));
var resolver = new HandsToolResolver(Map.of(
        runTests, request -> sandboxes.executor(sandboxFor(request.session()), runTests),
        getDiff, request -> mcp));
```

解析器先校验工具名、路由和摘要，再选择资源。宿主在接纳命令时校验命名空间和操作权限。MCP 调用使用绑定的远端工具名和本次参数，并校验服务端实际工具描述。只有沙箱调用会选择工作区。给另一个 Agent 开放已授权的绑定，只需修改 Brain 配置。增加绑定、权限或服务连接时，先由部署方在 Hands 配置生效，再由 Brain 开放给 Agent。

自定义工具由用户在 Hands 部署实现。用 Hands 的 `Toolkit` 注册方法，通过 `AgentScopeToolExecutor.onHands(toolkit, name, version, route)` 生成契约，用 `new AgentScopeToolExecutor(toolkit, List.of(binding), timeout)` 绑定实现。将版本化契约交给 Brain，由 Agent 注册。Hands 在启动时检查已部署实现的 schema。仅在 Brain Toolkit 注册的普通工具仍在 Brain 本地执行。

原生内容、元数据和显式结果状态在交接中保留；普通已完成返回值遵循 AgentScope 终态判定。
调用异常、空返回或挂起仍表示结果未确认。`ToolCallParam.propagateErrors(true)` 使 Toolkit
和注解工具透传异常，不启用重试，默认行为不变。进程内的工具方法会随 Worker 退出而停止。
如果需要查询原操作、确认取消或持久记录进度，选择支持相应能力的执行器。

`BatchExecutor` 支持 ORDERED 与有界 PARALLEL，受理时固定模式、并发上限及子调用身份；
替换实例继续原批次，最终结果按清单顺序标识各子调用和执行。宿主逐项授权冻结清单。

## MCP 连接与显式恢复

`McpConnections` 管理有界连接池，初始化中和退休中的连接也计入容量。发现工具或执行调用
期间持有 Lease；配置轮换后，旧连接等待最后一个使用者释放再关闭，空闲连接自动淘汰。
关闭池后拒绝新借用，已有 Lease 可完成调用。连接身份按租户和服务器隔离，凭据解析由宿主负责。

通过 `McpExecutor.binding(alias, version, route, server, tool, catalog)` 冻结发现结果，
使用 `new McpExecutor(binding, resolver, timeout)`。解析器可以返回
`McpExecutor.Target.leased(pool.borrow(identity, resolvedConfiguration), remoteTool, arguments)`。
连接配置支持 streamable_http 或 sse、headers/queryParams、ISO-8601 格式的 timeout
及 initializationTimeout，以及 propagateMeta。不要在绑定中持久化解析后的凭据。

普通 MCP 不保证原操作查询或取消确认。远端工具可通过
`_meta["io.agentscope.durable/execution"]` 显式声明 Durable 扩展：version 为 1，
queryTool、可选 cancelTool 及明确的 idempotentStart。查询工具须声明 readOnlyHint。
发现时冻结主工具与控制工具描述。调用携带稳定执行身份及请求摘要，控制响应须匹配身份
并通过共用 JSON Schema 校验；无效观察保持 UNKNOWN。取消受理与确认停止分别表达。
主工具发生变化后，原操作仍可使用未变化的控制描述。完整协议位于源码中的
`agentscope-durable/protocol/README.md`。

## 持久 Sandbox 绑定

`agentscope-extensions-durable-sandbox` 的可选组件 `SandboxBindings` 管理现有
`SandboxClient / Sandbox`。绑定包含 namespace、稳定资源标识、定义版本和冻结配置引用。
同一 namespace 的 Session 可经宿主授权共享绑定；调用仍保留独立执行身份和冻结 `ToolBinding` 摘要。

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

`records` 是宿主的 RecordStore；`shellBinding` 是私有目标包含 `operation: "sandbox.exec"`
的冻结工具。其他操作包括 `fs.upload`、`fs.download` 和 `artifact.publish`。
Executor 可直接注册，也可接入 WorkerRuntime/RocketMqWorker。resolver 只解析配置、凭据并构造
Target，不能创建资源。云供应商可使用 `Target.using(client, workspace, options, physicalIdentity)`，
按需提供 `withKeepAlive` 和 `withDestroy`。resume 必须连接原实例且不能重建工作区；
destroy 必须幂等并确认资源已不存在。

创建身份在调用供应商前持久化，回包丢失不会自动新建替代环境。初始化失败仍会保存已知连接状态；
重连同时校验物理身份和工作区标记。创建结果无法确认时，需要宿主授权的 `reconcileCreation`，
提交原状态及独立核实的证据；该操作不会创建资源或重写身份标记。
`protect(encrypt, decrypt)` 用于连接状态加密，默认直接保存。绑定配置中不要放入明文凭据。

`requestDeletion(binding)` 先持久化删除意图并拒绝新启动。清理等待宿主确认
**所有共享绑定的 Session 和执行均已收尾**，再持有租约进行幂等删除和重试。
默认屏障拒绝删除；等待收尾期间仍可查询与取消原操作。`close()` 仅停止维护并清空连接缓存，
不会销毁资源。保活待办持久化，因此缓存淘汰或宿主替换不会遗弃已有环境。

需要提前准备 Sandbox 时，可在 Session 准入阶段调用 `requestPreparation(binding)`，
也可通过宿主准入 Outbox 补提交。准备请求可在重启后恢复。`start()` 会处理该队列，
宿主管理的 Dispatcher 也可直接调用 `tickPreparation()`。准备期间，使用该绑定的执行
进入 Worker 的重试路径。Worker 在沙箱就绪后才记录工具的首次派发。创建结果未获确认时，
保留原身份供后续核实。

LocalSandboxClient 是显式选择的开发适配，需要 POSIX shell 和 Python 3，命令具有宿主权限。
内联 FileEntry/DirEntry 和环境变量只初始化一次，副本进程必须共享原文件系统。
它拒绝快照恢复、不支持的条目以及重建已丢失目录。生产隔离与独立资源生命周期应使用云 Sandbox。

Worker 的 `drain` 停止受理并等待当前控制调用结束，不等待所有远程工具结束。
RocketMqWorker 还会等待已受理的 MQ 回调和待发布事件。宿主应先 drain，再 close，最后关闭
借用的 SDK 客户端和存储。强制 close 中断自有线程、释放排队容量，并最多等待五秒，不会取消
外部副作用。宿主回调需要响应中断或使用有界 IO；回调关闭自身宿主时不能等待自身线程。
