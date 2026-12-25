---
title: "模型推理与回复重放"
description: "判断一次推理是否需要重发、已保存的回复怎样继续处理，以及独立 ModelWorker 在哪里接手。"
en_link: /dev/en/docs/durable/internals/model-recovery
---

页面已经显示了最后一句话，为什么重启后还可能再次调用模型？决定恢复路径的关键是**中断前有没有提交与这轮请求匹配的完整回复，以及 Harness 是否已应用它**。

## 一次 Turn 中有哪些调用

一个 Turn 可以经历多轮推理。每轮模型可能直接回答，也可能提出多个工具调用。工具结果回到上下文后，模型再做下一轮判断。一次执行中可以有多个 Step，重新调用 Agent 则会创建新的 Run。

| 层次 | 识别方式 | 发生中断时怎样理解 |
| --- | --- | --- |
| 用户任务 | `turnId` | 仍在处理同一次请求 |
| Agent 执行 | `runId`、`previousRunId` | 新 Run 可以沿用上一次已提交的工作 |
| 执行步骤 | `stepId`、`phase`、`resumedFromStepId` | `REASONING`、`ACTING` 和 `FINALIZATION` 分别表示推理、行动和收尾。后续步骤可能引用恢复来源 |
| 逻辑模型调用 | `modelCallId`、`purpose`、`iteration` | 区分主推理和摘要等辅助调用。仅凭消息条数无法推算调用次数 |
| 供应商请求 | `requests()`、`observation()` | 一次逻辑调用可能发出多次请求。模型未报告的内部重试无法从这里还原 |

这也是为什么切换实例后，Run 数增加，供应商请求数却可能不变。重放已完成的回复只让 Harness 继续处理已有结果。

## 直连模型如何恢复

以 AgentScope 适配器为例，`ModelCapture` 汇总流式输出，在调用完成时保存可重放的响应。`model/end` 中的完成状态和响应内容是判断依据。客户端看到的增量、供应商已经发出的字节、服务端已经接收但尚未提交的完整回复，都无法单独证明结果已保存。

```mermaid
flowchart TD
    A["恢复本轮推理"] --> B{"已应用回复？"}
    B -->|"是"| C["继续处理工具或收尾"]
    B -->|"否"| D{"有匹配的完整回复？"}
    D -->|"有"| E["重放已有回复"]
    D -->|"无"| F["检查错误分类和重试预算"]
    E --> C
```

直连调用重放时，适配器在本 Turn 对应的日志区间查找尚未重放的成功记录。请求摘要覆盖模型、调用用途、规范化后的消息、工具定义和生成参数。消息 ID、时间戳等每次重建可能变化的字段会被排除。只比较用户最后一句话会把两次工具结果不同的请求误认为同一次推理。

例如，模型已经返回“调用查询工具”的结构化结果，进程在处理该结果前退出。只要请求和恢复位置仍匹配，就能读回原工具调用。若进程只收到一半参数，框架无法从半段 JSON 继续生成。允许重试时会重新请求模型，新答案和计费都可能不同。

## 独立 ModelWorker 多了一道交接

通过 `withModelExecutions(...)` 将主推理交给独立 Worker 时，适配器先把请求和迭代位置记入原生日志，再按原调用身份提交给模型执行存储。受理后，Turn 可以保存等待键和回复期限，释放执行资源。`ModelWorker` 按路由领取模型请求，它有独立的执行租约。

| 中断点 | 恢复行为 |
| --- | --- |
| 请求已准备，受理回执丢失 | 按原执行键重试受理，核对已经存在的请求 |
| Worker 已领取，尚未登记供应商调用开始 | 原租约过期后，其他 Worker 可以领取同一项工作 |
| 已登记开始，Worker 失去租约且没有提交完整结果 | 对仍然有效的任务，接手方将模型执行标为 `UNKNOWN`。默认不自动重发这次请求 |
| 完整结果和就绪条件已经提交 | 接手的 Agent 按原执行键读取响应，校验模型和推理轮次，再继续处理 |

这里的 `UNKNOWN` 属于模型执行记录，Turn 的最终状态还要看适配器如何处理。显式返回的可重试供应商错误有独立的重试路径。等待期限耗尽时应检查 Worker 路由、执行记录和供应商状态，超时本身无法证明供应商没有执行。

### 让独立 Worker 通过 RocketMQ 接收请求

在 Brain 和模型 Worker 两端分别创建同一 MQ 命名空间的 `RocketMqTurnScheduler`。将各自的调度器作为 `TransactionalModelExecutionStore(records, outputs, scheduler)` 的第三个参数。Brain 的后端也要使用 `withWakeups(scheduler)`。两端共享模型账本和结果存储，模型路由须与 `withModelExecutions(...)` 一致。

调用 `worker.start()` 后，Worker 显式订阅该路由。收到消息时，`claim(key, route, workerId, duration)` 在领取事务中核对路由、租约和 Turn 状态。无关会话的变更不会触发队列查询。默认构造的 Worker 启动时检查一次待办，之后每 2 秒补查到期记录。未配置按键通知时默认间隔为 100 毫秒。自定义构造器的 `pollInterval` 可调整间隔。关闭时先关闭 Worker，再关闭调度器。详见 [RocketMQ 路由](/dev/zh/docs/durable/internals/rocketmq-routing)。

## 答复生成后还可能做什么

Harness 可能还要整理记忆、更新工作区或完成其他收尾步骤。进入收尾时，适配器记录最终答复、原生状态、执行位置和工作区版本。如果收尾中断，重建过程可以沿用该答复，继续未完成的工作。收尾阶段自身调用模型时，适配器还会校验调用顺序与请求摘要。

因此，`message.completed` 说明一条消息完成。应用确认整项任务是否成功时，要读取 Turn 的终态和输出。扩展代码在收尾期间写入外部系统时，需要自行保证重试安全。

## 如何确认是否多调用了一次模型

```java
for (var run : turn.listRuns(null, 20).items()) {
    for (var call : turn.listModelCalls(run.runId(), null, null, 50).items()) {
        System.out.printf("%s %s %s %s %s %d%n",
                run.runId(), call.modelCallId(), call.purpose(), call.status(),
                call.observation(), call.requests().size());
    }
}
```

上例只读各列表的第一页。第二个参数 `stepId` 为 `null` 时，查询覆盖当前 Run 的所有步骤。`PROVIDER_ATTEMPTS` 表示可以观察供应商尝试，`MODEL_CALL` 只提供逻辑调用层面的信息。请求次数和实际费用还需结合 `usageComplete()` 与供应商记录核对。

`modelRetry` 控制支持该配置的模型如何在一次调用中重试，`recoveryPolicy` 控制执行失败后 Runtime 如何再调度原 Turn。独立 Worker 的供应商请求策略配置在 Worker 一侧。参见[配额与使用跟踪](/dev/zh/docs/durable/features/quotas-and-usage)和[模型恢复配置](/dev/zh/docs/durable/features/interruption-recovery#请求和模型推理)。
