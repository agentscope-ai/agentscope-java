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
- 工具调用 → `delta.tool_calls[]`
- 流结束 → 带 `finish_reason` 的 chunk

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

## 模型列表

`GET /v1/models` 返回标准 OpenAI 模型列表结构：

```json
{
  "object": "list",
  "data": [
    {
      "id": "qwen-max",
      "object": "model",
      "created": 0,
      "owned_by": "agentscope"
    }
  ]
}
```

默认情况下，该接口返回已配置 `ReActAgent` 的模型名称（通过 `ReActAgent#getModel(RuntimeContext)` 解析后的 `Model#getModelName()`）。如需对外暴露其他名称，可配置显式列表：

```yaml
agentscope:
  chat-completions:
    models-path: /v1/models   # 默认值
    models:
      - my-agent-model
```

显式配置优先，按配置顺序返回，并忽略空白项、去除重复项。`owned_by` 固定为 `agentscope`；由于 AgentScope 不记录模型创建时间，`created` 固定为 `0`。模型列表仅用于客户端发现，不会改变请求路由，也不代表支持根据请求中的 `model` 字段动态切换模型。
