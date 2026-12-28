---
title: Anthropic
zh_link: /dev/zh/integration/model/anthropic
---

`agentscope-extensions-model-anthropic` integrates Anthropic Claude models, including Anthropic-specific formatter and request DTO support.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-anthropic</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

Set `ANTHROPIC_API_KEY`, then use the `anthropic:<model>` id:

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("anthropic:claude-sonnet-4.5") // Resolved internally by ModelRegistry.resolve(modelId)
    .build();
```

## Explicit builder

Use the builder when you need a custom endpoint, formatter, transport, prompt caching, thinking, or generation options:

```java
import io.agentscope.extensions.model.anthropic.AnthropicChatModel;

AnthropicChatModel model = AnthropicChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName("claude-sonnet-4.5")
    .stream(true)
    .build();
```

## Messages API version

Requests default to Anthropic API version `2026-10-21`. That version rejects
`temperature`, `top_p`, and `top_k`, including values set through
`additionalBodyParam`. AgentScope reports these settings before sending the request.
It also rejects documents directly in assistant messages and non-empty citations
on user text, including within search results and document content. Send documents in user messages.

To retain sampling settings on a model or gateway that supports the older API,
set `anthropic-version` explicitly:

```java
import io.agentscope.core.model.GenerateOptions;

GenerateOptions legacyOptions = GenerateOptions.builder()
    .additionalHeader("anthropic-version", "2023-06-01")
    .temperature(0.2)
    .build();
```

Pass these options to `AnthropicChatModel.Builder.defaultOptions(legacyOptions)` or
to a single model call. A version set on a single call takes precedence over
the model default, regardless of header-name casing. Omit the version header to
use the default, or supply a nonblank value. The same rules apply to streaming
and non-streaming calls.

Custom formatters that construct SDK messages can use `MessageParam.ofUser(...)`,
`MessageParam.ofAssistant(...)` or the corresponding `…OfContentBlockParams(...)`
factories. Start-of-conversation system instructions continue to use the top-level
`system` field.

When the service includes an error code or request ID in an HTTP failure,
AgentScope includes the available fields in the reported error.

## Prompt caching

Enable automatic prompt-caching breakpoints per request or via `defaultOptions` with
`GenerateOptions.builder().cacheControl(true).build()`, and optionally configure `cacheTtl("1h")` on
`AnthropicChatModel.builder()` (defaulting to Anthropic's 5-minute ephemeral cache).
The built-in formatters reserve space for explicit breakpoints on tools, the system prompt,
and conversation messages, including a top-level `cache_control` supplied through
`additionalBodyParams`. AgentScope uses the remaining slots in order for the last eager client tool,
the leading system prompt, and the latest eligible conversation message. When the supplied
breakpoints exceed four, AgentScope logs a warning and sends them unchanged. The provider
decides whether to accept the request.

`MessageMetadataKeys.CACHE_CONTROL` controls where the built-in formatters place breakpoints:

- `true` places a breakpoint on the last eligible block of the message or the leading
  `SYSTEM` prompt, even when automatic placement is disabled.
- `false` skips that message or leading `SYSTEM` prompt when placing a breakpoint.
  A later breakpoint can still cache the prefix that contains it.

With automatic placement enabled, the formatters look backward past excluded messages and
thinking-only messages. Setting `GenerateOptions.cacheControl` to `null` or `false` disables
AgentScope's automatic placement. Subclasses inherit the built-in cache policy unless they
override a legacy hook such as `format(List)` or `applyCacheControl(List)`. A formatter that
overrides an options-aware formatting hook uses the request-scoped path.

## Server-side tools

Anthropic built-in tools run on Anthropic's infrastructure instead of the local AgentScope toolkit.
Build a strongly typed SDK tool definition, then wrap the resulting `ToolUnion` with
`AnthropicServerTool.of(...)`:

```java
import com.anthropic.models.messages.ToolUnion;
import com.anthropic.models.messages.WebSearchTool20250305;
import io.agentscope.extensions.model.anthropic.tool.AnthropicServerTool;

AnthropicChatModel model = AnthropicChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName("claude-sonnet-4.5")
    .addServerTool(AnthropicServerTool.of(
        ToolUnion.ofWebSearchTool20250305(WebSearchTool20250305.builder().build())))
    .build();
```

Server tools can be combined with local function tools. Anthropic selects tools by name, so a name
collision fails fast. `AnthropicServerTool.of(...)` accepts SDK built-in tools only, not custom
client tools.

### Extended thinking

Use adaptive thinking on models that support it. For models that require manual extended thinking,
set `thinkingBudget(2048)` to send `thinking: {"type": "enabled", "budget_tokens": 2048}`.
`thinkingBudget` must be at least 1024 tokens; smaller values fail locally. For ordinary manual
thinking, also set `maxTokens` higher than the thinking budget. Interleaved thinking permits a
budget larger than `maxTokens`, so AgentScope leaves that model-dependent validation to the API.
Check [Anthropic's thinking documentation](https://platform.claude.com/docs/en/build-with-claude/extended-thinking)
for supported modes and budget rules for your model.

A per-call `thinkingBudget` or explicit `thinking` additional body parameter replaces the entire
default thinking configuration. Do not set both in the same `GenerateOptions`. For example,
`additionalBodyParam("thinking", Map.of("type", "disabled"))` overrides a default manual budget
without inheriting `budget_tokens`.

Manual thinking supports only `ToolChoice.Auto` and `ToolChoice.None`. When it is active, the
adapter converts `ToolChoice.Specific` and `ToolChoice.Required` to `Auto`, including automatic
structured-output retries. The thinking configuration and `parallelToolCalls` setting remain
unchanged. Tool selection follows the model's decision and the structured-output prompt.

Thinking, text, server tool calls/results, and local tool calls retain their interleaved order
through reasoning accumulation and subsequent requests.
Keep the returned `ThinkingBlock` metadata when saving conversation history or sending tool
results back. It carries the native thinking signatures and redacted blocks needed for a round
trip. Malformed Anthropic-owned metadata fails locally with an actionable error; restore the
original signed block or remove the affected turn and its tool results from history. Silently
converting a damaged signed block to text cannot repair the signature.

### Bearer token authentication

For an Anthropic-compatible gateway that requires `Authorization: Bearer <token>`, set
`authToken` on the model builder:

```java
AnthropicChatModel model = AnthropicChatModel.builder()
    .baseUrl("https://gateway.example.com/anthropic")
    .authToken(System.getenv("ANTHROPIC_AUTH_TOKEN"))
    .modelName("claude-sonnet-4.5")
    .build();
```

Pass the token without the `Bearer ` prefix; the SDK adds it. `apiKey` sets `X-Api-Key`,
while `authToken` sets `Authorization`. Configure only one: setting both causes model
construction to fail with an `IllegalArgumentException`.
Configure authentication through the builder rather than `GenerateOptions.additionalHeaders`,
because the SDK owns these authentication headers.

## Spring Boot

Spring Boot applications can use the Anthropic starter:

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-anthropic-spring-boot-starter</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

To use a gateway with bearer token authentication:

```yaml
agentscope:
  model:
    provider: anthropic
  anthropic:
    base-url: https://gateway.example.com/anthropic
    auth-token: ${ANTHROPIC_AUTH_TOKEN}
    model-name: claude-sonnet-4.5
```

`agentscope.anthropic.auth-token` is optional. An unset or blank value leaves bearer
authentication disabled. Existing `agentscope.anthropic.api-key` configuration remains supported,
but configuring both nonblank credentials causes startup to fail. Builder customizers run before
validation and can clear a credential with `apiKey(null)` or `authToken(null)`.

Full builder options, formatters, credentials, and registry context details are covered in [Model](/dev/en/docs/building-blocks/model).
