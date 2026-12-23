---
title: "Spring AI Alibaba"
description: "托管 StateGraph 和 ReactAgent，从图检查点恢复，接收外部回调并通过 DurableGraphTool 执行工具。"
en_link: /dev/en/docs/durable/adapters/spring-ai-alibaba
---

`SpringAIAlibabaAdapter` 接入的是 **Graph 的检查点和中断机制**。应用传入未编译的 `StateGraph`，或通过 `forAgent` 取得 `ReactAgent` 内部的图。适配器编译图时注册检查点存储，将节点状态、下一节点、并行进度和待处理中断随原 Turn 提交。接管实例根据这些记录继续执行。

需要让某个工具独立执行和恢复时，再用 `DurableGraphTool` 将调用交给 Durable 执行器。只有 `ChatClient` 或 `ChatModel` 的应用见 [Spring AI](/dev/zh/docs/durable/adapters/spring-ai)。

| 入口 | 输入与输出 | 恢复边界 |
| --- | --- | --- |
| `forGraph(stateGraph)` | 文本写入 `input`，从 `output` 读取结果。三参数重载可自定义映射。 | `CHECKPOINT`，从已提交的图状态和下一节点继续。 |
| `forAgent(reactAgent)` | 文本转为用户消息，取最后一条助手消息的文本。 | `CHECKPOINT`，恢复 Agent 内部的图进度。 |
| 任一入口追加 `withDurableTools()` | 用 `DurableGraphTool` 标记外部工具。 | `TOOL_BOUNDARY`，在图恢复的基础上跟踪工具派发和结果回填。 |

## 核心功能支持范围

| 核心功能 | `forGraph` / `forAgent` | 增加 `withDurableTools()` 后 |
| --- | --- | --- |
| [持久运行](/dev/zh/docs/durable/features/durable-execution) | 支持。客户端断开后图继续执行，等待外部回调时可释放执行槽。 | 外部执行或子 Turn 可独立推进，结果交回原图。 |
| [中断与恢复](/dev/zh/docs/durable/features/interruption-recovery) | 支持图检查点。恢复已提交的节点和分支，未提交的节点可能重跑。 | 额外保存外部调用和已确认结果，回填后从原中断处继续。 |
| [会话管理（Session Event Stream）](/dev/zh/docs/durable/features/session-events) | 支持 Turn 状态、等待、信号及审批事件和游标重连。无逐节点事件或模型分片。 | 增加工具派发、结果接收与回填事件。委派时可查子 Turn。 |
| [工具执行环境](/dev/zh/docs/durable/features/tool-execution) | 普通工具在节点内运行，不能独立恢复其内部操作。 | 支持 `DurableGraphTool` 路由至 `Executor` 或 `DelegationExecutor`。原有回调仍在节点内运行。 |
| [多端协作](/dev/zh/docs/durable/features/multi-client) | 可查看、排队、暂停、恢复和取消。普通中断用 `signal`，单个工具审批用 `respond`。不支持 `steer` 或 `inject`，新请求用 `submit`。 | 可跟踪外部调用、定位子任务。回调要发给实际等待的 Turn。 |
| [上下文压缩管理](/dev/zh/docs/durable/features/context-compaction) | 未接入 Harness 压缩。应用在图内管理历史或摘要，写入图状态后可随检查点恢复。 | 仍由图管理。工具结果回填不会自动触发压缩。 |
| [配额与使用跟踪](/dev/zh/docs/durable/features/quotas-and-usage) | 支持 Runtime 执行恢复策略。图内模型重试、预算和用量由应用管理。 | 可在 `turn.usage().tools()` 查托管工具调用次数。图内模型仍未计量。 |

此适配器的 `turn.usage().total().complete()` 返回 `false`。配置 Durable 模型调用次数或 token 上限会在执行前使 Turn 失败。运行中发送 `steer`、`inject` 或 `convertQueuedToSteer` 会被拒绝，原队列保持不变。

**图进度与任务图的区别。** `turn.taskGraph()` 可查等待条件和托管工具，图节点不会映射为 AgentScope 的 Run、Step 或模型调用。要展示节点内部进度，请接入图自身的观测能力。Turn 成功后通过 `turn.status().output()` 读取图输出。

上表适用于由 Durable 托管整张图的方式。若父图独立运行，只把一个节点委派给 Durable，表中的能力仅覆盖被委派的 Turn。

## 区分 AgentScope Thread 和图的 threadId

**AgentScope 的 Thread 决定请求在哪条队列里执行，Spring AI Alibaba 的 `threadId` 用于查找图的检查点。** 在 `forGraph` 和 `forAgent` 托管模式下，适配器将当前 **`turn.turnId()`** 传给根图的 `RunnableConfig.threadId`。

| 标识 | 从哪里读取 | 用途 |
| --- | --- | --- |
| AgentScope Durable 的 Thread | `turn.threadKey()`，包含 `SessionKey` 和 `threadId` | 同一 Session 内的一条执行队列，绑定 Agent 定义，可按顺序处理多个 Turn。 |
| Durable 的 Turn | `turn.turnId()` | 标识一次已受理的请求。等待回调、暂停或换实例恢复时沿用该 ID。 |
| Spring AI Alibaba 的图线程 | 根图节点中的 `config.threadId().orElseThrow()` | 标识一组图检查点，`checkPointId` 可进一步指定其中的某个检查点。 |

例如，下文的退款请求提交到 `shop/order-42` 会话的主 Thread。用 `T1`、`T2` 代指 Durable 返回的两个 Turn ID。

| 操作 | Durable Thread ID | Durable Turn ID | 根图 threadId |
| --- | --- | --- | --- |
| 首次提交退款请求 | `main` | `T1` | `T1` |
| 另一实例接收回执，恢复退款图 | `main` | `T1` | `T1` |
| 在原 Thread 提交新的请求 | `main` | `T2` | `T2` |

在同一 Durable Thread 上，重试相同请求 ID 和相同输入会找回原 Turn。用新的请求 ID 提交时，任务按序执行，适配器不会自动带入上一次执行的图状态或 `ReactAgent` 的消息历史。需要跨 Turn 共享的信息，请由应用保存并在下一次调用时提供。

使用[原生 AgentScope 适配器](/dev/zh/docs/durable/adapters/agentscope)时，`RuntimeContext.getThreadId()` 对应的是表中的 Durable Thread ID，Agent 可通过这条 Thread 的执行日志延续上下文。

## 添加依赖

当前适配器通过 Maven 的 `durable-saa` Profile 从源码构建。可恢复工具需要 Spring AI Alibaba 的 `AgentTool.Resumable` 和配套的图恢复接口。公开发布的 `2.1.0.1` 缺少这些接口，因此适配器暂未进入默认构建和发布版 BOM。

在 AgentScope Java 仓库根目录执行以下命令。需要 JDK 17 或以上版本、Maven 3.9.1 或以上版本、Bash、curl、tar 和 shasum。

```bash
bash agentscope-durable/scripts/install-saa-dependencies.sh
mvn -B -T1C -Pdurable-saa -pl :agentscope-durable-adapter-harness-saa -am clean install
```

脚本下载并校验指定提交的 Graph Core 和 Agent Framework，按顺序将两个 `2.1.0.2-SNAPSHOT` 依赖安装到本地 Maven 仓库。第二条命令构建和测试适配器并安装到同一仓库。应用显式引入 `io.agentscope:agentscope-durable-adapter-harness-saa`，将 `agentscope.version` 设为本次构建的版本。适配器使用 `json-schema-validator:3.0.1`。

<Accordion title="Maven 依赖（含本地 SQLite 后端）">

```xml
<dependencies>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-durable-adapter-harness-saa</artifactId>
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

## 让图等待业务回调

传入未编译的 `StateGraph`。下面的节点第一次运行时返回 `NodePause`，收到回执后从反馈中解析 `response`，将结果写入 `output`。构建图的代码放在可抛出 `Exception` 的方法中。

```java
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.NodePause;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.saa.SpringAIAlibabaAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

var flow = new StateGraph()
        .addNode("bank", (state, config) -> {
            var feedback = config.metadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY).orElse(null);
            if (feedback instanceof InterruptionMetadata answer && answer.metadata("response").isPresent()) {
                String json = (String) answer.metadata("response").orElseThrow();
                return CompletableFuture.completedFuture(Map.of("output", DurableJson.parse(json).asText()));
            }
            var pause = InterruptionMetadata.builder("bank", state).interruptionId("bank").build();
            return CompletableFuture.completedFuture(new NodePause(pause).withUpdates(Map.of()));
        })
        .addEdge(StateGraph.START, "bank")
        .addEdge("bank", StateGraph.END);

var backend = LocalBackend.open(Path.of("refund-data"));
var runtime = DurableRuntime.builder().backend(backend)
        .harness("refund", "v1", SpringAIAlibabaAdapter.forGraph(flow))
        .build();
runtime.start();
var key = new SessionKey("shop", "order-42");
var turn = runtime.createSession(key, "refund")
        .submit("refund-42", "order-42");
String durableThreadId = turn.threadKey().threadId();
String turnId = turn.turnId();
```

保存 `key`、`durableThreadId` 和 `turnId`。这里 `refund-42` 是 `submit` 的幂等请求 ID，`order-42` 是传给图的文本输入。`session.getTurn(turnId)` 默认查询主 Thread。下面显式选择 Durable Thread，子任务也可以用同样的方式定位。

每个普通中断都需要唯一的 `interruptionId`。示例使用 `bank`，对应信号键 `x.graph.bank`。Turn 进入 `WAITING` 后，应用验证银行回执，找到原 Turn 并提交信号。适配器负责恢复根图，回调处理器无需构造 `RunnableConfig`。

```java
var original = runtime.getSession(key)
        .getThread(durableThreadId)
        .getTurn(turnId);
var waiting = original.status().waiting();
if (waiting != null && "x.graph.bank".equals(waiting.key())) {
    original.signal("bank-receipt-42", waiting.key(), DurableJson.value("paid"));
}
```

同一回执重试时沿用请求 ID。回执早于等待记录到达时，应保存回执并在匹配到等待条件后再投递。恢复后节点读取到 `paid`，最终 `original.status().output().asText()` 为 `paid`。需要用户确认单个工具时，通过 `answerableInteractions()` 找到审批请求，调用 `respond(requestId, interactionId, approved)` 提交布尔决定。

## 为 ReactAgent 接入外部工具

已有 `ReactAgent` 可直接用 `SpringAIAlibabaAdapter.forAgent(agent)` 注册。需要独立恢复退款操作时，改用下面的配置。沿用前面的导入和 `backend`，准备 Spring AI `ChatModel` 实例 `model` 和实现 `io.agentscope.durable.Executor` 的 `bankExecutor`，在独立的服务中注册 `support`。

```java
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import io.agentscope.durable.saa.DurableGraphTool;
import org.springframework.ai.tool.definition.ToolDefinition;

var definition = ToolDefinition.builder()
        .name("refund")
        .description("Refund an order")
        .inputSchema("""
                {"type":"object","properties":{"order":{"type":"string"}},"required":["order"]}
                """)
        .build();
var refund = new DurableGraphTool(definition, "bank");
var agent = ReactAgent.builder().name("support").model(model).tools(refund).build();
var adapter = SpringAIAlibabaAdapter.forAgent(agent).withDurableTools();

var service = DurableRuntime.builder().backend(backend)
        .executor("bank", bankExecutor)
        .harness("support", "v1", adapter)
        .build();
service.start();
```

创建 Session 时指定 `support`。模型请求 `refund` 后，图挂起，执行器按 `bank` 路由执行。成功结果交回原节点，工具以失败终态结束时 Turn 失败。只有经 `DurableGraphTool` 分派的操作可独立跟踪。普通回调仍在节点内执行，提交检查点前中断可能重复执行。

## 将长任务委派给独立的 Durable Thread

当退款需要独立等待回调时，父图通过 `DurableGraphTool.node` 发起调用。`DelegationExecutor.isolated` 在**同一个 Durable Session** 中创建子 Thread，并在其中提交子 Turn。父图和退款图各自使用自己的 Turn ID 作为根图的 `threadId`。内联 `StateGraph` 子图则在原 Turn 内执行，即使图内部派生了其他检查点标识，也不会因此创建 Durable Thread。

下面复用退款示例的 `flow` 和 `backend`，用 `host` 替换原来的 Runtime。

```java
import io.agentscope.durable.DelegationExecutor;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.saa.DurableGraphTool;

var child = SpringAIAlibabaAdapter.forGraph(flow);
var orders = new StateGraph()
        .addNode("refund", DurableGraphTool.node("refund", "children",
                state -> DurableJson.value(DurableMessages.Input.text(state.<String>value("input").orElseThrow())),
                "output"))
        .addEdge(StateGraph.START, "refund")
        .addEdge("refund", StateGraph.END);
var binding = new ThreadBinding("refund", "v1", child.capabilities().stateVersion());
var host = DurableRuntime.builder().backend(backend)
        .executor("children", DelegationExecutor.isolated(backend, binding, 1))
        .harness("refund", "v1", child)
        .harness("orders", "v1", SpringAIAlibabaAdapter.forGraph(orders).withDurableTools())
        .build();
host.start();
var parent = host.createSession(new SessionKey("shop", "case-43"), "orders")
        .submit("order-43", "order-43");
```

深度 `1` 允许子任务，禁止继续向下委派。父图等待时释放执行槽，父任务取消时会请求取消尚未结束的子任务。

示例只有一次退款调用。子任务关联建立后，通过 `child()` 取得子 Thread 和子 Turn，按前面的方式检查 `refundTurn.status().waiting()`，将银行回执发给 `refundTurn`。

```java
var link = parent.taskGraph().tools().stream()
        .filter(tool -> "refund".equals(tool.name()) && tool.child() != null)
        .findFirst().orElseThrow().child();
var refundTurn = host.getSession(link.thread().session())
        .getThread(link.thread().threadId())
        .getTurn(link.turnId());
```

## 父图由 Spring AI Alibaba 独立运行

如果应用自己运行父图，只将一个节点交给 Durable，可引入 `com.alibaba.cloud.ai:spring-ai-alibaba-starter-durable`，用 `DurableAgent.builder()` 指定定义和业务操作标识，通过 `asNode()` 加入父图。

- **恢复父图**时，应用在 `RunnableConfig` 中指定稳定的父图 `threadId`，用它读取父图自己的检查点。
- **查找委派任务**时，starter 为每个逻辑操作创建或复用一个 Durable Session，向其主 Thread 提交请求。父图检查点保存的 `DurableTask` 含 `namespace`、`sessionId`、`threadId` 和 `turnId`。其中的 `threadId` 指向 Durable 的主 Thread。查询和回调使用这份任务引用。

宿主收到通知后调用 `DurableWakeup.check`，或用 `watch` 定期检查，等待委派的 Turn 结束后继续父图。

## 换实例后从哪里继续

- 连接同一后端，注册相同名称和版本。适配器从最近一次成功提交的图检查点恢复节点状态、并行进度和待处理中断。每个新 Turn 从头执行图，模型输出按完整结果交付（`COMPLETED`）。
- 子图使用内联 `StateGraph`。适配器会拒绝独立编译的子图，以保证所有节点使用同一套检查点。图结构或序列化格式发生不兼容变化时，为新任务注册新版本。
- 操作结果不明时，执行器应按原 `executionId` 向外部系统核实。详见[中断与恢复](/dev/zh/docs/durable/features/interruption-recovery)。

应用退出时先关闭 Runtime，再关闭后端。
