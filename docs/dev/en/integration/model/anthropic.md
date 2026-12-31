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

## Explicit prompt caching

`AnthropicChatModel` supports explicit prompt caching for Claude models and Anthropic-compatible endpoints such as Alibaba Cloud Bailian Qwen4 (`/apps/anthropic`):

```java
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.PromptCacheConfig;
import io.agentscope.core.model.PromptCacheTtl;
import io.agentscope.extensions.model.anthropic.AnthropicChatModel;
import java.util.List;
import java.util.Map;

AnthropicChatModel model =
        AnthropicChatModel.builder()
                .apiKey(System.getenv("DASHSCOPE_API_KEY"))
                .baseUrl("https://<WorkspaceId>.cn-beijing.maas.aliyuncs.com/apps/anthropic")
                .modelName("qwen4-max")
                .stream(true)
                .defaultOptions(
                        GenerateOptions.builder()
                                .promptCache(PromptCacheConfig.autoCache(PromptCacheTtl.ONE_HOUR))
                                .build())
                .build();

Msg systemMsg =
        Msg.builder()
                .role(MsgRole.SYSTEM)
                .content(
                        List.of(
                                TextBlock.builder().text(stableInstructions).build(),
                                TextBlock.builder().text(perRequestNote).build()))
                .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                .build();
```

Protocol details:
- **Auto-cache**: `PromptCacheConfig.autoCache(...)` sets top-level `cache_control: {"type": "ephemeral", ...}` with an optional `"5m"` / `"1h"` `ttl` (omitted when using the default `5m`). Providing `additionalBodyParams("cache_control", ...)` overrides the generated top-level `cache_control`.
- **Provider-managed automatic caching**: The service places the request-level automatic breakpoint even when the final message has `CACHE_CONTROL = false`. The opt-out applies to the SDK’s legacy automatic strategy.
- **Manual breakpoints**: `MessageMetadataKeys.CACHE_CONTROL` (`true`) and `MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS` add block-level `cache_control` across system prompts, user/assistant messages, client tool-result batches, and `AnthropicMultiAgentFormatter` conversations.
- **Per-request TTL isolation**: `PromptCacheTtl` configured in `GenerateOptions.promptCache` is resolved per request without mutating shared formatter state, overriding model-level `.cacheTtl(...)` safely across concurrent calls.
- **Usage breakdown**: non-streaming and streaming (`message_start` / `message_delta`) parsers map `cache_read_input_tokens`, `cache_creation_input_tokens`, and `cache_creation.{ephemeral_5m_input_tokens, ephemeral_1h_input_tokens}` into `ChatUsage` without double-counting `prompt_tokens_details.cached_tokens`.
- **Legacy compatibility**: `GenerateOptions.cacheControl(true)` continues to tag system, tools, and the trailing message automatically (unless opted out with `MessageMetadataKeys.CACHE_CONTROL = false`), and cannot be combined with `GenerateOptions.promptCache(...)`. See [Model](/dev/en/docs/building-blocks/model) for cross-protocol limits.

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
