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
import io.agentscope.core.chat.completions.model.ChatCompletionsChunk;
import io.agentscope.core.message.Msg;
import java.util.List;
import java.util.UUID;
import reactor.core.publisher.Flux;

ChatCompletionsStreamingAdapter adapter = new ChatCompletionsStreamingAdapter();

// agent 是 ReActAgent。将对话消息传给适配器。
List<Msg> messages = List.of(Msg.builder().textContent("Hello").build());
Flux<ChatCompletionsChunk> stream =
    adapter.stream(agent, messages, UUID.randomUUID().toString(), "my-model");
```

适配器把 AgentScope 的 `Event` 流（含 `REASONING`、`TOOL_RESULT` 等）转成 OpenAI 兼容的 `ChatCompletionsChunk`，包括：

- 文本增量 → `delta.content`
- 工具调用 → `delta.tool_calls[]`
- 流结束 → 带 `finish_reason` 的 chunk

## 消息内容

回传工具结果时，请在同一请求中保留此前 assistant 消息中的 `tool_calls`。`tool` 消息只需提供 `tool_call_id` 和 `content`：转换器会按 ID 取出对应的函数名，即使并行调用的结果顺序不同也能匹配。
同一条 assistant 消息内的工具调用 ID 不能重复。其后必须紧跟每个调用各一条 `tool` 结果，全部返回后才能发送其他角色的消息或结束请求，否则接口返回 HTTP 400。

如果该 ID 没有对应的待返回调用，或者显式填写的 `name` 与调用的函数名不同，HTTP 接口会返回 400。如果工具执行完成但没有输出，只要调用匹配，`content` 就可以是空字符串（`""`）。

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

Spring Boot Starter 会自动注册控制器。请把仅含文本的 `system` 和 `developer` 消息放在 `messages` 的开头，后面至少跟一条有内容的对话消息。Starter 会按请求顺序将指令文本追加到本次请求的服务端系统提示中。没有对话内容、或把指令放在对话之后，都会返回 HTTP 400。

如果自行编写控制器，请在调用适配器前转换并校验 HTTP 请求。仅将对话消息传给 `stream`。需要传入请求指令时，构造 `SystemMessage`，并调用 `stream.contextWrite(ReActAgent.withRequestSystemMessage(instructions))`。将每个返回的数据块序列化为 SSE 数据，流结束时发送 `data: [DONE]`。

## 模型对照表

OpenAI 客户端发起调用时通常会带 `model` 字段，可在控制器层做映射：

```java
String model = req.getModel();
ReActAgent target = agentRegistry.lookup(model);  // 从自己的注册表查找 Agent
return adapter.stream(target, messages, requestId, model);
```

## 适合搭配

- **AG-UI**：偏 Web 前端可视化，关注事件粒度的 UI 渲染。
- **Chat Completions Web**：偏标准 LLM 接入，只关心 OpenAI 兼容。
