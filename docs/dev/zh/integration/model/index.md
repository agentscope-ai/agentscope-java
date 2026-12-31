---
title: 模型提供商
en_link: /dev/en/integration/model/index
---

模型提供商扩展用于把 AgentScope Java 接入托管或本地 Chat Model API。对应扩展模块在 classpath 中时，可以通过 `ModelRegistry` 字符串 id 选择模型。

- [OpenAI](/dev/zh/integration/model/openai)
- [OpenAI Official](/dev/zh/integration/model/openai-official)
- [DeepSeek](/dev/zh/integration/model/deepseek)
- [GLM](/dev/zh/integration/model/glm)
- [Kimi](/dev/zh/integration/model/kimi)
- [MiniMax](/dev/zh/integration/model/minimax)
- [Volcengine](/dev/zh/integration/model/volcengine)
- [SiliconFlow](/dev/zh/integration/model/siliconflow)
- [OpenRouter](/dev/zh/integration/model/openrouter)
- [DashScope](/dev/zh/integration/model/dashscope)
- [Gemini](/dev/zh/integration/model/gemini)
- [Anthropic](/dev/zh/integration/model/anthropic)
- [Ollama](/dev/zh/integration/model/ollama)

## 批量语音识别

使用 OpenAI 或 DashScope 模型扩展，可以直接转录音频字节，无需先上传到公开地址。文件名应包含正确的扩展名，不带目录。订阅返回的 Mono 时才会发送请求。

```java
import io.agentscope.core.model.asr.ASRModel;
import io.agentscope.core.model.asr.ASRResponse;
import io.agentscope.extensions.model.openai.OpenAIASRModel;
import reactor.core.publisher.Mono;

ASRModel asr = new OpenAIASRModel(System.getenv("OPENAI_API_KEY"), "gpt-4o-mini-transcribe");
Mono<ASRResponse> result = asr.transcribe(audioBytes, "meeting.wav");
```

使用 DashScope 时，将实现类换成 `io.agentscope.extensions.model.dashscope.DashScopeASRModel`，使用 `DASHSCOPE_API_KEY` 和 `qwen3-asr-flash`。三参数构造方法在密钥和模型名前接收以 `/api/v1` 结尾的地域地址。转录完成前请勿修改音频字节。服务商未返回用量时，usage 或其中的单项指标可能为 `null`。两种实现均只支持整段音频。
