---
title: SiliconFlow
en_link: /dev/en/integration/model/siliconflow
---

`agentscope-extensions-model-openai` 通过 OpenAI 兼容模型栈提供 SiliconFlow（硅基流动）的一等支持。引入 OpenAI 模型扩展模块后，可以通过 `ModelRegistry` 使用 `siliconflow:<model>`。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-openai</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

设置 `SILICONFLOW_API_KEY` 后，使用 `siliconflow:<model>` 字符串 id（支持带 `/` 命名空间的模型名）：

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("siliconflow:deepseek-ai/DeepSeek-V4-Flash") // 底层由 ModelRegistry.resolve(modelId) 解析
    .build();
```

`SiliconFlowModelProvider` 优先读取 `ModelCreationContext.apiKey`，缺失时回退到环境变量 `SILICONFLOW_API_KEY`。Provider **不做密钥前缀校验**，会将密钥原样放入 `Authorization: Bearer <key>`，因此同时支持新版 `pk-` 与旧版 `sk-` API Key。

## 端点配置

Provider 按以下优先级解析 Base URL：

1. `ModelCreationContext.baseUrl`
2. 环境变量 `SILICONFLOW_BASE_URL`
3. 默认国内站端点：`https://api.siliconflow.cn/v1`

如需接入国际站（`https://api.siliconflow.com/v1`）或其他兼容端点，请设置 `SILICONFLOW_BASE_URL` 或通过 `ModelCreationContext` 传入 `baseUrl`（以及可选的 `endpointPath`）：

```java
Model model = ModelRegistry.resolve(
    "siliconflow:Qwen/Qwen3-32B",
    ModelCreationContext.builder()
        .baseUrl("https://api.siliconflow.com/v1")
        .build());
```

默认开启流式输出（`stream = true`），可通过 `ModelCreationContext.stream(false)` 关闭。

## 思考模式

通过 `ModelCreationContext.enableThinking(...)` 开启或关闭思考模式：

```java
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;

Model model = ModelRegistry.resolve(
    "siliconflow:deepseek-ai/DeepSeek-V4-Flash",
    ModelCreationContext.builder()
        .enableThinking(true)
        .component(
            GenerateOptions.class,
            GenerateOptions.builder()
                .thinkingBudget(2048)
                .reasoningEffort("high")
                .build())
        .build());
```

`enableThinking(true/false)` 会映射为顶层布尔请求体参数 `enable_thinking`，未设置时省略；如果 `GenerateOptions` 显式传入 `additionalBodyParam("enable_thinking", ...)`，以调用方为准。`thinkingBudget` 与 `reasoningEffort` 会分别透传为 `thinking_budget` 和 `reasoning_effort`。

## 兼容性说明

默认 `SiliconFlowFormatter`（位于 `io.agentscope.extensions.model.openai.compat.siliconflow`）仅应用三项模型无关的通用兼容规则：

- **省略工具 `strict`**：`supportsStrict()` 返回 `false`，省略工具定义中的 `strict` 字段，避免托管开源模型返回 HTTP 400。
- **回放 `reasoning_content`**：将 assistant 轮次中全部非空 `ThinkingBlock` 按 `\n` 拼接写入 `reasoning_content`，并保留 `tool_calls`；无非空思考内容时省略 `reasoning_content`（不补写空字符串）。
- **`max_tokens` 映射**：仅设置 `maxCompletionTokens` 时，映射到 `max_tokens` 并省略 `max_completion_tokens`；两者同时设置时保留 `max_tokens` 并省略 `max_completion_tokens`。

如果托管的 DeepSeek 思考模型拒绝缺少 `reasoning_content` 的 assistant 轮次，或需要多智能体格式化，可以通过 `ModelCreationContext` 覆盖 formatter：

```java
import io.agentscope.core.formatter.Formatter;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekFormatter;

Model model = ModelRegistry.resolve(
    "siliconflow:deepseek-ai/DeepSeek-V4-Flash",
    ModelCreationContext.builder()
        .component(Formatter.class, new DeepSeekFormatter())
        .build());
```

多智能体场景可以按同样方式传入 `OpenAIMultiAgentFormatter` 或 `DeepSeekMultiAgentFormatter`。

## 能力默认值与上下文窗口

由于硅基流动托管了异构模型，`SiliconFlowModelProvider` 在默认端点和自定义端点下都将 `nativeStructuredOutput` 与 `supportsToolChoiceSpecific` 默认设为 `false`。确认目标模型支持后，可通过 `ModelCreationContext` option 显式开启：

```java
Model model = ModelRegistry.resolve(
    "siliconflow:deepseek-ai/DeepSeek-V4-Flash",
    ModelCreationContext.builder()
        .option("nativeStructuredOutput", true)
        .option("supportsToolChoiceSpecific", true)
        .option("contextWindowSize", 131072)
        .build());
```

上下文窗口大小复用 `ModelContextWindows` 自动解析（自动容忍 `/` 命名空间并在已知厂商表中查找，例如 `deepseek-ai/DeepSeek-V4-Flash` → `1000000`、`Qwen/Qwen3-32B` → `131072`）。未知模型回退为 `0`，可通过 `contextWindowSize` 显式覆盖。

## 范围与限制

本集成为 `agentscope-extensions-model-openai` 内的最小纯增量适配，以下内容明确不在当前范围内：

- 不新增独立 Maven 模块（`agentscope-extensions-model-siliconflow`）、`SiliconFlowCredential` 或 Spring Boot Starter。
- 不内置静态模型目录，也不实现 `/v1/models` 模型发现。
- 不按模型名前缀自动分发/切换 Formatter。
- 暂不新增独立的 `SiliconFlowMultiAgentFormatter`。
