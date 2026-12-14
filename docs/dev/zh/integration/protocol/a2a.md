---
title: A2A
en_link: /dev/en/integration/protocol/a2a
---

`agentscope-extensions-a2a` 实现了 [A2A 协议](https://a2aproject.github.io/A2A/)，包含两个子模块：

- `agentscope-extensions-a2a-client`：把一个远端 A2A Agent 包装成本地 `Agent`，可以直接 `agent.call(...)`。
- `agentscope-extensions-a2a-server`：把本地 `ReActAgent` 暴露成 A2A Server。

两个模块可以单独使用。默认情况下，客户端和内置 JSON-RPC 服务端都支持 A2A 1.0 和 0.3。0.3 兼容范围仅限 JSON-RPC，不包括 REST、gRPC、推送通知和需要鉴权的扩展卡片。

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

显式配置 `A2aAgentConfig` 的 `withTransport(...)` 时，客户端优先使用自定义传输方式，需要远端提供兼容的 1.0 接口。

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

### 构建服务端

配置好 `model` 后，将 `ReActAgent` 构建器传给服务端。服务端根据部署配置生成卡片中的地址，由 Web 框架负责监听该地址。

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.a2a.server.transport.DeploymentProperties;
import io.agentscope.core.a2a.server.transport.jsonrpc.JsonRpcTransportWrapper;

ReActAgent.Builder agentBuilder = ReActAgent.builder()
    .name("backend-agent")
    .description("Answers questions")
    .model(model);

AgentScopeA2aServer server = AgentScopeA2aServer.builder(agentBuilder)
    .deploymentProperties(new DeploymentProperties("127.0.0.1", 8080, "/"))
    .build();

JsonRpcTransportWrapper rpc =
    server.getTransportWrapper("JSONRPC", JsonRpcTransportWrapper.class);
```

让 `GET /.well-known/agent-card.json` 返回 `server.getAgentCardJson()`。收到 `POST /` 请求时，将请求体和 HTTP 请求头传给 `rpc.handleRequest(body, headers, Map.of())`。如果结果是 `String`，直接作为 JSON 返回。如果结果是 `Flux<String>`，则逐条发送为服务器推送事件（SSE）。接口就绪后调用 `server.postEndpointReady()`，应用关闭时调用 `server.close()`。

### 接收 A2A 0.3 客户端请求

两个版本共用同一个 JSON-RPC 地址和同一批任务。使用 `SendMessage` 等 1.0 方法时，需要发送 `A2A-Version: 1.0` 请求头。使用下表中的 0.3 方法时，可以省略版本头，也可以发送 `A2A-Version: 0.3` 或指定补丁版本，例如 `0.3.0`。如果版本头与方法不匹配，或调用 1.0 方法时省略版本头，服务端会拒绝请求。

| A2A 0.3 方法 | 用途 |
| --- | --- |
| `message/send` | 发送消息并接收一次回复 |
| `message/stream` | 通过 SSE 接收流式回复 |
| `tasks/get` | 按 ID 查询任务 |
| `tasks/cancel` | 取消任务 |
| `tasks/resubscribe` | 重新订阅运行中任务的事件流 |

启动服务后，可以发送一条不带版本头的消息来验证 0.3 调用。服务端会按 0.3 格式回复，响应中的 JSON-RPC `id` 与请求一致。

```bash
curl -sS http://127.0.0.1:8080/ -H 'Content-Type: application/json' -d '{
  "jsonrpc": "2.0", "id": 1, "method": "message/send",
  "params": {
    "message": {
      "kind": "message", "messageId": "m1", "role": "user",
      "parts": [{"kind": "text", "text": "Hello"}]
    },
    "configuration": {"blocking": true}
  }
}'
```

对于未指定租户的公开 JSON-RPC 接口，服务端会在卡片顶层添加 `url`、`preferredTransport` 和 `protocolVersion`，方便 0.3 客户端自动发现服务。1.0 客户端仍然读取 `supportedInterfaces`。如果卡片已签名、配置了安全方案，或在卡片或技能上声明了安全要求，服务端不会添加旧版字段。

### 可选组件

- `TaskStore` / `QueueManager`：任务和事件队列存储，默认是内存实现，生产可换成持久化版本。
- `AgentRegistry`：把 `AgentCard` 注册到外部注册中心（如 Nacos，见 [Nacos](/dev/zh/integration/infrastructure/nacos)）。

## Spring Boot Starter

在 Spring Boot Web 应用中，引入 `io.agentscope:agentscope-a2a-spring-boot-starter`，并提供一个 `ReActAgent`、`ReActAgent.Builder` 或 `AgentRunner` 类型的 Bean。Starter 会自动配置服务端和上述两个 HTTP 接口。详见[快速开始](/dev/zh/docs/quickstart)。
