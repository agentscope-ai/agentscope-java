---
title: A2A
en_link: /dev/en/integration/protocol/a2a
---

`agentscope-extensions-a2a` 实现了 [A2A 协议](https://a2aproject.github.io/A2A/)，包含两个子模块：

- `agentscope-extensions-a2a-client`：把一个远端 A2A Agent 包装成本地 `Agent`，可以直接 `agent.call(...)`。
- `agentscope-extensions-a2a-server`：把本地 `ReActAgent` 或 `HarnessAgent` 暴露成 A2A Server。

服务端会使用客户端模块的消息转换器。手动组装服务端时，请同时引入下面的客户端依赖。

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

## 服务端：将本地 Agent 接入 A2A

### 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-a2a-server</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

### 使用 ReActAgent

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.a2a.server.AgentScopeA2aServer;

ReActAgent.Builder agentBuilder = ReActAgent.builder()
    .name("backend-agent")
    .model(model);

AgentScopeA2aServer server = AgentScopeA2aServer.builder(agentBuilder)
    .deploymentProperties(8080)
    .build();
```

### 使用 HarnessAgent

如果 Agent 需要工作区，请添加可选的 Harness 依赖，并将 `HarnessAgentRunner` 传给服务端。发布 AgentCard 时，服务端直接使用传入的名称和描述，无需打开工作区。

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-harness</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

```java
import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.a2a.server.executor.runner.HarnessAgentRunner;
import io.agentscope.harness.agent.HarnessAgent;

HarnessAgent.Builder agentBuilder = HarnessAgent.builder()
    .name("support")
    .model(model)
    .workspace("./support");

HarnessAgentRunner runner = new HarnessAgentRunner("support", "Customer support", agentBuilder);
AgentScopeA2aServer server = AgentScopeA2aServer.builder(runner)
    .deploymentProperties(8080)
    .build();
```

每个请求都会创建一个独立的 Agent。运行器通过 `RuntimeContext` 传入服务端解析出的用户和会话标识。要延续同一段对话，请在多轮请求间保持标识和存储后端一致。取消 A2A 任务时，运行器按任务 ID 中断对应调用。事件流结束、出错或取消时，运行器都会关闭该 Agent。

### 接入 Web 框架

两种接入方式都使用 `deploymentProperties(8080)` 声明 JSON-RPC 端点。由 Web 框架监听该端口并将请求转发给传输层。端点开始监听后调用 `server.postEndpointReady()`，服务关闭时调用 `server.close()`。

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

使用 `agentscope-a2a-spring-boot-starter` 时，将上面的 `HarnessAgentRunner` 注册为 `AgentRunner` Bean 即可。Starter 会自动创建服务端和控制器。已有的 ReActAgent 应用可以沿用原有配置。
