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

### 直接传入 AgentCard

```java
import io.a2a.spec.AgentCard;
import io.agentscope.core.a2a.agent.A2aAgent;

AgentCard card = AgentCard.builder()
    .name("remote-translator")
    .url("http://other-service:8080")
    // ...
    .build();

A2aAgent remote = A2aAgent.builder()
    .name("remote-translator")
    .agentCard(card)
    .build();

Msg result = remote.call(new UserMessage("Translate to English: 你好")).block();
```

### 用 well-known 自动获取 AgentCard

```java
import io.agentscope.core.a2a.agent.card.WellKnownAgentCardResolver;

WellKnownAgentCardResolver resolver = WellKnownAgentCardResolver.builder()
    .baseUrl("http://127.0.0.1:8080")
    .relativeCardPath("/.well-known/agent-card.json")
    .build();

A2aAgent remote = A2aAgent.builder()
    .name("remote")
    .agentCardResolver(resolver)
    .build();
```

`A2aAgent` 是 `AgentBase` 的子类，可以像普通 Agent 一样组合到 Pipeline、MsgHub、Subagent 中。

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

## 在一个 Spring Boot 服务中暴露多个 Agent

使用 `agentscope-a2a-spring-boot-starter` 时，注册一个 `NamedAgentController` Bean 即可把单 Agent 端点换成按名称区分的路由。下面的应用在 8080 端口提供两个 Agent，分别使用应用提供的 `orderRunner` 和 `billingRunner` 两个 `AgentRunner` Bean。

```java
import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.a2a.server.executor.runner.AgentRunner;
import io.agentscope.core.a2a.server.transport.DeploymentProperties;
import io.agentscope.spring.boot.a2a.controller.NamedAgentController;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class AgentRoutes {
    @Bean
    AgentScopeA2aServer orders(@Qualifier("orderRunner") AgentRunner runner) {
        return server("orders", runner);
    }

    @Bean
    AgentScopeA2aServer billing(@Qualifier("billingRunner") AgentRunner runner) {
        return server("billing", runner);
    }

    private AgentScopeA2aServer server(String name, AgentRunner runner) {
        return AgentScopeA2aServer.builder(runner)
                .deploymentProperties(new DeploymentProperties(
                        "127.0.0.1", 8080, "/agents/" + name))
                .build();
    }

    @Bean
    NamedAgentController routes(@Qualifier("orders") AgentScopeA2aServer orders,
                                @Qualifier("billing") AgentScopeA2aServer billing) {
        return new NamedAgentController(Map.of("orders", orders, "billing", billing));
    }
}
```

控制器只公开映射表中列出的服务。每个服务默认使用独立的任务存储。Spring 在应用就绪后触发注册，并在应用关闭时关闭各个服务 Bean。

| Agent | 获取卡片（GET） | JSON-RPC 和流式调用（POST） |
| --- | --- | --- |
| 订单 | `/agents/orders/.well-known/agent-card.json` | `/agents/orders` |
| 账单 | `/agents/billing/.well-known/agent-card.json` | `/agents/billing` |

路由名可使用英文字母、数字、下划线和连字符。未知路由返回 HTTP 404。请在 `DeploymentProperties` 中填写客户端可访问的主机、端口和路径，并包含应用的上下文路径。要调用订单 Agent，在上文的解析器构建器中设置 `.relativeCardPath("/agents/orders/.well-known/agent-card.json")`。客户端将向卡片中公布的地址发送请求。

## Spring Boot Starter

如果你使用 Spring Boot，建议直接引入 `agentscope-spring-boot-starter-a2a-server`，自动装配上述 server 和控制器，详见[快速开始](/dev/zh/docs/quickstart)。
