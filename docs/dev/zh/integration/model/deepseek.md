---
title: DeepSeek
en_link: /dev/en/integration/model/deepseek
---

`agentscope-extensions-model-openai` 通过 OpenAI 兼容模型栈提供 DeepSeek 的一等支持。引入 OpenAI 模型扩展模块后，可以通过 `ModelRegistry` 使用 `deepseek:<model>`。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-openai</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

设置 `DEEPSEEK_API_KEY` 后，使用 `deepseek:<model>` 字符串 id：

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("deepseek:deepseek-flash") // 底层由 ModelRegistry.resolve(modelId) 解析
    .build();
```

Provider 默认使用 `https://api.deepseek.com`，发送请求前会去掉 `deepseek:` 前缀，并使用 `io.agentscope.extensions.model.openai.compat.deepseek` 下的 DeepSeek formatter。

## 思考模式

通过 `ModelCreationContext` 解析模型时可以开启 DeepSeek 思考模式：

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

流式调用时可以把 `ThinkingBlockDeltaEvent` 和 `TextBlockDeltaEvent` 分开渲染。

## 在对话中联网搜索

为 `deepseek-flash` 开启 `webSearch` 后，模型会自行判断是否需要搜索，由 DeepSeek 在服务端执行。用户消息中包含图片时，模型也可以按图搜索。将 `enableThinking` 设为 `true` 可以启用多步深度搜索。

```java
Model searchModel = ModelRegistry.resolve(
    "deepseek:deepseek-flash",
    ModelCreationContext.builder()
        .option("webSearch", true)
        .enableThinking(false)
        .build());
ReActAgent searchAgent = ReActAgent.builder().name("assistant").model(searchModel).build();
```

联网搜索默认关闭。开启后仍可使用工具集注册本地工具，请勿同时在请求体中手动设置 `tools`。

DeepSeek 返回搜索详情时，可从助手消息的 `getMetadata()` 读取搜索步骤和来源（`deepseek.server_tool_calls`）、引用位置（`deepseek.annotations`）及工具调用次数（`deepseek.server_tool_use`）。多轮对话请保留完整的助手消息。使用 [DeepSeek 服务端联网工具](https://api-docs.deepseek.com/zh-cn/guides/web_tools/) 只按模型 Token 用量计费。

## 直接搜索网页或图片

如果应用需要指定搜索方式、控制结果条数或只搜索图片的某个区域，可以直接使用 `DeepSeekSearchTool`。下面的示例用文字搜索一张图片，无需调用对话模型。

```java
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekSearchTool;

var search = new DeepSeekSearchTool(System.getenv("DEEPSEEK_API_KEY"));
ToolResultBlock result = search.search("text_to_image", "小熊猫", null, 1, false).block();
```

参数依次为搜索方式 `type`、搜索词 `query`、图片 `image`、结果条数 `count`（1～50，默认 10）和是否返回正文 `needContent`。搜索网页用 `text`，以文搜图用 `text_to_image`。两者都需要提供搜索词，图片参数传 `null`。

以图搜图用 `image_to_image`。图片地址（HTTP 或 HTTPS）与不含 `data:` 前缀的标准 Base64 二选一，图片大小上限为 32 MiB。还可以附带文字缩小搜索范围。下例只搜索图片中央的区域，请将示例地址替换为公网可访问的图片地址。

```java
var region = new DeepSeekSearchTool.Region(0.25, 0.25, 0.75, 0.75);
var image = new DeepSeekSearchTool.Image("https://example.org/photo.jpg", null, region);
ToolResultBlock matches = search.search("image_to_image", "背包", image, 3, true).block();
```

`image.region` 使用 0 到 1 之间的相对坐标，顺序为 `(x_min, y_min, x_max, y_max)`。搜索整张图时，区域参数传 `null`。在响应式代码中，请直接处理返回的 `Mono`，避免调用 `block()`。

通过 `result.getOutput()` 读取文字和图片内容块。将 `needContent` 设为 `true` 可获取网页正文，图片搜索会保留正文中的图文顺序。搜索成功后，`result.getMetadata().get("results")` 中包含与输出对应的结果，可查看来源网页及可用的图片、缩略图临时链接。DeepSeek 的临时链接有效期为 7 天。

要让智能体调用同一个 `deepseek_search` 工具，可以用 `toolkit.registerTool(search)` 注册，再将工具集传给智能体。直接调用和通过工具集调用都使用 [DeepSeek Search API](https://api-docs.deepseek.com/zh-cn/guides/search/)。只有成功且至少返回一条结果的请求才计费，文本和图片搜索同价。

### 去除相似图片

图片去重默认关闭。`withImageDeduplication()` 返回一个开启去重的新工具实例。可以直接调用它，也可以用 `toolkit.registerTool(filteredSearch)` 注册它。

```java
var filteredSearch = search.withImageDeduplication();
ToolResultBlock filtered = filteredSearch.search("text_to_image", "小熊猫", null, 3, false).block();
```

工具只比较同一次 `text_to_image` 或 `image_to_image` 搜索中 DeepSeek 返回的缩略图。相似图片中只保留排名最高的一张，无法比较的图片也会保留。下载缩略图会增加耗时，工具不会额外搜索来补足条数。

去重后的结果保存在 `filtered.getMetadata().get("results")` 中。只有实际移除图片时，`filtered.getMetadata().get("raw_results")` 才会保留原始列表。

运行 `DeepSeekSearchExample` 时加上 `--deduplicate` 即可请求三条结果并开启去重。

## 兼容性说明

DeepSeek 兼容 formatter 会保留 DeepSeek 兼容的消息字段，包括 `system` 角色和支持的 `name` 字段。它会对所有 assistant 轮次完整回传 `reasoning_content`——包括框架合成的、不含思考内容的消息，这类消息会被补齐空字符串，避免携带 `tools` 的请求被 HTTP 400 拒绝。

DeepSeek 稳定端点默认不使用工具 schema 的 `strict` 字段，因此默认 formatter 会省略 `strict`，即使工具注册时开启了严格 schema 校验。结构化输出默认使用 AgentScope 的 fallback 行为；只有在你明确确认兼容端点支持 native structured output 时才需要手动开启。

使用 beta 或其他兼容端点时，可以通过 `ModelCreationContext` 传入 `baseUrl`、`endpointPath`、生成参数或 formatter 覆盖。
