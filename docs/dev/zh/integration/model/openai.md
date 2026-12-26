---
title: OpenAI
en_link: /dev/en/integration/model/openai
---

`agentscope-extensions-model-openai` 接入 OpenAI Chat Completions 风格的模型。OpenAI 兼容端点也使用这个适配模块，例如 DeepSeek、GLM、Kimi、MiniMax 等遵循 OpenAI API 载荷格式的服务。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-openai</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

设置 `OPENAI_API_KEY` 后，使用 `openai:<model>` 字符串 id：

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("openai:gpt-4.1-mini") // 底层由 ModelRegistry.resolve(modelId) 解析
    .build();
```

## 显式 builder

需要自定义 endpoint、formatter、transport 或生成参数时，使用 builder：

```java
import io.agentscope.extensions.model.openai.OpenAIChatModel;

OpenAIChatModel model = OpenAIChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName("gpt-4.1-mini")
    .stream(true)
    .build();
```

收到 `[DONE]` 帧，或所有请求的候选项都有结束原因且 HTTP 响应体结束时，流式调用才成功完成。提前结束会报告模型调用失败，Durable 可按已有策略恢复。

AgentScope Core 自带 Reactor Netty 作为默认 HTTP 传输。OpenAI 通过它非阻塞读取模型流。传输对 10 秒内无入站数据的 HTTP/2 连接进行 PING 探测，并设置首段和分段间隔超时。每行流式数据支持最多 4 MiB 的 UTF-8 内容。连接层默认每次只发一个 POST。模型层默认只尝试一次，提高尝试上限后只对 HTTP 429 重试。Durable 可按自身恢复策略和预算处理断连、超时和 5xx。

可从 `OpenAIChatModel.httpTransportDefaults()` 开始定制 `.httpTransportConfig(...)`。PING 间隔设为零可关闭 PING。通过 `.proxy(...)` 配置 HTTP 代理时，代理需支持 CONNECT 隧道。显式传入的 `.httpTransport(...)` 优先，应用级工厂覆盖在 builder 使用默认传输时生效。

## 生成图片

`OpenAIMultiModalTool.openaiTextToImage` 默认使用 `gpt-image-2.6-flare` 生成一张 `1024x1024` 的图片。使用 GPT Image 时，`quality` 可设为 `low`、`medium`、`high` 等值，也可以传入 `null`，让 [OpenAI 图片生成接口](https://developers.openai.com/api/reference/resources/images/methods/generate) 使用默认值 `auto`。

如果已有代码切换到 GPT Image 后仍传入旧版画质参数，工具会将 `standard` 转换为 `medium`，将 `hd` 转换为 `high`。

下面的命令行示例将默认返回的 PNG 图片保存为 `lighthouse.png`。

```java
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.extensions.model.openai.tool.OpenAIMultiModalTool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

class GenerateImage {
    public static void main(String[] args) throws java.io.IOException {
        var tool = new OpenAIMultiModalTool(System.getenv("OPENAI_API_KEY"));
        var result = tool.openaiTextToImage(
            "一幅描绘夕阳下灯塔的水彩画", null, 1, "1024x1024", "high", null
        ).block();
        if (result.getOutput().get(0) instanceof ImageBlock image
                && image.getSource() instanceof Base64Source source) {
            Files.write(Path.of("lighthouse.png"), Base64.getDecoder().decode(source.getData()));
        }
    }
}
```

GPT Image 返回 Base64 编码的图片数据。即使最后一个参数传入 `"url"`，工具也不会向 GPT Image 发送 `response_format`。如果兼容端点实际返回了图片链接，`ImageBlock.getSource()` 会返回 `URLSource`。

## 工具参数 Schema

发送工具前，`OpenAIChatFormatter` 会检查每个工具的参数 schema：当其中含有 `$defs` / `definitions` 定义块时，把可解析的本地 `$ref` 引用内联展开并移除定义块——许多 OpenAI 兼容端点不接受带引用的 schema。不含定义块的 schema 原样发送。从 Java 类生成的 schema（如 Jackson、victools）普遍使用 `$defs`，因此无需手工预处理。

如果 schema 在根节点或嵌套节点声明了 `$id`，或使用了 `$dynamicRef`、`$recursiveRef` 或锚点，格式化器会原样发送该 schema，以保留引用目标。普通 `$ref` 形成循环时，重复出现的引用会替换为普通 object schema，该处的校验约束会放宽。实例值（`default`、`const`、`enum`、`example`、`examples`）与 `dependentRequired` 原样保留。继承 `OpenAIChatFormatter` 的格式化器（DeepSeek、Kimi、GLM、MiniMax）自动获得同样行为。

## 拒绝响应

当 Chat Completions 响应包含 `message.refusal` 或流式 `delta.refusal` 时，拒绝文本会保留为助手文本，流式片段按顺序拼接。如果普通 `content` 和 `refusal` 同时出现，两者都会保留，同一响应或分片内先放 `content`。

包含非空拒绝文本的响应会在 `ChatResponse` 元数据中设置 `openai.refusal=true`。该标记也会传递到 `call()` 或 `streamEvents()` 返回的最终 `Msg`：

```java
boolean refused = Boolean.TRUE.equals(reply.getMetadata().get("openai.refusal"));
String text = reply.getTextContent();
```

模型返回的结束原因保持原样。这项处理不改变结构化输出校验及重试策略。

## 推理元数据隔离

`OpenAIChatModel` 会在助手响应中写入轻量级来源元数据（`_model_provider`、`_model_name` 和哈希后的 `_model_endpoint` 指纹；未设置 `baseUrl` 时统一按 `https://api.openai.com/v1` 计算）。发送请求时，`OpenAIChatFormatter` 和 `OpenAIMultiAgentFormatter` 仅在来源与目标 `(provider, model, endpoint)` 一致、消息不在重置边界之前且 `reasoning_details[].type` 合法时，才回放模型绑定的推理元数据（`reasoning_details` 与工具调用 `thought_signature`）；否则仅在请求级 DTO 副本上剥离这些字段，保留可迁移的 `reasoning_content`、文本内容、工具调用和持久化历史 `Msg`。

如果同模型同端点在产生首个输出前仍以 HTTP 400 拒绝回放的推理元数据（例如 `invalid_encrypted_content`），`OpenAIChatModel` 会在剥离模型绑定推理元数据后自动重试一次，并在修复后的响应上写入 `_reasoning_replay_reset=true`。

### 升级前挂起签名工具调用的迁移路径

在引入来源标记之前持久化的历史不包含 `_model_*` 元数据，默认无法通过来源校验。若会话在升级前暂停在工具调用中间，且目标模型在下次提交工具结果时要求保留 `thought_signature`，可在恢复该会话前按其升级前的真实 `(provider, model, endpoint)` 对挂起调用执行回填：

```java
import io.agentscope.core.model.ModelProvenance;
import io.agentscope.extensions.model.openai.formatter.OpenAIReasoningReplayPolicy;

List<Msg> upgraded = ModelProvenance.backfillPendingToolCallProvenance(
    persistedMessages,
    OpenAIReasoningReplayPolicy.PROVIDER_OPENAI,
    previousModelName,
    OpenAIReasoningReplayPolicy.endpointFingerprint(previousBaseUrl));
```

由于来源标记绑定在会话自身的挂起工具调用上而非目标模型实例上，在同模型同端点恢复时会保留签名，而路由到任意无关模型或端点时都会被安全剥离。

## Spring Boot

Spring Boot 应用可以使用 OpenAI starter：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-openai-spring-boot-starter</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

| Spring Boot 配置 | 默认值 |
| --- | --- |
| `agentscope.openai.http2-ping-interval` | `10s` |
| `agentscope.openai.read-timeout` | `5m` |
| `agentscope.openai.retry-on-connection-failure` | `false` |
| `agentscope.openai.max-attempts` | `1` |

开启 `retry-on-connection-failure` 会允许连接层重发 POST。模型尝试上限只控制模型层重试。

完整 builder 选项、formatter、credential 和 registry context 细节见 [模型](/dev/zh/docs/building-blocks/model)。
