---
title: Studio
zh_link: /dev/zh/integration/ecosystem/studio
---

`agentscope-extensions-studio` integrates Agents with [AgentScope Studio](https://github.com/agentscope-ai/agentscope-studio): every Agent invocation is pushed to Studio for visual debugging, trace replay, and human-in-the-loop input.

## When to use

- You want to inspect event streams, reasoning, and tool calls in Studio during development.
- You need to issue `requestUserInput` from Studio and let a real user respond.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-studio</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## Quickstart

```java
import io.agentscope.core.studio.StudioManager;

// 1) Initialize Studio connection (HTTP + WebSocket)
StudioManager.init()
    .studioUrl("http://localhost:8000")
    .project("MyProject")
    .runName("experiment_001")
    .initialize()
    .block();

// 2) Agents created after initialization inherit the automatic Studio hook
ReActAgent agent = ReActAgent.builder()
    .name("Assistant")
    .model(model)
    .build();

// 3) Use the Agent normally; Studio mirrors the conversation
agent.call(msg).block();
```

## Route replies to a Studio run per user

Use `StudioMessageMiddleware` to share agents across users without reinitializing `StudioManager`. Register a client for each Studio run and attach the same middleware to each participating agent. Each new `StudioConfig` generates its own run ID. The application can also set it with `runId(...)`.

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

The resolver runs for each completed reply and must be thread-safe. Return `null` to skip delivery. The agent waits for the push, but lookup or delivery failures leave the reply intact. Even if a `StudioMessageHook` is installed, a routed agent skips the shared run. Tracing and WebSocket input still use their existing configuration. Keep clients alive until all calls finish.

Run [StudioRunRoutingExample](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/documentation/src/main/java/io/agentscope/examples/documentation2/middleware/StudioRunRoutingExample.java) with a local Studio server to see the writer and reviewer share Alice's run while Bob's replies go to a separate run. The example uses a local echo model.

## Lifecycle

Call `StudioManager.shutdown()` when Studio integration is no longer needed. It unregisters and deactivates the automatic message hook, including references held by existing Agents. Reinitialization reuses that hook and switches it to the new client only after the latest initialization succeeds; an older attempt cannot activate a pending client or shut down a newer attempt. Failed or cancelled attempts release their own clients. An initialization shut down or superseded before activation signals `IllegalStateException` instead of completing successfully, so success continuations do not run. While the WebSocket handshake is pending, shutdown or supersession aborts the attempt without waiting for the network timeout; a late acknowledgement cannot activate it. Cleanup only releases a tracer installed by Studio; cancelling an attempt before activation or replacing the global tracer externally does not close that external tracer.

`StudioWebSocketClient.close()` permanently closes the instance. Construct a new client to reconnect; automatic reconnection remains available until the instance is explicitly closed.

Explicitly constructed `StudioMessageHook` instances are not managed by `StudioManager`; avoid attaching an additional hook when using automatic registration.

## What Studio gives you

- **Message push**: every user / assistant / tool message is mirrored to Studio.
- **Traces**: Studio organizes events into a trace tree per `runName`.
- **Human-in-the-loop**: via `StudioUserAgent` or `requestUserInput`, Studio's UI prompts a real user to fill in input before execution continues.

## API overview

| Class | Purpose |
| --- | --- |
| `StudioManager` | Singleton entry point — initialize and access clients |
| `StudioConfig` | URL / project / runName configuration |
| `StudioClient` | HTTP client for events, messages, and run registration |
| `StudioWebSocketClient` | WebSocket client for inbound commands (e.g. user input) |
| `StudioMessageHook` | A `Hook` for `ReActAgent` that auto-pushes `Msg` |
| `StudioMessageMiddleware` | Routes completed replies to a Studio client selected per call |
| `StudioUserAgent` | "Human-played" Agent that blocks on Studio user input |

## When to disable

In production, you usually don't want Studio enabled (every call writes to Studio). Control initialization with a configuration flag and complete it before constructing Agents:

```java
if (studioEnabled) {
    StudioManager.init().studioUrl(url).project(project).initialize().block();
}
```

In Spring, arrange initialization before any Agent beans are constructed. `ApplicationRunner` runs after singleton bean creation and is too late for those Agents to inherit the automatic hook.
