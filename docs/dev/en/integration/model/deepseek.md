---
title: DeepSeek
zh_link: /dev/zh/integration/model/deepseek
---

`agentscope-extensions-model-openai` provides first-class DeepSeek support through the OpenAI-compatible model stack. Add the OpenAI model extension module, then use `deepseek:<model>` with `ModelRegistry`.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-openai</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

Set `DEEPSEEK_API_KEY`, then use the `deepseek:<model>` id:

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("deepseek:deepseek-flash") // Resolved internally by ModelRegistry.resolve(modelId)
    .build();
```

The provider defaults to `https://api.deepseek.com`, strips the `deepseek:` prefix before sending the model name, and uses the DeepSeek formatter from `io.agentscope.extensions.model.openai.compat.deepseek`.

## Thinking mode

Enable DeepSeek thinking mode through `ModelCreationContext` when resolving the model:

```java
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;

Model model = ModelRegistry.resolve(
    "deepseek:deepseek-flash",
    ModelCreationContext.builder()
        .enableThinking(true)
        .build());
```

Streaming callers can render `ThinkingBlockDeltaEvent` separately from `TextBlockDeltaEvent`.

## Web search in a conversation

Enable `webSearch` on `deepseek-flash` to let the model decide when to search. DeepSeek runs the search on its servers. If the user message contains an image, the model can search by image. Set `enableThinking(true)` for multi-step research.

```java
Model searchModel = ModelRegistry.resolve(
    "deepseek:deepseek-flash",
    ModelCreationContext.builder()
        .option("webSearch", true)
        .enableThinking(false)
        .build());
ReActAgent searchAgent = ReActAgent.builder().name("assistant").model(searchModel).build();
```

Search is off by default. With `webSearch` enabled, register any local tools through the toolkit and omit the raw `tools` request parameter.

When DeepSeek returns search details, the assistant message's `getMetadata()` includes `deepseek.server_tool_calls` for search steps and sources, `deepseek.annotations` for citations, and `deepseek.server_tool_use` for usage counts. Keep the original assistant message in the conversation history. DeepSeek charges only for model tokens when using [server-side web tools](https://api-docs.deepseek.com/guides/web_tools/).

## Search for pages or images directly

Use `DeepSeekSearchTool` when your application needs to choose the search mode, limit the results, or search a specific part of an image. This example requests one image without calling a chat model.

```java
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekSearchTool;

var search = new DeepSeekSearchTool(System.getenv("DEEPSEEK_API_KEY"));
ToolResultBlock result = search.search("text_to_image", "red panda", null, 1, false).block();
```

The arguments are `type`, `query`, `image`, `count` (1–50, default 10), and `needContent`. Use `text` to find pages or `text_to_image` to find images by keyword. Both require a query and take a null image.

For `image_to_image`, supply either an HTTP(S) URL or standard Base64 without the `data:` prefix. The image size limit is 32 MiB. The optional query narrows the search. The example below searches the center of the image. Replace the URL with a publicly accessible image.

```java
var region = new DeepSeekSearchTool.Region(0.25, 0.25, 0.75, 0.75);
var image = new DeepSeekSearchTool.Image("https://example.org/photo.jpg", null, region);
ToolResultBlock matches = search.search("image_to_image", "backpack", image, 3, true).block();
```

`image.region` uses relative coordinates `(x_min, y_min, x_max, y_max)` from 0 to 1. Pass `null` for the whole image. In reactive code, compose the returned `Mono` instead of calling `block()`.

Read text and image blocks from `result.getOutput()`. Set `needContent` to `true` to include page content. Image searches preserve the order of text and images in that content. On success, `result.getMetadata().get("results")` provides the results shown in the output, including source pages and any temporary image and thumbnail links. DeepSeek's temporary links expire after seven days.

To let an agent call the same `deepseek_search` tool, register it with `toolkit.registerTool(search)` and pass the toolkit to the agent. Both direct calls and calls through this toolkit use the [Search API](https://api-docs.deepseek.com/guides/search/). DeepSeek bills each successful request with at least one result at the same rate for text and images.

### Remove similar images

Image deduplication is off by default. `withImageDeduplication()` returns a new tool instance with deduplication enabled. Call it directly or register it with `toolkit.registerTool(filteredSearch)`.

```java
var filteredSearch = search.withImageDeduplication();
ToolResultBlock filtered = filteredSearch.search("text_to_image", "red panda", null, 3, false).block();
```

The tool compares only the thumbnails DeepSeek returns in a single `text_to_image` or `image_to_image` search. It keeps the highest-ranked image among near-duplicates and any images it cannot compare. Downloading thumbnails takes extra time. The tool makes no additional searches to replace removed results.

Read the filtered results from `filtered.getMetadata().get("results")`. The tool saves the original list in `filtered.getMetadata().get("raw_results")` only if it removes an image.

Run `DeepSeekSearchExample` with `--deduplicate` to request three results and enable deduplication.

## Compatibility notes

The DeepSeek compatibility formatter preserves DeepSeek-compatible message fields, including `system` roles and supported `name` fields. It fully passes back `reasoning_content` for every assistant turn — including framework-synthesized messages without thinking content, which are backfilled with an empty string so tool-carrying requests are not rejected with HTTP 400 (issue #3246).

DeepSeek's stable endpoint does not use the tool schema `strict` field by default, so the default formatter omits `strict` even when a tool is registered with strict schema validation. Structured output uses the normal AgentScope fallback behavior unless you explicitly configure native structured output for a compatible endpoint.

For beta or compatible endpoints, pass `baseUrl`, `endpointPath`, generation options, or formatter overrides through `ModelCreationContext`.
