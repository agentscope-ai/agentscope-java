---
title: DashScope
en_link: /dev/en/integration/model/dashscope
---

`agentscope-extensions-model-dashscope` 接入阿里云 DashScope Qwen Model，包括多模态和推理能力的 Qwen 模型。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-dashscope</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

设置 `DASHSCOPE_API_KEY` 后，可以使用 `dashscope:<model>`，也可以使用 Qwen 短名：

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("dashscope:qwen-plus") // 底层由 ModelRegistry.resolve(modelId) 解析
    .build();
```

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("qwen-plus") // 底层由 ModelRegistry.resolve(modelId) 解析
    .build();
```

## 显式 builder

需要 DashScope 专属配置时使用 builder，例如 endpoint type、thinking、search、encryption：

```java
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;

DashScopeChatModel model = DashScopeChatModel.builder()
    .apiKey(System.getenv("DASHSCOPE_API_KEY"))
    .modelName("qwen-plus")
    .stream(true)
    .build();
```

## 提示词缓存

`DashScopeChatModel` 对接的是 DashScope 原生接口（`/api/v1/services/aigc/...`），继续保留旧版 `GenerateOptions.cacheControl(true)` 与 `MessageMetadataKeys.CACHE_CONTROL` 的内容块 ephemeral `cache_control` 标记能力。

阿里云百炼 Qwen4 显式缓存进阶能力（`prompt_cache_options`、输入末尾自动显式缓存及 `1h` TTL）目前仅在三条兼容协议接口文档化，并未在 DashScope 原生协议文档化。因此向 `DashScopeChatModel` 传入非空的 `GenerateOptions.promptCache(...)` 会快速失败并抛出 `IllegalArgumentException`。如需使用 Qwen4 显式前缀缓存，请接入 [OpenAI](/dev/zh/integration/model/openai)、[OpenAI Official](/dev/zh/integration/model/openai-official) 或 [Anthropic](/dev/zh/integration/model/anthropic) 兼容协议模块。

## Spring Boot

Spring Boot 应用可以使用 DashScope starter：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-dashscope-spring-boot-starter</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

配置 DashScope API Key 后，starter 默认使用 `qwen4-max`。可以通过
`agentscope.dashscope.model-name` 选择其他模型。

完整 builder 选项、formatter、credential 和 registry context 细节见 [模型](/dev/zh/docs/building-blocks/model)。
