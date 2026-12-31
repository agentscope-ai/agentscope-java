---
title: AG-UI
en_link: /dev/en/integration/protocol/agui
---

## 兼容性说明

`agentscope-extensions-agui` 把 AgentScope v2 的 `AgentEvent` 流转换为 [AG-UI Protocol](https://github.com/ag-ui-protocol/ag-ui) 事件，让前端 UI 可以实时渲染 agent 的运行过程，包括文本、推理内容、工具调用、状态、自定义事件、token usage 和 HITL interrupt。

`RUN_ERROR` 和 `RUN_FINISHED` 是互斥终态事件。只有还需要旧版 `RUN_ERROR` + `RUN_FINISHED` 序列时，才开启 `emitRunFinishedAfterError=true`。

`AguiMessage.content` 现在使用类型化消息内容表示。仅处理纯文本时，请使用 `getTextContent()`。

多模态输入支持 image/audio/video/document。document part 会转换为 `DocumentBlock`；不同模型提供方的支持情况不同。

只有 AG-UI user 和 tool 消息会输出结构化 blocks，其它角色使用文本引用。ASJ 到 AGUI 的消息出站转换官方后续不再保障，请各位开发者自行实现。

包含文档的工具结果在 AG-UI JSON 往返转换后仍保留 `ERROR` 状态，即使文本输出为空或只有空白。此时使用文档引用生成非空的协议错误字段，不把内联文档字节复制到错误中。回退文字在序列化前加入内容，使多次往返转换保持相同的内容块顺序。若失败结果既无文本也无文档引用，则使用 `Tool execution failed` 标记。若错误文字已存在于结构化文本部分中，则不再次前置追加；与输出不同的前端错误仍会保留。

## 何时使用

- 需要把 AgentScope agent 接入 AG-UI 兼容前端或自研 Chat UI。
- 需要以 SSE 流式输出 `RUN_*`、`TEXT_MESSAGE_*`、`TOOL_CALL_*`、`CUSTOM` 等 AG-UI 事件。
- 需要前端工具、用户审批中断、运行上下文或自定义事件转换扩展。

## 添加依赖

手动使用协议适配器时添加：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-agui</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

Spring Boot 应用直接使用 starter：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-agui-spring-boot-starter</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## 快速上手

先按[快速开始](/dev/zh/docs/quickstart)配置共享的 `HarnessAgent.Builder agentBuilder`。每次请求创建一个 Agent，SSE 流结束或取消时关闭：

```java
import io.agentscope.core.agui.adapter.AguiAdapterConfig;
import io.agentscope.core.agui.adapter.AguiAgentAdapter;
import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.core.agui.model.RunAgentInput;
import io.agentscope.harness.agent.HarnessAgent;
import java.time.Duration;
import reactor.core.publisher.Flux;

AguiAdapterConfig config = AguiAdapterConfig.builder()
    .enableReasoning(true)
    .emitTokenUsage(true)
    .runTimeout(Duration.ofMinutes(5))
    .build();

Flux<AguiEvent> events = Flux.using(
    agentBuilder::build,
    agent -> new AguiAgentAdapter(agent, config).run(runAgentInput),
    HarnessAgent::close);
```

`RunAgentInput` 由前端传入，包含 `threadId`、`runId`、`messages`、`tools`、`state`等。适配器内部完成消息转换、调用 Agent 流式 API，再把事件映射到 AG-UI。

跨请求保留会话的 agent 则需要增量输入，见[会话历史](#会话历史)。

## 事件映射

v2 正常链路以 `AgentEvent` 为输入，内置 converter 负责语义映射，未映射事件会回退为官方 `RAW` 事件。

| AgentScope 事件 / 内容               | AG-UI 事件 |
|----------------------------------| --- |
| `AgentStartEvent`                | `RUN_STARTED` |
| `AgentEndEvent`                  | `RUN_FINISHED` |
| 文本                               | `TEXT_MESSAGE_START` / `TEXT_MESSAGE_CONTENT` / `TEXT_MESSAGE_END` |
| 推理（`enableReasoning=true`）       | `REASONING_MESSAGE_START` / `REASONING_MESSAGE_CONTENT` / `REASONING_MESSAGE_END` |
| 工具调用与参数增量                        | `TOOL_CALL_START` / `TOOL_CALL_ARGS` / `TOOL_CALL_END` |
| 工具结果                             | `TOOL_CALL_RESULT` |
| `CustomEvent`                    | `CUSTOM` |
| token usage（`emitTokenUsage=true`） | `CUSTOM`，`name=token_usage` |
| 未映射 `AgentEvent`                 | `RAW`，包含官方 `event` 和 `source` 字段 |

正常运行的 `RUN_STARTED` 和 `RUN_FINISHED` 由上游 `AgentStartEvent` / `AgentEndEvent` 决定。正常流结束但上游没有发 `AgentEndEvent` 时，adapter 不会额外补 `RUN_FINISHED`。异常路径会输出带 `timestamp` 的 `RUN_ERROR`。 `RUN_ERROR` 和 `RUN_FINISHED` 是互斥终态事件。只有旧客户端仍依赖错误后补发完成事件时，才设置 `emitRunFinishedAfterError=true`（Spring Boot 配置为 `agentscope.agui.emit-run-finished-after-error=true`）。

## 子 agent 事件

默认（`emitSubagentEventsAsNative=false`）下，带非空 `source` 的 AgentEvent（子 / 远程子 agent 事件）**不会**映射为原生的 `TEXT_MESSAGE_*` / `RUN_*` / 工具调用事件，而是变成 `subagent.*` 命名空间下的 AG-UI `CUSTOM` 事件，避免污染父 run 的生命周期与文本流：

| CUSTOM `name` | 典型 AgentEvent |
| --- | --- |
| `subagent.lifecycle` | `AgentStartEvent` / `AgentEndEvent` |
| `subagent.text` | `TextBlockDeltaEvent` |
| `subagent.thinking` | `ThinkingBlockDeltaEvent` |
| `subagent.tool_call` | `ToolCallStartEvent` / `ToolCallEndEvent` |
| `subagent.tool_result` | `ToolResultEndEvent` |
| `subagent.require_confirm` | `RequireUserConfirmEvent` |

payload 至少包含 `source` 与 `type`（以及 `delta`、`toolCallId` 等类型相关字段）。

若要恢复子事件与父事件使用同一套原生 converter 的旧行为：

```java
AguiAdapterConfig config = AguiAdapterConfig.builder()
    .emitSubagentEventsAsNative(true)
    .build();
```

## AG-UI Base Event Properties

所有 `AguiEvent` 都支持官方 base event properties：可选 `timestamp` 和 `rawEvent`。

默认配置不会启用 `BaseEventPropertiesEnricher`，因此框架不会默认给所有事件补 `timestamp`，也不会默认暴露内部 `AgentEvent` 作为 `rawEvent`。如需给事件补时间戳，可以显式开启默认 enricher：

```java
AguiAdapterConfig config = AguiAdapterConfig.builder()
    .baseEventPropertiesEnricherEnabled(true)
    .build();
```

`BaseEventPropertiesEnricher` 只会填充缺失的 `timestamp`，不写入 `rawEvent`。如果要暴露 `rawEvent`，请注册自定义 `AguiEventEnricher`。

Spring Boot starter 不会隐式启用默认 base properties enricher。需要该行为时，可以声明一个 `BaseEventPropertiesEnricher` bean，或声明自己的 `AguiEventEnricher` bean。

## 自定义 Converter 与 Enricher

`AgentEventConverter` 用于扩展或覆盖语义映射。同一个 `AgentEvent` 类型上，用户 converter 会覆盖内置 converter。

```java
@Bean
AgentEventConverter customEventConverter() {
    return new AgentEventConverter() {
        @Override
        public Set<Class<? extends AgentEvent>> eventTypes() {
            return Set.of(CustomEvent.class);
        }

        @Override
        public void convert(AgentEvent event, AguiStreamContext context) {
            CustomEvent customEvent = (CustomEvent) event;
            context.emit(new AguiEvent.Custom(
                context.getThreadId(),
                context.getRunId(),
                customEvent.getName(),
                customEvent.getValue()));
        }
    };
}
```

`AguiEventEnricher` 在 converter 之后执行，适合处理 `timestamp`、`rawEvent`、追踪字段等横切属性，也可以修改、追加或过滤 converter 输出的事件。

```java
@Bean
AguiEventEnricher timestampEnricher() {
    return (source, events, context) -> events.stream()
        .map(event -> AguiEvents.withBaseProperties(
            event,
            event.timestamp() != null ? event.timestamp() : System.currentTimeMillis(),
            event.rawEvent()))
        .toList();
}
```

Spring Boot starter 会自动收集 `AgentEventConverter` 和 `AguiEventEnricher` bean，并使用 `orderedStream()` 保留 `@Order` / `Ordered` 顺序。

## Token Usage

Token usage 默认不发送。手动配置：

```java
AguiAdapterConfig config = AguiAdapterConfig.builder()
    .emitTokenUsage(true)
    .build();
```

Spring Boot 配置：

```yaml
agentscope:
  agui:
    emit-token-usage: true
```

开启后，每个携带 usage 的 `ModelCallEndEvent` 会输出一个 `CUSTOM` 事件：`delta` 表示当前模型调用消耗，`cumulative` 表示本次 AG-UI run 内累计消耗。

## RuntimeContext

`AguiAgentAdapter.run(input, runtimeContext)` 支持调用方传入自定义 `RuntimeContext`。适配器会先复制调用方 context，再覆盖 AG-UI 协议元数据，确保默认元数据不会因为自定义 context 丢失。

| RuntimeContext 内容 | 来源 |
| --- | --- |
| `sessionId` | `RunAgentInput.threadId` |
| `RunAgentInput.class` | 完整 `RunAgentInput` |
| `agui.threadId` | `RunAgentInput.threadId` |
| `agui.runId` | `RunAgentInput.runId` |
| `agui.messages` | `RunAgentInput.messages` |
| `agui.tools` | `RunAgentInput.tools` |
| `agui.context` | `RunAgentInput.context` |
| `agui.state` | `RunAgentInput.state` |
| `agui.forwardedProps` | `RunAgentInput.forwardedProps` |
| `agui.resume` | `RunAgentInput.resume` |

`sessionId` 来自 `threadId`。沿用相同的用户、thread 和持久存储配置，新实例可以继续原会话；不同 thread 使用各自的会话身份。

## Spring Boot 集成

starter 会自动注册 MVC 或 WebFlux 入口。常用配置如下：

```yaml
agentscope:
  agui:
    path-prefix: /agui
    cors-enabled: true
    run-timeout: 10m
    default-agent-id: default
    enable-path-routing: true
    agent-id-header: X-Agent-Id
    emit-state-events: true
    emit-tool-call-args: true
    emit-token-usage: false
    enable-reasoning: false
    emit-run-finished-after-error: false
    server-side-memory: false
    interrupt-on-disconnect: true
```

`interrupt-on-disconnect` 用于控制 MVC/WebFlux 的 SSE 连接关闭、超时或发送事件失败时是否中断
Agent run。默认值为 `true`，用于保持现有行为兼容。设置为 `false` 后，客户端断开时 Agent
会继续执行；连接关闭期间产生的事件不会由 starter 重放。

可以通过 bean 扩展默认链路：

- `AgentEventConverter`：注册自定义事件语义映射。
- `AguiEventEnricher`：注册事件横切增强。
- `AguiRuntimeContextResolver`：为每次 Web 请求注入自定义 `RuntimeContext`。
- `AguiAgentAdapterFactory`：替换默认 `AguiAgentAdapter` 构造逻辑。

`AguiRuntimeContextResolver` 可以读取 transport、path agentId、header agentId、headers、query params 和原生 Web request。

```java
@Bean
AguiRuntimeContextResolver runtimeContextResolver() {
    return request -> RuntimeContext.builder()
        .put("tenantId", request.firstHeader("X-Tenant-Id"))
        .put("traceId", request.firstHeader("X-Trace-Id"))
        .build();
}
```

`forwardedProps` 来自客户端请求体，适合传递 UI 选项或前端上下文。不要把它当作可信身份来源；服务端用户身份应由认证链路或服务端 resolver 注入。

## 会话历史

AgentScope 把 `RunAgentInput.messages` 当作增量输入处理：每次调用都把收到的消息追加到 agent 的会话里，没有任何逻辑拿它们和 agent 已持有的内容作比较。只有一种检查：开启了线程 journal 的 agent（`HarnessAgent` 默认开启）会略过 id 已被记录过的消息。请只发送当前这一轮的消息。每个请求新建的 agent 不持有会话，对它来说重发的历史就是会话本身。

CopilotKit 每轮都会重发整个会话。请升级到 CopilotKit 1.73.1 或更高版本，用它的 `messageFilter` 选项决定每次 run 实际发送哪些消息；CopilotKit 会修复被过滤器拆开的 tool call 与 result 配对（参见 [CopilotKit 消息历史](https://docs.copilotkit.ai/backend/message-history)）：

```tsx
import { CopilotKit } from "@copilotkit/react-core/v2";

<CopilotKit
  runtimeUrl="/api/agui"
  messageFilter={(messages) => messages.slice(-1)}
>
  <YourApp />
</CopilotKit>
```

对于无法修改的前端，请注册 `InputMessageDeduplicationMiddleware`。它在 `onAgentStateReady` 中（时点在本次调用的 `AgentState` 就绪之后）把输入替换为 agent 尚未持有的消息；让 agent 继续等待的重放，则由 `onActing` 和 `onAgent` 结束：

```java
import io.agentscope.core.agui.middleware.InputMessageDeduplicationMiddleware;

HarnessAgent agent = HarnessAgent.builder()
    .name("assistant")
    // ...
    .middleware(new InputMessageDeduplicationMiddleware())
    .build();
```

该中间件会在会话中客户端所能显示的最新 16 条消息里，找出最新的、被输入重复的那条消息，只把它在输入中的对应消息之后的部分交给 agent。它按以下特征在输入中辨认会话消息：消息携带的 tool call id、消息文本，以及消息没有文本时的消息 id；assistant 消息按内容匹配，因为流式返回给前端的消息 id 不是持久化的消息 id。仅凭用户消息的文本不足以认定重复，因为用户可能把同样的话再写一遍：只有客户端同时发来相同的消息 id，或输入在它前面也重复了回复或 tool call，才算重复。用户消息的附件还必须内容相同（按地址、数据或文件比较），所以文字相同但图片或文档不同的消息是新消息；附件无法比较时，只由消息 id 决定。没有重复会话内容的输入不会被裁剪。重发的 reasoning 消息会被丢弃。对应消息之后那一部分的开头（先跳过工具结果和审批），如果用户消息依次复制了框架加在被重复消息之后的消息，也就是文本相同、其余内容也相同，也会被丢弃；这类副本只会出现在按会话重建的历史里。新写的消息如果文本相同但其余内容不同，或者不在这个位置，就会被保留。工具结果只在 agent 等待它时才会送达，且只送达它等待的那些，无论客户端把它放在哪里；等待审批的调用所需的确认也是这样。当输入带来了新的用户消息、而某个工具调用仍在等待结果时，中间件会为该调用补上一条已取消的结果，让 agent 继续处理新消息，而不是拒绝这次调用。中间件只对以 `enablePendingToolRecovery(true)` 构建的 agent 这样做，这是 agent 自己用于处理没有结果的调用的开关。未开启时，本次运行会像未注册中间件时一样失败：调用继续等待，新消息也不会被保留。等待用户审批的调用保持原样：agent 仍处于暂停状态，直到收到确认。不带确认的 run 会失败，会话不变；确认到来时，该 run 里的其他消息不会被保留。agent 等待工具结果（而非等待审批）期间，如果重发的输入既没有带来结果，也没有带来新消息，中间件不会再次请求该调用：agent 会以 `TOOL_SUSPENDED` 结束这次调用，返回的结果指明仍在等待的调用；这些调用保持打开，直到客户端送来结果。AG-UI 的 run 随即结束，不会再为这些调用发出 tool call。完全不带消息的调用不在此列：agent 会像未注册中间件时一样继续执行等待中的调用。重发的输入没有带来新消息、且 agent 未在等待工具结果时，最后一条用户消息会以新的 id 再次交给 agent，由 agent 再回答一次。请只把它注册在跨请求保留会话的 agent 上。

> **`server-side-memory: true` 迁移提示** —— 此前只要 `AgentResolver.hasMemory()` 报告存在服务端记忆，重发的历史就会被裁剪。该裁剪逻辑已移除：它按固定位置裁剪，并非对每个客户端都成立；agent 现在每轮都会收到完整的历史。注册 `InputMessageDeduplicationMiddleware` 即可只把新消息交给 agent。

> **前端工具** —— 未注册该中间件时，重发的 tool call 会再次进入会话。在 `HarnessAgent` 上这会让本次运行失败：第一份副本仍在等待结果时，报 `Duplicate or missing tool call id`；调用已有结果之后，报 `Unresolved tool calls in model input`，因为重发的结果副本因 id 已被记录而被略过。旧结果换一个 id 重发时，报 `Tool result without matching call`。在 `ReActAgent` 上，agent 等待工具结果期间，带着更早一轮结果的重发会让本次运行以 `Invalid tool result IDs` 失败，且只要 agent 还在等待，之后每个带着该结果的请求都会同样失败。因此，会执行前端工具的前端需要只发送当前这一轮的消息，或者对接注册了该中间件的 agent——它只把 agent 正在等待的结果交给 agent。

> **服务端工具调用** —— 服务端因工具调用而挂起的 run 仍需通过 `resume` 应答。中间件不能替代它：只有输入带来新的用户消息、且 agent 以 `enablePendingToolRecovery(true)` 构建时，中间件才会取消等待中的调用。

> **重新生成与重试** —— AG-UI 没有用于重新生成的信号。前端的请求方式是：去掉想替换的那条回复后重发会话，会话便以那条用户消息结尾。对于没有带来新内容的重发，中间件会把 agent 会话中最后一条用户消息再交给 agent，因此重新生成的是最新那条回复，第一个回答仍留在会话里。中间件不会把这种输入与连同回复一起重发的完整会话区分开：对已经完成的 run 进行重试也会得到同样的处理，agent 会把最后一个问题再回答一遍。只重发到更早某个问题的会话，同样会再回答最后一个问题；如果那个问题已经不在被搜索的消息范围内，就没有消息算作重复，整段输入都会被当作新消息。尚未得到回答的问题不会再次交给 agent；agent 直接基于会话回答。

## Frontend Tools 与合并模式

AG-UI 前端可以在 `RunAgentInput.tools` 中传入工具 schema。adapter 将它们转换成单次 run 的 `ToolRequestConfig` 并放入 RuntimeContext，不修改 agent toolkit，因此结束或取消时无需恢复注册表。

| `ToolMergeMode` | 行为 |
| --- | --- |
| `EXTERNAL_ONLY` | 只使用前端传入工具，临时隐藏 agent 原有工具 |
| `AGENT_ONLY` | 忽略前端传入工具，只使用 agent toolkit |
| `MERGE_EXTERNAL_PRIORITY` | 合并两侧工具；同名时前端工具优先 |

默认值是 `MERGE_EXTERNAL_PRIORITY`。枚举位于 `io.agentscope.core.tool.ToolMergeMode`。`EXTERNAL_ONLY` 在外部工具为空时不暴露任何工具，且不受 Toolkit 的删除开关影响；它只控制请求可见性。

## HITL Interrupt

当一次 run 因工具决策暂停时，AG-UI adapter 会在 `RUN_FINISHED` 上输出官方 interrupt outcome。AgentScope Java 内置了两类 tool-call interrupt 路径：

- **工具挂起 / 外部执行**：挂起的 `ToolResultBlock` 会转换成 `tool_call` interrupt，恢复时桥接回 `ToolResultBlock`。
- **权限确认**：`RequireUserConfirmEvent` 会转换成带 AgentScope metadata 的 `tool_call` interrupt，恢复时桥接为 `ConfirmResult`。

这两类场景都使用官方 AG-UI `reason: "tool_call"`，因为 interrupt 绑定到具体 `toolCallId`。不要把这类工具审批写成 `reason: "confirmation"`。

对于 Durable 事件流，`DurableAguiEventStreamSink` 使用 `run.ended` 中已提交的交互快照，
为等待人工输入的 Run 输出带 interrupt outcome 的 `RUN_FINISHED`。发出
`RUN_FINISHED` 或 `RUN_ERROR` 后，事件转发在下一次 Run 开始时恢复。

```json
{
  "type": "RUN_FINISHED",
  "outcome": {
    "type": "interrupt",
    "interrupts": [
      {
        "id": "reply-1:call-1",
        "reason": "tool_call",
        "toolCallId": "call-1",
        "message": "Need approval before running this tool",
        "responseSchema": {
          "type": "object",
          "properties": {
            "approved": { "type": "boolean" },
            "editedArgs": {
              "type": "object",
              "description": "Full replacement of the tool args. Not merged."
            },
            "reason": {
              "type": "string",
              "description": "拒绝该工具调用时可选的说明。"
            }
          },
          "required": ["approved"]
        },
        "metadata": {
          "agentscope.interruptKind": "permission_confirm",
          "toolName": "request_approval",
          "toolInput": { "path": "/tmp/report.txt" },
          "toolContent": "{\"path\":\"/tmp/report.txt\"}",
          "replyId": "reply-1"
        }
      }
    ]
  }
}
```

前端拿到 interrupt 后可以弹出审批或外部执行 UI。用户完成操作后，在同一个 `threadId` 的下一次 `runAgent` 请求中带回官方 `resume[]`：

```json
{
  "threadId": "thread-1",
  "runId": "run-2",
  "messages": [],
  "resume": [
    {
      "interruptId": "reply-1:call-1",
      "status": "resolved",
      "payload": {
        "approved": true,
        "editedArgs": {
          "path": "/tmp/reviewed-report.txt"
        }
      }
    }
  ]
}
```

`status` 支持官方的 `resolved` 和 `cancelled`。对于用户拒绝某个工具请求的常见审批场景，建议仍使用 `resolved`，并在 `payload` 中表达业务决策，例如 `{ "approved": false }`；`cancelled` 更适合表示该 interrupt 本身被取消。

对于权限确认，只有 `payload.approved` 是布尔值 `true` 时才会批准工具；缺失、非布尔值或 `false` 都会视为拒绝。`payload.editedArgs` 如果存在，必须是 JSON object，并且是对原始工具参数的**完整替换**，不是局部 merge。AgentScope Java 会根据 `editedArgs` 同时重建 `ToolUseBlock.input` 和原始 JSON `ToolUseBlock.content`，因此被批准的工具会使用修改后的参数执行。

`payload.reason` 是可选字符串。拒绝时会写入 `ConfirmResult.reason`，并作为 DENIED tool-result 文本返回给模型；缺失或为空白时，AgentScope 保持默认的 `Permission denied by user` 文案。

前端不需要在 `resume[]` 中回传 `metadata`；只需要发送 `interruptId`、`status` 和 `payload`。通过 Spring `AguiRequestProcessor` 入口时，AgentScope Java 会在服务端记录最近一次 `RUN_FINISHED.outcome.interrupts[]`，校验下一次 `resume[]` 是否覆盖所有 open interrupts，并把原始 interrupt 传给 adapter 做恢复转换。

## 忙碌会话的消息排队

默认情况下，一个会话同一时刻只允许一件事在跑。当用户在回答过程中又发一条消息，或者会话还在等待 HITL 确认时，新的请求会以 `AGUI_INTERRUPT_CONTRACT_ERROR` 被拒绝。可选的排队功能让服务端先把这类消息收下：

```yaml
agentscope:
  agui:
    queue:
      enabled: true               # 默认 false
      capacity: 16                # 每个会话最多排队条数
      idempotency-retention: 64   # 用于去重的消息编号保留个数，不得小于 capacity
```

该功能默认关闭。关闭时下列接口不会被注册，发消息接口的行为与之前完全一致。未注册路径最终返回什么状态码，取决于宿应用对未映射 URL 的处理方式，客户端不要依赖具体状态码。

| 方法 | 路径 | 用途 |
|---|---|---|
| `POST` | `{prefix}/queue/{threadId}` | 收下一条消息；返回 `status`、`messageId`、`position` 和 `state` |
| `GET` | `{prefix}/queue/{threadId}` | 查看队列快照，以及 `active`（有 run 正在执行）、`awaitingConfirmation`（有未解决 interrupt）两个状态 |
| `DELETE` | `{prefix}/queue/{threadId}/{messageId}` | 撤回排队中的消息（`204`；编号不存在、已经撤回或已被去重台账遗忘时 `404`；已被领走 `409`） |
| `POST` | `{prefix}/queue/{threadId}/claim` | 会话空闲时领走最早的一条；返回 `messageId` 和可重放的 `input` |

队列不会自己开跑。客户端领到消息后，把返回的 `input` 对象照常发给原来的发消息接口，因此流式输出、中断和断线处理都不变。收消息并不要求会话正在忙：会话空闲时提交的消息同样入队，等待领取。领取会在请求到达时重新读取会话状态：如果此时有 run 在跑，或还有未解决的确认，消息会留在队列里，领取返回 `204`。这次复查和出队与“启动一轮 run”共用同一把按 thread 分片的锁：如果复查时 run 仍在跑，领取就会看到它，消息留在队列；如果 run 在复查前已经结束，会话就是空闲的，复查不会以它为由拒绝领取。如果领取先拿到锁，run 必须等出队完成。`{prefix}` 取自 `agentscope.agui.path-prefix`（默认 `/agui`）。收消息接口必须带 `Content-Type: application/json`，与发消息接口一致；缺了它 Spring 会在解析请求体之前以 `415` 拒绝。

消息编号取请求体最后一条消息的 `id`。因此同一份请求体重试会返回 `DUPLICATE` 而不是重复入队；编号相同但末尾消息不同会以 `409` 拒绝。去重台账每个会话最多保留 `idempotency-retention` 个编号，满了先淘汰最早插入且不在排队的编号；编号一旦被淘汰，同一份请求体重试会被当作新消息再次入队，而不再返回 `DUPLICATE`。消息仍在排队的编号不会被淘汰，因此排队消息的重试一定能命中；淘汰会跳过这些编号，可能先淘汰已领走或已撤回的编号。比较范围仅限这条末尾消息：`runId`、更早的消息、`tools`、`context`、`state`、`forwardedProps` 不同仍算同一条重试，此时重放的是最初入队的那份请求体。消息离开队列后 `position` 为 `-1`，`state` 在排队时为 `QUEUED`、被领走后为 `CLAIMED`、被撤回后为 `WITHDRAWN`、被拒时为 `CONFLICT` 或 `FULL`。请求体至少要有一条消息，且最后一条必须带非空 `id`。带非空 `resume`（确认答复）的请求体会以 `400` 拒绝：等待确认的会话永远不会空闲，因此确认答复始终应发给发消息接口。撤回排队中的消息会把该编号以 `WITHDRAWN` 留在台账里，直到超出保留窗口，因此撤回响应丢失后、客户端重新提交原来那条消息时会得到 `DUPLICATE`，而不会被重新入队再执行一遍；编号未被淘汰时用同一编号提交不同的末尾消息仍会被拒绝。

一次空闲窗口最多只交付一条：领取成功之后，后续领取会返回 `204`，直到某次领取在交付之后观察到该会话正忙（有 run 在跑，或还有未解决的确认）、或该会话最近启动的一轮正是本次交付给出的那个 `runId`、或满五秒。"最近一轮对上 runId"这条规则意味着：回放期间不轮询 `claim` 的客户端，只要重放的那轮结束、会话重新空闲，下一次领取就能立刻拿到下一条消息。任何不复用本次交付 runId 的 run——别的客户端直接发起的、或使用自己编号的确认答复——都不开闸；复用该 runId 的确认答复就是这次回放本身。五秒兜底覆盖的是"领取时始终没观察到编号对上"的情形：交付后从未重放，或证据先被后来的 run 覆盖。`204` 同时也表示会话正忙或队列为空，客户端按此轮询即可。领取响应使用 AgentScope 自己的 JSON 编解码器生成（与解析请求所用的是同一套），客户端原样重放 `input` 即可。领取返回的 `input` 带一个新的 `runId`：会话忙时入队的请求体通常复用了当时那轮的 runId，原样重放会让两轮共用同一个编号，客户端无法区分，按 runId 去重的网关也会拒绝。其余字段原样保留；重放这一轮产生的事件使用新的 `runId`，客户端按它关联即可。请把领取到的 `input` 当作一次性回放凭据：AgentScope 本身不按 runId 去重，重放第二次会把消息再跑一遍，而按 runId 去重的网关会直接以"重复请求"拒绝第二次重放。请只回放一次，绝不要把领到的 `input` 当作可重试的请求体再次发送——消息一经交出即消费完毕，下一次领取返回的是下一条消息。

注意事项：

- 队列保存在进程内存中。进程重启会丢失排队消息和去重台账，多实例之间也不共享队列与运行状态。请单实例部署，或把同一会话固定路由到同一实例。注册表为每个提交过消息的会话保留一个队列且不淘汰，处理器同样会记住每个会话最近启动的是哪一轮 run，每条排队消息保存完整请求体，因此内存随这类会话数量线性增长。
- 领走即从队列移除。客户端领走后若在重放前崩溃，该条会丢失；领取响应在网络中丢失、客户端重试领取时同理——重试不是回放，下一次领取返回的是下一条消息。这是有意为之：长任务不能被重复领取并执行两次。队列的保证是只交付一次；同一份 `input` 重放两次会把这条消息跑两遍，因为发消息接口不按 runId 去重，请务必只重放一次。
- 领到消息后要尽快重放。若期间另一个客户端先在同一会话上开了跑，重放会被发消息接口以 `AGUI_INTERRUPT_CONTRACT_ERROR` 拒绝，该条既不能回队也不能撤回，会就此丢失。同一个会话请只让一个客户端领取。
- `active=false` 只表示 AGUI 处理器侧没有活跃 run，不表示调用方自己的持久化、审计或异步消费者已经收尾。调用方若有自己的终态落库或并发闸，应在自己的收尾完成后再回放领取到的 `input`；队列不会等待调用方的下游写入。
- 使用客户端记忆时（`agentscope.agui.server-side-memory=false`，默认值），领取返回的 `input` 是消息入队那一刻的对话快照。如果该会话在领取前又跑完了若干轮，请把这条消息合并进你当前的对话，而不是原样重放快照；使用服务端记忆时无此问题。
- 如果某一轮以错误结束、且仍有未解决的确认，该会话会保持阻塞：队列仍会照常收下新消息，但不会交付任何消息，也不会接受不带 `resume` 的请求，直到同一个 interrupt 被再次答复，或者客户端换一个新的 threadId 重来。这是被中断会话的上游契约；下游用过滤器静默消解未解决的 interrupt 会改变运行语义，不受支持。
- `capacity` 限制每个会话的队列长度，队列满时返回 `429`；请求体不是合法 AG-UI JSON、没有消息、消息元素为 `null`、末尾消息缺少非空 `id`、带 `resume`、或 `threadId` 与路径不一致时返回 `400`。这个 `400` 映射只对到达收消息接口的请求生效；宿主应用调用链里更靠前的组件（例如为了记日志而自行解析请求体的过滤器）仍可能在请求到达接口之前以自己的错误响应（如 500）失败。
- 这些接口沿用发消息接口的鉴权模型：队列本身不校验客户端，而领取会返回该会话的完整对话内容。请在网关层像保护 `{prefix}/run` 一样保护 `{prefix}/queue/**`。
- 队列只保存请求体。通过 URL 路径或 agent-id 请求头指定的 agent 不在请求体内，重放时不会保留；若重放必须指定 agent，请把 agent id 放进 `forwardedProps`。

## 示例项目

完整示例见 [agentscope-examples/documentation](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/documentation)：

```bash
export DASHSCOPE_API_KEY=your-key
cd agentscope-examples/documentation
mvn spring-boot:run -Dspring-boot.run.mainClass=io.agentscope.examples.documentation2.agui.AguiExampleApplication
```

启动后访问 http://localhost:8080 查看默认前端示例。该示例展示了多 agent 路由、自定义 converter、自定义 enricher、token usage 和 HITL interrupt。
