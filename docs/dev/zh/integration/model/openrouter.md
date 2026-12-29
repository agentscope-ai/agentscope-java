---
title: OpenRouter
en_link: /dev/en/integration/model/openrouter
---

`agentscope-extensions-model-openai` 通过 OpenAI 兼容模型栈提供 OpenRouter 的一等支持。引入 OpenAI 模型扩展模块后，可以通过 `ModelRegistry` 使用 `openrouter:<model>`。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-openai</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

设置 `OPENROUTER_API_KEY` 后，使用 `openrouter:<model>` 字符串 id：

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("openrouter:anthropic/claude-sonnet-4") // 底层由 ModelRegistry.resolve(modelId) 解析
    .build();
```

Provider 默认使用 `https://openrouter.ai/api/v1`，发送请求前只会去掉 `openrouter:` 前缀（保留 `:free`、`:thinking` 等变体后缀），并复用 `OpenAIChatFormatter`（包含现有的 `reasoning_details` 处理）。

## 默认归因请求头

默认会携带以下请求头：

- `HTTP-Referer: https://github.com/agentscope-ai/agentscope-java`
- `X-Title: AgentScope Java`

可以在 `ModelCreationContext` 或单次请求的 `GenerateOptions.builder().additionalHeader(...)` 中按大小写不敏感的方式覆盖。同一个构造器中重复设置同名请求头时，使用最后一次设置的名称大小写和值。替换默认标题头时请覆盖 `X-Title` 而不是 `X-OpenRouter-Title`（否则两个头会同时发送）；当前也不支持传 `null` 来删除默认请求头（会在 `ReactorNettyHttpTransport` 设置 Netty header 时触发包装为 `OpenAIException` 的 `NullPointerException`）。

## 类型化路由与压缩参数

使用 `OpenRouterOptions` 配置备用模型 `models`、`provider` 路由偏好（例如 `zdr`、`quantizations`、`data_collection`、`sort` 和 `max_price`）以及上下文 `transforms`：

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

需要按单次请求覆盖时，可以把 `routing.toBodyParams()` 传给 `GenerateOptions.builder().additionalBodyParams(...)`。请注意以下行为：

- **`provider` 按整对象浅替换：** `GenerateOptions.mergeOptions` 对 `additionalBodyParams` 仅做顶层 key 浅覆盖，不会深合并嵌套对象。建议通过 `routing.toBuilder()` 和 `ProviderPreferences.toBuilder()`（以及 `MaxPrice.toBuilder()`）基于基线配置派生副本，避免静默丢失 `zdr`、`data_collection` 等约束。另外 `OpenAIRequest` 不会省略 `@JsonAnyGetter` Map 中的 `null` 值，传 `additionalBodyParam("provider", null)` 会发出 `"provider": null` 而非清除默认值。
- **配合 `ModelRegistry` 缓存：** 由于 `OpenRouterOptions` 作为 `ModelCreationContext` 组件传入，开启 `CachePolicy.ENABLED` 时必须同时显式指定 `.cacheId(...)`。
- **`model` 与 `models` 并存：** `OpenAIChatModel` 始终会写入 `"model"`，并把 `"models"` 平铺在顶层。请使用 OpenRouter 格式（不含 `openrouter:` 前缀）填写备用模型列表，并遵循 OpenRouter 的 fallback 顺序与数量规则。
- **fallback 与动态路由溯源风险：** 当前响应溯源使用请求侧的 `modelName` 而非 `response.getModel()`。无论是配置 `models` 回退，还是使用 `openrouter/auto` 等动态路由器，其返回的 `reasoning_details` 或 `thought_signature` 都可能被标记为主模型/路由模型溯源（仅依赖上游返回特定 HTTP 400 文案时的单次降级重试兜底）。
- **`transforms`、`plugins` 与空白值：** 显式传入空的 `transforms` 列表会发送 `"transforms": []`，不设置则省略该字段。OpenRouter 仅对 8k 及以下上下文的端点默认开启 middle-out 压缩，并推荐使用 `plugins: [{"id": "context-compression", "enabled": false}]`（可通过 `GenerateOptions.builder().additionalBodyParam("plugins", ...)` 传入）显式关闭默认压缩。`dataCollection` 和 `sort` 传入空白字符串会被视为未设置并省略。

## 兼容性说明

由于 OpenRouter 后端会路由到多种上游模型与服务商，`nativeStructuredOutput` 和 `supportsToolChoiceSpecific` 默认为 `false`，以确保走通用 fallback 行为。确认目标模型与上游服务商支持时，可通过 `ModelCreationContext` 的 `nativeStructuredOutput`、`supportsToolChoiceSpecific` 选项按需开启。

复用 `OpenAIChatFormatter` 会在流式请求中发送 `stream_options: {"include_usage": true}`。直连 OpenRouter 时流式响应默认已返回 usage，配合 `provider.require_parameters(true)` 或较严格的代理网关时需留意该字段。

通过代理或网关访问时，可以通过 `ModelCreationContext` 传入 `baseUrl`、`endpointPath`、`GenerateOptions` 或自定义 `Formatter`。
