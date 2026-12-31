---
title: OpenAI Official
en_link: /dev/en/integration/model/openai-official
---

# OpenAI Official 模型

`agentscope-extensions-model-openai-official` 通过官方 OpenAI Java SDK 集成 OpenAI 模型。暂时只支持 Responses API，未来会考虑支持 Chat Completions API。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-openai-official</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

设置 `OPENAI_API_KEY` 后，使用 `openai-official:<model>` 字符串 id：

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("openai-official:gpt-4o")
    .build();
```

## 显式 Builder

需要自定义 base URL、多 Agent formatter 时使用 Builder：

```java
import io.agentscope.extensions.model.openaiofficial.OpenAIResponsesChatModel;

OpenAIResponsesChatModel model = OpenAIResponsesChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName("gpt-4o")
    .stream(true)
    .build();
```

## 服务端内置工具

OpenAI 官方文档: https://developers.openai.com/api/docs/guides/tools#available-tools

Responses API 的 provider-executed built-in tools 可通过 `serverTools` 启用：

```java
import com.openai.models.responses.Tool;
import com.openai.models.responses.WebSearchTool;
import io.agentscope.extensions.model.openaiofficial.tool.OpenAIServerTool;

OpenAIResponsesChatModel model = OpenAIResponsesChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName("gpt-5")
    .serverTools(List.of(OpenAIServerTool.of(
        Tool.ofWebSearch(WebSearchTool.builder()
            .type(WebSearchTool.Type.WEB_SEARCH)
            .build()))))
    .build();
```

支持 `web_search`、`code_interpreter`、`image_generation` 和 `tool_search`。

模型返回的内置工具调用和结果会保留为 server-tool 标记的 `ToolUseBlock` / `ToolResultBlock`，并将原始 Responses item 存至 metadata 在后续轮次回放。

`tool_search` 仅支持 "Hosted" 模式，暂不支持 "Client-executed" 模式。 可为单个本地函数工具标注 `@Tool(deferLoading = true)`，其参数 schema 会延迟到模型通过 hosted tool search 加载时才进入上下文。未标注的工具保持立即可用；配置了 `deferLoading` 但未启用 `tool_search` server tool 时会快速失败。

消息 annotations（包括 `container_file_citation`）会保留在 `openai.response.citations` 响应 metadata 中。Code Interpreter 的图片输出会表示为带 `URLSource` 的 `DataBlock`，容器 ID 会保留在工具结果 metadata 中。

`image_generation` 的结果会映射为带 `Base64Source` 的 `DataBlock`。启用 `partial_images` 后，每个 `response.image_generation_call.partial_image` 事件会以 `RUNNING` 状态的 server-tool result 输出预览 `DataBlock`，terminal response 会用最终图片替换它。

## Spring Boot

Spring Boot 应用可以使用 OpenAI Official starter：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-openai-official-spring-boot-starter</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

```yaml
agentscope:
  model:
    provider: openai-official
  openai-official:
    api-key: ${OPENAI_API_KEY}
    model-name: gpt-4o
```

## 推理

通过 `GenerateOptions.reasoningEffort` 控制推理力度（`low` / `medium` / `high` / `minimal`）。要在响应中看到推理内容，需显式开启 `reasoning.summary`：

```java
GenerateOptions options = GenerateOptions.builder()
    .reasoningEffort("high")
    .additionalBodyParam("reasoning.summary", "auto")
    .build();
```

前序轮次的加密推理内容会通过 `Msg.metadata` 自动在多轮对话中回放，无需手动管理。

## 显式前缀缓存

`OpenAIResponsesChatModel` 在阿里云百炼 Qwen4 等 OpenAI 兼容 Responses 端点支持显式输入前缀缓存：

```java
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.PromptCacheConfig;
import io.agentscope.core.model.PromptCacheTtl;
import io.agentscope.extensions.model.openaiofficial.OpenAIResponsesChatModel;
import java.util.List;
import java.util.Map;

OpenAIResponsesChatModel model =
        OpenAIResponsesChatModel.builder()
                .apiKey(System.getenv("DASHSCOPE_API_KEY"))
                .baseUrl("https://<WorkspaceId>.cn-beijing.maas.aliyuncs.com/compatible-mode/v1")
                .modelName("qwen4-max")
                .stream(true)
                .generateOptions(
                        GenerateOptions.builder()
                                .promptCache(PromptCacheConfig.manualOnly(PromptCacheTtl.ONE_HOUR))
                                .build())
                .build();

Msg inputWithBreakpoint =
        Msg.builder()
                .role(MsgRole.USER)
                .content(
                        List.of(
                                TextBlock.builder().text(longDocument).build(),
                                TextBlock.builder().text("这篇文档的核心结论是什么？").build()))
                .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                .build();
```

协议映射细节：
- `PromptCacheConfig` 会把 `autoCache=true` 映射为 `prompt_cache_options.mode = "implicit"`，把 `autoCache=false`（或未开启 `autoCache` 的仅 TTL 配置）显式映射为 `mode = "explicit"`，并附带可选 `ttl`（`"5m"` 或 `"1h"`）。若同时通过 `additionalBodyParams("prompt_cache_options", ...)` 传参，手动参数优先级更高。
- 整条消息断点（`CACHE_CONTROL = true`）与内容块断点（`CACHE_BREAKPOINT_BLOCKS`）会在单 Agent 和 `ResponsesMultiAgentFormatter` 路径中为 `input_text`、`input_image`、`input_file` 项附加 `prompt_cache_breakpoint: {"mode": "explicit"}`。
- 显式断点必须位于消息内容项上。直接标记工具调用、工具结果或回放的推理项会报错。对于包含工具调用的 assistant 消息，请用块索引标记文本。
- 响应中的缓存读取量（`input_tokens_details.cached_tokens`）、写入总量以及分 TTL 创建明细（`cache_write_tokens_details.ttl_5m_tokens` / `ttl_1h_tokens`）会统一解析到 `ChatUsage`；服务端回传的 `prompt_cache_options` 会记录到响应 metadata 的 `openai.response.prompt_cache_options`。通用配置与 Qwen4 限制见 [模型](/dev/zh/docs/building-blocks/model)。

## 兼容性说明

本模块通过 OpenAI Java SDK 集成，暂时只支持 Responses API，未来会考虑支持 Chat Completions API。显式前缀缓存请使用 `GenerateOptions.promptCache`；旧版 `cacheControl` 以及以下选项**不支持**，设置非空值时会 fail-fast：`frequencyPenalty`、`presencePenalty`、`topK`、`seed`、`cacheControl`、`thinkingBudget`、`endpointPath`、每请求级 `additionalHeaders` 和 `additionalQueryParams`。

Responses 专有参数通过 `GenerateOptions.additionalBodyParams` 白名单键透传：`reasoning.summary`、`reasoning.context`、`reasoning.mode`、`service_tier`、`prompt_cache_key`、`prompt_cache_options`、`max_tool_calls`、`safety_identifier`、`store`、`previous_response_id`。

`store` 控制服务端响应存储，默认为 `false`。如需使用 OpenAI 服务端会话续链，先存储第一轮响应，从响应 metadata 的 `openai.response.id` 读取 ID，并在后续请求中传入 `previous_response_id`。使用 `previous_response_id` 时应只发送本轮新增 input，不要重复完整会话历史。

原生结构化输出默认开启（`supportsNativeStructuredOutput()` 返回 `true`）。SDK 重试已禁用（`maxRetries=0`），重试由 AgentScope 管理。
