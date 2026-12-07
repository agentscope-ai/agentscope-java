---
title: "长耗时工具与异步结果"
description: "为工具分配执行身份，让 Hands 独立执行并将结果交给原 Turn。"
en_link: /dev/en/docs/durable/core/async-tools
---

当命令运行几十分钟、执行环境在内网，或工具需要在 Brain 重启期间继续运行时，把它路由到 Hands。Agent 仍通过普通工具 schema 提出调用。Brain 保存执行身份与原生恢复点，Hands 负责执行并交回结果。后续推理需要这次结果时，Turn 会进入等待。

## 配置工具与执行路由

这个示例在同一进程中装配 Brain 和 Hands。`handsRecords` 是持久的 Hands 账本，`sandboxes` 是已配置的 `SandboxBindings`，`sandboxBinding` 指向本次示例的工作区。`"hands"` 在工具绑定、Worker 和 Runtime 三处指向同一路由。生产中按 Session 选择已授权的沙箱。[Sandbox 工具配置](/dev/zh/docs/durable/core/tool-bindings)

```java
var tests = SandboxOperation.EXEC.bind(
        "sandbox.exec", "v1", "hands", "Run tests in the session sandbox");
var adapter = AgentScopeAdapter.forReAct(
        binding -> ReActAgent.builder().name("tester").model(model), List.of(tests));
var worker = WorkerRuntime.builder().recordStore(handsRecords)
        .executor("hands", sandboxes.executor(sandboxBinding, tests)).build();
var runtime = DurableRuntime.builder().backend(backend)
        .harness("tester", "v1", adapter).executor("hands", worker.localExecutor()).build();
worker.start();
runtime.start();
```

宿主关闭时先关闭 Runtime，再关闭 Worker 和各自的存储。若要分开部署，Brain 侧将 `worker.localExecutor()` 换成 SSE 或 MQ 执行器，Agent 仍使用相同的工具契约。[部署拓扑](/dev/zh/docs/durable/deployment)

## 在后台执行 Durable 工具

使用 `AgentScopeAdapter.forHarness(factory, toolBindings, Set.of("report_lookup"), true)`
配置允许后台执行的工具名单。最后一个参数控制工具完成后能否唤醒空闲的父 Thread。
为名单中的绑定配置支持持久队列的执行器，例如 `RocketMqRemoteExecutor`。
该能力要求执行器支持原子入队和独立结果交付，路由不支持时会返回工具拒绝结果。

模型对允许的工具传入 `background: true`。入队事务提交后，原 Turn 收到
`{"status":"accepted","task_id":"…"}`，其中任务 ID 就是 Durable execution ID。
同批附着调用完成后，原 Turn 可以继续。执行查询仍返回操作的实际状态。
最终结果或错误会进入父 Thread 的下一个推理边界。父 Thread 空闲时，满足宿主策略的
完成事件可以创建一个 Turn。传入 `wake_on_completion: false` 可关闭这次额外唤醒。
后台完成事件不会解除无关的等待或审批。

混部升级时，先让 Brain、执行传输和 Hands Worker 全部运行支持后台请求的版本，
再启用该工具名单。恢复保证取决于执行器。外部副作用已发生但结果无法核实的情况下，
执行状态会保留为未确认。

## 恢复工具与等待

将外部工具注册为只有 Schema 的原生工具，并将工具名映射到 Runtime 注册的 Executor。
原生权限检查通过后才提交工具意图。原生恢复点与意图一起保存；
外部结果接收后唤醒原 Turn，应用确认与包含该结果的原生恢复点一起提交。

模型在同一步请求多个工具时，获批的 Hands 调用各自保留独立的执行 ID，可以按任意顺序完成。
整组结果结清后，下一次推理按模型发起调用的原始顺序接收结果，其中包括拒绝和失败。

用 `turn.getToolCall(callId)` 查询原生工具，用 `turn.getToolExecution(executionId)`
查询外部执行。已路由的工具支持两种 ID。查询返回已提交的状态和结果应用状态。
`DISPATCHED` 表示已记录派发尝试，`RUNNING` 表示已收到运行观察。接管后，原工具调用和
结果应用可以属于不同的 Run/Step。

派发开始后，查询还会返回已登记的 Executor 能力。对于消息驱动执行器，这些能力描述传输层
提供的控制。执行者无法核实结果时，状态仍可为 `UNKNOWN`。Hands 通过实时订阅发送展示用输出和进度。需要保留输出时，工具可在最终结果中返回制品引用。

`agentscope-extensions-durable-sandbox` 提供 `DirectSandboxExecutor`，
使用已存在且固定身份的 `HarnessSandbox` 连接。POSIX/Python 操作日志让 Agent
进程退出后仍能查询独立运行的命令。`agentscope-durable-worker` 提供独立执行账本
和 Worker，适合需要独立容量或隔离的场景。`DelegationExecutor` 使用同一边界实现可恢复的异步子 Agent。

无法核实的远程结果或取消状态保留为 `UNKNOWN`。普通本地工具保留原生恢复边界。
凭证、环境创建和保留策略由应用负责。

需要客户端提供决定或结果时，参阅[审批、外部输入与等待](/dev/zh/docs/durable/core/interactions)。

## 工具策略与结果 Hooks

使用 `AgentScopeAdapter.withToolHooks(new AgentScopeToolHooks(version, timeout, policies,
normalizers))` 配置有序的工具策略和结果规范化回调。可以运行同一固定 Agent 定义的宿主应
使用相同的 Hook 版本和配置。策略可以改写参数、拒绝调用或要求审批。Adapter 在审批或工具
执行前将决定和实际参数冻结在原生检查点中，原生权限依然生效。策略报错或超时会拒绝该调用。

结果回调在本地工具、Hands 及手动外部工具的结果进入模型上下文前处理内容。回执按执行身份与
原始结果摘要保存规范化内容，恢复时可沿用。Hands 执行账本继续保留原始结果。结果回调失败时
沿用 Runtime 的调用恢复策略。策略和结果回调应避免执行外部副作用。

需要向外部投递时，使用 Session 句柄、稳定的订阅 ID、事件过滤条件和持久 `RecordStore`
构造 `CommittedEventOutbox`。调用 `capture(limit)` 原子保存一页事件和游标，再由应用 Worker
调用 `deliver(receiver)`。投递失败后使用原事件 ID 重试，接收方可用该 ID 去重。投递超时应
小于配置的租期。若尚未保存的历史已被裁剪，采集会报告游标过期，由应用决定如何重新同步。
通过 HTTP 投递时，可将 Runtime 模块中的 `DurableWebhookPublisher` 传给 `deliver`。
它只发送事件 ID、类型、资源 ID、序号、游标和提交时间，并添加 Standard Webhooks
请求头和 HMAC-SHA256 签名。接收方可通过授权 API 取资源当前状态，或从上次已应用
游标继续补读历史。先验证签名和时间，再用重试时保持稳定的 `webhook-id` 去重。
[Standard Webhooks 验签](https://www.standardwebhooks.com/verify)
