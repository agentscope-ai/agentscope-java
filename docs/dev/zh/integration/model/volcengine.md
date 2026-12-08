---
title: Volcengine
en_link: /dev/en/integration/model/volcengine
---

`agentscope-extensions-model-openai` 通过 OpenAI 兼容模型栈提供火山引擎 Ark / 豆包的一等支持。引入 OpenAI 模型扩展模块后，可以通过 `ModelRegistry` 使用 `volcengine:<model>`。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-openai</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

设置 `VOLCENGINE_API_KEY` 后，使用 `volcengine:<model>` 字符串 id：

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("volcengine:doubao-seed-2-1-pro-260628") // 底层由 ModelRegistry.resolve(modelId) 解析
    .build();
```

Provider 默认使用 `https://ark.cn-beijing.volces.com/api/v3`（请求 URL 为 `.../api/v3/chat/completions`），发送请求前去掉 `volcengine:` 前缀，并使用 `io.agentscope.extensions.model.openai.compat.volcengine` 下的 Ark formatter。可通过 `ModelCreationContext.apiKey`、`baseUrl`、`endpointPath` 覆盖默认值。

## 思考模式

通过 `ModelCreationContext` 解析模型时开启或关闭 Ark 思考模式：

```java
Model model = ModelRegistry.resolve(
    "volcengine:doubao-seed-2-1-pro-260628",
    ModelCreationContext.builder()
        .enableThinking(true)
        .build());
```

`enableThinking(true/false)` 发送 `thinking` 为 `{"type":"enabled"}` / `{"type":"disabled"}`；不设置则省略 `thinking`，沿用 Ark 默认。调用方自带的 `thinking` body 参数以**整对象替换**方式优先——它整体替换派生对象（不做内层字段合并），因此同时需要多个字段时请提供包含 `type` 的完整对象。`reasoningEffort` 独立透传为顶层 `reasoning_effort` 字段。

## 音频输入

Ark formatter 把音频块转换为 `input_audio` 部分：远程 URL 透传为 `{url, format}`，base64 源为 `{data, format}`，`file://` URL 会被读取并 base64 编码。MIME 到格式映射覆盖 mp3（`audio/mpeg`、`audio/mp3`）、wav（`audio/wav`）、aac（`audio/aac`）、m4a（`audio/mp4`）；不支持的音频 MIME 会被跳过而非误标。

模型调用在订阅时读取本地文件（上限 50 MB），文件不可读、非普通文件或超过 50 MB 时会返回错误。可用 `Path.toUri()` 构造本地文件 URL，无法从 URL 推断 MIME 时请显式指定。

## 推理历史回放

assistant 轮次会把全部 `ThinkingBlock` 用换行拼接进 `reasoning_content`，在多轮工具调用中保留多块推理内容。

## 能力默认值

由于没有任何默认运行的 Ark 回归验证，Ark 原生结构化输出（`response_format` json_schema）与命名 `tool_choice` 支持**默认不假定**，agent 使用 fallback 策略。确认你的部署支持后，可通过 context 选项显式开启：

```java
ModelCreationContext.builder()
    .option("nativeStructuredOutput", true)
    .option("supportsToolChoiceSpecific", true)
    .build();
```

## 范围之外

本入口暂不承载任意 `DataBlock` 媒体附加参数（`model_extra`）与 opt-in 内容过滤错误归一化；这两项需要 core/跨 provider 改动，单独跟踪。能构造请求不等于线上某部署支持该参数——请用你自己的模型/deployment 实测。
