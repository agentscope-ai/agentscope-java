---
title: Anthropic
en_link: /dev/en/integration/model/anthropic
---

`agentscope-extensions-model-anthropic` 接入 Anthropic Claude Model，并提供 Anthropic 专属 formatter 和请求 DTO 支持。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-anthropic</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

设置 `ANTHROPIC_API_KEY` 后，使用 `anthropic:<model>` 字符串 id：

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("anthropic:claude-sonnet-4.5") // 底层由 ModelRegistry.resolve(modelId) 解析
    .build();
```

## 显式 builder

需要自定义 endpoint、formatter、transport、prompt caching、thinking 或生成参数时，使用 builder：

```java
import io.agentscope.extensions.model.anthropic.AnthropicChatModel;

AnthropicChatModel model = AnthropicChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName("claude-sonnet-4.5")
    .stream(true)
    .build();
```

## Messages API 版本

请求默认使用 Anthropic API `2026-10-21`。该版本拒绝 `temperature`、
`top_p` 和 `top_k`，包括通过 `additionalBodyParam` 配置的值。
AgentScope 会在发送请求前报告这些配置。该版本也拒绝 assistant 消息中直接包含文档，
以及 user 文本带有非空引用的情况，包括搜索结果和文档内容中的文本。请将文档放在 user 消息中。

如果模型或网关支持旧版 API，可以显式设置 `anthropic-version` 来保留采样设置：

```java
import io.agentscope.core.model.GenerateOptions;

GenerateOptions legacyOptions = GenerateOptions.builder()
    .additionalHeader("anthropic-version", "2023-06-01")
    .temperature(0.2)
    .build();
```

可将这些选项传给 `AnthropicChatModel.Builder.defaultOptions(legacyOptions)`，
也可在单次模型调用中传入。单次调用配置的版本覆盖模型默认版本，头名称不区分大小写。
省略版本头即可使用默认值。显式设置版本头时请提供非空白值。流式和非流式调用使用相同规则。

自定义 formatter 构造 SDK 消息时，可以使用 `MessageParam.ofUser(...)`、
`MessageParam.ofAssistant(...)` 或对应的 `…OfContentBlockParams(...)` 工厂方法。
对话开头的系统指令继续使用顶层 `system` 字段。

如果 HTTP 错误包含服务端错误码或请求 ID，AgentScope 会在失败信息中附上可用的字段。

## 提示词缓存（Prompt caching）

可以通过单次请求的选项或 `defaultOptions` 设置 `GenerateOptions.builder().cacheControl(true).build()` 开启自动断点。也可以在 `AnthropicChatModel.builder()` 上通过 `cacheTtl("1h")` 配置 TTL（默认使用 Anthropic 的 5 分钟临时缓存）。

内置 formatter 会先为工具、系统提示词、对话消息上的显式断点预留名额，也会计入通过 `additionalBodyParams` 传入的顶层 `cache_control`。AgentScope 按最后一个非延迟加载的客户端工具、前置系统提示词、最近一条可缓存的对话消息的顺序分配剩余自动断点。调用方提供的断点超过四个时，AgentScope 会记录警告并原样发送，由服务端决定是否接受。

可通过 `MessageMetadataKeys.CACHE_CONTROL` 控制内置 formatter 的断点位置：

- `true` 会在该消息最后一个可缓存块或首条 `SYSTEM` 提示词上设置显式断点，关闭自动断点时也生效。
- `false` 会让 formatter 在放置断点时跳过该消息或首条 `SYSTEM` 提示词。后续断点仍可能缓存包含该消息的前缀。

开启自动断点时，formatter 会倒序跳过已排除的消息和只含思考内容的消息。将 `GenerateOptions.cacheControl` 设为 `null` 或 `false` 会关闭 AgentScope 的自动断点。内置 formatter 的子类会继承缓存策略。只覆写 `format(List)` 或 `applyCacheControl(List)` 等旧扩展点时，模型继续调用原有扩展点。覆写接收请求选项的格式化入口时，模型使用请求级缓存路径。

## 服务端工具

Anthropic 内置工具由 Anthropic 在模型服务端执行，不会进入 AgentScope 本地 Toolkit。使用 SDK
的强类型工具定义构造 `ToolUnion`，再交给 `AnthropicServerTool.of(...)` 包装：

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

服务端工具可以与本地 function tools 同时配置；Anthropic 按工具名称选择工具，因此两者名称冲突时会快速
失败。`AnthropicServerTool.of(...)` 只接受 SDK 内置工具定义，不接受自定义 client tool。

### Bearer Token 鉴权

对于需要 `Authorization: Bearer <token>` 的 Anthropic 兼容网关，通过模型 builder 设置
`authToken`：

```java
AnthropicChatModel model = AnthropicChatModel.builder()
    .baseUrl("https://gateway.example.com/anthropic")
    .authToken(System.getenv("ANTHROPIC_AUTH_TOKEN"))
    .modelName("claude-sonnet-4.5")
    .build();
```

传入的 Token 不需要包含 `Bearer ` 前缀，SDK 会自动添加。`apiKey` 设置 `X-Api-Key`，
`authToken` 设置 `Authorization`；两者只能配置一个，同时配置会在创建模型时抛出
`IllegalArgumentException`。
这些鉴权请求头由 SDK 管理，请通过 builder 配置，不要通过 `GenerateOptions.additionalHeaders` 添加。

## 显式前缀缓存

`AnthropicChatModel` 在 Anthropic Claude 模型与阿里云百炼 Qwen4 Anthropic 兼容端点（`/apps/anthropic`）支持显式前缀缓存：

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

协议映射细节：
- **自动缓存**：`PromptCacheConfig.autoCache(...)` 会在请求顶层生成 `cache_control: {"type": "ephemeral", ...}`，并按配置附加 `"5m"` 或 `"1h"` 的 `ttl`。若用户同时通过 `additionalBodyParams("cache_control", ...)` 传参，以用户参数优先。
- **服务端自动缓存**：即使末尾消息设置了 `CACHE_CONTROL = false`，服务端也会按请求顶层配置设置自动断点。该元数据只用于跳过 SDK 的旧版自动标记。
- **手动断点**：`MessageMetadataKeys.CACHE_CONTROL`（`true`）与 `MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS` 支持在系统消息、user/assistant 消息、客户端工具结果批次以及 `AnthropicMultiAgentFormatter` 对话中写入内容块级 `cache_control`。
- **请求级 TTL 线程安全隔离**：`GenerateOptions.promptCache` 中的 `PromptCacheTtl` 按单次请求解析，不会修改共享 formatter 实例状态，并发请求时可安全覆盖模型级 `.cacheTtl(...)`。
- **用量明细**：非流式响应与流式事件（`message_start` / `message_delta`）均会把 `cache_read_input_tokens`、`cache_creation_input_tokens` 及 `cache_creation.{ephemeral_5m_input_tokens, ephemeral_1h_input_tokens}` 解析到 `ChatUsage`，且不会重复计入 `prompt_tokens_details.cached_tokens`。
- **旧版兼容**：原有 `GenerateOptions.cacheControl(true)` 仍会自动标记 system、tools 与末尾消息（支持在末尾消息设置 `MessageMetadataKeys.CACHE_CONTROL = false` 排除），且不能与 `GenerateOptions.promptCache(...)` 同时开启。跨协议选项与 Qwen4 限制见 [模型](/dev/zh/docs/building-blocks/model)。

## Spring Boot

Spring Boot 应用可以使用 Anthropic starter：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-anthropic-spring-boot-starter</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

通过 Bearer Token 接入网关的配置示例：

```yaml
agentscope:
  model:
    provider: anthropic
  anthropic:
    base-url: https://gateway.example.com/anthropic
    auth-token: ${ANTHROPIC_AUTH_TOKEN}
    model-name: claude-sonnet-4.5
```

`agentscope.anthropic.auth-token` 为可选配置，未设置或为空白时不启用 Bearer 鉴权。
原有的 `agentscope.anthropic.api-key` 配置仍然可用，但同时配置两个非空白凭据会导致启动失败。
Builder customizer 在校验前执行，可以通过 `apiKey(null)` 或 `authToken(null)` 清除其中一种凭据。

完整 builder 选项、formatter、credential 和 registry context 细节见 [模型](/dev/zh/docs/building-blocks/model)。
