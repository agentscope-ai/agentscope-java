---
title: Studio
en_link: /dev/en/integration/ecosystem/studio
---

`agentscope-extensions-studio` 把 Agent 接入 [AgentScope Studio](https://github.com/agentscope-ai/agentscope-studio)：每次 Agent 调用都会被推送到 Studio，用作可视化调试、链路回放、Human-in-the-Loop 输入。

## 何时使用

- 开发期想在 Studio 里看到 Agent 的事件流、推理过程、工具调用。
- 需要在 Studio 里发起 `requestUserInput`，让真人介入答题。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-studio</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## 快速上手

```java
import io.agentscope.core.studio.StudioManager;

// 1) 初始化 Studio 连接（HTTP + WebSocket）
StudioManager.init()
    .studioUrl("http://localhost:8000")
    .project("MyProject")
    .runName("experiment_001")
    .initialize()
    .block();

// 2) 初始化后创建的 Agent 会自动继承 Studio Hook
ReActAgent agent = ReActAgent.builder()
    .name("Assistant")
    .model(model)
    .build();

// 3) 正常调用 Agent，Studio 上会同步看到对话
agent.call(msg).block();
```

## 按用户把回复发送到不同的 Studio run

多个用户共用 Agent 时，可以用 `StudioMessageMiddleware` 按用户分发回复，无需反复初始化 `StudioManager`。每个 Studio run 注册一个客户端，参与对话的多个 Agent 可以共用同一个中间件。每次新建 `StudioConfig` 时会自动生成独立的 run ID，也可以用 `runId(...)` 指定。

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.studio.StudioClient;
import io.agentscope.core.studio.StudioConfig;
import io.agentscope.core.studio.StudioMessageMiddleware;
import java.util.Map;

var clients = Map.of(
    "alice", new StudioClient(StudioConfig.builder()
        .studioUrl("http://localhost:8000").project("Writing").runName("Alice").build()),
    "bob", new StudioClient(StudioConfig.builder()
        .studioUrl("http://localhost:8000").project("Writing").runName("Bob").build()));
try {
    clients.values().forEach(client -> client.registerRun().block());
    var routing = new StudioMessageMiddleware(
        ctx -> ctx.getUserId() == null ? null : clients.get(ctx.getUserId()));
    ReActAgent writer = ReActAgent.builder()
        .name("Writer").model(model).middleware(routing).build();
    writer.call("Draft a note",
        RuntimeContext.builder().userId("alice").sessionId("draft").build()).block();
} finally {
    clients.values().forEach(StudioClient::shutdown);
}
```

每次回复完成时都会调用客户端选择函数，该函数须支持并发访问。返回 `null` 可跳过推送。Agent 会等待推送完成，查找客户端或推送失败时仍会正常返回回复。启用中间件后，即使安装了 `StudioMessageHook`，该 Agent 也不会再把回复发到共享 run。链路追踪和 WebSocket 输入仍沿用原有配置。请等所有调用结束后再关闭客户端。

启动本地 Studio 服务并运行 [StudioRunRoutingExample](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/documentation/src/main/java/io/agentscope/examples/documentation2/middleware/StudioRunRoutingExample.java)，可以看到 Writer 和 Reviewer 的回复出现在 Alice 的同一个 run 中，而 Bob 的回复单独显示。示例使用本地回显模型。

## 生命周期

不再需要 Studio 集成时，调用 `StudioManager.shutdown()`。它会注销并停用自动消息 Hook，已有 Agent 持有的 Hook 引用也会停止转发。重新初始化会复用该 Hook，且只有最新一次初始化成功后才切换到新客户端；旧初始化不能提前启用尚未就绪的客户端，也不能关闭较新的初始化。失败或取消的初始化会释放自己创建的客户端。激活前被关闭或被新初始化取代的初始化会返回 `IllegalStateException`，而非成功完成，因此不会执行成功续接。WebSocket 握手等待期间，关闭或被新初始化取代会立即中止该尝试，无须等待网络超时；晚到的连接确认也不能将其激活。清理只释放 Studio 自己安装的 tracer；激活前取消初始化，或外部替换全局 tracer，都不会关闭该外部 tracer。

`StudioWebSocketClient.close()` 会永久关闭该实例，重新连接须创建新客户端；显式关闭前仍支持自动重连。

手动构造的 `StudioMessageHook` 不由 `StudioManager` 管理；使用自动注册时，不要再额外挂载一个 Hook。

## Studio 提供的能力

- **消息推送**：每条 user / assistant / tool 消息都被同步到 Studio。
- **链路追踪**：Studio 内部会按 `runName` 把整次运行编排成一棵 trace 树。
- **Human-in-the-Loop**：通过 `StudioUserAgent` 或 `requestUserInput`，让 Studio UI 弹出输入框等待真人填写后再继续。

## API 概览

| 类 | 用途 |
| --- | --- |
| `StudioManager` | 单例式入口，初始化和获取 client |
| `StudioConfig` | URL / project / runName 等配置 |
| `StudioClient` | HTTP 客户端，推送事件、消息、注册 run |
| `StudioWebSocketClient` | WebSocket 客户端，接收 Studio 侧的指令（如 user input） |
| `StudioMessageHook` | 注入到 `ReActAgent` 的 `Hook`，自动推送 `Msg` |
| `StudioMessageMiddleware` | 按本次调用的上下文选择 Studio 客户端并推送回复 |
| `StudioUserAgent` | "真人扮演的 Agent"，调用时阻塞等待 Studio 输入 |

## 何时关闭

生产部署一般不启用 Studio（避免每次调用都向 Studio 写一份）。通过配置开关控制初始化，并在构造 Agent 前等待初始化完成：

```java
if (studioEnabled) {
    StudioManager.init().studioUrl(url).project(project).initialize().block();
}
```

在 Spring 中，须确保 Studio 初始化先于 Agent Bean 的构造。`ApplicationRunner` 在单例 Bean 创建后执行，此时初始化已无法让这些 Agent 继承自动 Hook。
