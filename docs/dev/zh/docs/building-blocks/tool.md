---
title: Tool
description: 定义、注册并管理 agent 可调用的能力
en_link: /dev/en/docs/building-blocks/tool
---

## 概述

Tool 是 agent 与外部世界交互的方式 —— 执行业务操作、调用 API、读写数据等。每个 tool 通过 JSON Schema 暴露给 LLM，agent 通过统一接口完成调用。

AgentScope 把 tool 相关的构件组织成三个概念：

- **Tool** —— 任意实现 `AgentTool` 接口（通常通过继承 `ToolBase`）或在普通类的方法上标注 `@Tool` 注解的对象。Java 端把后者称为 *reflective function tool*，由 `Toolkit#registerTool(Object)` 自动反射注册。
- **Toolkit** —— 容器，负责注册 tool、MCP 客户端与 skill，向模型暴露它们的 JSON schema，并把每次工具调用分发到对应的 tool 对象。
- **Tool Group** —— 一组带名称的 tool / MCP / skill 集合，可以作为整体激活或停用。Agent 在运行时通过内置 meta tool 切换 group，让上下文保持聚焦。

```java
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.builtin.TodoTools;

Toolkit toolkit = new Toolkit();
toolkit.registerTool(new TodoTools());
toolkit.registerTool(new MyCustomTools());
```

只调用 `registerTool(Object)` 时，被注册对象上所有 `@Tool` 方法都进入特殊的 `"basic"` 组 —— 该组始终激活。追加 MCP 客户端、tool group 或 skill 即可拓展 agent 的能力 —— 见下文各节。

## Java Tool

Java tool 是任意满足 `AgentTool` 契约的对象。AgentScope 同时提供了一个 `ToolBase` 抽象基类用于显式建模带参数 schema 的 tool，以及一个反射适配器用于把普通方法包装成 tool。

### AgentTool / ToolBase 接口

`ToolBase` 是 `AgentTool` 的抽象实现，下表列出其属性与方法。

向 agent 与运行时描述 tool 的属性：

| 方法 | 类型 | 说明 |
|---|---|---|
| `getName()` | `String` | 暴露给 agent 的 tool 名称 |
| `getDescription()` | `String` | 面向 agent 的功能描述 |
| `getParameters()` | `Map<String, Object>` | 定义参数的 JSON Schema |
| `isConcurrencySafe()` | `boolean` | 是否可并发调用 |
| `isReadOnly()` | `boolean` | 是否只读、不产生副作用 |
| `isExternalTool()` | `boolean` | 为 `true` 时执行委派给外部（见 [定义外部执行 Tool](#定义外部执行-tool)） |
| `isStateInjected()` | `boolean` | 为 `true` 时框架注入 `AgentState` 参数 |
| `isMcp()` | `boolean` | 是否来自 MCP 服务 |
| `getMcpName()` | `String` | `isMcp()` 为 `true` 时所属 MCP 服务名 |

接入执行流程与权限系统的方法：

| 方法 | 必需 | 说明 |
|---|---|---|
| `checkPermissions(toolInput, context)` | 是 | 执行前的运行时权限检查；返回 `Mono<PermissionDecision>` |
| `matchRule(ruleContent, toolInput)` | 可选 | 权限系统中的自定义规则匹配；返回 `boolean` |
| `generateSuggestions(toolInput)` | 可选 | 基于本次工具调用生成建议规则；返回 `List<PermissionRule>` |
| `callAsync(param)` | 可选 | tool 的执行逻辑；返回 `Mono<ToolResultBlock>`。外部执行 tool 不需要实现。 |

### 使用内置 Tool

AgentScope 当前提供以下内置 tool：

| Tool | 说明 | 只读 |
|------|------|------|
| `TodoTools.todoWrite` | 维护当前会话的结构化任务列表（全列表替换语义；`todo_write` 返回不可变短回执，Java 兼容方法 `todoWrite(...)` 保持完整清单输出） | 否 |

使用方式：

```java
Toolkit toolkit = new Toolkit();
toolkit.registerTool(new io.agentscope.core.tool.builtin.TodoTools());
```


<Note>

Toolkit 在出现额外 tool group 或 skill 时会自动注册 `reset_tools` meta tool 与 skill 查看器工具 `load_skill_through_path`，开发者无需手动实例化。详见 [自我管理 Tool](#自我管理-tool) 与 [Skill](#skill)。

</Note>


### 自定义 Tool（注解式）

最轻量的写法：在普通类的方法上标注 `@Tool` 与 `@ToolParam`，然后通过 `Toolkit#registerTool(Object)` 反射注册。框架自动从 Java 类型推导 JSON schema，从 `description` 取面向 agent 的说明。

```java
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

public class SimpleTools {

    @Tool(
            name = "get_current_time",
            description = "Returns the current time in a given IANA timezone.",
            readOnly = true,
            concurrencySafe = true)
    public String getCurrentTime(
            @ToolParam(name = "timezone", description = "IANA timezone, e.g. Asia/Shanghai")
                    String timezone) {
        return LocalDateTime.now(ZoneId.of(timezone))
                .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }
}

Toolkit toolkit = new Toolkit();
toolkit.registerTool(new SimpleTools());
```

`@Tool` 常用属性：

| 属性 | 类型 | 说明 |
|------|------|------|
| `name` | `String` | tool 名（默认取方法名） |
| `description` | `String` | 面向 agent 的描述 |
| `readOnly` | `boolean` | 是否只读（默认 `false`） |
| `concurrencySafe` | `boolean` | 是否可并发调用（默认 `true`） |
| `evictable` | `boolean` | 超大结果卸载是否可以替换该工具的结果（默认 `true`） |
| `prunable` | `boolean` | 对话裁剪是否可以修剪该工具的较旧结果（默认 `true`） |
| `stateInjected` | `boolean` | 是否在调用时注入 `AgentState` 作为额外参数（默认 `false`） |
| `dangerousFiles` / `dangerousDirectories` | `String[]` | 追加自定义危险路径列表 |
| `converter` | `Class<? extends ToolResultConverter>` | 自定义返回值到 `ToolResultBlock` 的转换器 |

[CodingAgent 示例](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/agents/agentscope-codingagent/README_zh.md) 通过 `@Tool` 注册了自定义工具 `fetch_url`，默认使用 HTTP 抓取网页。要渲染依赖 JavaScript 的公开网页，请在启动示例前将 `CODING_MOLI_PATH` 设为 Moli 可执行文件的绝对路径。Moli 在会话沙箱外的应用主机上运行。

### 自定义 Tool（继承 `ToolBase`）

需要自定义权限策略、外部执行或更复杂的 schema 时，继承 `ToolBase`：

```java
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Mono;

public class WebSearchTool extends ToolBase {

    public WebSearchTool() {
        super(
                ToolBase.builder()
                        .name("WebSearch")
                        .description("Search the web for information on a given query.")
                        .inputSchema(Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "query", Map.of(
                                                "type", "string",
                                                "description", "The search query.")),
                                "required", List.of("query")))
                        .readOnly(true)
                        .concurrencySafe(true));
    }

    @Override
    public Mono<PermissionDecision> checkPermissions(
            Map<String, Object> toolInput, PermissionContextState context) {
        return Mono.just(PermissionDecision.allow("Web search is read-only."));
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        String query = (String) param.getInput().get("query");
        return doSearchAsync(query)
                .map(text ->
                        ToolResultBlock.builder()
                                .id(param.getId())
                                .name(getName())
                                .output(List.of(TextBlock.builder().text(text).build()))
                                .build());
    }
}
```

### 定义外部执行 Tool

外部执行 tool 把实际执行委派给 agent 运行时之外 —— 通常是人工操作员或外部系统。Agent 调用此类 tool 时会发出 `RequireExternalExecutionEvent` 并暂停。下一次调用回传匹配的 `ToolResultBlock` 后，agent 会发出带有相同 `replyId` 的 `ExternalExecutionResultEvent`，然后继续执行。

这种模式是 [human-in-the-loop](/dev/zh/docs/building-blocks/agent) 工作流的基础 —— 某些动作需要人工确认或人工执行。

创建外部执行 tool 只需把 `externalTool` 设为 `true`，不必实现 `callAsync`：

```java
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolBase;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Mono;

public class HumanApprovalTool extends ToolBase {

    public HumanApprovalTool() {
        super(
                ToolBase.builder()
                        .name("HumanApproval")
                        .description("Request human approval for a sensitive operation.")
                        .inputSchema(Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "action", Map.of("type", "string"),
                                        "reason", Map.of("type", "string")),
                                "required", List.of("action", "reason")))
                        .readOnly(false)
                        .concurrencySafe(true)
                        .externalTool(true));
    }

    @Override
    public Mono<PermissionDecision> checkPermissions(
            Map<String, Object> toolInput, PermissionContextState context) {
        return Mono.just(PermissionDecision.allow("External tool dispatch is always allowed."));
    }
}
```

完整可运行示例：`agentscope-examples/documentation/.../tool/ToolBaseExample.java`、`tool/ToolExecutionContextExample.java`。

## 接收 Context

每次 `agent.call(msgs, runtimeContext)` 传入的 [`RuntimeContext`](/dev/zh/docs/building-blocks/agent#runtimecontext-per-call-上下文) 会自动透传到所在 reply 内每一次工具调用。Tool 可以用两种方式拿到它：注解式 tool 走自动注入，`ToolBase.callAsync` 走 `ToolCallParam`。

### 自动注入（`@Tool` 方法）

`@Tool` 方法签名里，**没有标注 `@ToolParam`** 的参数会被框架视为「需要从框架注入」，并按下表的优先级解析：

| 参数类型 | 注入来源 |
|---------|---------|
| `ToolEmitter` | 流式中间产物 emitter 和工具调用上下文（无配置时为 no-op） |
| `Agent` | 当前 agent 实例 |
| `AgentState` | 当前 call 的 per-session 状态（通过 `RuntimeContext.getAgentState()` 获取） |
| `RuntimeContext` | 当前 per-call 上下文 |
| `ToolExecutionContext` | `runtimeContext.asToolExecutionContext()`（兼容层，已 deprecated） |
| 其它用户自定义 POJO 类型 | `runtimeContext.get(ParamType.class)` —— 即调用方在 `RuntimeContext.builder().put(ParamType.class, value)` 注册的对象 |

注入的 `ToolEmitter` 会提供当前工具调用 ID，可用于把进度与前端状态或其它共享存储关联起来：

```java
@Tool(name = "run_task", description = "Run a long-running task")
public String runTask(ToolEmitter emitter) {
    String toolCallId = emitter.getToolCallId();
    if (toolCallId != null) {
        progressByToolCall.put(toolCallId, "running");
    }
    return "done";
}
```

当 emitter 没有工具调用上下文时（例如 no-op 或自定义 emitter），`getToolCallId()` 返回 `null`。

「用户自定义 POJO」的判定：参数没有 `@ToolParam`、不是基本类型、不是 `ContentBlock` / `Msg`、不在 `java.*` / `javax.*` 包下。其余参数（带 `@ToolParam` 或属于上述兜底类型）从 LLM 提供的 JSON 输入按名称取值。

```java
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

public record UserContext(String username, String locale) {}

public class PersonalizedTools {

    @Tool(name = "greet", description = "Greet the user with a custom greeting")
    public String greet(
            @ToolParam(name = "greeting", description = "Greeting word, e.g. 'Hello'")
                    String greeting,                  // ← 由模型提供
            UserContext userCtx) {                    // ← 由框架自动注入
        return greeting + ", " + (userCtx == null ? "unknown" : userCtx.username()) + "!";
    }
}
```

调用方按类型注册同款 POJO 后，每次 `call` 就会自动把对应实例分发到所有需要它的 tool：

```java
RuntimeContext ctx =
        RuntimeContext.builder()
                .put(UserContext.class, new UserContext("alice", "en"))
                .userId("alice")
                .build();

agent.call(List.of(new UserMessage("Greet me.")), ctx).block();
```

模型不需要把 `userCtx` 写进 JSON 参数——schema 里也不会出现它。完整示例：`agentscope-examples/documentation/.../tool/ToolExecutionContextExample.java`。

### `ToolBase.callAsync` 中访问

继承 `ToolBase` 的 tool 通过 `ToolCallParam` 取 context：

```java
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import reactor.core.publisher.Mono;

public class TenantAwareTool extends ToolBase {

    public TenantAwareTool() {
        super(/* builder ... */);
    }

    @Override
    public Mono<io.agentscope.core.message.ToolResultBlock> callAsync(ToolCallParam param) {
        RuntimeContext rc = param.getRuntimeContext();
        String tenantId = rc != null ? rc.getUserId() : null;
        TenantConfig cfg = rc != null ? rc.get(TenantConfig.class) : null;
        // ... 用 tenantId / cfg 执行业务 ...
    }
}
```

`ToolCallParam` 同时暴露 `getAgent()`、`getInput()`、`getEmitter()`、`getToolUseBlock()` 以及（已 deprecated 的）`getContext()`。新代码使用 `getRuntimeContext()`。

### 协调 hook 与 tool

`RuntimeContext` 的 string 层（`put(String, Object)` / `get(String)`）是同一次 `call` 内 middleware 与 tool 之间的临时通信通道——middleware 在 `onActing`/`onReasoning` 等位置写入，tool 通过注入 `RuntimeContext` 参数读取；调用结束后该实例与 hook 一并解绑。

## MCP

AgentScope 集成 [Model Context Protocol (MCP)](https://modelcontextprotocol.io/)，让 agent 可以接入任意 MCP 兼容的工具提供方。框架自动处理协议协商、工具发现与结果转换。

支持三种连接方式：

- **STDIO** —— 本地进程 stdin/stdout 通信
- **SSE / Streamable HTTP** —— 远程 HTTP 长连接

MCP tool 在 toolkit 中以 `mcp__{server_name}__{tool_name}` 命名，避免冲突；标注了 `readOnlyHint` 的 tool 会被权限系统自动放行。

### 注册 MCP Tool

通过 `McpClientBuilder` 构建 `McpClientWrapper`，再注册到 `Toolkit`：


<Tabs>


<Tab title="STDIO">

```java
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;

McpClientWrapper filesystem =
        McpClientBuilder.create("filesystem")
                .stdioTransport("mcp-server-filesystem", "--root", "/my/project")
                .buildAsync()
                .block();

Toolkit toolkit = new Toolkit();
toolkit.registerMcpClient(filesystem).block();
```

</Tab>


<Tab title="Streamable HTTP">

```java
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;

McpClientWrapper weather =
        McpClientBuilder.create("weather")
                .streamableHttpTransport("https://api.weather.com/mcp")
                .header("Authorization", "Bearer xxx")
                .buildAsync()
                .block();

Toolkit toolkit = new Toolkit();
toolkit.registerMcpClient(weather).block();
```

**无状态模式**。如果服务端明确允许跳过 MCP 握手直接发送 `tools/list` 和 `tools/call`，可在构建客户端前加上 `.stateless(true)`。每次操作创建独立的 MCP 会话和传输对象，跳过 `initialize` 和 `notifications/initialized`。需要协议协商或用户交互（elicitation）的服务端请保留默认的有状态模式。无状态模式仅支持 Streamable HTTP。端点必须是完整的 HTTP 或 HTTPS URL，`timeout` 必须为正值。客户端可以接收 POST 返回的 JSON 或 SSE 事件流，不会另发 GET 建立事件流。

每个无状态客户端复用一个 JDK HTTP 客户端和连接池。`customizeStreamableHttpClient` 在构建每个客户端时执行一次。`buildSync()` 在调用线程上执行该回调，`buildAsync()` 在 Reactor 的 `boundedElastic` 调度器上执行。请通过 `httpRequestCustomizer` 为每次请求设置身份凭证，避免在共享的 Cookie 存储中保存租户身份。无论使用 `buildSync()` 还是 `buildAsync()`，POST 和会话清理 DELETE 的请求回调都在 Reactor 的 `boundedElastic` 调度器上执行。回调可能并发运行，需保证线程安全。

使用同一个 `McpTransportContext` 实例的并发工具发现请求可以共享一次查询。单个订阅者取消不会影响其他订阅者。不同凭证请使用独立的上下文，工具集不同时还应分别创建 `Toolkit`。如果配置了 HTTP 自定义回调但未提供身份上下文，客户端会分别查询。查询完成后，客户端不缓存工具列表。

无状态工具发现的所有分页共用 `timeout` 设置的时限。游标重复时，查询会报错并停止。传输清理单独计时，最长为 2 秒，且不超过 `timeout`。清理失败时，客户端记录警告并保留原始结果或异常。DELETE 返回 404（会话已不存在）或 405（服务端不支持 DELETE）时不记录警告。最后一个等待者取消后，客户端会释放本次查询的传输资源。注册失败或取消后可复用客户端。

多个 `Toolkit` 共享同一个客户端时，任意一个调用 `removeMcpClient(name)` 移除它或调用 `closeMcpClients()` 都会关闭该客户端，影响所有共享方。如果需要独立关闭，请分别构建客户端。

</Tab>


<Tab title="SSE">

```java
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;

McpClientWrapper search =
        McpClientBuilder.create("search")
                .sseTransport("https://api.search.com/mcp/sse")
                .buildAsync()
                .block();

Toolkit toolkit = new Toolkit();
toolkit.registerMcpClient(search).block();
```

</Tab>


</Tabs>


完整运行示例：`agentscope-examples/documentation/.../mcp/McpStdioExample.java`、`mcp/McpSseExample.java`、`mcp/McpStreamableHttpExample.java`。

### 按请求传递 HTTP 认证

当凭证随用户或请求变化时，在应用的请求入口取得凭证，并通过 Reactor Context 传递。HTTP 请求定制器可以从 `McpTransportContext` 参数中读取它，即使执行已经切换到其他线程。存储在 Spring Security 线程局部变量中的 `Authentication` 不会自动出现在定制器中。

通过 `buildSync()` 和 `buildAsync()` 创建的客户端均支持此用法，适用于 SSE 和 Streamable HTTP。同步 wrapper 仍在 `boundedElastic` 上执行阻塞的 SDK 操作。

```java
import io.agentscope.core.message.Msg;
import io.modelcontextprotocol.common.McpTransportContext;
import reactor.core.publisher.Mono;

McpClientWrapper orders = McpClientBuilder.create("orders")
        .streamableHttpTransport(mcpUrl)
        .httpRequestCustomizer((builder, method, uri, body, ctx) -> {
            String token = (String) ctx.get("orders.accessToken");
            if (token != null) {
                builder.setHeader("Authorization", "Bearer " + token);
            }
        })
        .buildSync();

Toolkit toolkit = new Toolkit();
McpTransportContext setupContext = McpTransportContext.create(
        Map.of("orders.accessToken", registrationToken));
toolkit.registerMcpClient(orders)
        .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, setupContext))
        .block();

// Build the agent with this toolkit. Capture userToken before crossing threads.
McpTransportContext callContext = McpTransportContext.create(
        Map.of("orders.accessToken", userToken));
Mono<Msg> reply = agent.call(message, runtimeContext)
        .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, callContext));
```

从响应式请求处理器返回 `reply`，或在应用的执行边界订阅它。为初始化和工具发现提供注册时的凭证，再为每次 Agent 调用创建对应的上下文。同样的 `contextWrite` 也适用于 `streamEvents()`，以及 wrapper 的 `listTools()`、`callTool()` 等直接调用。将上下文放在每次返回的 publisher 上，不要在共享 Agent 或客户端上保存“当前 token”。一次调用需要多个 MCP 客户端的凭证时，使用不同的元数据键。在不同身份之间复用客户端，还要求 MCP 服务端允许这样使用其会话。

`RuntimeContext` 属性和 MCP 请求的 `_meta` 不会自动转换成 HTTP 认证。如果自行构造 SDK 的 `McpSyncClient` 再传入 `McpSyncClientWrapper`，仍以其已配置的 SDK context provider 为准；builder 的 Reactor Context 桥接不会重新配置外部客户端。

### MCP 工具结果元数据

MCP server 可以在工具结果里附带 `_meta` 映射。AgentScope 默认不会暴露这份原始映射。如需暴露选中的字段，可以在连接上注册有序的 `resultCustomizers` 列表。AgentScope 将 customizer 累积的元数据写入工具结果的 `McpTool.METADATA_MCP_RESULT_META`（`io.agentscope/mcpResultMeta`）字段。运行时把该元数据复制到 `ToolResultEndEvent` 上，并将工具结果的 `output` 发送给模型。

如需显式暴露 server 返回的整份 map，可以这样复制：

```java
McpClientWrapper customized =
        McpClientBuilder.create("customized-mcp")
                .streamableHttpTransport("https://mcp.example.com/http")
                .resultCustomizers(
                        List.of(
                                (ctx, resultMetadata) ->
                                        resultMetadata.putAll(ctx.resultMeta())))
                .buildSync();
```

Customizer 也可用于筛选字段或生成稳定 key。它们按列表顺序对该连接上每次调用完成执行，包括 server 标记为失败的结果。每个 customizer 会收到调用身份（`toolName`、`remoteToolName`、`toolCallId`）、实际发送的参数（已合并 preset 参数）、server 的 `_meta`、原始 `CallToolResult`，以及截至当前已累积元数据的可变浅拷贝。第一个 customizer 收到的是空 map。后面的 customizer 可以覆盖或删除前面的条目。列表在 wrapper 构建时固定。要调整规则，请重建连接。

如果某个 customizer 抛出异常，框架会记录异常，丢弃该回调对顶层条目的修改，然后继续执行下一个 customizer。请将已有值视为只读，需要修改时请替换整个值。框架会在附加元数据前清理 null key 和 null value。未配置 customizer 时，即使 server 返回了 `_meta`，也不会添加 `io.agentscope/mcpResultMeta`。

如果业务实现自定义 `McpClientWrapper` 装饰器，应把 `delegate.getResultCustomizers()` 传给父类构造器，或重写 `getResultCustomizers()` 返回 delegate 的列表；同时应让 `propagateMeta` 与 delegate 保持一致。

## Skill

Skill 是基于 markdown 的指令集，无需写新工具代码即可拓展 agent 能力。每个 skill 是一个目录，包含一个带 frontmatter 元数据与详细指令的 `SKILL.md` 文件。

与 tool 不同，skill 不能被直接调用。Agent 通过自动注册的查看器工具 `load_skill_through_path` 读取 skill 指令，再用现有的 tool 按指令执行。

### 注册 Skill

通过 `ReActAgent.builder().skillRepository(...)` 直接挂载一个或多个 `AgentSkillRepository`。Builder 在 `build()` 时自动装配 `DynamicSkillMiddleware`，每次 `call()` 都会按 skill 来源刷新 skill prompt 与 tool group：

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.skill.repository.FileSystemSkillRepository;
import java.nio.file.Paths;

ReActAgent agent =
        ReActAgent.builder()
                .name("SkillCreator")
                .sysPrompt("...")
                .model(model)
                .skillRepository(new FileSystemSkillRepository(Paths.get("/path/to/skills"), false))
                .build();
```

多次调用 `skillRepository(...)` 按调用顺序追加（低 → 高优先级），同名 skill 后者覆盖前者；如需替换整批，调用 `skillRepositories(List<AgentSkillRepository>)`。

如果使用 `DynamicSkillMiddleware.toolOnly(...)` 通过加载器按需读取资源，请将所有仓库按优先级从低到高传给这一个中间件。Agent 构建时会拒绝第二个参与生成提示词的动态技能中间件，包括由 `skillRepository(...)` 自动安装的中间件。

在 `toolOnly` 模式下，请让 `load_skill_through_path` 在本地执行且不加入工具组。首次生成提示词时，中间件会拒绝预设了 `skillId` 或 `path` 的加载器，因为预设值会覆盖模型的选择。可用 `toolkit.hasToolPresetParameter(toolName, parameterName)` 检查参数是否已预设，无需读取参数值。

在 `toolOnly` 模式下，每次调用的 `ToolRequestConfig` 也必须保留本地加载器。使用 `EXTERNAL_ONLY` 或传入名为 `load_skill_through_path` 的外部工具时，本次调用会在读取仓库或调用模型前失败。要同时使用技能和外部工具，请选择 `MERGE_EXTERNAL_PRIORITY` 并为外部工具使用不同的名称。后续调用仍可使用本地加载器。

参考实现：`agentscope-examples/documentation/.../skill/AgentSkillExample.java`、`skill/SkillWithToolGroupExample.java`。

### Skill 的工作方式

`Toolkit` 在含 skill 时，注册与查看分两阶段进行。

初始化阶段：

- Toolkit 扫描所有注册的 skill 来源，收集每个 skill 的名称、描述与目录。
- 自动把内置查看器工具 `load_skill_through_path`（实现位于 `io.agentscope.core.skill.SkillToolFactory`）作为无分组、始终可见的工具注册。
- 组装一段 system prompt 片段，列出可用 skill（仅名称与描述），并指示 agent 通过 `load_skill_through_path` 读取完整内容。

运行时阶段，agent 用两个必填参数调用查看器：

| 参数 | 类型 | 说明 |
| --- | --- | --- |
| `skillId` | `string`（枚举：已注册的 skill ID） | 要加载的 skill。 |
| `path` | `string` | 传 `"SKILL.md"` 取该 skill 的 markdown 指令；或传 skill 声明过的精确资源路径，例如 `"references/guide.md"`、`"scripts/run.py"`。不要传 `"."`、`"./"`、目录或绝对路径。 |

调用示例：

```json
{
  "name": "load_skill_through_path",
  "input": { "skillId": "pdf-extractor", "path": "SKILL.md" }
}
```

每次成功调用产生两件事：

1. 返回请求的内容（`SKILL.md` markdown，或指定的资源文件）。
2. **激活该 skill** —— Toolkit 中与之绑定的 tool group 被启用，本轮对话余下时段都可调用 skill 自带的工具。如果 `path` 不存在，查看器会返回错误并列出可用资源路径（`SKILL.md` 始终排在第一位），便于 agent 重试。


<Note>

Skill 不是 tool —— agent 不能直接调用 skill。它必须先用 `load_skill_through_path` 读取指令，再用其他 tool 按描述的步骤执行。

</Note>


### Skill 执行脚本：配置 Shell 工具

Skill 只提供指令，真正的执行依赖 agent 已有的 tool。如果 skill 指令涉及脚本执行（例如 `scripts/run.py`），agent 需要拥有 shell 执行能力：

- **`ReActAgent`** —— 注册 `ShellCommandTool` 到 toolkit：

```java
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.coding.ShellCommandTool;
import io.agentscope.core.tool.file.ReadFileTool;
import io.agentscope.core.tool.file.WriteFileTool;

Toolkit toolkit = new Toolkit();
toolkit.registerTool(new ShellCommandTool());
toolkit.registerTool(new ReadFileTool("/path/to/base/dir"));
toolkit.registerTool(new WriteFileTool("/path/to/base/dir"));

ReActAgent agent =
        ReActAgent.builder()
                .name("SkillAgent")
                .sysPrompt("...")
                .model(model)
                .toolkit(toolkit)
                .skillRepository(skillRepo)
                .build();
```

- **`HarnessAgent`** —— harness 模块自带 workspace 感知的 shell 与文件工具（`execute`、`read_file`、`write_file` 等），无需额外注册。

### Skill + ToolGroup：按需披露工具

`SkillToolGroup` 把一组 tool 绑定到某个 skill name —— agent 加载该 skill 时 tool group 自动激活，未加载时 tool 不出现在模型 schema 中，减少上下文噪音。

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.tool.Toolkit;

Toolkit toolkit = new Toolkit();

// 1. 创建与 skill 绑定的 tool group（初始不激活）
toolkit.createSkillToolGroup(
        "analysis-tools",                // group 名
        "Data analysis tools",           // 描述
        false,                           // 初始不激活
        "data-analysis");                // 绑定的 skill name

// 2. 把 tool 注册到该 group
toolkit.registration()
        .tool(new AnalysisTools())
        .group("analysis-tools")
        .apply();

// 3. 构建 agent，启用 meta tool 支持模型主动切换 group
ReActAgent agent =
        ReActAgent.builder()
                .name("AnalysisAgent")
                .sysPrompt("...")
                .model(model)
                .toolkit(toolkit)
                .skillRepository(skillRepo)
                .enableMetaTool(true)
                .build();
```

当 agent 通过 `load_skill_through_path` 加载名为 `data-analysis` 的 skill 时，`analysis-tools` group 自动激活，其中的 tool 立即可用。配合 `enableMetaTool(true)`，模型还可以通过 `reset_tools` 主动管理 tool group 的激活状态。

参考实现：`agentscope-examples/documentation/.../skill/SkillWithToolGroupExample.java`。

## 自我管理 Tool

内置 **meta tool**（`reset_tools`）让 agent 在运行时自我管理哪些 tool group 处于激活状态，从而保持上下文聚焦 —— 只有与当前任务相关的 tool 暴露给模型。

### 定义 Tool Group

`ToolGroup` 是带名称的 tool / MCP / skill 集合。把 group 注册到 `Toolkit` 后再用 builder 启用 meta tool：

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolGroup;
import io.agentscope.core.tool.ToolGroupScope;

Toolkit toolkit = new Toolkit();
toolkit.registerTool(new BasicTools());

ToolGroup database =
        ToolGroup.builder()
                .name("database")
                .description("Tools for database operations.")
                .scope(ToolGroupScope.SESSION)
                .active(false)
                .build();
database.addTool("db_query");
database.addTool("db_migrate");
toolkit.registerTool(new DatabaseTools());
toolkit.registerToolGroup(database);

ToolGroup deployment =
        ToolGroup.builder()
                .name("deployment")
                .description("Tools for deploying services.")
                .scope(ToolGroupScope.SESSION)
                .active(false)
                .build();
deployment.addTool("deploy");
deployment.addTool("rollback");
toolkit.registerTool(new DeploymentTools());
toolkit.registerToolGroup(deployment);

ReActAgent agent =
        ReActAgent.builder()
                .name("router")
                .toolkit(toolkit)
                .enableMetaTool(true)
                .build();
```

`ToolGroup` 接收名称、描述、作用域（`ToolGroupScope`）以及初始激活态。保留名 `"basic"` 由 `Toolkit#registerTool(Object)` 自动构成，且始终激活。

### 使用 Meta Tool

只要存在至少一个非 basic 的 tool group，并通过 `enableMetaTool(true)` 打开开关，`Toolkit` 就会自动注册 `reset_tools` 并把其 schema 暴露给 agent。每个非 basic group 在 schema 中表示为一个布尔字段，agent 调用 meta tool 时声明期望的最终状态。

运行时行为：

- `"basic"` 组中的 tool 始终暴露，meta tool 不会影响它们。
- 每次调用 `reset_tools` 都会**整体覆盖**激活集合 —— 任何未显式置为 `true` 的非 basic group 都会被停用，无论之前的状态。
- 对每个本次切换为激活的 group，其 description 与（若提供的）使用说明会被拼接进 meta tool 的返回值，告诉 agent 如何正确使用该组。
- 未激活 group 中的 tool 不会出现在 agent 的工具 schema 中，从而把上下文留给当前激活的工具集。


<Warning>

Meta tool 的输入表示所有 group 的**最终状态**而非增量。任何未显式置为 `true` 的 group 都会被停用，无论之前的状态如何。

</Warning>


## 延伸阅读


<CardGroup cols={2}>



<Card title="Agent" href="/dev/zh/docs/building-blocks/agent">


Agent 如何在 ReAct 循环中编排 tool 调用

</Card>


<Card title="Permission System" href="/dev/zh/docs/building-blocks/permission-system">


精细控制哪个 tool 可以执行、何时执行

</Card>


<Card title="Middleware" href="/dev/zh/docs/building-blocks/middleware">


用洋葱式 middleware 拦截并改写 tool 调用

</Card>


<Card title="Human-in-the-Loop" href="/dev/zh/docs/building-blocks/agent">


外部执行 tool 与人工审批工作流

</Card>



</CardGroup>


## 复用 LangChain4j 工具

可选模块 `agentscope-extensions-langchain4j` 让 Toolkit 直接复用带有 LangChain4j `@Tool` 注解的对象。模块注册原有的绑定执行器，因此工具名称、继承的注解以及 LangChain4j 的参数转换逻辑仍然生效。依赖版本应与项目中的 AgentScope 版本一致：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-langchain4j</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

同步工具应使用有界调度器执行，并显式映射当前调用的上下文。下面将 AgentScope 会话 ID 映射为 LangChain4j 的 chat memory ID，原工具可以通过 `@ToolMemoryId` 接收它：

```java
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import dev.langchain4j.invocation.InvocationContext;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.langchain4j.LangChain4jTools;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

class SessionTools {
    @Tool("Return the current session ID")
    public String currentSession(@ToolMemoryId String sessionId) {
        return sessionId;
    }
}

Scheduler toolWorkers = Schedulers.newBoundedElastic(4, 64, "langchain4j-tools");
Toolkit toolkit = new Toolkit();
LangChain4jTools.registerAnnotated(
        toolkit, new SessionTools(), toolWorkers,
        param -> InvocationContext.builder()
                .chatMemoryId(param.getRuntimeContext().getSessionId())
                .build());
```

将此 Toolkit 传给 AgentScope Agent，并在每次调用的 `RuntimeContext` 中提供会话 ID。映射函数每次执行时都会运行，不应捕获上一次调用者的会话；其他 LangChain4j invocation parameters 也可以从同一上下文映射。应用负责管理 `toolWorkers`：调用期间保持调度器存活，在应用关闭时释放。取消订阅可以中断同步执行，但无法撤销工具已经产生的副作用。

适配后的工具继承 `ToolBase`，因此会经过 Agent 的权限引擎。外部注解不会自动获得只读权限，工具也默认标记为不支持批次内并行执行。Toolkit 的参数校验、中间件和错误处理继续生效。这些标记不能保证原对象在多个 Agent 或独立并发调用之间的线程安全，应用仍需保护共享状态。应在共享 Toolkit 前完成注册；工具列表内部或与现有注册重名时，会在修改注册表之前拒绝整次注册，不支持并发修改注册表。

模块使用 LangChain4j 1.22.0 验证。注解发现依赖 `ToolService.findTools`，该 API 在 LangChain4j 中标记为 `Internal`，因此升级依赖后需要重新验证兼容性。如果应用已经持有绑定好的 `AiServiceTool` 列表，可使用 `LangChain4jTools.register(toolkit, tools, toolWorkers, contextMapper)`，避免调用注解发现入口。`adapt` 则返回一个尚未注册的工具。

适配器保留 JSON Schema 约束与引用、工具调用 ID、有序文本结果块及结构化成功或错误状态。当前仅支持 `ReturnBehavior.TO_LLM`；两种立即返回模式在混合工具批次中的语义与 AgentScope `returnDirect` 不同，因此注册时会拒绝。非文本结果会明确失败，不会静默转换为文本。本模块只复用工具，不负责打通两个框架的 Agent 循环、记忆存储或凭据。

## 请求级工具视图与会话隔离

Agent 构建时复制工具注册表和注册元数据；已有工具实例仍按引用共享，因此自定义工具需要自行保证并发安全。构建某个 Agent 时添加的 Hook、知识库等工具不会覆盖其他 Agent 的注册。

调用期间不要通过修改共享 Toolkit 注入外部工具或切换会话的工具组。使用 `io.agentscope.core.tool.ToolRequestConfig` 描述本次请求的工具视图：

```java
ToolRequestConfig tools = new ToolRequestConfig(
        Map.of(schema.getName(), new SchemaOnlyTool(schema)),
        ToolMergeMode.MERGE_EXTERNAL_PRIORITY);
RuntimeContext ctx = RuntimeContext.builder()
        .userId(userId).sessionId(sessionId)
        .toolRequestConfig(tools).build();
agent.streamEvents(messages, ctx).subscribe(this::handleEvent);
```

外部工具只包含 schema，执行时返回 suspended，由调用方执行后提交结果。同名外部工具覆盖后端工具；`EXTERNAL_ONLY` 隐藏全部后端工具，即使外部列表为空或 Toolkit 禁止删除工具也一样，因为请求视图不会删除注册。`AGENT_ONLY` 不允许同时配置外部工具。

`Toolkit.callTool` 和 `callTools` 同样读取显式传入的 RuntimeContext。无配置的 `getTool(name)` 查看原始注册表；需要请求视图时使用 `getTool(name, config)`。工具组激活状态保存在会话的 `ToolContextState`，流式工具回调绑定本次调用。

需要按用户或会话加载技能的仓库实现 Core 中的 `io.agentscope.core.skill.repository.RuntimeContextSkillRepository`。Core 和 Harness 都将当前上下文传给仓库。动态 Skill 视图按内容签名缓存，并发缓存未命中共享一次完整的资源物化；淘汰后重建视图使用新目录，保留运行中执行所引用的文件。缓存淘汰只限制保留的 SkillBox 数量，不限制磁盘占用：自动生成的目录保留到 JVM 退出时清理。调用方指定的工作目录由调用方负责清理；不要在仍有执行引用资源时删除它。
