---
title: Chat Completions Web
en_link: /dev/en/integration/ecosystem/chat-completions-web
---

`agentscope-extensions-chat-completions-web` 把 AgentScope Agent 包装成 [OpenAI Chat Completions](https://platform.openai.com/docs/api-reference/chat) 兼容接口，让 OpenAI SDK、LangChain、LlamaIndex、ChatBox 等客户端"以为自己在调 OpenAI"。

## 何时使用

- 想把 Agent 变成"标准 LLM"暴露给已有客户端，无需改对端代码。
- 希望保留流式输出、工具调用过程，符合 OpenAI 的 SSE 协议格式。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-chat-completions-web</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

注意：本扩展**只**提供框架无关的核心适配器，真正的 HTTP/SSE 路由请使用对应的 Spring Boot Starter（或自行写 Controller）。

## 核心适配器

```java
import io.agentscope.core.chat.completions.streaming.ChatCompletionsStreamingAdapter;
import io.agentscope.core.chat.completions.model.ChatCompletionsRequest;
import io.agentscope.core.chat.completions.model.ChatCompletionsChunk;
import reactor.core.publisher.Flux;

ChatCompletionsStreamingAdapter adapter = new ChatCompletionsStreamingAdapter();

// 把 OpenAI 风格 Request 转成 Agent 调用 + 反向把事件流转回 OpenAI chunks
Flux<ChatCompletionsChunk> stream = adapter.stream(agent, request);
```

适配器把 AgentScope 的 `Event` 流（含 `REASONING`、`TOOL_RESULT` 等）转成 OpenAI 兼容的 `ChatCompletionsChunk`，包括：

- 文本增量 → `delta.content`
- 工具调用 → `delta.tool_calls[]`。按 `index` 分组，依次拼接 `function.arguments`，调用完整后再解析 JSON。并行调用各有独立的索引。
- 启用最终答案门控（final answer gate）或 `onAgent` 中间件时，根代理的推理文本和 `returnDirect` 工具的输出都等到最终回复再展示，不会提前展示该工具的进度或已被替换的候选答案。若只有 `onModelCall` 中间件，推理文本仍等到最终回复，但 `returnDirect` 工具的输出保持实时。普通工具调用及其结果仍然可见。
- 流结束 → 一个带 `finish_reason` 的 chunk，原因与 JSON 响应一样取自 Agent 的最终回复。模型达到输出上限时为 `length`，触发安全过滤时为 `content_filter`。达到迭代上限时，流在结束 chunk 前仅输出一次最终摘要正文。中间模型轮次、工具结果和子代理回复不会结束流。

`convertEventToChunks` 独立转换单个事件。根 `AGENT_RESULT` 先输出完整回复，再输出结束块。消费连续事件时请使用 `stream`，避免重复输出先前已发送的内容。

## 消息内容

`messages[].content` 支持 OpenAI 协议的两种写法：字符串，或 content part 数组。数组里的每个 part 按顺序转成一个 AgentScope 内容块：

| content part | 转换结果 |
| --- | --- |
| `{"type": "text", "text": "..."}` | `TextBlock` |
| `{"type": "image_url", "image_url": {"url": "https://..."}}` | 带 `URLSource` 的 `ImageBlock`（需开启远程图片地址） |
| `{"type": "image_url", "image_url": {"url": "data:image/png;base64,..."}}` | 带 `Base64Source` 的 `ImageBlock` |

其他类型的 part（如 `input_audio`、`file`）和其他形式的图片地址（如本地路径、`file://` 地址）会在反序列化时失败，starter 对这类请求返回 HTTP 400。拒绝本地路径是为了不让客户端借此读取服务器上的文件。

远程 HTTP(S) 图片地址默认会被拒绝，starter 返回 HTTP 400。部分模型集成（如 Gemini、Ollama）会由服务器自己去下载远程图片，如果接受不受信任客户端传来的地址，对方就能让服务器向它能访问到的任意地址发请求。只有在端点只对受信任的客户端开放，或服务器的出站网络访问已受限时，才开启这个选项：

```yaml
agentscope:
  chat-completions:
    allow-remote-image-urls: true
```

不使用 starter 时，在创建转换器时传入：`new ChatMessageConverter(true)`。

## 在 Spring Boot 里暴露 SSE

最简单的方式是引入 starter（推荐），它会自动注册控制器。也可以自己写：

```java
@RestController
public class ChatController {
    private final ChatCompletionsStreamingAdapter adapter = new ChatCompletionsStreamingAdapter();
    @Autowired private Agent agent;

    @PostMapping(value = "/v1/chat/completions",
                 produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(@RequestBody ChatCompletionsRequest req) {
        return adapter.stream(agent, req)
            .map(this::toSseLine);  // 序列化 + "data: ..." 包装
    }
}
```

## 模型对照表

OpenAI 客户端发起调用时通常会带 `model` 字段，可在控制器层做映射：

```java
String model = req.getModel();   // 例如 "gpt-4o"，路由到不同 Agent
Agent target = agentRegistry.lookup(model);
return adapter.stream(target, req);
```

## 适合搭配

- **AG-UI**：偏 Web 前端可视化，关注事件粒度的 UI 渲染。
- **Chat Completions Web**：偏标准 LLM 接入，只关心 OpenAI 兼容。
