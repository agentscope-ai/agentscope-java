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
import io.agentscope.core.chat.completions.model.ChatCompletionsRequest;
import io.agentscope.core.chat.completions.model.ChatCompletionsChunk;
import reactor.core.publisher.Flux;

ChatCompletionsStreamingAdapter adapter = new ChatCompletionsStreamingAdapter();

// Convert OpenAI-style request → Agent invocation, and Agent events → OpenAI chunks
Flux<ChatCompletionsChunk> stream = adapter.stream(agent, request);
```

The adapter converts AgentScope's `Event` stream (including `REASONING` and `TOOL_RESULT`) into OpenAI-compatible `ChatCompletionsChunk` objects:

- Text deltas → `delta.content`
- Tool calls → `delta.tool_calls[]`
- Stream end → a chunk with `finish_reason`

## Message content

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

Easiest is the starter — it registers the controller. To do it manually:

```java
@RestController
public class ChatController {
    private final ChatCompletionsStreamingAdapter adapter = new ChatCompletionsStreamingAdapter();
    @Autowired private Agent agent;

    @PostMapping(value = "/v1/chat/completions",
                 produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(@RequestBody ChatCompletionsRequest req) {
        return adapter.stream(agent, req)
            .map(this::toSseLine);  // serialize and wrap "data: ..."
    }
}
```

## Model routing

OpenAI clients send a `model` field; route at the controller layer:

```java
String model = req.getModel();   // e.g. "gpt-4o"; route to different Agents
Agent target = agentRegistry.lookup(model);
return adapter.stream(target, req);
```

## Pairs well with

- **AG-UI** for fine-grained UI rendering with event semantics.
- **Chat Completions Web** for plain LLM-style integrations focused on OpenAI compatibility.

## List models

`GET /v1/models` returns the standard OpenAI models-list envelope:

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

By default the endpoint reports the model name of the configured `ReActAgent` (`Model#getModelName()`, resolved through `ReActAgent#getModel(RuntimeContext)`). To expose different names, configure an explicit list:

```yaml
agentscope:
  chat-completions:
    models-path: /v1/models   # default
    models:
      - my-agent-model
```

When configured, the list takes precedence and is returned in order with blank entries removed and duplicates dropped. `owned_by` is always `agentscope`, and `created` is always `0` because AgentScope does not track model creation times. Listing models is only for client discovery; it does not route requests or add model switching based on the request `model` field.
