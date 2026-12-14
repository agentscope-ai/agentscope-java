---
title: A2A
en_link: /dev/en/integration/protocol/a2a
---

`agentscope-extensions-a2a` 实现了 [A2A 协议](https://a2aproject.github.io/A2A/)，包含两个子模块：

- `agentscope-extensions-a2a-client`：把一个远端 A2A Agent 包装成本地 `Agent`，可以直接 `agent.call(...)`。
- `agentscope-extensions-a2a-server`：把本地 `ReActAgent` 暴露成 A2A Server。

两个模块完全独立，可以单用其一。

## 客户端：调用远端 A2A Agent

### 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-a2a-client</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

### 用 well-known 自动获取 AgentCard

默认客户端会在发送消息前，按远端卡片选择兼容接口。远端同时提供 A2A 1.0 和 0.3 时，优先使用 1.0。只有 0.3 JSON-RPC 可用时，普通调用、流式回复和任务取消自动使用旧协议。请求失败后，客户端不会换用另一个版本重发。

```java
import io.agentscope.core.a2a.agent.A2aAgent;
import io.agentscope.core.a2a.agent.card.WellKnownAgentCardResolver;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;

A2aAgent remote = A2aAgent.builder()
    .name("remote-translator")
    .agentCardResolver(WellKnownAgentCardResolver.builder()
        .baseUrl("http://127.0.0.1:8080")
        .build())
    .build();

Msg request = Msg.builder().role(MsgRole.USER).textContent("Translate to English: 你好").build();
Msg reply = remote.call(request).block();
```

默认从 `/.well-known/agent-card.json` 读取卡片。旧卡片可以通过 `url` 和 `preferredTransport` 声明主接口，也可以在 `additionalInterfaces` 中列出 JSON-RPC 地址。

### 直接传入 AgentCard

如果已知服务地址，可以在 `AgentInterface` 的最后一个参数中指定协议版本。示例中的 `version("2.0")` 是远端应用版本，`"0.3.0"` 才是协议版本。

```java
import io.agentscope.core.a2a.agent.A2aAgent;
import java.util.List;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;

AgentCard card = AgentCard.builder()
    .name("remote-translator")
    .description("Translates text")
    .version("2.0")
    .capabilities(AgentCapabilities.builder().streaming(true).build())
    .defaultInputModes(List.of("text/plain"))
    .defaultOutputModes(List.of("text/plain"))
    .skills(List.of())
    .supportedInterfaces(List.of(
        new AgentInterface("JSONRPC", "http://127.0.0.1:8080/rpc", null, "0.3.0")))
    .build();

A2aAgent remote = A2aAgent.builder()
    .name(card.name())
    .agentCard(card)
    .build();
```

显式配置 `A2aAgentConfig` 的 `withTransport(...)` 时，客户端保留自定义传输方式，需要远端提供兼容的 1.0 接口。0.3 兼容仅适用于客户端的 JSON-RPC 调用，不支持 1.0 的任务推送配置。AgentScope A2A 服务端仍只接收 1.0 请求。

`A2aAgent` 是 `AgentBase` 的子类，可以像普通 Agent 一样组合到 Pipeline、MsgHub、Subagent 中。

### 选择 A2A 1.0 的通信方式

默认情况下，`A2aAgent` 按远端卡片中 `supportedInterfaces` 的顺序，选择第一个兼容的 A2A 1.0 接口。如果 REST（`HTTP+JSON`）排在 JSON-RPC（`JSONRPC`）前面，客户端就使用 REST 地址。远端只提供 REST 时也无需额外配置。请求失败后，客户端不会切换协议重发。

如果在 SDK 的 `ClientConfig` 中将 `useClientPreference` 设为 `true`，默认客户端会优先使用 JSON-RPC，其次是 REST。要固定通信方式，可以用 `withTransport(...)` 注册指定的协议。显式配置的 `clientTransports` 会替换默认选项，自定义鉴权或接入 gRPC 时也遵循这条规则。

下面的客户端只使用 JSON-RPC。如果卡片只提供 REST，调用会在发送消息前失败。

```java
import io.agentscope.core.a2a.agent.A2aAgent;
import io.agentscope.core.a2a.agent.A2aAgentConfig;
import io.agentscope.core.a2a.agent.card.WellKnownAgentCardResolver;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransport;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransportConfig;

A2aAgentConfig rpcOnly = A2aAgentConfig.builder()
    .withTransport(JSONRPCTransport.class, new JSONRPCTransportConfig())
    .build();

A2aAgent remote = A2aAgent.builder()
    .name("remote-translator")
    .agentCardResolver(WellKnownAgentCardResolver.builder()
        .baseUrl("http://127.0.0.1:8080")
        .build())
    .a2aAgentConfig(rpcOnly)
    .build();
```

## 服务端：把 ReActAgent 暴露成 A2A Server

### 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-a2a-server</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

### 构建 server

```java
import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.a2a.server.transport.jsonrpc.JsonRpcTransportProperties;

ReActAgent.Builder agentBuilder = ReActAgent.builder()
    .name("backend-agent")
    .model(model);

AgentScopeA2aServer server = AgentScopeA2aServer.builder()
    .agentBuilder(agentBuilder)
    .transportProperties(new JsonRpcTransportProperties())
    // .agentCard(customCard)
    // .agentRegistry(myRegistry)
    .build();

// 在你的 Web 框架里把请求委托给 transportWrapper
TransportWrapper wrapper = server.getTransportWrapper("JSONRPC");
// ... Spring/Quarkus controller 转发到 wrapper.handle(...)

server.postEndpointReady();   // Web 服务监听端口后再调用，触发注册等动作
```

`AgentScopeA2aServer` 本身不监听端口、不暴露 endpoint，只负责构建组件、组装请求处理链；具体监听由你的 Web 框架完成。这样可以无缝接入 Spring Boot、Quarkus、Vert.x 等。

### 可选组件

- `TaskStore` / `QueueManager`：任务和事件队列存储，默认是内存实现，生产可换成持久化版本。
- `PushNotificationConfigStore` / `PushNotificationSender`：推送通知。
- `AgentRegistry`：把 `AgentCard` 注册到外部注册中心（如 Nacos，见 [Nacos](/dev/zh/integration/infrastructure/nacos)）。

## Spring Boot Starter

如果你使用 Spring Boot，建议直接引入 `agentscope-spring-boot-starter-a2a-server`，自动装配上述 server 和控制器，详见[快速开始](/dev/zh/docs/quickstart)。
