---
title: A2A
zh_link: /dev/zh/integration/protocol/a2a
---

`agentscope-extensions-a2a` implements the [A2A protocol](https://a2aproject.github.io/A2A/) and ships two sub-modules:

- `agentscope-extensions-a2a-client`: wraps a remote A2A Agent as a local `Agent` you can `call(...)` directly.
- `agentscope-extensions-a2a-server`: exposes a local `ReActAgent` or `HarnessAgent` as an A2A Server.

The server uses message converters from the client module. Include the client dependency below when assembling the server manually.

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

WellKnownAgentCardResolver resolver = new WellKnownAgentCardResolver(
    "http://127.0.0.1:8080",
    "/.well-known/agent-card.json",
    Map.of()
);

A2aAgent remote = A2aAgent.builder()
    .name("remote")
    .agentCardResolver(resolver)
    .build();
```

`A2aAgent` is a subclass of `AgentBase`, so it composes naturally with Pipeline, MsgHub, Subagent, etc.

With the default JSON-RPC transport, each call owns its HTTP stream tracker. Call cleanup closes tracked SSE streams and cancels a stream future that finishes registering after cleanup, so a late registration does not outlive the call. Closing the local stream is separate from requesting cancellation of a known remote task; it does not prove that remote work has already stopped. Custom client transports remain responsible for their own stream cleanup.

## Server: expose a local agent

### Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-a2a-server</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

### Use a ReActAgent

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

### Use a HarnessAgent

To serve an agent with a workspace, add the optional Harness dependency and pass a `HarnessAgentRunner` to the server. The runner uses the supplied name and description to publish the AgentCard without opening a workspace.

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

The runner builds a fresh agent for each request and passes the resolved user and session IDs through `RuntimeContext`. Keep the same identities and storage across turns to continue a conversation. Cancelling an A2A task interrupts the corresponding call by task ID. The runner closes each agent when its stream completes, fails or is cancelled.

### Connect the server to your web framework

For either runner, `deploymentProperties(8080)` advertises the JSON-RPC endpoint. Your web framework listens on that port and forwards requests to the transport wrapper. Call `server.postEndpointReady()` once the endpoint is listening and `server.close()` on shutdown.

### Optional components

- `TaskStore` / `QueueManager`: task and event queue stores; in-memory by default, swap for persistent versions in production.
- `PushNotificationConfigStore` / `PushNotificationSender`: outbound notifications.
- `AgentRegistry`: register `AgentCard` to an external registry such as Nacos (see [Nacos](/dev/en/integration/infrastructure/nacos)).

## Spring Boot Starter

With `agentscope-a2a-spring-boot-starter`, register the `HarnessAgentRunner` above as an `AgentRunner` bean. The starter creates the server and controllers for you. Existing ReActAgent applications can keep their current configuration.
