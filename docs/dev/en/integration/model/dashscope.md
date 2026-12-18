---
title: DashScope
zh_link: /dev/zh/integration/model/dashscope
---

`agentscope-extensions-model-dashscope` integrates Alibaba Cloud DashScope Qwen models, including multimodal and reasoning-capable Qwen models.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-dashscope</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

Set `DASHSCOPE_API_KEY`, then use either `dashscope:<model>` or the Qwen short form:

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("dashscope:qwen-plus") // Resolved internally by ModelRegistry.resolve(modelId)
    .build();
```

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("qwen-plus") // Resolved internally by ModelRegistry.resolve(modelId)
    .build();
```

## Explicit builder

Use the builder when you need DashScope-specific options such as endpoint type, thinking, search, encryption:

```java
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;

DashScopeChatModel model = DashScopeChatModel.builder()
    .apiKey(System.getenv("DASHSCOPE_API_KEY"))
    .modelName("qwen-plus")
    .stream(true)
    .build();
```

## Prompt caching

`DashScopeChatModel` targets the native DashScope API (`/api/v1/services/aigc/...`) and continues to support legacy ephemeral `cache_control` content-part marking via `GenerateOptions.cacheControl(true)` and `MessageMetadataKeys.CACHE_CONTROL`.

Alibaba Cloud Bailian's Qwen4 explicit caching features (`prompt_cache_options`, automatic end-of-input caching, and `1h` TTL) are only documented for the three compatible endpoints, not the DashScope native protocol. Passing a non-empty `GenerateOptions.promptCache(...)` to `DashScopeChatModel` fails fast with an `IllegalArgumentException`; use [OpenAI](/dev/en/integration/model/openai), [OpenAI Official](/dev/en/integration/model/openai-official), or [Anthropic](/dev/en/integration/model/anthropic) for Qwen4 explicit prefix caching.

## Spring Boot

Spring Boot applications can use the DashScope starter:

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-dashscope-spring-boot-starter</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

With a DashScope API key configured, the starter uses `qwen4-max` by default.
Set `agentscope.dashscope.model-name` to choose a different model.

Full builder options, formatters, credentials, and registry context details are covered in [Model](/dev/en/docs/building-blocks/model).
