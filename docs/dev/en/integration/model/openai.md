---
title: OpenAI
zh_link: /dev/zh/integration/model/openai
---

`agentscope-extensions-model-openai` integrates OpenAI Chat Completions-style models. It is also the module to use for OpenAI-compatible endpoints such as DeepSeek, GLM, Kimi, MiniMax, and similar services when their wire format follows the OpenAI API.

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

## Tool parameter schemas

Before tools are sent, `OpenAIChatFormatter` checks each tool's parameter schema: when it contains `$defs` / `definitions` blocks, resolvable local `$ref` references are inlined and the definition blocks are removed, because many OpenAI-compatible endpoints reject schemas that contain references. Schemas without definition blocks are sent unchanged. Schemas generated from Java classes (for example by Jackson or victools) commonly use `$defs`, so no manual preprocessing is needed.

Schemas that use `$dynamicRef`, `$recursiveRef`, anchors, or a root or nested `$id` are sent unchanged so their references remain valid. For ordinary circular `$ref` chains, the repeated reference becomes a plain object schema. This relaxes validation at that point. Instance values (`default`, `const`, `enum`, `example`, `examples`) and `dependentRequired` are kept verbatim. Formatters that extend `OpenAIChatFormatter` (DeepSeek, Kimi, GLM, MiniMax) inherit the same behavior.

## Refusal responses

When a Chat Completions response includes `message.refusal` or streaming `delta.refusal`, the refusal text is preserved as assistant text. Streaming fragments are concatenated in order. If ordinary `content` and `refusal` appear together, both are kept, with `content` first within that response or chunk.

A response containing non-empty refusal text has `openai.refusal=true` in its `ChatResponse` metadata. The marker also reaches the final `Msg` returned by `call()` or `streamEvents()`:

```java
boolean refused = Boolean.TRUE.equals(reply.getMetadata().get("openai.refusal"));
String text = reply.getTextContent();
```

The provider's finish reason is preserved. This handling does not change structured-output validation or retry policies.

## Reasoning metadata isolation

Assistant responses from `OpenAIChatModel` record lightweight provenance metadata (`_model_provider`, `_model_name`, and an opaque hashed `_model_endpoint` fingerprint; unset `baseUrl` resolves to `https://api.openai.com/v1`). On outbound requests, `OpenAIChatFormatter` and `OpenAIMultiAgentFormatter` replay model-bound reasoning metadata (`reasoning_details` and tool-call `thought_signature`) only when provenance matches the target `(provider, model, endpoint)`, no reset boundary covers the message, and `reasoning_details[].type` is valid. Otherwise those model-bound fields are stripped on request-local DTO copies while preserving portable `reasoning_content`, text content, tool calls, and persisted `Msg` history.

If the same model/endpoint still rejects replayed reasoning metadata with HTTP 400 before first output (for example, `invalid_encrypted_content`), `OpenAIChatModel` retries once without model-bound reasoning metadata and stamps `_reasoning_replay_reset=true` on the repaired response.

### Upgrading persisted pending signed tool calls

History persisted before provenance tagging was introduced has no `_model_*` metadata and fails the provenance check by default. When upgrading a persisted session paused mid-tool-call on a model that requires `thought_signature` on the next tool-result submission, backfill the session's known pre-upgrade `(provider, model, endpoint)` onto pending signed calls before resuming:

```java
import io.agentscope.core.model.ModelProvenance;
import io.agentscope.extensions.model.openai.formatter.OpenAIReasoningReplayPolicy;

List<Msg> upgraded = ModelProvenance.backfillPendingToolCallProvenance(
    persistedMessages,
    OpenAIReasoningReplayPolicy.PROVIDER_OPENAI,
    previousModelName,
    OpenAIReasoningReplayPolicy.endpointFingerprint(previousBaseUrl));
```

Because provenance is attached to the session's pending tool call rather than the target model, resuming on the same model and endpoint preserves the signature while routing to any unrelated model or endpoint strips it.

## Explicit prompt caching

`OpenAIChatModel` supports explicit input prefix caching on OpenAI-compatible endpoints such as Alibaba Cloud Bailian Qwen4 (`compatible-mode/v1`):

```java
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.PromptCacheConfig;
import io.agentscope.core.model.PromptCacheTtl;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.util.List;
import java.util.Map;

OpenAIChatModel model =
        OpenAIChatModel.builder()
                .apiKey(System.getenv("DASHSCOPE_API_KEY"))
                .baseUrl("https://<WorkspaceId>.cn-beijing.maas.aliyuncs.com/compatible-mode/v1")
                .modelName("qwen4-max")
                .stream(true)
                .generateOptions(
                        GenerateOptions.builder()
                                .promptCache(PromptCacheConfig.autoCache(PromptCacheTtl.ONE_HOUR))
                                .build())
                .build();

Msg userMsg =
        Msg.builder()
                .role(MsgRole.USER)
                .content(
                        List.of(
                                TextBlock.builder().text(longDocument).build(),
                                TextBlock.builder().text("Summarize the document.").build()))
                .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                .build();
```

Protocol details:
- `GenerateOptions.promptCache(...)` maps `autoCache=true` to `prompt_cache_options.mode = "implicit"` (automatic explicit caching at the end of input) and `autoCache=false` to `mode = "explicit"` (manual breakpoints only), with optional `ttl` (`"5m"` / `"1h"`).
- Manual message breakpoints (`CACHE_CONTROL = true`) and intra-message block breakpoints (`CACHE_BREAKPOINT_BLOCKS`) emit `prompt_cache_breakpoint: {"mode": "explicit"}` on content parts in both single-agent and multi-agent formatters. If an older message also carries `cache_control`, AgentScope normalizes markers to `prompt_cache_breakpoint` when `promptCache` is configured so requests do not mix both syntaxes.
- Streaming requests enable `stream_options.include_usage` by default. Supply `additionalBodyParam("stream_options", ...)` to replace the whole options object.
- A block index for a tool result marks the complete converted `ToolResultBlock`, including all of its output parts.
- Do not combine `GenerateOptions.promptCache(...)` with legacy `GenerateOptions.cacheControl(true)`. For cross-protocol options, `ChatUsage` breakdowns, and Qwen4 limits, see [Model](/dev/en/docs/building-blocks/model).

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
