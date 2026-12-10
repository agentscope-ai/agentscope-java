---
title: Volcengine
zh_link: /dev/zh/integration/model/volcengine
---

`agentscope-extensions-model-openai` provides first-class Volcengine Ark / Doubao support through the OpenAI-compatible model stack. Add the OpenAI model extension module, then use `volcengine:<model>` with `ModelRegistry`.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-openai</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

Set `VOLCENGINE_API_KEY`, then use a `volcengine:<model>` id:

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("volcengine:doubao-seed-2-1-pro-260628") // Resolved via ModelRegistry.resolve(modelId)
    .build();
```

The provider defaults to `https://ark.cn-beijing.volces.com/api/v3` (request URL `.../api/v3/chat/completions`), strips the `volcengine:` prefix before sending the model name, and uses the Ark formatter from `io.agentscope.extensions.model.openai.compat.volcengine`. Pass `ModelCreationContext.apiKey`, `baseUrl`, or `endpointPath` to override the defaults.

## Thinking mode

Enable or disable Ark thinking through `ModelCreationContext` when resolving the model:

```java
Model model = ModelRegistry.resolve(
    "volcengine:doubao-seed-2-1-pro-260628",
    ModelCreationContext.builder()
        .enableThinking(true)
        .build());
```

`enableThinking(true/false)` sends `thinking` equal to `{"type":"enabled"}` / `{"type":"disabled"}`; leaving it unset omits `thinking` so the Ark default applies. A caller-supplied `thinking` body parameter takes precedence by **whole-object replacement** — it replaces the derived object entirely (inner fields are not merged), so supply the full object including `type` when you need both. `reasoningEffort` is forwarded independently as the top-level `reasoning_effort` field.

## Audio input

The Ark formatter converts audio blocks into `input_audio` parts: remote URLs pass through as `{url, format}`, base64 sources as `{data, format}`, and `file://` URLs are read and base64-encoded. Supported MIME-to-format mapping covers mp3 (`audio/mpeg`, `audio/mp3`), wav (`audio/wav`), aac (`audio/aac`) and m4a (`audio/mp4`); unsupported audio MIME is skipped rather than mislabeled.

Local files are read when the model call is subscribed to (up to 50 MB). Unreadable files, non-regular files, or files exceeding 50 MB fail the call. Use `Path.toUri()` to build a file URL and supply the MIME type explicitly if it cannot be inferred.

## Reasoning history replay

Assistant turns replay every `ThinkingBlock` joined into `reasoning_content` (newline-separated), preserving multi-block reasoning across tool-calling rounds.

## Capability defaults

Ark native structured output (`response_format` json_schema) and named `tool_choice` support are **not** assumed by default, because no default-running Ark regression verifies them; the agent uses its fallback strategies. Opt in through context options once you have confirmed support for your deployment:

```java
ModelCreationContext.builder()
    .option("nativeStructuredOutput", true)
    .option("supportsToolChoiceSpecific", true)
    .build();
```

## Out of scope

This entry does not yet carry arbitrary `DataBlock` media extra parameters (`model_extra`) or opt-in content-filter error normalization; those require core/cross-provider changes and are tracked separately. Constructing a request does not prove a given online deployment supports a parameter — verify against your own model/deployment.
