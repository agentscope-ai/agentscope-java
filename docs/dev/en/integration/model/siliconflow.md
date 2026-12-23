---
title: SiliconFlow
zh_link: /dev/zh/integration/model/siliconflow
---

`agentscope-extensions-model-openai` provides first-class SiliconFlow support through the OpenAI-compatible model stack. Add the OpenAI model extension module, then use `siliconflow:<model>` with `ModelRegistry`.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-openai</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

Set `SILICONFLOW_API_KEY`, then use the `siliconflow:<model>` id (including slash-namespaced model names):

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("siliconflow:deepseek-ai/DeepSeek-V4-Flash") // Resolved internally by ModelRegistry.resolve(modelId)
    .build();
```

`SiliconFlowModelProvider` reads the bearer token from `ModelCreationContext.apiKey` first and falls back to `SILICONFLOW_API_KEY`. It performs **no key-prefix validation** and passes the key verbatim in `Authorization: Bearer <key>`, so both newer `pk-` keys and legacy `sk-` keys are supported.

## Endpoints

The provider resolves the base URL in precedence order:

1. `ModelCreationContext.baseUrl`
2. `SILICONFLOW_BASE_URL` environment variable
3. Default China endpoint: `https://api.siliconflow.cn/v1`

To target the International endpoint (`https://api.siliconflow.com/v1`) or a custom compatible endpoint, set `SILICONFLOW_BASE_URL` or pass `baseUrl` (and optional `endpointPath`) through `ModelCreationContext`:

```java
Model model = ModelRegistry.resolve(
    "siliconflow:Qwen/Qwen3-32B",
    ModelCreationContext.builder()
        .baseUrl("https://api.siliconflow.com/v1")
        .build());
```

Streaming is enabled by default (`stream = true`) and can be disabled with `.stream(false)` on `ModelCreationContext`.

## Thinking mode

Enable or disable SiliconFlow thinking mode with `ModelCreationContext.enableThinking(...)`:

```java
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;

Model model = ModelRegistry.resolve(
    "siliconflow:deepseek-ai/DeepSeek-V4-Flash",
    ModelCreationContext.builder()
        .enableThinking(true)
        .component(
            GenerateOptions.class,
            GenerateOptions.builder()
                .thinkingBudget(2048)
                .reasoningEffort("high")
                .build())
        .build());
```

`enableThinking(true/false)` maps to the top-level boolean body parameter `enable_thinking` and is omitted when unset. Caller-supplied `additionalBodyParam("enable_thinking", ...)` in `GenerateOptions` takes precedence. `thinkingBudget` and `reasoningEffort` pass through as `thinking_budget` and `reasoning_effort`.

## Compatibility notes

The default `SiliconFlowFormatter` (`io.agentscope.extensions.model.openai.compat.siliconflow`) applies three minimal, model-agnostic rules for heterogeneous SiliconFlow-hosted models:

- **Tool `strict` omitted**: `supportsStrict()` returns `false`, omitting `strict` from tool definitions to avoid HTTP 400 rejections.
- **`reasoning_content` replay**: Joins all non-empty assistant `ThinkingBlock`s with `\n` into `reasoning_content` while preserving `tool_calls`. Turns without non-empty thinking content omit `reasoning_content` (no empty-string backfill).
- **`max_tokens` mapping**: When only `maxCompletionTokens` is set, maps it to `max_tokens` and omits `max_completion_tokens`. When both are set, preserves `max_tokens` and omits `max_completion_tokens`.

If a hosted DeepSeek thinking model rejects assistant turns that lack `reasoning_content`, or if you need multi-agent formatting, override the formatter via `ModelCreationContext`:

```java
import io.agentscope.core.formatter.Formatter;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekFormatter;

Model model = ModelRegistry.resolve(
    "siliconflow:deepseek-ai/DeepSeek-V4-Flash",
    ModelCreationContext.builder()
        .component(Formatter.class, new DeepSeekFormatter())
        .build());
```

Multi-agent callers can pass `OpenAIMultiAgentFormatter` or `DeepSeekMultiAgentFormatter` the same way.

## Capability defaults and context window

Because SiliconFlow hosts heterogeneous models, `SiliconFlowModelProvider` defaults both `nativeStructuredOutput` and `supportsToolChoiceSpecific` to `false` on default and custom endpoints. Opt in via `ModelCreationContext` options once verified for your target model:

```java
Model model = ModelRegistry.resolve(
    "siliconflow:deepseek-ai/DeepSeek-V4-Flash",
    ModelCreationContext.builder()
        .option("nativeStructuredOutput", true)
        .option("supportsToolChoiceSpecific", true)
        .option("contextWindowSize", 131072)
        .build());
```

Context window sizes are resolved automatically via `ModelContextWindows` (which tolerates slash namespaces across known vendor tables, e.g., `deepseek-ai/DeepSeek-V4-Flash` → `1000000`, `Qwen/Qwen3-32B` → `131072`). Unknown models fall back to `0` unless overridden by `contextWindowSize`.

## Scope and limitations

This integration is intentionally minimal and additive inside `agentscope-extensions-model-openai`. The following are out of scope:

- No standalone Maven module (`agentscope-extensions-model-siliconflow`), `SiliconFlowCredential`, or Spring Boot Starter.
- No hardcoded model catalog or `/v1/models` discovery.
- No automatic formatter switching by model-name prefix.
- No dedicated `SiliconFlowMultiAgentFormatter`.
