---
title: Model Providers
zh_link: /dev/zh/integration/model/index
---

Model provider extensions connect AgentScope Java to hosted or local chat model APIs. Each provider can be selected through a `ModelRegistry` id when its extension module is on the classpath.

- [OpenAI](/dev/en/integration/model/openai)
- [OpenAI Official](/dev/en/integration/model/openai-official)
- [DeepSeek](/dev/en/integration/model/deepseek)
- [GLM](/dev/en/integration/model/glm)
- [Kimi](/dev/en/integration/model/kimi)
- [MiniMax](/dev/en/integration/model/minimax)
- [Volcengine](/dev/en/integration/model/volcengine)
- [SiliconFlow](/dev/en/integration/model/siliconflow)
- [OpenRouter](/dev/en/integration/model/openrouter)
- [DashScope](/dev/en/integration/model/dashscope)
- [Gemini](/dev/en/integration/model/gemini)
- [Anthropic](/dev/en/integration/model/anthropic)
- [Ollama](/dev/en/integration/model/ollama)

## Batch speech recognition

Use the OpenAI or DashScope model extension to transcribe a recording directly from bytes. Supply a plain filename with the correct extension. The service receives the audio when you subscribe to the returned Mono.

```java
import io.agentscope.core.model.asr.ASRModel;
import io.agentscope.core.model.asr.ASRResponse;
import io.agentscope.extensions.model.openai.OpenAIASRModel;
import reactor.core.publisher.Mono;

ASRModel asr = new OpenAIASRModel(System.getenv("OPENAI_API_KEY"), "gpt-4o-mini-transcribe");
Mono<ASRResponse> result = asr.transcribe(audioBytes, "meeting.wav");
```

For DashScope, use `io.agentscope.extensions.model.dashscope.DashScopeASRModel` with `DASHSCOPE_API_KEY` and `qwen3-asr-flash`. The three-argument constructor takes a regional base URL ending in `/api/v1` before the key and model. Keep the bytes unchanged until completion. Usage or individual metrics can be `null` if the provider omits them. Both adapters are batch-only.
