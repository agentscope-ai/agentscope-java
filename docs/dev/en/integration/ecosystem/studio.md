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

## Authenticate trace exports

By default, Studio exports traces to `{studioUrl}/v1/traces` with no custom headers. To use a separate OTLP/HTTP collector, set `tracingUrl` to its full trace endpoint and pass the required headers to `tracingHeaders`. For example, set `OTLP_AUTHORIZATION` to the complete `Authorization` value, including the `Bearer` or `Basic` prefix:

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

Only trace exports carry these headers. Run registration, message pushes, and the WebSocket connection still use `studioUrl` without them.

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
| `StudioUserAgent` | "Human-played" Agent that blocks on Studio user input |

## When to disable

In production, you usually don't want Studio enabled (every call writes to Studio). Control initialization with a configuration flag and complete it before constructing Agents:

```java
if (studioEnabled) {
    StudioManager.init().studioUrl(url).project(project).initialize().block();
}
```

In Spring, arrange initialization before any Agent beans are constructed. `ApplicationRunner` runs after singleton bean creation and is too late for those Agents to inherit the automatic hook.
