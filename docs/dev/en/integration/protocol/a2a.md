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

### Auto-discover via well-known

Before sending a message, the default client selects a compatible endpoint from the remote agent card. It prefers A2A 1.0 when the agent advertises both versions. If only 0.3 JSON-RPC is available, the client uses it for regular calls, streaming replies and task cancellation. A failed request is never resent with a different protocol version.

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

The default card path is `/.well-known/agent-card.json`. A legacy card can advertise its primary endpoint with `url` and `preferredTransport`, or list a JSON-RPC endpoint in `additionalInterfaces`.

### Pass an AgentCard directly

If you know the endpoint, specify its protocol version in the last argument of `AgentInterface`. Here `version("2.0")` is the remote application's version and `"0.3.0"` is the protocol version.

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

Explicit transports configured with `withTransport(...)` on the `A2aAgentConfig` builder take precedence and require a compatible 1.0 interface. Compatibility with 0.3 covers client-side JSON-RPC only and excludes 1.0 task push notification settings. The AgentScope A2A server still accepts only 1.0 requests.

`A2aAgent` is a subclass of `AgentBase`, so it composes naturally with Pipeline, MsgHub, Subagent, etc.

### Choose the A2A 1.0 transport

By default, `A2aAgent` uses the first compatible A2A 1.0 interface in the card's `supportedInterfaces` list. If the card lists REST (`HTTP+JSON`) before JSON-RPC (`JSONRPC`), the client uses the REST URL. A REST-only agent needs no extra client configuration. The client never switches transports to retry a failed request.

If you set `useClientPreference` to `true` in the SDK's `ClientConfig`, the default client prefers JSON-RPC over REST. To require a specific transport, register it with `withTransport(...)`. An explicit `clientTransports` configuration replaces the defaults, including when you supply a custom transport for authentication or gRPC.

The following client requires JSON-RPC. If the card advertises only REST, the call fails before sending a message.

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

## Spring Boot Starter

If you're on Spring Boot, prefer `agentscope-spring-boot-starter-a2a-server` — it auto-configures the server and controller. See [Quickstart](/dev/en/docs/quickstart).
