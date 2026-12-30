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

### 扩展思考

对于支持 adaptive thinking 的模型，使用 adaptive 模式。对于要求 manual extended thinking 的模型，
设置 `thinkingBudget(2048)` 会发送 `thinking: {"type": "enabled", "budget_tokens": 2048}`。
`thinkingBudget` 至少为 1024 tokens，更小的值会在本地报错。普通 manual thinking 还需要将
`maxTokens` 设置得高于 thinking budget。Interleaved thinking 允许 budget 大于 `maxTokens`，
因此 AgentScope 将这项与模型相关的校验交给 API。请查阅
[Anthropic thinking 文档](https://platform.claude.com/docs/en/build-with-claude/extended-thinking)
确认所用模型支持的模式和预算规则。

单次调用中的 `thinkingBudget` 或显式 `thinking` additional body parameter 会替换整个默认
thinking 配置。不要在同一个 `GenerateOptions` 中同时设置两者。例如，
`additionalBodyParam("thinking", Map.of("type", "disabled"))` 会覆盖默认的 manual budget，
不会继承 `budget_tokens`。

Manual thinking 仅支持 `ToolChoice.Auto` 和 `ToolChoice.None`。启用时，适配器会将
`ToolChoice.Specific` 和 `ToolChoice.Required` 转为 `Auto`，包括结构化输出的自动重试。
thinking 配置和 `parallelToolCalls` 设置保持不变，工具选择由模型根据结构化输出提示决定。

Thinking、文本、服务端工具调用及结果、本地工具调用在推理聚合和后续请求中会保留交错顺序。
保存对话历史或回传工具结果时，请保留返回的 `ThinkingBlock` metadata，其中包含多轮往返所需的
原生思考签名和 redacted blocks。如果 Anthropic 专属 metadata 损坏，会在本地给出明确错误；
请恢复原始签名块，或从历史中移除受影响的轮次及其工具结果。将损坏的签名块静默转换为文本无法修复签名。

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
