---
title: "LangChain4j"
description: "用 HarnessAdapter 将 LangChain4j 的同步文本调用接入 Durable，提交请求并在重新连接后读取结果。"
en_link: /dev/en/docs/durable/adapters/langchain4j
---

已有 LangChain4j 应用可以保留自己的 [`ChatModel`](https://docs.langchain4j.dev/tutorials/chat-and-language-models/)，将一次文本调用托管为一个 Turn。本文的 `LangChain4jAdapter` 是需要放入应用的示例类，当前开发版未单独发布 LangChain4j 适配器。

**切入点是一次同步的 `model.chat(prompt)` 调用。** 适配器从 Turn 读取输入，将完整答复与成功状态一起提交。适合摘要、分类等允许整次重试的请求。下表描述本文示例的能力，其他 LangChain4j 集成方式需要单独实现相应的适配逻辑。

## 核心功能支持范围

| 核心功能 | 示例支持程度 | 应用需要了解的边界 |
| --- | --- | --- |
| [持久运行](/dev/zh/docs/durable/features/durable-execution) | 支持 | 请求已保存后客户端可断开。兼容实例可接管原 Turn，已提交的结果可反复查询。 |
| [中断与恢复](/dev/zh/docs/durable/features/interruption-recovery) | 限整次调用 | 没有模型内部检查点。暂停或故障发生在结果提交前，恢复时可能再次调用模型。 |
| [会话管理（Session Event Stream）](/dev/zh/docs/durable/features/session-events) | 限任务状态 | 可按游标重连并跟踪排队、开始和结束。成功后读 `turn.status().output()`。没有助手消息事件、模型增量或 Run、Step 明细。 |
| [工具执行环境](/dev/zh/docs/durable/features/tool-execution) | 不支持 | 示例没有工具路由。若包装的服务内部调用工具，Durable 无法审批、单独重试或核实这些操作。 |
| [多端协作](/dev/zh/docs/durable/features/multi-client) | 部分支持 | 可多端查看、排队、暂停、恢复和取消。不处理 `steer`、`inject`、审批或业务回调。新问题用 `submit` 提交。 |
| [上下文压缩管理](/dev/zh/docs/durable/features/context-compaction) | 不支持 | 只发送当前 Turn 的文本。应用负责 ChatMemory、跨 Turn 历史和压缩。 |
| [配额与使用跟踪](/dev/zh/docs/durable/features/quotas-and-usage) | 仅执行恢复 | Runtime 按 `recoveryPolicy` 处理可重试错误。模型请求重试、调用与 token 预算、用量上报由应用负责。 |

此适配器的 `turn.usage().total().complete()` 返回 `false`。配置 Durable 模型调用次数或 token 上限会在执行前使 Turn 失败。运行中发送 `steer`、`inject` 或 `convertQueuedToSteer` 会被拒绝，原队列保持不变。

自定义适配器使用五参数 `HarnessAdapter.Capabilities` 构造器时，两项能力默认关闭。只有实现了补充输入的消费和提交，才能将第六个参数 `new HarnessAdapter.Features(true, false)` 中的第一项设为 `true`。第二项要求适配器在每次调用前检查预算并登记用量。

## 添加依赖

使用 `io.agentscope:agentscope-durable-runtime` 提供的 `HarnessAdapter` 接口。将 `agentscope.version` 设为项目使用的 AgentScope 版本。示例使用 `langchain4j-core:1.1.0`，模型实现由应用提供。已有模型集成时，保持 LangChain4j 各模块版本一致。

<Accordion title="Maven 依赖（含本地 SQLite 后端）">

```xml
<dependencies>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-durable-runtime</artifactId>
        <version>${agentscope.version}</version>
    </dependency>
    <dependency>
        <groupId>dev.langchain4j</groupId>
        <artifactId>langchain4j-core</artifactId>
        <version>1.1.0</version>
    </dependency>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-extensions-durable-jdbc</artifactId>
        <version>${agentscope.version}</version>
    </dependency>
</dependencies>
```

</Accordion>

## 实现文本适配器

将以下代码保存为 `LangChain4jAdapter.java`。Runtime 可能在多个会话中并发使用同一适配器，请提供可并发调用的模型。当前 Turn 的输入和输出只保留在方法内。

```java
import dev.langchain4j.model.chat.ChatModel;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.HarnessContext;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

public record LangChain4jAdapter(ChatModel model) implements HarnessAdapter {
    @Override
    public Capabilities capabilities() {
        return new Capabilities("lc4j-text-v1", RecoveryBoundary.NONE,
                EventDelivery.COMPLETED, false, List.of("text"));
    }

    @Override
    public void execute(HarnessContext context) {
        var frame = context.initialFrame();
        var input = DurableJson.convert(frame.input(), DurableMessages.Input.class);
        String prompt = input.content().stream()
                .map(part -> {
                    if (part instanceof DurableMessages.Text text) return text.text();
                    throw new IllegalArgumentException("Expected text input");
                })
                .collect(Collectors.joining("\n"));

        var control = context.verifyControl();
        if (control.cancellationRequested() || control.status() == TurnStatus.PAUSING) {
            return;
        }
        String reply = Objects.requireNonNull(model.chat(prompt), "Missing text response");
        long revision = context.commitRevision();
        context.commit(new Commit(
                "lc4j:" + revision, revision, frame.checkpoint(),
                List.of(), List.of(), List.of(), List.of(),
                TurnStatus.SUCCEEDED, null, DurableJson.value(reply), null));
    }
}
```

`capabilities()` 声明只接收文本、按完整结果交付、没有内部恢复点或外部工具路由。`execute` 在调用模型前检查取消和暂停请求，取得完整答复后，在同一次提交中保存结果与成功状态。模型抛出的异常由 Runtime 按恢复策略处理。

## 注册并提交请求

将应用配置的 `ChatModel` 实例作为 `model` 传入。下面使用本地 SQLite 保存请求和结果。

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;

var backend = LocalBackend.open(Path.of("langchain4j-data"));
var runtime = DurableRuntime.builder().backend(backend)
        .harness("summary", "v1", new LangChain4jAdapter(model))
        .build();
runtime.start();

var key = new SessionKey("demo", "report-42");
var turn = runtime.createSession(key, "summary")
        .submit("summary-1", "Summarize: Revenue grew 8% and costs fell 3%.");
String turnId = turn.turnId();
```

记录 `key` 和 `turnId`。客户端可以先返回任务标识，稍后再查询。应用关闭时先关闭 Runtime，再关闭后端。

## 重连与恢复

重新连接时使用原 Session 和 Turn。进程重启后，先用原数据目录、定义名称和版本重新启动 Runtime，再执行下面的查询。

```java
var original = runtime.getSession(key).getTurn(turnId);
var result = original.await(Duration.ofSeconds(60)).toCompletableFuture().join();
System.out.println(result.status());
if (result.output() != null) {
    System.out.println(result.output().asText());
}
```

| 中断位置 | 恢复行为 |
| --- | --- |
| 请求已受理，模型尚未调用 | Runtime 领取原 Turn，适配器从已保存的输入构造提示词。 |
| 模型请求已发出，结果尚未提交 | 恢复边界为 `NONE`。接管或重试可能再次调用 `chat`，产生额外用量。 |
| 结果已经提交 | 可以反复读取原结果，查询不会再次调用模型。 |
