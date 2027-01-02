---
title: Chat Completions Web
zh_link: /dev/zh/integration/ecosystem/chat-completions-web
---

`agentscope-extensions-chat-completions-web` exposes an AgentScope Agent behind an [OpenAI Chat Completions](https://platform.openai.com/docs/api-reference/chat)-compatible API, so OpenAI SDKs, LangChain, LlamaIndex, ChatBox, etc. can connect as if they were talking to OpenAI.

## When to use

- You want to expose your Agent as a "standard LLM" without modifying clients.
- You need streaming with tool-call events that match the OpenAI SSE format.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-chat-completions-web</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

Note: this module ships only the framework-agnostic core adapter — wire HTTP/SSE through the matching Spring Boot Starter (recommended) or your own controller.

## Core adapter

```java
import io.agentscope.core.chat.completions.streaming.ChatCompletionsStreamingAdapter;
import io.agentscope.core.chat.completions.model.ChatCompletionsChunk;
import io.agentscope.core.message.Msg;
import java.util.List;
import java.util.UUID;
import reactor.core.publisher.Flux;

ChatCompletionsStreamingAdapter adapter = new ChatCompletionsStreamingAdapter();

// agent is a ReActAgent. Pass conversation messages to the adapter.
List<Msg> messages = List.of(Msg.builder().textContent("Hello").build());
Flux<ChatCompletionsChunk> stream =
    adapter.stream(agent, messages, UUID.randomUUID().toString(), "my-model");
```

The adapter converts AgentScope's `Event` stream (including `REASONING` and `TOOL_RESULT`) into OpenAI-compatible `ChatCompletionsChunk` objects:

- Text deltas → `delta.content`
- Tool calls → `delta.tool_calls[]`
- Stream end → a chunk with `finish_reason`

## Message content

When sending tool results, include the assistant's preceding `tool_calls` in the same request. A `tool` message needs only `tool_call_id` and `content`: the converter uses the matching call's function name, even when parallel results arrive out of order.
Each ID in an assistant's tool-call batch must be unique. Follow the batch with exactly one `tool` result per call before sending another role or ending the request; otherwise the endpoint returns HTTP 400.

The HTTP endpoint returns 400 if there is no pending call with that ID or if an explicit `name` differs from the call’s function name. A matching result may have empty `content` (`""`), for example when a tool completes without producing output.

`messages[].content` accepts both forms of the OpenAI API: a string, or an array of content parts. Each part becomes one AgentScope content block, in order:

| Content part | Converted to |
| --- | --- |
| `{"type": "text", "text": "..."}` | `TextBlock` |
| `{"type": "image_url", "image_url": {"url": "https://..."}}` | `ImageBlock` with a `URLSource` (only when remote image URLs are enabled) |
| `{"type": "image_url", "image_url": {"url": "data:image/png;base64,..."}}` | `ImageBlock` with a `Base64Source` |

Any other part type (such as `input_audio` or `file`) and any other image URL (such as a local path or a `file://` URL) fails deserialization, which the starter returns as HTTP 400. Local paths are rejected so that a client cannot make the server read its own files.

Remote HTTP(S) image URLs are rejected by default, and the starter returns HTTP 400. Some model integrations, such as Gemini and Ollama, download a remote image from your server, so accepting these URLs from untrusted clients lets them make your server send requests to any address it can reach. Enable them only when the endpoint is reachable by trusted clients alone, or when the server's outbound network access is restricted:

```yaml
agentscope:
  chat-completions:
    allow-remote-image-urls: true
```

Without the starter, pass the setting to the converter: `new ChatMessageConverter(true)`.

## Expose as SSE in Spring Boot

The Spring Boot starter registers the controller. Put text-only `system` and `developer` messages at the start of `messages`, followed by at least one conversation message with content. The starter appends the instruction text, in request order, to the server's system prompt for this request. Instructions without conversation content or after a conversation message return HTTP 400.

If you write your own controller, convert and validate the HTTP request before calling the adapter. Pass only conversation messages to `stream`. To include request instructions, pass a `SystemMessage` via `stream.contextWrite(ReActAgent.withRequestSystemMessage(instructions))`. Serialize each returned chunk as SSE data and send `data: [DONE]` on completion.

## Model routing

OpenAI clients send a `model` field; route at the controller layer:

```java
String model = req.getModel();
ReActAgent target = agentRegistry.lookup(model);  // Look up the agent in your registry
return adapter.stream(target, messages, requestId, model);
```

## Pairs well with

- **AG-UI** for fine-grained UI rendering with event semantics.
- **Chat Completions Web** for plain LLM-style integrations focused on OpenAI compatibility.
