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

可以通过单次请求的选项或 `defaultOptions` 设置 `GenerateOptions.builder().cacheControl(true).build()` 开启自动缓存断点，也可在 `AnthropicChatModel.builder()` 上通过 `cacheTtl("1h")` 配置 TTL（默认为 Anthropic 5 分钟 ephemeral 缓存）。开启后，AgentScope 会为最后一个非延迟加载的客户端工具定义、前置系统提示词以及最近一条可缓存的对话消息打上 `cache_control` 断点，并在工具、system 与消息之间严格遵守 Anthropic 的 4 断点上限。

可通过消息元数据 `MessageMetadataKeys.CACHE_CONTROL` 进行消息级覆盖：

- `true`：即使未开启全局 `GenerateOptions.cacheControl`，也会显式为该消息（或首条 `SYSTEM` 提示词）添加 `cache_control`。
- `false`：将该消息（或首条 `SYSTEM` 提示词）排除在缓存之外；开启自动缓存时，断点会倒序回退到之前最近一条可缓存消息（例如自动跳过 Harness 尾部瞬态投影和纯 Thinking 消息）。

当 `GenerateOptions.cacheControl` 为 `null` 或 `false` 时，不会输出任何自动 `cache_control` 标记。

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
