---
title: Gemini
en_link: /dev/en/integration/model/gemini
---

`agentscope-extensions-model-gemini` 接入 Google Gemini 模型。它支持 Gemini API，也可以通过显式配置走 Vertex AI 路径。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-model-gemini</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## ModelRegistry

设置 `GEMINI_API_KEY` 后，使用 `gemini:<model>` 字符串 id：

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model("gemini:gemini-2.0-flash") // 底层由 ModelRegistry.resolve(modelId) 解析
    .build();
```

## 显式 builder

需要自定义 API 设置、Vertex AI credentials、formatter、transport 或生成参数时，使用 builder：

```java
import io.agentscope.extensions.model.gemini.GeminiChatModel;

GeminiChatModel model = GeminiChatModel.builder()
    .apiKey(System.getenv("GEMINI_API_KEY"))
    .modelName("gemini-2.0-flash")
    .streamEnabled(true)
    .build();
```

## Thinking

Gemini 会将 `includeThoughts` 映射为思考摘要输出开关，将 `reasoningEffort` 映射为模型思考等级，
将 `thinkingBudget` 映射为思考 token 预算：

```java
GenerateOptions.builder()
    .includeThoughts(true)
    .reasoningEffort("high")
    .build();
```

不支持的取值和组合由 Gemini API 拒绝。

## 函数工具参数

Gemini 格式化器通过 `parametersJsonSchema` 发送本地工具的参数定义。它会展开本地引用，
合并兼容的 `allOf` 约束，不修改原始 `ToolSchema`。
格式化器和 AgentScope 输入校验器都使用 JSON Schema Draft 2020-12。格式化器会移除
OpenAPI 的 `nullable` 标记，但不会修改 `required` 或放宽类型约束。如需允许空值，
请显式使用 `type: ["string", "null"]` 等类型声明。

根类型应为 `object`。条件参数请放在嵌套属性中，并为每个分支提供完整定义。
Gemini 可能会忽略与 `properties` 同级的联合类型分支。

只有互斥的 `oneOf` 分支才会转换为 `anyOf`。只有各位置约束相同、且尾部约束兼容的元组
才会转换为单一的 `items` 定义。递归引用、声明了其他方言或带有未知结构化扩展的参数定义保持原样。
如果服务端不接受这类定义，请简化工具参数，格式化器不会自动放宽约束。

## 服务端工具

Gemini 内置工具由模型服务商执行，不会通过 AgentScope 本地 Toolkit 执行。使用显式 model
builder 配置这些工具：

```java
import io.agentscope.extensions.model.gemini.tool.GeminiServerTool;
import com.google.genai.types.GoogleSearch;
import com.google.genai.types.Tool;
import com.google.genai.types.UrlContext;

GeminiChatModel model = GeminiChatModel.builder()
    .apiKey(System.getenv("GEMINI_API_KEY"))
    .modelName("gemini-3.8-flash")
    .serverTools(List.of(
        GeminiServerTool.of(Tool.builder()
            .googleSearch(GoogleSearch.builder()
                .excludeDomains(List.of("example.com"))
                .build())
            .build()),
        GeminiServerTool.of(Tool.builder()
            .urlContext(UrlContext.builder())
            .build())
    ))
    .build();
```

`GeminiServerTool.of(...)` 可用于包装 Google GenAI SDK `Tool` builder 构建的内置服务端工具定义，
例如 Google Search、Google Maps、URL Context、Code Execution、File Search 和 Enterprise Web Search。

配置至少一个服务端工具后，AgentScope 会自动启用 Gemini 服务端调用上下文，并在对话历史中保留返回的
工具调用和结果。服务端工具与本地 function tools 相互独立，因此可以在同一次请求中同时提供。
不要用它包装自定义 function tools；`GeminiServerTool.of(...)` 会拒绝这类定义。

## Spring Boot

Spring Boot 应用可以使用 Gemini starter：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-gemini-spring-boot-starter</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

完整 builder 选项、formatter、credential 和 registry context 细节见 [模型](/dev/zh/docs/building-blocks/model)。
