---
title: "嵌入式部署"
description: "用 SQLite 保存任务，按需要在同一进程内装配 Brain 和 Hands。"
en_link: /dev/en/docs/durable/deploy/local
---

## 组件与存储

![嵌入式部署架构。示例应用调用进程内的 DurableRuntime，Runtime 驱动 ReActAgent 与离线模型，并通过 LocalBackend 保存状态。](/imgs/durable-deployment/local-zh.svg)

应用在自己的进程中运行 Brain，通过 Session API 提交任务并订阅事件。重启时继续使用同一数据目录。`LocalBackend` 使用 SQLite 保存记录。Windows 将新对象写入 SQLite，其他平台写入 `objects/`。关闭后端并复制完整数据目录后，在任一平台重新打开都能读取这两种格式的对象。按照 [快速开始](/dev/zh/docs/durable/quickstart) 运行示例，可以看到两次启动复用同一个 Turn。需要从浏览器访问时，可另外挂载 HTTP 路由。[公共 API 与协议适配](/dev/zh/docs/durable/core/public-api)

## 嵌入宿主

使用与 Core/Harness 同版本的
`io.agentscope:agentscope-durable-adapter-harness-agentscope` 和
`io.agentscope:agentscope-extensions-durable-jdbc`。
SQLite 是默认本地持久后端；PostgreSQL 为多个兼容宿主提供共享存储。
两种方式都不要求部署 Worker 或消息队列。

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.util.Map;

var backend = LocalBackend.open(Path.of("./durable"));
var adapter = AgentScopeAdapter.forReAct(binding ->
        ReActAgent.builder().name("assistant").model(model), Map.of());
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "definition-v1", adapter).build();
var session = new SessionKey("application", "conversation-1");
runtime.createSession(session, "assistant");
var receipt = runtime.getSession(session).submit("request-1", "Describe this workspace");
runtime.start();
```

应用使用已有配置提供 `model`。在宿主生命周期内保持 Runtime 运行，关闭宿主时调用
`close()`。相同请求 ID 与输入再次提交时返回原 Turn；改变输入会发生冲突。
通过 `receipt.status()` 查询状态。

使用 `AgentScopeAdapter.forHarness` 提供返回全新 `HarnessAgent.Builder` 的工厂，并配置工作区。
两种工厂都返回 Builder；adapter 注入本次调用的 Thread Journal 后构建 Agent。
公开 Binding 只提供定义、运行时上下文和 Durable workspace。Runtime 持有 Durable 租约和任务调度；
ThreadJournal 负责 Agent 原生历史，Durable 调度仍由 Durable Runtime 负责。
namespace 映射为 `RuntimeContext.userId`，身份限定在每次调用内。

Harness 从 Durable 工作区构建上下文时，每个 Turn 读取一个已提交的资源版本。
原生 checkpoint 保存这个版本，接管的 Brain 可据此恢复同一份上下文。
工作区读取使用快照，写入保留受租约保护的幂等回执。 当认领已固定工作区版本时，adapter
将原生启动日志合入首次模型或工具的持久化边界。如果初始化改写了提示词所需的工作区，
使用新版本前先记录 checkpoint。

通过 `forHarness` 接入时，异步输入发送给 Durable Thread。外部工具和后台委派通过
Durable 执行器声明，父 Thread 接管后仍可接收结果。适配器不启动 Harness 本地文件收件箱
和本地后台工具注册表。独立运行的 Harness 仍可使用本地收件箱和后台工具。

若模型实现 `Model.observesProviderAttempts()`，Durable 会在订阅供应商请求前
将 checkpoint、请求意图和首次 attempt 一起提交。后续每次重试在发请求前
各自记录一个新 attempt。实现此能力的模型必须使用调用范围内的请求观察器，
并将供应商 I/O 延迟到订阅阶段。
