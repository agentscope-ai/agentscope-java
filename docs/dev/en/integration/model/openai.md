---
title: OpenAI
zh_link: /dev/zh/integration/model/openai
---

`agentscope-extensions-model-openai` integrates OpenAI Chat Completions-style models. It is also the module to use for OpenAI-compatible endpoints such as DeepSeek, GLM, Kimi, MiniMax, and similar services when their wire format follows the OpenAI API.

> **Note:** This module calls `/v1/chat/completions`. For OpenAI models that require the Responses API for tool calling (such as `gpt-6.2-astra` and `gpt-6.2-sol`), use [OpenAI Official](/dev/en/integration/model/openai-official) (`openai-official`) instead. Also note that `temperature` and `top_p` are forwarded when set; omit them for models that disallow sampling parameters.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-openai</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

Set `OPENAI_API_KEY`, then use the `openai:<model>` id:

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("openai:gpt-4.1-mini") // Resolved internally by ModelRegistry.resolve(modelId)
    .build();
```

## Explicit builder

Use the builder when you need a custom endpoint, formatter, transport, or generation options:

```java
import io.agentscope.extensions.model.openai.OpenAIChatModel;

OpenAIChatModel model = OpenAIChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName("gpt-4.1-mini")
    .stream(true)
    .build();
```

Streaming completes after a `[DONE]` frame or when the HTTP body ends after every requested choice has a terminal finish reason. An earlier EOF is reported as a failed model call so a durable run can apply its recovery policy.

AgentScope Core includes Reactor Netty as its default HTTP transport. OpenAI uses it for non-blocking stream reads. The transport probes quiet HTTP/2 connections after 10 seconds of inactivity and applies first-chunk and inter-chunk timeouts. Each streaming line can contain up to 4 MiB of UTF-8 data. It sends each POST once by default. The model defaults to one attempt and only retries HTTP 429 when a higher attempt limit is set. Durable can apply its recovery policy and budget to connection failures, timeouts, and 5xx responses.

Use `OpenAIChatModel.httpTransportDefaults()` as a starting point for `.httpTransportConfig(...)`. A zero PING interval disables PING. For `.proxy(...)`, HTTP proxies must support CONNECT tunnels. An explicitly supplied `.httpTransport(...)` takes precedence, and application-wide factory overrides apply when the builder uses the default.

## Refusal responses

When a Chat Completions response includes `message.refusal` or streaming `delta.refusal`, the refusal text is preserved as assistant text. Streaming fragments are concatenated in order. If ordinary `content` and `refusal` appear together, both are kept, with `content` first within that response or chunk.

A response containing non-empty refusal text has `openai.refusal=true` in its `ChatResponse` metadata. The marker also reaches the final `Msg` returned by `call()` or `streamEvents()`:

```java
boolean refused = Boolean.TRUE.equals(reply.getMetadata().get("openai.refusal"));
String text = reply.getTextContent();
```

The provider's finish reason is preserved. This handling does not change structured-output validation or retry policies.

## Spring Boot

Spring Boot applications can use the OpenAI starter:

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-openai-spring-boot-starter</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

| Spring Boot property | Default |
| --- | --- |
| `agentscope.openai.http2-ping-interval` | `10s` |
| `agentscope.openai.read-timeout` | `5m` |
| `agentscope.openai.retry-on-connection-failure` | `false` |
| `agentscope.openai.max-attempts` | `1` |

Enabling `retry-on-connection-failure` allows the transport to resend a POST. The model attempt limit applies only to model-level retries.

Full builder options, formatters, credentials, and registry context details are covered in [Model](/dev/en/docs/building-blocks/model).
