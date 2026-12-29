---
title: "配额与使用跟踪"
description: "为一个 Turn 设置模型调用和 token 预算，分别控制请求重试与运行恢复，查看跨实例的模型、摘要和工具用量。"
en_link: /dev/en/docs/durable/features/quotas-and-usage
---

一个 Turn 可能经历多轮推理、工具调用和[上下文压缩](/dev/zh/docs/durable/features/context-compaction)，也可能中途换实例。用 `DurableSettings` 限制后续模型调用，用 `turn.usage()` 查看这个 Turn 在所有 Run 中已经消耗了多少。新实例接管原 Turn 后，已记录的用量仍然计入预算。

**模型计量与预算。** `AgentScopeAdapter` 支持本页的模型预算、`modelRetry` 和用量统计。通过 `adapter.capabilities().features().modelAccounting()` 检查适配器是否接入了计量与预算检查。未接入时，配置 `maxModelCallsPerTurn` 或 `maxTokensPerTurn` 会使 Turn 在调用适配器前以 `FAILED` 结束，错误原因见 `turn.status().error()`。

不设上限时任务可以执行，`turn.usage().total().complete()` 返回 `false`。`calls=0` 只表示没有登记调用。Spring AI 和 Spring AI Alibaba 仍可通过 `turn.usage().tools()` 查询托管工具次数，模型费用需在调用侧核算。所有适配器都可以配置 `recoveryPolicy`。详见[框架适配对照表](/dev/zh/docs/durable/index#框架适配)。

## 选择限制范围

| 希望控制什么 | 在哪里配置 | 什么时候生效 |
| --- | --- | --- |
| 一次请求能放多少内容 | `HarnessAgent.builder().contextPolicy(...)` | 准备模型输入时，按模型窗口选取材料和压缩历史。 |
| 一项任务能推理几轮 | Agent builder 的 `maxIters(n)` | 按原生推理进度限制迭代次数。恢复时应用已有工具结果不会额外消耗一次推理。 |
| 一个 Turn 能发起几次模型调用、累计使用多少 token | `DurableSettings` 的 `maxModelCallsPerTurn` 和 `maxTokensPerTurn` | `AgentScopeAdapter` 在发起新调用前检查，包含有记录的摘要等辅助调用。 |
| 一台宿主能同时执行多少个 Thread | `DurableRuntime.builder().parallelism(n)` | 各执行实例分别限制并发。 |
| 某租户的日预算或账户余额 | 应用的配额服务 | 受理请求时按租户和请求 ID 预留，结束后按实际用量对账。 |

## 配置调用预算和重试

沿用[快速开始](/dev/zh/docs/durable/quickstart)的 `backend` 和 `adapter`，在启动执行实例时设置策略。以下配置允许一个 Turn 发起 8 次模型调用，累计已知输入和输出达到 60,000 token 后停止发起新调用。

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSettings;
import io.agentscope.durable.DurableTypes.RecoveryPolicy;

var settings = DurableSettings.builder()
        .modelRetry(new RecoveryPolicy(1, 500, 2_000))
        .recoveryPolicy(new RecoveryPolicy(2, 1_000, 10_000))
        .maxModelCallsPerTurn(8)
        .maxTokensPerTurn(60_000)
        .build();

var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("quickstart-demo", "v1", adapter)
        .settings(settings)
        .build();
runtime.start();
```

两项限制默认关闭，可以单独配置，设置时必须为正数。**达到任一阈值，下一次需要模型时才会被拒绝。** 如果最后一次调用已生成最终答复，Turn 可以正常完成。若还需要继续主推理，默认以 `FAILED` 结束，`turn.status().error()` 给出触发的限制。新 Turn 独立计算。

例如，前几次调用累计使用了 59,000 token，下一次调用返回 2,000 token。这次结果仍会保留，已知用量变为 61,000，剩余额度显示为 0。已经发出的请求、同一次调用的供应商重试、并发请求和供应商未报告的用量都可能造成超出。需要严格限制费用时，应用还要在调用前预留额度并限制单次输出。

### 两层重试如何配合

`RecoveryPolicy(maxRetries, initialDelayMillis, maxDelayMillis)` 的第一个参数是**首次尝试之外**的重试次数，设为 `0` 可关闭该层重试。后两个参数以毫秒指定初始退避时间和上限。

| 配置 | 发生失败时 | 示例的效果 |
| --- | --- | --- |
| `modelRetry(...)` | 直连模型时，适配器把策略传给支持 `ExecutionConfig` 的模型。Core 通用重试逻辑会判断错误是否可重试，已输出可见内容后停止自动重发。 | 一次逻辑调用最多尝试 2 次。两次都可能消耗 token。 |
| `recoveryPolicy(...)` | 执行过程仍然失败时，Runtime 对可恢复错误记录失败次数和下次执行时间，按退避策略调度原 Turn。 | 最多额外恢复 2 次，分别等待 1 秒和 2 秒。再次执行 Agent 会创建新 Run。 |

省略 `modelRetry` 时沿用模型本身的配置。Runtime 默认允许额外恢复 3 次，从 1 秒开始逐次翻倍，退避上限为 30 秒。只修改运行恢复策略也可以直接用 `DurableRuntime.builder().recoveryPolicy(...)`。两层设置都不会授权重新执行结果未知的外部工具，详见[中断与恢复](/dev/zh/docs/durable/features/interruption-recovery)。

要**动态配置**，可以将 `.settings(settings)` 换成 `.settings(key -> policies.get(key.session().namespace()))`，由应用的线程安全配置表 `policies` 为每个命名空间提供一份非空策略。Runtime 每次尝试领取任务时按 `ThreadKey` 读取一次策略，同一次执行共用这份配置。多实例应读取相同的配置源。Turn 第一次记录执行失败时会保存恢复策略，接管实例沿用已记录的退避和恢复次数。模型预算则按本次领取的阈值与原 Turn 的累计用量比较。

直连时也可以通过 `ReActAgent.builder().modelExecutionConfig(...)` 设置超时、退避时间和重试条件。这些执行参数仅在当前进程使用。调整退避时间不会改变已提交响应的重放标识。温度、工具选择等生成参数仍参与请求匹配。

**独立 ModelWorker** 使用 Worker 进程自己的连接和重试配置。Brain 不会随请求传递 API Key、请求头、连接地址、查询参数或 `ExecutionConfig`。将下面的 `executor` 传给 [ModelWorker](/dev/zh/docs/durable/features/interruption-recovery)。Turn 的准入检查和运行恢复仍由执行 Agent 的一侧负责。

```java
import io.agentscope.durable.agentscope.ModelExecutor;

var executor = ModelExecutor.using(name -> model, settings);
```

## 查看消耗和剩余额度

在提交请求后或任务结束时调用 `usage()`。例如，服务可以在收到 Turn 终态事件时刷新用量面板，重连后用 `session.getTurn(turnId)` 找回同一任务。

```java
var usage = turn.usage();
var total = usage.total();
var remaining = settings.remaining(usage);

System.out.printf("calls=%d requests=%d retries=%d tokens=%d complete=%s%n",
        total.calls(), total.requests(), total.retries(),
        total.knownTokens(), total.complete());
System.out.printf("remaining calls=%s tokens=%s%n",
        remaining.modelCalls(), remaining.tokens());

for (var row : usage.models()) {
    var tokens = row.usage().tokens();
    System.out.printf("%s/%s %s input=%s output=%s%n",
            row.provider(), row.model(), row.purpose(),
            tokens.inputTokens(), tokens.outputTokens());
}
```

用快速开始的离线模型运行一次，会看到 `calls=1 requests=0 retries=0 tokens=0 complete=false`，剩余调用次数为 `7`。离线模型没有报告 token，`knownTokens()` 只能显示已知部分。实际接入时，建议同时设置调用次数上限。

| 读取入口 | 统计范围 |
| --- | --- |
| `turn.usage(runId)` | 单次 Run，可用 `turn.listRuns(null, 100)` 查找 Run ID。 |
| `turn.usage()` | 原 Turn 在暂停、恢复及换实例前后的所有 Run。用这个范围计算 `settings.remaining(...)`。 |
| `thread.usage()` | 该 Thread 中的全部 Turn。 |
| `session.usage()` | 会话内所有 Thread，包括独立子 Thread。父 Turn 的预算只约束自身。 |

查看当前任务时，优先用 `turn.usage()`、`turn.usage(runId)` 和 `turn.taskGraph()`。内置事务后端按 Turn 索引读取新任务的工具记录。升级前创建的 Turn 仍从 Thread 历史中筛选，无需迁移。

查询按范围汇总已提交的记录。`remaining` 中未设置限制的字段返回 `null`。使用动态配置时，传入与执行宿主一致的策略。通过公共 HTTP 协议访问时，使用 `getUsage` 操作并传入 `session`，可逐级追加 `threadId`、`turnId`、`runId`。

### 读懂调用、请求和重试

假设一次推理的首次请求失败，已报告输入 4、输出 1。重试成功，报告输入 10、输出 5。

| 字段 | 此时的值 | 含义 |
| --- | --- | --- |
| `calls` | 1 | 发起了一次逻辑调用。重放已提交的回复、接收队列中已有的结果不会再次扣调用次数。 |
| `requests` / `retries` | 2 / 1 | 观测到两次供应商请求，其中一次是同一调用内的重试。 |
| `knownTokens()` | 20 | 输入 14 加输出 6。缓存、推理等 `details` 已包含在总量中。 |
| `complete()` | `false` | 有失败的请求，已知部分仍计入总量，最终费用需要核对。 |

`models()` 按供应商、模型和用途拆分同一份总量。`REASONING` 是主推理，`SUMMARY` 包括对话摘要和记忆整理。供应商不可见时 `provider()` 为 `null`。使用独立 Worker 时，调用次数归派发 Run，已返回的用量归接收 Run。Worker 或自定义模型内部未暴露的请求无法推算。

<Accordion title="按 Run 核对每次供应商请求">

`turn.listModelCalls(runId, null, cursor, limit)` 中的 `null` 表示包括整个 Run 的调用。传入 `stepId` 可缩小范围，已知调用 ID 时可以直接用 `turn.getModelCall(runId, modelCallId)`。

```java
String cursor = null;
do {
    var page = turn.listModelCalls(runId, null, cursor, 100);
    for (var call : page.items()) {
        System.out.println(call.modelCallId() + " " + call.status()
                + " usage=" + call.usage() + " complete=" + call.usageComplete());
        for (var request : call.requests()) {
            System.out.println(request.requestId() + " attempt=" + request.attempt()
                    + " " + request.status() + " usage=" + request.usage());
        }
    }
    cursor = page.cursor();
} while (cursor != null);
```

`PROVIDER_ATTEMPTS` 表示可以观察到独立请求。`MODEL_CALL` 只记录逻辑调用，空的 `requests()` 不代表没有费用。失联的请求显示为 `LOST`，保留已知部分。缺失的输入或输出计数保留 `null`。展示用量时应同时显示完整性，避免把未知显示为免费。

</Accordion>

## 单独跟踪工具用量

`usage.tools()` 按工具名统计，每个工具调用 ID 计一次。工具内部若调用了独立的模型服务，可以在返回的 `ToolResultBlock` 上附带本次调用的累计 token。只上报额外消耗，避免重复计算框架已记录的模型用量。

```java
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.durable.DurableTypes.TokenUsage;
import java.util.Map;

var result = ToolResultBlock.success("indexed")
        .withMetadata(Map.of("durable.usage",
                new TokenUsage(1_200L, 80L, Map.of())));
```

返回该结果后，`usage.tools().get("index")` 可查询名为 `index` 的工具。`calls()` 是工具调用数，`reports()` 是其中提供有效用量的调用数，`tokens()` 汇总各调用最后一次有效上报。未上报时仍保留调用数。工具上报独立展示，不会扣减 Turn 的模型 token 预算。

## 估算费用

如果所有调用使用同一费率，可按每百万输入和输出 token 的单价估算。下面用示例单价 2 和 8，金额单位由应用决定。

```java
import java.math.BigDecimal;

var estimate = total.estimateCost(new BigDecimal("2.00"), new BigDecimal("8.00"));
System.out.println("estimate=" + estimate + " complete=" + total.complete());
```

不同模型价格不同时，遍历 `usage.models()` 并对每行的 `row.usage()` 分别计价。缓存折扣、分档价格、工具费用和最终账单由应用核算。总计、按模型拆分和请求明细是同一批消耗的不同视图，只选一层计费。
