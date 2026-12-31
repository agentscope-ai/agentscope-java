---
title: Model
description: 在 AgentScope Java 中配置并连接 LLM 模型提供商
en_link: /dev/en/docs/building-blocks/model
---

## 概述

模型层把共享契约和具体模型提供商实现分开。`agentscope-core` 只保留通用 API（`Model`、`ChatModelBase`、`Formatter`、`ModelRegistry` 和 `ModelProvider` SPI）；OpenAI、DashScope、Gemini、Anthropic、Ollama 的具体实现分别位于各自的模型扩展模块中。

运行时模型层采用两层结构：上层是 **Credential**（基于 `io.agentscope.core.credential` 中的通用基类），承载某个提供商的 API 鉴权字段；下层是 **Chat Model**，即在该凭证基础上对接的具体推理模型实现。

```text
CredentialBase/
└── ChatModelBase/
    ├── OpenAIChatModel
    ├── AnthropicChatModel
    ├── DashScopeChatModel
    ├── GeminiChatModel
    └── OllamaChatModel
```

**Credential** 承载某个提供商的 API 认证字段（`apiKey`、`baseUrl` 等）。从一个凭证出发，可以通过 `listModels()` 获取该提供商支持的模型列表（`List<ModelCard>`）。

这种分层与前端的自然交互流程一致 —— 先注册凭证，再从凭证下挑选模型 —— 让界面只需鉴权一次，就能展示该提供商支持的所有模型。

## 模型扩展模块

特定模型提供商的实现已经从 `agentscope-core` 迁移到独立扩展模块中。每个模型适配模块自己维护 chat model、credential、formatter、DTO、异常、SDK/API client 等。

| 提供商 | Maven artifact | 主要包名 |
|--------|----------------|----------|
| OpenAI | `agentscope-extensions-model-openai` | `io.agentscope.extensions.model.openai` |
| OpenAI Official | `agentscope-extensions-model-openai-official` | `io.agentscope.extensions.model.openaiofficial` |
| DashScope | `agentscope-extensions-model-dashscope` | `io.agentscope.extensions.model.dashscope` |
| Gemini | `agentscope-extensions-model-gemini` | `io.agentscope.extensions.model.gemini` |
| Anthropic | `agentscope-extensions-model-anthropic` | `io.agentscope.extensions.model.anthropic` |
| Ollama | `agentscope-extensions-model-ollama` | `io.agentscope.extensions.model.ollama` |

### 迁移步骤

1. 增加对应模型提供商扩展模块依赖。以 DashScope 为例：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-dashscope</artifactId>
</dependency>
```

其他模型扩展 artifact 遵循同样模式：`agentscope-extensions-model-openai`、`agentscope-extensions-model-openai-official`、`agentscope-extensions-model-gemini`、`agentscope-extensions-model-anthropic`、`agentscope-extensions-model-ollama`。

2. 将模型提供商实现的 import 从 `io.agentscope.core.model.*` 改为 `io.agentscope.extensions.model.<provider>.*`。
3. 将模型提供商 formatter import 从 `io.agentscope.core.formatter.<provider>.*` 改为 `io.agentscope.extensions.model.<provider>.formatter.*`。
4. Spring Boot 应用中，改用对应提供商 starter 和 `agentscope.<provider>.*` 配置：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-dashscope-spring-boot-starter</artifactId>
</dependency>
```

## 选择模型创建方式

### 字符串 model id

简单的非 Spring 应用可以使用 `dashscope:qwen-plus`、`openai:gpt-4.1-mini`、`deepseek:deepseek-v4-flash`、`siliconflow:deepseek-ai/DeepSeek-V4-Flash`、`xai:grok-4.7` 这样的字符串 id。引入对应模型扩展模块，设置模型提供商的标准环境变量，例如 `DASHSCOPE_API_KEY`、`OPENAI_API_KEY`、`DEEPSEEK_API_KEY`、`SILICONFLOW_API_KEY` 或 `XAI_API_KEY`，然后直接把 id 传给 agent：

```java
ReActAgent agent =
        ReActAgent.builder()
                .name("assistant")
                .model("dashscope:qwen-plus") // 底层由 ModelRegistry.resolve(modelId) 解析
                .build();
```

扩展模块会通过 Java SPI 被自动发现。模型提供商会读取自己的标准环境变量，例如 `DASHSCOPE_API_KEY`、`OPENAI_API_KEY`、`GLM_API_KEY`、`DEEPSEEK_API_KEY`、`SILICONFLOW_API_KEY`、`XAI_API_KEY`、`ANTHROPIC_API_KEY`、`GEMINI_API_KEY`。Ollama 会在存在时读取 `OLLAMA_BASE_URL`，否则默认使用本地 Ollama endpoint。

### 显式 Model builder

需要自定义 API key、base URL、formatter、transport、timeout、生成参数或其他提供商专属配置时，推荐显式构造模型，再把 `Model` 实例传给 agent：

```java
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.extensions.model.dashscope.formatter.DashScopeChatFormatter;

DashScopeChatModel model =
        DashScopeChatModel.builder()
                .apiKey(System.getenv("DASHSCOPE_API_KEY"))
                .modelName("qwen-plus")
                .stream(true)
                .formatter(new DashScopeChatFormatter())
                .build();

ReActAgent agent =
        ReActAgent.builder()
                .name("assistant")
                .model(model)
                .build();
```

### 流式调度与并发配置

模型请求准备、阻塞式流读取和响应交付分别使用三个独立、按需创建的 AgentScope 线程池，
不再使用 Reactor 共享的 `boundedElastic` 池。JDK transport 在专用流线程中同步发送流式请求，
避免 JDK `sendAsync` 完成通知对 commonPool 的依赖。JDK 和 OkHttp transport 都在独立响应
调度器上按顺序交付 chunk，并限制预取数量，默认每个订阅 32 个 chunk。

以下 JVM 属性必须在**对应线程池第一次使用之前**设置：

| 属性 | 默认值 | 含义 |
| --- | --- | --- |
| `agentscope.model.requestThreadCap` | `max(64, availableProcessors × 10)` | 请求准备与阻塞式非流模型调用 |
| `agentscope.model.streamThreadCap` | `max(64, availableProcessors × 10)` | 阻塞式流连接与读取 |
| `agentscope.model.responseThreadCap` | `max(64, availableProcessors × 10)` | 响应交付 |
| `agentscope.model.taskQueueCapacity` | `256` | 各池中**每个底层线程**允许排队的任务数 |

所有值必须为正数。这些限制作用于同一个 JVM 内的共享池，不是单个模型或 HTTP 连接池的限制。
线程是守护线程，空闲 60 秒后释放。组件不得自行关闭 `ModelSchedulers` 返回的共享调度器。

如果需要按业务隔离，`JdkHttpTransport.builder()` 和 `OkHttpTransport.builder()` 都支持
`streamScheduler` 和 `responseScheduler`：

```java
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.JdkHttpTransport;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

Scheduler reads = Schedulers.newBoundedElastic(128, 256, "my-model-reads");
Scheduler responses = Schedulers.newBoundedElastic(32, 256, "my-model-responses");
JdkHttpTransport transport = JdkHttpTransport.builder()
        .streamScheduler(reads)
        .responseScheduler(responses)
        .config(HttpTransportConfig.builder().responsePrefetch(16).build())
        .build();

// OpenAIChatModel.builder().httpTransport(transport)...
// DashScopeChatModel.builder().httpTransport(transport)...
// On application shutdown: transport.close(); reads.dispose(); responses.dispose();
```

注入的调度器由调用方管理：关闭 transport 不会关闭这些调度器。建议在多个模型实例间复用
transport，在所有使用者停止后再释放自定义调度器。`HttpTransportConfig.responsePrefetch`
必须为正数，只限制 transport 读取与交付之间的 chunk 数，不限制字节数，也不限制应用操作符
额外引入的缓冲区。示例中的数字不是所有部署场景的推荐容量。

阻塞式读取在等待数据期间会占用流线程。容量应按同时活跃的流（含子 agent）评估，并分别度量
调度等待、首 chunk 耗时和 chunk 处理耗时。预取耗尽后，慢消费者仍会拖慢自己的有序流；
回调应保持简短，耗时业务处理应使用有界并发隔离。原有首 chunk、流空闲超时和重试规则继续
生效。调度队列饱和时会返回错误，不会无限创建线程。这些 transport 配置适用于使用 JDK/OkHttp
transport 的提供商；基于其他 SDK 的模型扩展使用共享 AgentScope 调度器。

### Spring Boot 应用

Spring Boot 场景下，优先使用特定模型提供商的 starter，例如 `agentscope-openai-spring-boot-starter`、`agentscope-openai-official-spring-boot-starter`、`agentscope-dashscope-spring-boot-starter`、`agentscope-gemini-spring-boot-starter`、`agentscope-anthropic-spring-boot-starter`、`agentscope-ollama-spring-boot-starter`。这些 starter 直接依赖对应模型扩展模块，创建 Spring 管理的 `Model` bean，通用的 `agentscope-spring-boot-starter` 继续负责 AgentScope 的公共基础设施。它们不会通过静态 `ModelRegistry` 创建模型；高级用户始终可以自定义 `Model` bean。

OpenAI 示例：

```yaml
agentscope:
  model:
    provider: openai
  openai:
    api-key: ${OPENAI_API_KEY}
    model-name: gpt-4.1-mini
    stream: true
```

#### Builder customizer

各模型提供商的 Spring Boot starter 还提供了有序的 builder customizer bean。它适合用于
`application.yml` 已覆盖常见配置、但仍需要设置 builder 专属能力的场景，例如自定义
formatter、默认生成参数、代理/client 配置，或其他提供商专属开关。

| Starter | Customizer 类型 |
|---------|-----------------|
| `agentscope-openai-spring-boot-starter` | `OpenAIChatModelBuilderCustomizer` |
| `agentscope-openai-official-spring-boot-starter` | `OpenAIResponsesChatModelBuilderCustomizer` |
| `agentscope-dashscope-spring-boot-starter` | `DashScopeChatModelBuilderCustomizer` |
| `agentscope-gemini-spring-boot-starter` | `GeminiChatModelBuilderCustomizer` |
| `agentscope-anthropic-spring-boot-starter` | `AnthropicChatModelBuilderCustomizer` |
| `agentscope-ollama-spring-boot-starter` | `OllamaChatModelBuilderCustomizer` |

这些 customizer 会在 starter 属性绑定之后、调用 `builder.build()` 之前执行。可以注册多个
customizer，并通过 Spring 的 `@Order` 或 `Ordered` 控制执行顺序。

```java
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.spring.boot.openai.OpenAIChatModelBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;

@Configuration(proxyBeanMethods = false)
class ModelCustomizerConfiguration {

    @Bean
    @Order(0)
    OpenAIChatModelBuilderCustomizer openAIModelDefaults() {
        return builder ->
                builder.defaultOptions(
                        GenerateOptions.builder()
                                .temperature(0.2)
                                .parallelToolCalls(false)
                                .build());
    }
}
```

## ModelRegistry 与 ModelCreationContext

`ModelRegistry` 是一个用于模型实例创建与查找的全局注册中心，支持多种解析策略。解析时按优先级依次尝试：通过 `ModelRegistry.register(name, model)` 直接注册的命名模型实例、通过 `registerFactory(regex, factory)` 注册的自定义工厂，以及通过 Java SPI 机制自动发现的扩展模块提供的 `ModelProvider` 实现。

简单场景推荐使用 `provider:model` 格式的 id 和模型提供商的标准环境变量；需要精细控制时，优先使用显式的模型 Builder。`ModelCreationContext` 主要面向需要动态解析模型的集成层代码。

### 高级集成上下文

`ModelCreationContext` 面向需要动态创建模型、但不方便直接依赖具体提供商 builder 的集成层代码，例如多租户网关、插件系统或框架适配层。它可以把 API key、base URL、endpoint path、stream 模式，以及扩展模块定义的 options/components 传给 SPI 提供商实现：

```java
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;

ModelCreationContext context =
        ModelCreationContext.builder()
                .apiKey(tenantApiKey)
                .baseUrl(tenantBaseUrl)
                .stream(false)
                // 扩展模块定义的标量配置，key 由具体模型提供商文档约定。
                .option("contextWindowSize", 128000)
                // 以类型为 key 的组件对象，用于传入更复杂的提供商配置、transport 或 formatter。
                .component(
                        GenerateOptions.class,
                        GenerateOptions.builder()
                                .parallelToolCalls(false)
                                .build())
                .build();

Model model = ModelRegistry.resolve("openai:gpt-4.1-mini", context);
```

### 缓存策略

`ModelRegistry` 会缓存简单`provider:model`解析出的模型。带 context（`ModelCreationContext`）解析出的模型默认不缓存，避免不同租户的 API key、base URL 或 stream 配置复用到同一个模型实例。

| 策略 | 行为 |
|------|------|
| `DEFAULT` | `resolve(String)` 保持按 model id 缓存的旧行为；`resolve(String, nonEmptyContext)` 默认不缓存。 |
| `DISABLED` | 永不缓存，每次解析都会创建新的模型实例。 |
| `ENABLED` | 显式开启缓存。建议用 `cacheId(...)` 表达租户或配置维度的身份。 |

如果 `CachePolicy.ENABLED` 搭配 `option(...)` 或 `component(...)` 使用，用户必须提供 `cacheId`。

### ModelProvider SPI

模型提供商扩展模块通过 Java SPI 暴露 `META-INF/services/io.agentscope.core.model.spi.ModelProvider`，由 `ModelRegistry` 自动发现。新的模型提供商可以实现 `supports(String, ModelCreationContext)` 和 `create(String, ModelCreationContext)` 来消费 context。简单模型提供商仍可只实现原有的 `supports(String)` 和 `create(String)`，因为 context-aware 方法提供了兼容默认实现。

## Chat Model

**Chat Model** 是驱动 agent 对话与工具调用的 LLM，输入输出可以是文本之外的多模态内容。AgentScope Java 当前提供以下 Chat Model 类：

| 提供商 | 模型类 | 说明 |
|--------|--------|------|
| OpenAI | `OpenAIChatModel` | Chat Completions API，兼容 vLLM 与 OpenAI 兼容端点（含 DeepSeek、Kimi 等） |
| OpenAI Official | `OpenAIResponsesChatModel` | Responses API（官方 SDK）；推理、结构化输出 |
| Anthropic | `AnthropicChatModel` | Claude 模型，支持 prompt 缓存与 thinking |
| DashScope | `DashScopeChatModel` | Qwen 模型，多模态（视觉/音频/视频）、推理 |
| Gemini | `GeminiChatModel` | Google Gemini 模型，支持多模态 |
| Gemini Interactions | `GeminiInteractionsChatModel` | 无状态 Google Interactions API |
| Ollama | `OllamaChatModel` | 本地 LLM 托管，凭证可选 |
| xAI | `OpenAIChatModel`（通过 `XAIModelProvider`） | Grok 模型，OpenAI 兼容 Chat Completions REST |

模型提供商凭证类随对应模型扩展模块提供，例如 `OpenAICredential`、`OpenAIOfficialCredential`、`AnthropicCredential`、`DashScopeCredential`、`GeminiCredential`、`OllamaCredential`。OpenAI 兼容提供商的 `DeepSeekCredential`、`KimiCredential`、`XAICredential` 仍在 core 模块中可用。

### 创建 Chat Model

每个 Chat Model 通过 builder 构造，最常见的字段是 `apiKey`、`modelName`、`stream`、`formatter`、`defaultOptions`。下面三个 tab 分别展示流式、工具调用与推理三种典型初始化场景：


<Tabs>


<Tab title="Streaming">

```java
import io.agentscope.extensions.model.dashscope.formatter.DashScopeChatFormatter;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;

DashScopeChatModel model =
        DashScopeChatModel.builder()
                .apiKey(System.getenv("DASHSCOPE_API_KEY"))
                .modelName("qwen-plus")
                .stream(true)
                .formatter(new DashScopeChatFormatter())
                .build();
```

</Tab>


<Tab title="Tools">

```java
import io.agentscope.extensions.model.dashscope.formatter.DashScopeChatFormatter;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.core.model.GenerateOptions;

DashScopeChatModel model =
        DashScopeChatModel.builder()
                .apiKey(System.getenv("DASHSCOPE_API_KEY"))
                .modelName("qwen-plus")
                .stream(false)
                .formatter(new DashScopeChatFormatter())
                .defaultOptions(
                        GenerateOptions.builder()
                                .parallelToolCalls(false)
                                .build())
                .build();
```

</Tab>


<Tab title="Reasoning">

```java
import io.agentscope.extensions.model.dashscope.formatter.DashScopeChatFormatter;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.core.model.GenerateOptions;

DashScopeChatModel model =
        DashScopeChatModel.builder()
                .apiKey(System.getenv("DASHSCOPE_API_KEY"))
                .modelName("qwen3-235b-a22b-thinking-2507")
                .stream(true)
                .enableThinking(true)
                .formatter(new DashScopeChatFormatter())
                .defaultOptions(
                        GenerateOptions.builder()
                                .thinkingBudget(2048)
                                .build())
                .build();
```

设置 `preserveThinking(true)` 可在多轮对话中回放模型此前的思考过程：历史 每条 assistant 消息中非空的 `ThinkingBlock` 会按原顺序拼接，不额外添加分隔符，并通过 `reasoning_content` 字段回传，并在请求参数中设置 `preserve_thinking`。仅对官方文档声明支持接收思考历史的模型开启（如 `qwen4-max`、`qwen3.8-max`，这些模型在 API 侧默认要求完整回传思考内容）。回放的思考内容计入输入 Token 并计费。不要与 `thinking_display=summarized`（可通过 additional body params 设置）组合使用：加密思考密文不会被保留，回放摘要会违反 API 契约。默认不回放思考历史，也不显式下发 `preserve_thinking`，服务端默认值仍取决于具体模型；仅作用于默认的 `DashScopeChatFormatter`。

</Tab>


</Tabs>


各 Chat Model 的 builder 共享的字段大致相同：

| 字段 | 类型 | 说明 |
|------|------|------|
| `apiKey` | `String` | API key（部分提供商也支持 `credential(...)` 方式注入） |
| `modelName` | `String` | 模型标识符（如 `"qwen-plus"`） |
| `stream` | `boolean` | 是否流式输出 |
| `defaultOptions` | `GenerateOptions` | 提供商专属生成参数（`temperature`、`maxTokens`、`thinkingBudget`、`parallelToolCalls` 等） |
| `formatter` | `Formatter` | 覆盖默认的消息 formatter |
| `baseUrl` | `String` | 自定义服务端点（如 OpenAI 兼容的反代） |

### 调用 Chat Model

`Model` 接口暴露统一的 `stream(messages, tools, options)`，返回 `Flux<ChatResponse>`：

```java
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.dashscope.formatter.DashScopeChatFormatter;
import java.util.List;

DashScopeChatModel model =
        DashScopeChatModel.builder()
                .apiKey(System.getenv("DASHSCOPE_API_KEY"))
                .modelName("qwen-plus")
                .stream(true)
                .formatter(new DashScopeChatFormatter())
                .build();

model.stream(
                List.of(new UserMessage("Count from 1 to 5.")),
                /* tools = */ List.of(),
                GenerateOptions.builder().build())
        .doOnNext(chunk -> System.out.println("Chunk: " + chunk.getContent()))
        .doOnComplete(() -> System.out.println("Stream completed"))
        .blockLast();
```

`ChatResponse` 包含若干 content block（`TextBlock`、`ThinkingBlock`、`ToolUseBlock`、`DataBlock`）以及记录 token 数与耗时的 `ChatUsage`。

实际开发中通常不需要直接调模型，而是通过 `ReActAgent` 调度；要直连模型做轻量调用时，推荐参考 `agentscope-examples/documentation/.../model/ModelRegistryExample.java`。

### 显式前缀缓存

显式前缀缓存用于在连续请求之间复用相同输入前缀的 Prefill 计算（例如长系统提示词、工具定义、多轮历史或参考文档），从而降低响应延迟并减少输入成本。它缓存的是提示词前缀的 KV 状态，而不是回答缓存或会话记忆。不配置显式缓存时，AgentScope 保持原有默认请求载荷完全不变。

#### 开启自动缓存与 TTL 档位

通过 `GenerateOptions.promptCache(...)` 传入 `PromptCacheConfig` 和 `PromptCacheTtl`：

```java
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.PromptCacheConfig;
import io.agentscope.core.model.PromptCacheTtl;

// 开启输入末尾自动显式缓存，并使用 1 小时 TTL
GenerateOptions auto1h =
        GenerateOptions.builder()
                .promptCache(PromptCacheConfig.autoCache(PromptCacheTtl.ONE_HOUR))
                .build();

// 仅按手动断点缓存（未指定 ttl 时使用提供商默认 5m）
GenerateOptions manual5m =
        GenerateOptions.builder()
                .promptCache(PromptCacheConfig.manualOnly(PromptCacheTtl.FIVE_MINUTES))
                .build();
```

`PromptCacheTtl` 支持 `FIVE_MINUTES`（`"5m"`，提供商默认）和 `ONE_HOUR`（`"1h"`）两档。`PromptCacheConfig` 围绕用户意图设计：`autoCache(...)` 在输入末尾设置自动显式缓存断点，而 `manualOnly(...)` 仅让显式声明的手动断点生效。

#### 手动消息级与内容块级断点

通过 `Msg.metadata` 设置确定性手动断点，在单 Agent（`*ChatFormatter`）和多 Agent（`*MultiAgentFormatter`）格式化路径中均受支持：

- `MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS`：传入 `Collection<Integer>`（如 `List.of(0)`）或单个 `Integer`，指定消息内 0-based 内容块索引的缓存断点位置（例如将索引 `0` 的固定长文档设为缓存断点，而索引 `1` 随轮次变化的问题不进缓存）。
- `MessageMetadataKeys.CACHE_CONTROL`：`true` 在协议支持的位置标记整条消息末尾。`false` 让 SDK 的旧版 `cacheControl(true)` 策略跳过该消息。服务端仍按 `autoCache()` 配置在请求末尾设置断点。

```java
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import java.util.List;
import java.util.Map;

Msg promptWithBreakpoint =
        Msg.builder()
                .role(MsgRole.USER)
                .content(
                        List.of(
                                TextBlock.builder().text(longReferenceDocument).build(),
                                TextBlock.builder().text("请总结上述文档要点。").build()))
                .metadata(Map.of(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS, List.of(0)))
                .build();
```

#### 读取缓存用量明细

无论流式、非流式还是 `ReActAgent` 汇总后的用量，都可以从 `ChatUsage` 读取缓存读写及分 TTL 创建明细：

- `getCachedTokens()`：命中缓存读取的输入 Token 数（为 `getInputTokens()` 的子集）。
- `getCacheCreationTokens()`：本次新创建缓存写入的输入 Token 数（为 `getInputTokens()` 的子集）。
- `getCacheCreation5mTokens()`：按 `5m` 档位创建的缓存 Token 数。
- `getCacheCreation1hTokens()`：按 `1h` 档位创建的缓存 Token 数。

#### 协议支持矩阵（阿里云百炼 Qwen4）

| 模型模块 | 协议路径 | 自动缓存与 TTL | 手动断点 | 说明 |
| --- | --- | --- | --- | --- |
| `agentscope-extensions-model-openai` | OpenAI 兼容 Chat Completions | 支持（`prompt_cache_options`） | 支持（`prompt_cache_breakpoint`） | 见 [OpenAI](/dev/zh/integration/model/openai) |
| `agentscope-extensions-model-openai-official` | OpenAI 兼容 Responses | 支持（`prompt_cache_options`） | 支持（`prompt_cache_breakpoint`） | 见 [OpenAI Official](/dev/zh/integration/model/openai-official) |
| `agentscope-extensions-model-anthropic` | Anthropic 兼容 Messages | 支持（顶层 `cache_control`） | 支持（内容块 `cache_control`） | 见 [Anthropic](/dev/zh/integration/model/anthropic) |
| `agentscope-extensions-model-dashscope` | DashScope 原生接口 | 快速失败（Fail-fast） | 仅兼容旧版 `cacheControl(true)` / `CACHE_CONTROL` | 原生接口未文档化 Qwen4 显式缓存，请改用上述三条兼容协议；见 [DashScope](/dev/zh/integration/model/dashscope) |

#### 限制与兼容性说明

- **模型范围**：百炼 Qwen4 显式缓存仅适用于 Qwen4 系列模型及三条兼容协议端点。
- **最小前缀长度**：缓存前缀至少需要 `1,024` Token；不足时请求正常返回，但不会创建缓存。
- **断点与回溯上限**：每次请求最多保留最后 `4` 个有效断点（开启自动缓存时自动断点占用 `1` 个）；每个断点最多向前查找 `20` 个内容块以匹配最长已缓存前缀。
- **TTL 续期与升档计费**：命中有效缓存时按“原到期时间”与“本次缓存处理开始时间 + 当前 TTL”中的较晚值续期并保留较高档位；若用 `1h` 请求命中有效的 `5m` 缓存，命中范围会按 `1h` 重新创建并计费。
- **选项互斥**：同一生效请求不能同时配置 `GenerateOptions.promptCache(...)` 与旧版 `GenerateOptions.cacheControl(true)`，否则校验会快速失败。

### 生成结构化输出

Agent 层提供把模型输出绑定到 Java POJO 的便捷重载，由 `ReActAgent.call(msgs, structuredOutputClass, runtimeContext)` 暴露：

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import java.util.List;

public class WeatherInfo {
    public String city;
    public double temperature;
    public String unit;
}

Msg msg =
        agent.call(
                        List.of(new UserMessage("What's the weather in Shanghai?")),
                        WeatherInfo.class,
                        RuntimeContext.empty())
                .block();

WeatherInfo info = msg.getStructuredData(WeatherInfo.class);
```

实现细节：框架会基于目标 Class 合成强制结构化的工具调用，再校验并修复模型输出，最后把结果挂到 `Msg.metadata` 的 `_structured_output` 字段，供 `getStructuredData(Class)` 直接反序列化。完整示例：`agentscope-examples/documentation/.../structuredoutput/StructuredOutputExample.java`。

#### 结构化输出路径选择

框架提供两条结构化输出路径：

| 路径 | 条件 | 机制 |
|------|------|------|
| **Native** | `supportsNativeStructuredOutput() = true` | 通过 `response_format` + `json_schema` 让模型直接输出合规 JSON |
| **Fallback**（默认） | `supportsNativeStructuredOutput() = false` | 注入 `generate_response` 合成工具，模型通过 tool call 返回结构化数据 |

当 native 路径失败（如模型返回 400），框架会**自动降级**到 fallback 路径，无需用户干预。

Native structured output 默认不会强制 schema 进入 strict 模式。OpenAI 与 OpenAI Official
厂商可以通过 `strictJsonSchema(true)` 显式开启；schema 内的 `strict` 值优先。

#### 各模型提供商默认行为

| 模型提供商 | `supportsNativeStructuredOutput` | 说明 |
|----------|----------------------------------|------|
| OpenAI (GPT-4o 等) | `true` | 原生支持 `json_schema` |
| OpenAI Official (Responses API) | `true` | 原生支持 `json_schema` |
| OpenAI (DeepSeek/GLM formatter) | `false` | 不支持，自动走 fallback |
| DashScope | `false` | DashScope 原生端点仅支持 `json_object`，不支持 `json_schema`；框架默认走 fallback |
| Anthropic | `false`（默认） | — |

> **DashScope 用户注意**：DashScope 的思考模式（`enableThinking(true)`）不支持结构化输出，框架会强制走 fallback 路径。

#### 显式配置

如果确认你的模型/端点支持 `json_schema`，可以通过 builder 开启 native 路径：

```java
DashScopeChatModel model = DashScopeChatModel.builder()
        .apiKey(System.getenv("DASHSCOPE_API_KEY"))
        .modelName("qwen-plus")
        .nativeStructuredOutput(true)  // 显式开启 native json_schema 路径
        .build();
```

#### 结构化输出与工具调用共存

当 Agent 同时注册了工具并请求结构化输出时，部分 OpenAI 兼容 API（如 Kimi、Deepseek 等）会优先遵循 `response_format` 约束而跳过工具调用。设置 `nativeStructuredOutputWithTools(false)` 可解决此问题：

```java
OpenAIChatModel model = OpenAIChatModel.builder()
        .apiKey("...")
        .baseUrl("https://api.moonshot.cn/v1")
        .modelName("moonshot-v1-8k")
        .nativeStructuredOutputWithTools(false)
        .build();
```

`DashScopeChatModel` 同样支持此配置。对于 OpenAI 原生模型（GPT-4o 等）无需设置。

### Formatter

**Formatter** 负责把 AgentScope 的 `Msg` 对象转换为各提供商 API 期望的请求载荷。它通过 Chat Model builder 的 `formatter(...)` 字段配置。每个提供商内置两种 formatter：

| 类型 | 适用场景 |
|------|----------|
| **ChatFormatter**（默认） | 标准的单 agent 对话。每条 `Msg` 1:1 映射为一条 API 消息，保留原始角色（`USER`、`ASSISTANT`、`SYSTEM`）。 |
| **MultiAgentFormatter** | 多 agent 场景，例如辩论、moderator。连续的 agent 消息会被聚合，并标注发送者名字。 |

切换到多 agent 模式只需传入 MultiAgent 变体，无需修改 agent 代码：

```java
import io.agentscope.extensions.model.dashscope.formatter.DashScopeMultiAgentFormatter;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;

DashScopeChatModel model =
        DashScopeChatModel.builder()
                .apiKey(System.getenv("DASHSCOPE_API_KEY"))
                .modelName("qwen-plus")
                .stream(true)
                .formatter(new DashScopeMultiAgentFormatter())
                .build();
```

各模型提供商的 formatter 类现在随对应模型扩展模块一起提供：

| 模型提供商 | Chat | MultiAgent |
|---|---|---|
| DashScope | `DashScopeChatFormatter` | `DashScopeMultiAgentFormatter` |
| OpenAI | `OpenAIChatFormatter` | `OpenAIMultiAgentFormatter` |
| OpenAI Official | — | `ResponsesMultiAgentFormatter` |
| Anthropic | `AnthropicChatFormatter` | `AnthropicMultiAgentFormatter` |
| Gemini | `GeminiChatFormatter` | `GeminiMultiAgentFormatter` |
| Ollama | `OllamaChatFormatter` | `OllamaMultiAgentFormatter` |

一条 `ToolResultMessage` 可以包含多个 `ToolResultBlock`。OpenAI Chat Completions、DashScope 和 Ollama 的内置格式化器会在构造请求时逐项发送工具结果，保留每个结果与原调用的对应关系。上下文和检查点仍保留原来的消息结构。使用 OpenAI Chat Completions 时，请把完整消息列表传给 `OpenAIChatFormatter.format(...)`。直接调用 `OpenAIMessageConverter.convertToMessage(...)` 只能生成一条消息，传入多个结果时会抛出 `IllegalArgumentException`。

如果提供商的载荷格式不属于以上几种，开发者可以实现 `Formatter<TReq, TResp, TParams>` 接口（位于 `io.agentscope.core.formatter`），并通过同一个 `formatter(...)` 字段传入。

### 自定义模型提供商

接入自定义模型提供商的最小路径是：实现一个 `CredentialBase` 子类与一个 `ChatModelBase` 子类。

#### 步骤 1：定义 Credential

继承 `CredentialBase`，实现 `getChatModelClass()`：

```java
import io.agentscope.core.credential.CredentialBase;
import io.agentscope.core.model.ChatModelBase;

public class MyProviderCredential extends CredentialBase {

    private final String apiKey;
    private final String baseUrl;

    public MyProviderCredential(String apiKey, String baseUrl) {
        super("my_provider:" + apiKey.substring(0, Math.min(4, apiKey.length())));
        this.apiKey = apiKey;
        this.baseUrl = baseUrl == null ? "https://api.myprovider.com/v1" : baseUrl;
    }

    public String getApiKey() {
        return apiKey;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    @Override
    public Class<? extends ChatModelBase> getChatModelClass() {
        return MyProviderChatModel.class;
    }
}
```

#### 步骤 2：实现 Chat Model

继承 `ChatModelBase`，实现 `doStream`：

```java
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import java.util.List;
import reactor.core.publisher.Flux;

public class MyProviderChatModel extends ChatModelBase {

    private final MyProviderCredential credential;
    private final String modelName;

    public MyProviderChatModel(MyProviderCredential credential, String modelName) {
        this.credential = credential;
        this.modelName = modelName;
    }

    @Override
    protected Flux<ChatResponse> doStream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        // 调用提供商 API、把响应封装为 ChatResponse 流
        return Flux.empty();
    }
}
```

#### 步骤 3：注册到 ModelRegistry（可选）

`ModelRegistry` 可以让 `ReActAgent.builder().model("provider:model-name")` 字符串化解析模型：

```java
import io.agentscope.core.model.ModelRegistry;

ModelRegistry.registerFactory(
        "myprov:.*",
        modelId -> new MyProviderChatModel(
                new MyProviderCredential(System.getenv("MYPROV_API_KEY"), null),
                modelId.substring("myprov:".length())));

// 之后即可：
// ReActAgent.builder().model("myprov:my-model-v1")...
```

## 分类模型

用 `ClassifierModel` 可以针对同一份输入提出多个有名称的问题，无需生成聊天回复。核心模块只定义接口和数据类型，具体实现由应用或扩展模块提供。

```java
import io.agentscope.core.classifier.ChoiceAnswer;
import io.agentscope.core.classifier.ChoiceQuestion;
import io.agentscope.core.classifier.ClassifierModel;
import io.agentscope.core.classifier.ClassifierRequest;
import io.agentscope.core.classifier.RefusalAnswer;
import java.util.Map;
import java.util.Optional;
import reactor.core.publisher.Mono;

class TicketRouting {
    static Mono<Optional<String>> topic(ClassifierModel classifier, String text) {
        var topic = new ChoiceQuestion(
                "Which queue should handle this ticket?",
                Map.of("orders", "Shipping or returns", "support", "Technical help"));
        var request = new ClassifierRequest(
                new ClassifierRequest.Text(text), Map.of("topic", topic));
        return classifier.classify(request)
                .map(response -> {
                    var answer = response.answer("topic");
                    if (answer instanceof RefusalAnswer) {
                        return Optional.empty();
                    }
                    return Optional.of(((ChoiceAnswer) answer).choice());
                });
    }
}
```

提供商拒绝回答某个问题时，分类器仍会返回这批问题的结果。示例在应用层用空的 `Optional` 表示该题未获答复。不受支持的问题和执行失败则通过 Reactor 错误信号报告。

处理结构化输入时，用 `ClassifierRequest.Json` 替代 `Text`。还可以通过 `ClassifierRequest` 的第三个参数传入本次调用的选项。

适配 Jev 或 OpenAI Decisions 等客户端时，将选项和可选描述转换成对应的问题格式。指令为 `null` 或空白时使用问题名。SDK 类型和提供商特有的限制都留在扩展模块中。用 `new ClassifierResponse(request, answers)` 按问题名匹配答案，每个问题必须有一个兼容的答案，或用 `RefusalAnswer` 明确表示拒答，不依赖返回顺序。保留提供商返回的置信度和概率分布；两者都缺失时使用 `new ChoiceAnswer(choice)`。扩展模块可以为边界框或自定义评分量表等提供商特有的格式定义配套的问答类型。

## 前端集成

### 什么是 ModelCard

`ModelCard`（`credential/ModelCard.java`）是对模型能力与约束的声明式描述，用于驱动前端 —— 模型选择器、参数表单、能力开关都可以基于它动态渲染，无需在前端硬编码任何提供商相关的逻辑。

当前 `ModelCard` 是一个最小化的 record，包含：

| 字段 | 类型 | 说明 |
|------|------|------|
| `modelName()` | `String` | 模型标识符（例如 `"claude-sonnet-4-6"`） |
| `displayName()` | `String` | 用于展示的可读名称（例如 `"Claude Sonnet 4.6"`） |
| `contextSize()` | `Integer` | 最大上下文窗口（token 数） |


<Note>

ModelCard 字段当前最小化；能力标记（输入/输出 MIME 类型）与参数 schema 将随模型发现基础设施完善而扩展。

</Note>


### 获取 ModelCard

通过 `CredentialBase#listModels()` 获取 Model Card，返回 `Mono<List<ModelCard>>`：

```java
import io.agentscope.core.credential.ModelCard;
import io.agentscope.extensions.model.anthropic.credential.AnthropicCredential;
import java.util.List;

AnthropicCredential cred = new AnthropicCredential(System.getenv("ANTHROPIC_API_KEY"));
List<ModelCard> cards = cred.listModels().block();

for (ModelCard card : cards) {
    System.out.println(
            card.modelName() + ": context=" + card.contextSize());
}
```

`getChatModelClass()` 返回对应的 `ChatModelBase` 子类，可用于反向构造默认 model：

```java
Class<? extends io.agentscope.core.model.ChatModelBase> modelCls = cred.getChatModelClass();
```

这种设计让前端只需一个 credential，就能发现该模型提供商下的可用模型 —— 无需任何硬编码的提供商逻辑。
