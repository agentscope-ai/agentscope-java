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

## 为链路上报配置鉴权

默认情况下，Studio 将链路数据上报到 `{studioUrl}/v1/traces`，不添加自定义请求头。使用独立的 OTLP/HTTP 采集器时，将 `tracingUrl` 设为完整的链路上报地址，通过 `tracingHeaders` 传入所需的请求头。例如，先将环境变量 `OTLP_AUTHORIZATION` 设为完整的 `Authorization` 值，包含 `Bearer` 或 `Basic` 前缀：

```java
import io.agentscope.core.studio.StudioManager;
import java.util.Map;

StudioManager.init()
    .studioUrl("http://localhost:8000")
    .tracingUrl("https://collector.example.com/v1/traces")
    .tracingHeaders(Map.of("Authorization", System.getenv("OTLP_AUTHORIZATION")))
    .initialize()
    .block();
```

只有链路上报请求会携带这些请求头。注册运行、推送消息和建立 WebSocket 连接仍使用 `studioUrl`，不携带这些请求头。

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
| `StudioUserAgent` | "真人扮演的 Agent"，调用时阻塞等待 Studio 输入 |

## 何时关闭

生产部署一般不启用 Studio（避免每次调用都向 Studio 写一份）。通过配置开关控制初始化，并在构造 Agent 前等待初始化完成：

```java
if (studioEnabled) {
    StudioManager.init().studioUrl(url).project(project).initialize().block();
}
```

在 Spring 中，须确保 Studio 初始化先于 Agent Bean 的构造。`ApplicationRunner` 在单例 Bean 创建后执行，此时初始化已无法让这些 Agent 继承自动 Hook。
