---
title: A2A
zh_link: /dev/zh/integration/protocol/a2a
---

`agentscope-extensions-a2a` implements the [A2A protocol](https://a2aproject.github.io/A2A/) and ships two sub-modules:

- `agentscope-extensions-a2a-client`: wraps a remote A2A Agent as a local `Agent` you can `call(...)` directly.
- `agentscope-extensions-a2a-server`: exposes a local `ReActAgent` as an A2A Server.

The two modules are independent — use either one alone.

## Client: call a remote A2A Agent

### Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-a2a-client</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

### Pass an AgentCard directly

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

### Auto-discover via well-known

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

`A2aAgent` is a subclass of `AgentBase`, so it composes naturally with Pipeline, MsgHub, Subagent, etc.

## Server: expose a ReActAgent as an A2A Server

### Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-a2a-server</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

### Build the server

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

// Delegate inbound requests to the transport wrapper from your web framework
TransportWrapper wrapper = server.getTransportWrapper("JSONRPC");
// ... Spring/Quarkus controller forwards to wrapper.handle(...)

server.postEndpointReady();   // call after the web server is listening — triggers registration etc.
```

`AgentScopeA2aServer` does not bind a port or expose endpoints itself; it only assembles components and the request-handling chain. You wire transport into Spring Boot, Quarkus, Vert.x, etc. as you prefer.

### Optional components

- `TaskStore` / `QueueManager`: task and event queue stores; in-memory by default, swap for persistent versions in production.
- `PushNotificationConfigStore` / `PushNotificationSender`: outbound notifications.
- `AgentRegistry`: register `AgentCard` to an external registry such as Nacos (see [Nacos](/dev/en/integration/infrastructure/nacos)).

## Multiple agents in one Spring Boot service

With `agentscope-a2a-spring-boot-starter`, register a `NamedAgentController` bean to replace the single-agent endpoints with named routes. This example uses two application-provided `AgentRunner` beans, `orderRunner` and `billingRunner`, on port 8080.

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

The controller publishes only the mapped servers. Each has its own default task store. Spring invokes registration when the application is ready and closes each server bean on shutdown.

| Agent | Discovery (GET) | JSON-RPC and streaming (POST) |
| --- | --- | --- |
| Orders | `/agents/orders/.well-known/agent-card.json` | `/agents/orders` |
| Billing | `/agents/billing/.well-known/agent-card.json` | `/agents/billing` |

Use letters, digits, underscores and hyphens for route names. Unknown routes return HTTP 404. Set the host, port and path in `DeploymentProperties` to the address clients can reach, including any context path. For the orders client, use `.relativeCardPath("/agents/orders/.well-known/agent-card.json")` on the resolver builder above. The client sends calls to the URL advertised in that card.

## Spring Boot Starter

If you're on Spring Boot, prefer `agentscope-spring-boot-starter-a2a-server` — it auto-configures the server and controller. See [Quickstart](/dev/en/docs/quickstart).
