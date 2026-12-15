---
title: "Spring AI"
description: "接入已有 ChatClient，或通过 ChatModel 将工具审批、执行和结果回填交给 Durable。"
en_link: /dev/en/docs/durable/adapters/spring-ai
---

`SpringAIAdapter` 有两个切入点。**只需找回整次问答的结果**时，用 `forChatClient` 包住已有客户端。Durable 在调用前保存输入，调用结束后提交结果。

**需要在工具执行前审批或在执行后核实结果**时，用 `forTools` 传入 `ChatModel` 和工具定义。适配器构建专用客户端，通过 `ToolCallingAdvisor` 在工具批次执行前暂停，把已批准的调用交给 Durable 执行器。结果确认后，`ToolCallingManager` 将结果写回本 Turn 的对话，模型可以继续推理。

已有 `StateGraph` 或 `ReactAgent` 的应用见 [Spring AI Alibaba](/dev/zh/docs/durable/adapters/spring-ai-alibaba)。

## 核心功能支持范围

| 核心功能 | `forChatClient` · 整次调用 | `forTools` · 托管工具 |
| --- | --- | --- |
| [持久运行](/dev/zh/docs/durable/features/durable-execution) | 支持。请求可排队、跨实例接管，完成后可读原结果。 | 支持。等待审批或工具时可释放执行槽，仍保留原 Turn。 |
| [中断与恢复](/dev/zh/docs/durable/features/interruption-recovery) | 限整次调用（`NONE`）。中断或暂停时尚未提交的调用可能整体重发。 | 支持工具边界（`TOOL_BOUNDARY`）。恢复已保存的请求、审批和工具结果，尚未提交的模型轮次可能重发。 |
| [会话管理（Session Event Stream）](/dev/zh/docs/durable/features/session-events) | 支持 Turn 状态和游标重连。`STREAM` 在适配器内聚合，客户端收不到模型分片。 | 另有审批、工具派发、结果接收与回填事件。模型回复同样按完整结果交付。 |
| [工具执行环境](/dev/zh/docs/durable/features/tool-execution) | 不支持独立托管。客户端内部回调由应用保证幂等。 | 支持显式注册的 `Tool` 和 `Executor`。可按 `executionId` 核实结果，通过 `turn.taskGraph().tools()` 查看进度。 |
| [多端协作](/dev/zh/docs/durable/features/multi-client) | 支持查看、排队、暂停、恢复和取消。不能插话或由 Durable 审批内部工具。 | 还可通过 `respond` 跨端审批工具。不支持向运行中的 Turn 追加输入。 |
| [上下文压缩管理](/dev/zh/docs/durable/features/context-compaction) | 未接入。跨 Turn 记忆与压缩由客户端管理。 | 未接入。仅恢复当前 Turn 的文本与工具历史，新 Turn 从新输入开始。 |
| [配额与使用跟踪](/dev/zh/docs/durable/features/quotas-and-usage) | 仅支持 Runtime 的执行恢复策略。模型重试、预算和用量由应用管理。 | 同样不支持模型计量。`turn.usage().tools()` 可查托管工具调用次数。 |

**接入页面时**，收到 `turn.succeeded` 后读取 `turn.status().output()`。两种入口均不生成 AgentScope 的 Run、Step 和模型调用明细。`message.completed` 可能来自用户输入或审批答复，不能据此判断模型已完成。

两个入口都拒绝 `steer`、`inject` 和 `convertQueuedToSteer`，原队列保持不变。新问题用 `submit` 排队，审批用 `respond`。模型用量的 `complete()` 返回 `false`。配置 Durable 模型调用次数或 token 上限会在发出请求前使 Turn 失败。

## 添加依赖

引入 `io.agentscope:agentscope-durable-adapter-harness-spring-ai`，将 `agentscope.version` 设为项目的 AgentScope 版本。开发版适配器依赖 `spring-ai-client-chat:2.1.0` 和 `json-schema-validator:3.0.1`。模型服务由应用配置。

<Accordion title="Maven 依赖（含本地 SQLite 后端）">

```xml
<dependencies>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-durable-adapter-harness-spring-ai</artifactId>
        <version>${agentscope.version}</version>
    </dependency>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-extensions-durable-jdbc</artifactId>
        <version>${agentscope.version}</version>
    </dependency>
</dependencies>
```

</Accordion>

## 方式一　复用 ChatClient

把应用已配置的 `org.springframework.ai.chat.client.ChatClient` 实例 `client` 交给适配器。`forChatClient(client)` 默认使用 `CALL`。

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.springai.SpringAIAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;

var adapter = SpringAIAdapter.forChatClient(client, SpringAIAdapter.Mode.CALL);
try (var backend = LocalBackend.open(Path.of("spring-chat"));
     var runtime = DurableRuntime.builder().backend(backend)
             .harness("chat", "v1", adapter).build()) {
    runtime.start();
    var session = runtime.createSession(new SessionKey("demo", "chat-1"), "chat");
    var turn = session.submit("message-1", "Summarize the refund policy");
    var result = turn.await(Duration.ofSeconds(60)).toCompletableFuture().join();
    if (result.output() != null) {
        System.out.println(result.output().asText());
    }
}
```

一次 Turn 传入当前请求的文本，成功后 `output()` 是 JSON 字符串。客户端内部使用的记忆、Advisor 和工具由应用管理。若客户端内部会产生外部操作，需要自行保证重复调用安全。

## 方式二　托管工具调用

以下是独立的接入方式，沿用上面的 Java 导入。准备支持 `ToolCallingChatOptions` 且没有默认工具回调的 Spring AI `ChatModel` 实例 `model`，以及实现 `io.agentscope.durable.Executor` 的 `bankExecutor`。模型负责提出退款请求，执行器负责向银行发起和查询退款。

```java
import java.util.List;
import org.springframework.ai.tool.definition.ToolDefinition;

var definition = ToolDefinition.builder()
        .name("refund")
        .description("Refund an order")
        .inputSchema("""
                {"type":"object","properties":{"order":{"type":"string"}},"required":["order"]}
                """)
        .build();
var refund = new SpringAIAdapter.Tool(definition, "bank", true, false);
var adapter = SpringAIAdapter.forTools(model, SpringAIAdapter.Mode.STREAM, List.of(refund));

var backend = LocalBackend.open(Path.of("spring-tools"));
var runtime = DurableRuntime.builder().backend(backend)
        .executor("bank", bankExecutor)
        .harness("support", "v1", adapter)
        .build();
runtime.start();

var key = new SessionKey("shop", "order-42");
var turn = runtime.createSession(key, "support").submit("refund-42", "Refund order 42");
String turnId = turn.turnId();
```

`Tool` 的后两个参数分别为 `confirmation` 和 `returnDirect`。这里要求人工确认，并将结果交回模型生成答复。单个工具设置 `returnDirect=true` 时，可直接返回工具结果，省去下一轮推理。

### 处理审批

模型提出 `refund` 时，Turn 进入 `WAITING`。应用收到 [`interaction.requested` 事件](/dev/zh/docs/durable/features/session-events)后，展示调用参数。审批前不会派发退款。

保存 `key`、`turnId` 和交互 ID。在审批接口核对用户权限和展示过的调用参数后，按原 `interactionId` 定位请求。用 `approved` 传入用户决定，同一次答复重试时复用 `responseRequestId`。

```java
var original = runtime.getSession(key).getTurn(turnId);
var approval = original.answerableInteractions().stream()
        .filter(item -> item.id().equals(interactionId))
        .filter(item -> "refund".equals(item.call().path("name").asText()))
        .filter(item -> "confirmation".equals(item.kind()))
        .findFirst().orElseThrow();
original.respond(responseRequestId, approval.id(), approved);
```

同意后，Runtime 通过 `bank` 路由派发操作。拒绝时跳过该调用，Spring AI 将拒绝决定交回模型。通过 `original.taskGraph().tools()` 查看已派发操作的状态。

### 恢复与限制

- **恢复。** 新实例连接原后端，注册相同的定义、工具和执行器路由。若银行已受理但响应丢失，执行器按原 `executionId` 核实结果，业务系统按退款号去重。确认结果后由适配器回填，再继续推理。[执行器接入](/dev/zh/docs/durable/features/tool-execution)
- **模型配置。** `CALL` 和 `STREAM` 都支持。每个 Turn 最多 64 次工具调用。避免再安装 `MemoryAdvisor`、其他 `ToolAdvisor` 或让模型自行执行工具。
- **生命周期。** 执行实例保持运行以处理回调。应用退出时依次关闭 Runtime 和后端。
