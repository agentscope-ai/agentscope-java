---
title: "模型执行与用量"
description: "观察调用尝试与用量，按需把推理交给独立 ModelWorker。"
en_link: /dev/en/docs/durable/core/model-execution
---

默认情况下，Brain 通过原生 Agent 调用模型。要排查一次调用的耗时、重试和 token 用量，读取既有 Run 下的模型记录即可。需要独立配置推理容量、供应商凭据或结果交接时，再把模型请求路由到 `ModelWorker`。

## 查询模型调用

模型明细通过 `turn.listModelCalls(runId, stepId, cursor, limit)` 与
`turn.getModelCall(runId, modelCallId)` 查询；stepId 为 null 时列出 Run 的全部调用。
每条调用包含独立请求、重试次数、来源步骤、耗时和已知 token 用量，恢复回放不重复计量。
`usageComplete=false` 表示只知道部分用量，缺失计数保留 null；details 是总 token 的子集。
`PROVIDER_ATTEMPTS` 表示共用模型请求边界的观测；自定义模型若只暴露外层调用，则标记
`MODEL_CALL`，不推断隐藏重试。没有结束事实的失联请求保留 LOST 和已知部分，不伪造完整用量。

同一 Turn 的累计推理位置随原生 checkpoint 保存，重建 Runtime 不会重置 `maxIters`。
应用已有工具结果的恢复 Step 不额外消耗一次推理次数；新 Turn 重新计算预算。
恢复推理、工具结果应用和 finalization 都会记录属于新 Run 的 Step，并可通过
`resumedFromStepId` 关联中断前的步骤。Step 阶段可以推进到 FINALIZATION，阶段变化可从事件中查看。

## 通过 Durable Worker 执行模型推理

通过 `withModelExecutions` 将 ReAct 或 Harness Agent 的推理交给 `ModelWorker`。
Brain 先提交恢复位置和模型请求意图。Worker 按路由认领请求，在租约保护下启动 Provider，
并在内存中聚合分片。生成结束后，Worker 保存完整结果，原子提交结果引用、终态和原 Thread 的就绪条件。
Brain 读取一次完整结果，从已保存的位置继续原生循环。同一 Thread 的后续 Turn 等当前 Turn 结束后再执行。

原生模型直接执行时，保留 Agent 的 `modelExecutionConfig` 和
`GenerateOptions.executionConfig`。使用 Model Worker 时，连接参数和 `executionConfig`
由 Worker 自己配置；请在 Worker 的模型上设置 Provider 超时与重试。
`withModelExecutions(executions, route, timeout)` 设置 Brain 的回包期限，
`DurableRuntime.recoveryPolicy` 控制 Turn 恢复。

本地部署可用 SQLite 保存状态和完整结果。

```java
var records = JdbcRecordStore.sqlite(Path.of("./durable.db"));
var objects = new RecordObjectStore(records);
var wakeups = Wakeups.local();
var backend = new TransactionalSessionBackend(records, objects).withWakeups(wakeups);
var executions = new TransactionalModelExecutionStore(
        records, new ObjectModelOutputStore(objects), wakeups);
var adapter = AgentScopeAdapter.forReAct(
        binding -> ReActAgent.builder().name("assistant").model(model), Map.of())
        .withModelExecutions(executions, "reasoning");
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "definition-v1", adapter).build();
var worker = new ModelWorker(executions, "reasoning", ModelExecutor.using(name -> model));
worker.start();
runtime.start();
```


Worker 和 Runtime 随宿主启动和关闭。`ModelExecutor.using` 根据 Worker 的 Provider 配置解析模型名。

分离部署时共享 PostgreSQL 等事务数据库和 `S3ObjectStore` 或 `OssObjectStore` 等持久对象存储。
配置 `RocketMqWakeups` 发送唤醒提示。提示丢失时，Worker 仍能发现已受理请求，Brain 可从已提交状态修复就绪。
自定义 `ModelOutputStore` 需为完整结果返回稳定引用，并允许另一实例在 Turn 可恢复期间读取该结果。

Worker 在 Provider 启动后、结果提交前失去租约时，执行进入 `UNKNOWN`，恢复不会自动重发这次调用。
已明确归类为可重试的 Provider 失败可消耗宿主重试预算，在同一 Turn 发起新的调用。
可用 `withModelExecutions(executions, route, timeout)` 配置回包期限。

Worker 可通过 `ModelWorker.Previews` 发布实时预览，由宿主投影器选出允许观察者查看的内容块。
预览丢失不影响恢复或最终消息。
