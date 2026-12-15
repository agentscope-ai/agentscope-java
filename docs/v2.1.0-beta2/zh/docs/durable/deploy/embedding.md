---
title: "宿主与扩展接口"
description: "选择运行时模块，配置 Agent 工厂、工作区与自定义基础设施。"
en_link: /v2.1.0-beta2/en/docs/durable/deploy/embedding
---

## 模块与部署边界

库 JAR 位于 `durable-runtime`、`durable-worker` 和 `durable-adapters`。adapter 聚合模块包含
AgentScope Harness adapter、Claude Managed Agents 事件 adapter 与 AG-UI 事件 adapter；
`agentscope-examples/durable` 是独立示例聚合模块。库由宿主打包，引入依赖不会自动启动服务。
AgentScope adapter 依赖 runtime、Core 和 Harness；
worker 仅依赖 runtime（以上不含测试依赖）。不再有独立的 codec 制品。

- `agentscope-durable-runtime` 独立于 Spring 实现 Durable 协议。提供 HTTP 服务的 Spring Boot 宿主可选用 MVC 或 WebFlux starter，挂载公共 Agent API 或 Hands 私有通道。Brain 使用 `AgentScopeAdapter` 驱动原生 Agent，`DurableRuntime` 管理 Turn 调度与恢复。
- 只处理 checkpoint 的后端使用 `agentscope-durable-adapter-harness-agentscope` 中的
  `io.agentscope.durable.codec.agentscope.AgentScopeCheckpoints` 和
  `AgentScopeCheckpointCodec.STATE_VERSION`。这些 codec 操作不构造或启动 Agent，
  但引入制品会带入 Harness 依赖。codec 准备并校验原生 baseline，
  `SessionBackend` 负责事务安装及目标空闲/位置检查。
- `agentscope-durable-runtime` 的 `QueuedExecutor` 部署在 Brain 或 Backend 服务中，
  持久化命令并将收到的结果交给 Backend。
  `WorkerRuntime` 配合 `ExecutionStore` 部署在 Hands，管理工具执行、恢复、取消和输出。
  `BatchExecutor` 组合子工具执行。引入 worker JAR 不等于启动 Hands。
- 宿主可以在应用进程中同时运行 Brain 和 Hands。独立部署可使用内置 HTTP 通道，也可选用
  RocketMQ 扩展，在两端分别装配 `RocketMqRemoteExecutor` 和 `RocketMqWorker`。

## 协议与后端选择

SDK 接口契约定义在 `DurableTypes`、`DurableMessages` 和 `DurableProtocol` 中。
Backend/Executor 的 HTTP 调用使用 Runtime JAR 内同一套带版本 JSON Schema 校验，
无效请求在执行前拒绝。损坏的成功响应仍视为结果不确定，使用原请求或提交回执恢复。

私有 Frame 携带检查点元数据：Harness、定义/状态版本、独立字符串位置和规范化摘要。
适配器在原生恢复前校验绑定；公共快照和事件不包含该状态。
已经提交的原生检查点不能通过 null 丢弃。

| 实现 | 持久性与用途 |
| --- | --- |
| `LocalBackend.open(directory)` | 本地持久存储，供同机兼容进程使用 |
| `PostgresBackend.builder().dataSource(dataSource).build()` | 兼容宿主共享 PostgreSQL，应用需引入 optional PostgreSQL 驱动 |
| `HttpSessionBackend(endpoint)` | 远程访问同一后端语义，能力来自服务端 |
| `TransactionalSessionBackend(recordStore)` | 通过 RecordStore 接入自定义原子存储，显式声明持久性与共享范围 |

`runtime.executionCapabilities()` 返回后端保证、Harness 恢复/事件边界及 Executor 查询/取消/输出能力。
动态解析器列在 `resolvedHarnesses`；使用 `runtime.capabilities(definition)` 查询冻结定义的能力，
不会认领任务或调用模型。静态宿主按定义/状态版本索引扫描，其他版本的积压不会阻挡当前任务。
AgentScope 声明原生 TOOL_BOUNDARY 恢复和 DELTA 交付。
恢复从已记录的边界继续。如果工具可能已经修改了外部状态，重试前应先核实原操作。

可以直接提交文本，也可以用 `DurableMessages.Input` 组合文本和媒体。

```java
import io.agentscope.durable.DurableMessages;
import java.util.List;

var input = new DurableMessages.Input("1", List.of(
        new DurableMessages.Text("描述这张图片"),
        new DurableMessages.Image(
                new DurableMessages.Url("https://example.org/image.png", "image/png"))));
var receipt = runtime.getSession(session).submit("picture-1", input);
```

支持文本、图片、音频、视频及 URL/base64 媒体源。任意原生对象会被拒绝。
最终 Turn 输出使用公共 Message 格式，完成事件和快照保留结构化内容，排除原生推理。
一个 Turn 可以包含多条助手消息；同一消息的恢复版本替换临时文本，不会创建重复消息。
自定义事件使用 `x.<namespace>.<name>`；保留的生命周期、工具、消息和制品事件有载荷约束。

## Agent 与工具接入

Agent 工厂返回全新的 `ReActAgent.Builder` 或 `HarnessAgent.Builder`；adapter 自动注入本次调用的 Thread Journal 后构建 Agent。公开的 `Binding` 只提供定义、`RuntimeContext` 和 Durable workspace，不向应用暴露日志存储。adapter 同时在 RuntimeContext 中绑定 `AgentExecutionHost`，统一执行边界检查、输入持久化应用和 finalization 恢复，不再要求安装额外输入 middleware。工具映射会将对应原生工具转为外部执行工具，保留原生权限校验。使用 `DelegationExecutor` 将已声明的子 Agent 工具路由到独立子 Turn；目标解析器必须按父 Thread 冻结的定义版本解析配置。

同一 Harness 名称可注册多个定义版本，或使用 `resolver` 按 `ThreadSpec` 动态解析。已有 Thread 始终使用其固定版本。Runtime 通过就绪索引发现工作，`parallelism` 限制接纳；`drain` 停止接纳并等待当前执行，超时停止本宿主后由新宿主恢复。

原生日志增量、检查点，以及该边界产生的工具和输入记录在同一个 Thread 事务中提交。
宿主可通过 `CommitPolicy` 事务性校验新的模型或工具意图及终态提交，回调内只访问事务存储。

`LocalBackend` 同时装配 SQLite、文件对象存储和本地通知。生产环境可向 PostgreSQL Backend 提供 `ObjectStore`。`agentscope-extensions-durable-objects` 提供 S3/MinIO 与 OSS，采用不可变、按会话隔离的摘要引用并在读取时校验。SDK 依赖为 optional，应用显式选择所用 SDK；客户端由宿主管理。配置外部对象存储时，大检查点、原生日志和私有资源用对象引用保存。使用数据库对象存储时，检查点和原生日志与所属 Thread 在同一事务中持久化。HTTP 支持有界二进制对象读写；MQ 的大消息可配置两侧共享的对象存储，原始内容不进入公共事件。

`binding.workspace()` 实现 Harness `BaseStore`，通过 Backend 执行带版本的 GET/SEARCH/PUT/CAS/DELETE；Brain 不需要数据库凭据。可使用 `new RemoteFilesystem(binding.workspace(), List.of("workspace"))` 接入 Harness。该存储已按 Session 隔离，内部命名空间使用稳定相对名称。外部共享文件或 Sandbox 内容由相应挂载负责，不自动成为私有检查点的一部分。

`AgentScopeCheckpoints.restore` 仅允许恢复已结束执行的原生 baseline，同时复制该检查点的私有资源；fork 重绑定原生身份，要求相同 namespace、Harness 和定义/状态版本。目标必须空闲，使用位置校验防止覆盖并发写入。

模型完成结果在状态应用前持久化。恢复时可重放已完成结果；辅助模型调用、Finalization 阶段和该阶段的工作区 IO 都有稳定回执。工具意图/结果应用继续沿原生 ThreadJournal 边界恢复，不保证任意自定义回调或不可查询外部副作用恰好一次。

每次 Hands 执行的持久决策按序编号，Brain 去重并按序应用。实时输出和进度使用独立的观察通道。

`BatchExecutor` 持久化子调用清单与稳定身份，恢复时查询原操作，取消后不接纳新子调用。`agentscope-extensions-durable-mcp` 的 `McpExecutor` 保留 MCP 内容块和结构化结果；普通 MCP 协议没有可靠的操作查询/取消确认，因此故障时返回 UNKNOWN，由 Worker 账本防止盲目重放。
