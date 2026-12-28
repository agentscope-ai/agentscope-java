---
title: OpenRouter
zh_link: /dev/zh/integration/model/openrouter
---

`agentscope-extensions-model-openai` provides first-class OpenRouter support through the OpenAI-compatible model stack. Add the OpenAI model extension module, then use `openrouter:<model>` with `ModelRegistry`.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-openai</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

Set `OPENROUTER_API_KEY`, then use the `openrouter:<model>` id:

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("openrouter:anthropic/claude-sonnet-4") // Resolved internally by ModelRegistry.resolve(modelId)
    .build();
```

The provider defaults to `https://openrouter.ai/api/v1`, strips only the `openrouter:` prefix (preserving variant suffixes such as `:free` or `:thinking`), and reuses `OpenAIChatFormatter`, including existing `reasoning_details` handling.

## Attribution headers

By default, requests include:

- `HTTP-Referer: https://github.com/agentscope-ai/agentscope-java`
- `X-Title: AgentScope Java`

Override them case-insensitively through `GenerateOptions.builder().additionalHeader(...)` either in `ModelCreationContext` or on individual calls. Within one builder, the last assignment wins, including the spelling of the header name. To replace the default title header without sending both headers, override `X-Title` rather than `X-OpenRouter-Title`. Passing `null` as a header value is not supported for removing default headers (it triggers a `NullPointerException` wrapped as `OpenAIException` when `ReactorNettyHttpTransport` sets Netty headers).

## Typed routing and transforms

Use `OpenRouterOptions` to configure fallback `models`, `provider` routing preferences (such as `zdr`, `quantizations`, `data_collection`, `sort`, and `max_price`), and prompt `transforms`:

```java
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.extensions.model.openai.compat.openrouter.OpenRouterOptions;
import io.agentscope.extensions.model.openai.compat.openrouter.OpenRouterOptions.MaxPrice;
import io.agentscope.extensions.model.openai.compat.openrouter.OpenRouterOptions.ProviderPreferences;
import java.util.List;

OpenRouterOptions routing = OpenRouterOptions.builder()
    .models(List.of("openai/gpt-4o"))
    .provider(
        ProviderPreferences.builder()
            .zdr(true)
            .quantizations(List.of("bf16", "fp8"))
            .maxPrice(MaxPrice.builder().prompt(2.0).completion(10.0).build())
            .build())
    .transforms(List.of(OpenRouterOptions.TRANSFORM_MIDDLE_OUT))
    .build();

Model model = ModelRegistry.resolve(
    "openrouter:anthropic/claude-sonnet-4",
    ModelCreationContext.builder()
        .component(OpenRouterOptions.class, routing)
        .build());
```

For per-request overrides, pass `routing.toBodyParams()` to `GenerateOptions.builder().additionalBodyParams(...)`. Keep these behaviors in mind:

- **`provider` is replaced wholesale (shallow merge):** `GenerateOptions.mergeOptions` replaces top-level `additionalBodyParams` keys rather than deep-merging nested maps. Derive overrides with `routing.toBuilder()` and `ProviderPreferences.toBuilder()` (and `MaxPrice.toBuilder()`) so constraints such as `zdr` and `data_collection` are not silently dropped. Also note that `OpenAIRequest` does not omit `null` entries inside `@JsonAnyGetter` maps, so `additionalBodyParam("provider", null)` sends `"provider": null` rather than clearing defaults.
- **Caching with `ModelRegistry`:** Because `OpenRouterOptions` is a component on `ModelCreationContext`, enabling `CachePolicy.ENABLED` requires an explicit `.cacheId(...)`.
- **`model` and `models` coexist:** `OpenAIChatModel` always sends `"model"` alongside top-level `"models"`. List fallback model IDs in OpenRouter format (without the `openrouter:` prefix) and follow OpenRouter's fallback ordering and length rules.
- **Fallback and dynamic-router provenance caveat:** Response provenance currently records the requested `modelName` rather than `response.getModel()`. Both `models` fallback and dynamic routers such as `openrouter/auto` can return responses from a different upstream model whose `reasoning_details` or `thought_signature` metadata may be tagged with the primary/router model name (relying on the single retry fallback when an upstream HTTP 400 rejects mismatched reasoning metadata).
- **`transforms`, `plugins`, and blank strings:** An explicitly empty `transforms` list emits `"transforms": []`, while leaving `transforms` unset omits the field. OpenRouter enables default middle-out compression only on endpoints with 8k tokens or less and recommends `plugins: [{"id": "context-compression", "enabled": false}]` (passed via `GenerateOptions.builder().additionalBodyParam("plugins", ...)`) to explicitly disable default compression. Blank values passed to `dataCollection` or `sort` are treated as unset and omitted.

## Compatibility notes

Because OpenRouter routes across heterogeneous upstream models and providers, `nativeStructuredOutput` and `supportsToolChoiceSpecific` default to `false` so AgentScope uses portable fallbacks. Opt in via `ModelCreationContext` options (`nativeStructuredOutput`, `supportsToolChoiceSpecific`) when targeting models and providers that support them.

Reusing `OpenAIChatFormatter` sends `stream_options: {"include_usage": true}` on streaming requests. Direct OpenRouter calls already return usage by default, so note this if pairing with `provider.require_parameters(true)` or strict proxy gateways.

Pass `baseUrl`, `endpointPath`, `GenerateOptions`, or a custom `Formatter` through `ModelCreationContext` when connecting through a proxy or gateway.
