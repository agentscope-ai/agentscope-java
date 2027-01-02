---
title: Gemini
zh_link: /dev/zh/integration/model/gemini
---

`agentscope-extensions-model-gemini` integrates Google Gemini models through two Google APIs: GenerateContent and Interactions. Both routes support the Gemini API key and explicit Vertex AI configuration.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-gemini</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## Choose an API

| Model id | Google API | Use it when |
| --- | --- | --- |
| `gemini:<model>` | GenerateContent API | You need the established Gemini chat path, server-side built-in tools. |
| `gemini-interactions:<model>` | Interactions API | You want the stateless Interactions path. |

## GenerateContent API

This route uses `GeminiChatModel`.

Set `GEMINI_API_KEY`, then use the `gemini:<model>` id:

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("gemini:gemini-2.0-flash") // Resolved internally by ModelRegistry.resolve(modelId)
    .build();
```

Use `GeminiChatModel.builder()` when you need custom API settings, Vertex AI credentials, formatter, transport, or generation options:

```java
import io.agentscope.extensions.model.gemini.GeminiChatModel;

GeminiChatModel model = GeminiChatModel.builder()
    .apiKey(System.getenv("GEMINI_API_KEY"))
    .modelName("gemini-2.0-flash")
    .streamEnabled(true)
    .build();
```

### Thinking

Gemini maps `includeThoughts` to thought-summary output, `reasoningEffort` to the model's
thinking level, and `thinkingBudget` to the thinking token budget:

```java
GenerateOptions.builder()
    .includeThoughts(true)
    .reasoningEffort("high")
    .build();
```

Unsupported values and combinations are rejected by the Gemini API.

### Function tool parameters

The GenerateContent formatter sends local tools through `parametersJsonSchema`. It inlines local
references and combines compatible `allOf` constraints without changing your `ToolSchema`.
Like AgentScope's input validator, the formatter uses JSON Schema Draft 2020-12. It removes
the OpenAPI-only `nullable` annotation without changing `required` or widening the type.
To allow null, use an explicit type such as `type: ["string", "null"]`.

Keep the root type as `object`. For conditional parameters, put self-contained alternatives
inside a nested property. Gemini can ignore union branches alongside `properties`.

Only disjoint `oneOf` alternatives can become `anyOf`, and only uniform tuples with a
compatible tail can use a single `items` schema. Recursive references, other declared dialects and
opaque structured extensions are passed through unchanged. If your endpoint rejects one of these schemas,
simplify the tool declaration rather than relying on the formatter to widen it.

### Server-side built-in tools

Gemini built-in tools run on the model provider instead of the local AgentScope toolkit. Build a
Google GenAI SDK `Tool` definition, then wrap it with `GeminiServerTool.of(...)`:

```java
import io.agentscope.extensions.model.gemini.tool.GeminiServerTool;
import com.google.genai.types.GoogleSearch;
import com.google.genai.types.Tool;
import com.google.genai.types.UrlContext;

GeminiChatModel model = GeminiChatModel.builder()
    .apiKey(System.getenv("GEMINI_API_KEY"))
    .modelName("gemini-3.8-flash")
    .serverTools(List.of(
        GeminiServerTool.of(Tool.builder()
            .googleSearch(GoogleSearch.builder().build())
            .build()),
        GeminiServerTool.of(Tool.builder()
            .urlContext(UrlContext.builder())
            .build())
    ))
    .build();
```

When at least one server-side tool is configured, AgentScope enables Gemini server-side invocation
context automatically and preserves returned calls and results in conversation history. Server-side
tools can be combined with local function tools. Do not use `GeminiServerTool.of(...)` for custom
function tools; it rejects those definitions.

## Interactions API

This route uses `GeminiInteractionsChatModel`.

Set `GEMINI_API_KEY`, then use the `gemini-interactions:<model>` id:

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("gemini-interactions:gemini-3.6-flash")
    .build();
```

The current implementation is an initial stateless Interactions slice. AgentScope sends the full formatted
conversation each turn and sets `store=false` and `automaticContinuation=false`. It supports local
function tools, `ToolChoice`, native structured output, multimodal messages, thinking summaries and
signatures, and streaming.

`thinkingBudget`, provider-executed built-in tools, stateful conversation chaining with
`previous_interaction_id`, and hop-aware automatic continuation are not supported. Unsupported
per-request connection overrides, `additionalBodyParams`, and generation options fail fast.

For direct construction, use `GeminiInteractionsChatModel.builder()` with the same core model,
credential, Vertex AI, and streaming settings.

## Spring Boot

Spring Boot applications can use the Gemini starter:

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-gemini-spring-boot-starter</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

The Gemini starter currently creates the GenerateContent `GeminiChatModel`. To use Interactions in
Spring Boot, define a `GeminiInteractionsChatModel` bean.

Full builder options, formatters, credentials, and registry context details are covered in [Model](/dev/en/docs/building-blocks/model).
