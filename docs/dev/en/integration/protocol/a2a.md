---
title: A2A
zh_link: /dev/zh/integration/protocol/a2a
---

`agentscope-extensions-a2a` implements the [A2A protocol](https://a2aproject.github.io/A2A/) and ships two sub-modules:

- `agentscope-extensions-a2a-client`: wraps a remote A2A Agent as a local `Agent` you can `call(...)` directly.
- `agentscope-extensions-a2a-server`: exposes a local `ReActAgent` as an A2A Server.

You can use either module on its own. By default, both the client and the built-in JSON-RPC server support A2A 1.0 and 0.3. The 0.3 integration covers JSON-RPC only. It excludes REST, gRPC, push notifications and authenticated extended agent cards.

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

Explicit transports configured with `withTransport(...)` on the `A2aAgentConfig` builder take precedence and require a compatible 1.0 interface.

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

With a configured `model`, pass the `ReActAgent` builder to the server. The deployment settings tell the server which address to advertise on the agent card. Your web framework listens on that address.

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

Serve `server.getAgentCardJson()` at `GET /.well-known/agent-card.json`. For `POST /`, pass the request body and HTTP headers to `rpc.handleRequest(body, headers, Map.of())`. Return a `String` as JSON or send each item in a `Flux<String>` as a server-sent event (SSE). Call `server.postEndpointReady()` once the endpoints are available and `server.close()` at shutdown.

### Accept A2A 0.3 clients

Both versions use the same JSON-RPC endpoint and share tasks. Use `A2A-Version: 1.0` with 1.0 methods such as `SendMessage`. With the following 0.3 methods, you can omit the header or send `A2A-Version: 0.3` or a patch version such as `0.3.0`. The server rejects a version that conflicts with the method. A 1.0 method still requires the version header.

| A2A 0.3 method | Operation |
| --- | --- |
| `message/send` | Send a message and receive a single response |
| `message/stream` | Stream responses over SSE |
| `tasks/get` | Look up a task by ID |
| `tasks/cancel` | Cancel a task |
| `tasks/resubscribe` | Resume the event stream for an active task |

To try a 0.3 call against the running server, send a message without a version header. The reply uses the 0.3 format and has the same JSON-RPC `id` as the request.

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

For a public JSON-RPC endpoint without a tenant, the discovery card includes the top-level fields `url`, `preferredTransport` and `protocolVersion` for 0.3 clients. A 1.0 client still reads `supportedInterfaces`. The server skips the legacy fields on signed cards and cards with security schemes or requirements, including requirements on individual skills.

### Optional components

- `TaskStore` / `QueueManager`: task and event queue stores; in-memory by default, swap for persistent versions in production.
- `AgentRegistry`: register `AgentCard` to an external registry such as Nacos (see [Nacos](/dev/en/integration/infrastructure/nacos)).

## Spring Boot Starter

In a Spring Boot web application, add `io.agentscope:agentscope-a2a-spring-boot-starter` and provide a `ReActAgent`, `ReActAgent.Builder` or `AgentRunner` bean. The starter configures the server and both HTTP endpoints automatically. See [Quickstart](/dev/en/docs/quickstart).
