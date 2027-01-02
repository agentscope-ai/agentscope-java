---
title: "AgentScope"
description: "将 HarnessAgent 或 ReActAgent 接入 DurableRuntime，恢复同一 Thread 的上下文，跟踪模型输出与工具调用。"
en_link: /dev/en/docs/durable/adapters/agentscope
---

`AgentScopeAdapter` 接入 `HarnessAgent` 和 `ReActAgent` 的**原生推理循环**。适配器把 Thread 的执行日志接到 Agent 上，在模型请求、工具调用和结果回填时保存进度。因此应用既能查询整个 Turn，也能定位某一次 Run、Step 和模型调用。

## 选择接入入口

| 已有的 Agent | 工厂方法 | 适用场景 |
| --- | --- | --- |
| `HarnessAgent` | `forHarness` | 在工作区运行，使用 Harness 的上下文管理、技能或子 Agent。 |
| `ReActAgent` | `forReAct` | 直接配置模型、Toolkit 和中间件，保留原生 ReAct 循环。 |

## 核心功能支持范围

| 核心功能 | 支持程度 | 可以做到什么 |
| --- | --- | --- |
| [持久运行](/dev/zh/docs/durable/features/durable-execution) | 支持 | 客户端断开后继续执行。兼容实例接管原 Turn，从同一 Thread 的日志和检查点恢复上下文。工作区文件也要能被接管实例访问。 |
| [中断与恢复](/dev/zh/docs/durable/features/interruption-recovery) | 支持 | 复用已提交的模型回复，恢复工具调用和审批。未提交的推理可能重发，结果未知的本地工具需要安全重试或人工核实。 |
| [会话管理（Session Event Stream）](/dev/zh/docs/durable/features/session-events) | 支持 | 可订阅 Run、Step、模型调用、完整消息和工具事件。流式模型可提供实时增量，重连后补读持久事件。 |
| [工具执行环境](/dev/zh/docs/durable/features/tool-execution) | 支持，按工具配置 | 可用本地工具、客户端工具和外部执行器。通过 `ToolBinding` 描述外部工具，在 Runtime 注册对应的 `executor`，可接入 MCP、沙箱或独立 Hands。 |
| [多端协作](/dev/zh/docs/durable/features/multi-client) | 支持 | 多端可查看、排队、审批、暂停、恢复和取消。`steer`、`inject` 在下一次可接收输入的推理边界生效。 |
| [上下文压缩管理](/dev/zh/docs/durable/features/context-compaction) | 取决于 Agent | `forHarness` 可恢复已提交的摘要和保留消息。`forReAct` 使用自身的上下文配置，未自动启用 Harness 的压缩策略。 |
| [配额与使用跟踪](/dev/zh/docs/durable/features/quotas-and-usage) | 支持 | 用 `DurableSettings` 设置模型调用与 token 预算。`turn.usage()` 汇总跨 Run 的模型用量，工具用量单独统计。未上报的 token 仍为未知。 |

**需要在工具内部保存进度时**，用 `withDurableTools` 注册 `defineTool` 定义的工具，用 `defineTask` 封装可复用阶段，`ThreadState` 保存跨 Turn 的业务状态。普通本地方法不会自动获得阶段检查点。

适配器接受文本、图片、音频和视频，具体输入类型还受模型限制。

## 添加依赖

引入 `io.agentscope:agentscope-durable-adapter-harness-agentscope`。将 `agentscope.version` 设为项目的 AgentScope 版本。下面使用本地存储和已有的 `io.agentscope.core.model.Model` 实例 `model`，也可以使用[快速开始](/dev/zh/docs/durable/quickstart)中的离线模型。

<Accordion title="Maven 依赖（含本地 SQLite 后端）">

```xml
<dependencies>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-durable-adapter-harness-agentscope</artifactId>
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

## 注册 Agent 并提交请求

工厂每次返回一个新的 Builder。适配器在构建 Agent 前绑定当前 Thread 的执行日志。下面的 `List.of()` 表示没有交给外部执行器的工具，Harness 仍可使用其本地工具。

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.util.List;

var data = Path.of("support-data").toAbsolutePath();
var backend = LocalBackend.open(data);
var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder()
                .name("support")
                .workspace(data.resolve("workspace"))
                .model(model),
        List.of());

var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("support", "v1", adapter)
        .build();
runtime.start();

var key = new SessionKey("demo", "case-42");
var session = runtime.createSession(key, "support");
var turn = session.submit("message-1", "Summarize the request");
String turnId = turn.turnId();
```

接入 `ReActAgent` 时，替换上面创建 `adapter` 的代码即可。两种入口使用相同的 Session 和 Turn API。

```java
import io.agentscope.core.ReActAgent;

var adapter = AgentScopeAdapter.forReAct(
        binding -> ReActAgent.builder().name("support").model(model),
        List.of());
```

`support` 和 `v1` 标识这份 Agent 定义。已有 Thread 绑定的定义需要保持兼容。若要切换 Agent 类型或改变状态格式，请为新 Thread 注册新版本，并保留原版本处理已有任务。

## 通过 HarnessGateway 受理私聊消息

使用上面的 runtime，将单条用户文本消息路由到已注册的 Agent 定义。使用经过验证的发送者 ID 作为 Durable 命名空间，重试时沿用相同的事件 ID。主 Thread 只接收文本，输入中不保存本次调用的上下文属性和回复地址。

```java
import io.agentscope.core.message.UserMessage;
import io.agentscope.durable.agentscope.DurableGatewayIntake;
import io.agentscope.harness.agent.gateway.HarnessGateway;
import io.agentscope.harness.agent.gateway.channel.ChannelConfig;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;

var gateway = HarnessGateway.create();
var intake = new DurableGatewayIntake(runtime);
var config = ChannelConfig.of("chat", "support");
var message = InboundMessage.dm("chat", "alice", List.of(new UserMessage("Hello")));
var receipt = gateway.submit(config, message, "event-42", intake).block();
var status = intake.resolve("alice", receipt).block();
System.out.println(status.phase() + " " + status.turn().status());
```

订阅后才会提交消息。示例在响应式事件循环之外调用 `block()`。回执表示 Turn 已受理，执行和回复投递均需另外确认。同一 Thread 内用相同的请求 ID 和文本重试会得到原来的 Turn，修改文本会触发冲突。同一会话应使用一种执行路径。现有的 `run` 和 `runStream` 默认仍使用本地会话锁。

使用事务后端时，先校验会话访问权限，再将经过认证的发送者 ID 传给 `resolve`。每次订阅按存储端时钟读取一次快照。阶段包括排队中 `QUEUED`、已取得租约 `CLAIMED`、正在执行原生调用 `ACTIVE`、释放租约后等待 `WAITING` 和已结束 `FINISHED`。通过 `turn().status()` 区分成功、失败和取消等结果。`EXPIRED` 表示上一份租约已过期，接管后原回执仍然有效。仅通过公共传输接口连接的客户端不支持此查询。

在同一持久化存储上启动工作节点，由配置的 `TurnScheduler` 或 runtime 的就绪扫描负责 FIFO 调度和租约恢复。网关进程关闭后，已提交的输入会保留到重启。未收到回执时使用原请求 ID 重试。同一会话不要叠加内存队列或本地 `SessionTurnGate` 的忙碌处理。出站投递确认单独使用 `Channel.deliverWithReceipt`。

## 重新连接原 Turn

保存 `key` 和 `turnId`。进程重启后，重新打开原数据目录，注册相同定义并启动 Runtime。下面的代码读取主 Thread 中的原任务，其他 Thread 使用 `session.getThread(threadId).getTurn(turnId)`。

```java
import java.time.Duration;

var original = runtime.getSession(key).getTurn(turnId);
var result = original.await(Duration.ofSeconds(30)).toCompletableFuture().join();
System.out.println(result.status());
if (result.output() != null) {
    System.out.println(result.output().path("content"));
}
```

`await` 只等待结果。Runtime 自动领取可执行的 Turn，等待审批或外部信号的 Turn 仍需收到对应答复。后续问题在原 Session 上用新的请求 ID 提交，沿用该 Thread 的上下文。应用关闭时先关闭 Runtime，再关闭后端。

## 有条件地写入工作区

原生工具可以通过本次调用的 `binding.workspace()` 更新带版本的资源。预期版本应取自上次在当前工作区分支上读取该键的结果。版本位置仅在所属分支内有效：从检查点恢复后，应重新读取该键，不要用恢复前的位置进行比较并写入（CAS）。相同的数值在恢复后的分支上可能代表另一次写入。版本为零表示仅在资源缺失时创建。

只有当模型提供方的工具调用 ID（`providerCallId`）在重试时保持不变，且在**同一 Turn 的所有模型响应中**唯一标识一次逻辑工具调用时，才使用以下示例。仅在单个响应中唯一是不够的：后续调用可能会复用先前写入的回执。在一次调用中，每个逻辑写入使用不同的稳定槽位（如 `"write-draft"`），重试该写入时沿用原槽位。

```java
import io.agentscope.durable.DurableJson;
import java.util.Map;

String operationId = DurableJson.hash(List.of(providerCallId, "write-draft"));
long position = binding.workspace().putIfVersion(
        operationId, List.of("notes"), "draft", Map.of("content", text), expectedVersion);
```

返回正数表示已提交的版本。零表示条件未满足。在同一 Turn 内重试同一操作会返回原版本或原冲突结果，即使后来已有其他写入。用相同 ID 提交不同参数会产生冲突。工具若还会修改外部系统，需要为该副作用单独定义恢复方式。
