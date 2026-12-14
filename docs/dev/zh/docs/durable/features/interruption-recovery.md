---
title: "中断与恢复"
description: "了解各执行阶段的恢复位置、介入条件和不同部署下的调度方式。"
en_link: /dev/en/docs/durable/features/interruption-recovery
---

Agent 实例中途退出后，Durable 会保留原来的 `turnId`。等原租约释放或到期，连接同一持久后端的兼容实例就能[自动接管就绪的 Turn](#不同部署如何触发恢复)。使用 `AgentScopeAdapter` 时，接手实例根据执行日志和[检查点](/dev/zh/docs/durable/internals/checkpoints)恢复上下文。再次调用 Agent 时会创建新的 Run，之前已提交的结果仍然有效。

**客户端重连时恢复的是进度视图，应用实例接管时恢复的是任务执行。** 客户端可以用保存的[事件游标](/dev/zh/docs/durable/features/session-events)补读进展。应用副本各自内嵌 `DurableRuntime`，通过共享后端协调执行权。用户离线期间，其他副本也能接手就绪的任务。

![客户端按游标续读事件。实例 A 退出后，实例 B 取得新租约，从共享后端恢复原 Turn，并按原标识查询外部作业。](/imgs/durable-deployment/instance-takeover-zh.svg)

**从哪里继续，取决于中断前保存了什么。** 下表以 AgentScope 为例。Spring AI 可恢复到托管工具边界，Spring AI Alibaba 可恢复到图检查点。只包装客户端调用时，未提交的请求可能整次重发。详见[框架适配对照表](/dev/zh/docs/durable/index#框架适配)。

如果还在等审批、回调或工具结果，接手实例也要等原来的条件满足。

| 中断时的情况 | 框架自动处理 | 谁需要介入 |
| --- | --- | --- |
| 直连模型时实例退出 | 接管原 Turn，复用已保存的完整回复，或在允许重试时重新发起本轮推理 | 通常无需操作 |
| 工具命令已发出，结果未确认 | 按原调用查询执行状态，取回或补送结果 | 无法确认操作是否生效时，开发者或授权人员核实 |
| 等待人工审批或外部回调 | 保留原交互、等待条件和已收到的答复 | 审批人作出决定，或业务系统提交回调 |
| 用户主动暂停 | 保留进度和暂停期间收到的结果 | 用户选择继续后，应用调用 `turn.resume(...)` |
| 任务已完成，页面没有收到通知 | 保留终态和最终答复 | 客户端查询原 Turn 或重新订阅 |

想了解接手实例如何判断下一步，可分别查看[模型回复重放](/dev/zh/docs/durable/internals/model-recovery)、[工具执行与结果应用](/dev/zh/docs/durable/internals/tool-recovery)和[调度与故障接管](/dev/zh/docs/durable/internals/turn-scheduling)。

## 请求和模型推理

如果提交请求后连接就断了，应用可能不知道请求是否已受理。在同一 Thread 中用**原请求 ID 和相同输入**重试 `submit`。如果请求已受理，Durable 会返回原 Turn。换用新请求 ID 可能会创建第二个 Turn。如果已拿到 Turn ID，直接查询原任务。

直连模型时，恢复位置取决于这轮推理的完整结果是否已经保存。

| 中断位置 | 恢复后从哪里继续 |
| --- | --- |
| 请求已受理，尚未调用模型 | Runtime 调度排到队首的 Turn。Agent 读取原输入和上下文，发起本轮推理。 |
| 页面已显示部分文字，或实例收到了完整回复但尚未提交 | 如果允许重试，Agent 用本轮可还原的输入重新请求模型。已显示的文字只是预览，新回复可能不同，也可能产生新的[模型调用费用](/dev/zh/docs/durable/features/quotas-and-usage)。 |
| 完整回复已保存，尚未处理其中的工具调用 | Agent 读取这份回复，从权限检查、工具处理或答复收尾处继续，无需再次生成这份回复。 |

<Accordion title="独立 ModelWorker 如何恢复模型请求？">

使用 `withModelExecutions` 时，Runtime 先保存恢复位置和模型请求。`ModelWorker` 按路由领取请求并调用模型服务。Worker 定期扫描自己的待执行记录，也会响应唤醒通知。它与 Turn 调度器分别管理模型请求和 Agent 任务。

- **尚未记录调用开始。** 原 Worker 的租约到期后，其他 Worker 可以领取同一请求。
- **已记录调用开始，完整结果尚未提交。** 如果 Worker 此时失去租约，接手方将模型执行标记为 `UNKNOWN`，不会自动重发。默认策略按不可重试错误处理。开发者应核对供应商记录和 Turn 终态，再决定是否发起新任务。
- **已提交完整结果。** Worker 一起提交结果引用、执行终态和原 Thread 的就绪条件。接手的 Agent 读取完整结果，继续处理这份回复。实时预览丢失不影响已保存的结果。

明确可重试的供应商错误仍可按恢复策略在原 Turn 内发起新的模型调用。可用 `withModelExecutions(executions, route, timeout)` 设置等待结果的期限。

下面的本地示例使用同一份 SQLite 存储和已有的 `model`，让 Worker 与 Runtime 匹配同一路由 `reasoning`。

```java
var records = JdbcRecordStore.sqlite(Path.of("./durable.db"));
var objects = new RecordObjectStore(records);
var wakeups = Wakeups.local();
var backend = new TransactionalSessionBackend(records, objects).withWakeups(wakeups);
var executions = new TransactionalModelExecutionStore(
        records, new ObjectModelOutputStore(objects), wakeups);
var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder()
                .name("assistant")
                .workspace(Path.of("workspace").toAbsolutePath())
                .model(model), List.of())
        .withModelExecutions(executions, "reasoning");
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "definition-v1", adapter).build();
var worker = new ModelWorker(executions, "reasoning", ModelExecutor.using(name -> model));
worker.start();
runtime.start();
```

应用退出时关闭 Runtime、Worker 和存储。分开部署时，两端需要共享事务数据库，并能按原引用读取完整结果。若配置 `ModelWorker.Previews`，由宿主决定允许展示的内容。

</Accordion>

## 工具执行与结果返回

**工具没有回执时，先确认原操作是否已经生效。** 例如，工具在外部系统创建了工单，随后进程在保存工单号前退出。此时重新创建可能产生两张工单。若服务能按原执行 ID 查到工单，就可以直接取回工单号。

`callId` 标识 Agent 发起的工具调用。交给外部执行器的操作还有 `executionId`。重连、查询和补送结果都沿用原标识。

| 中断位置 | 框架如何继续 | 需要介入的情况 |
| --- | --- | --- |
| 工具请求已保存，尚未派发 | 从原调用继续权限检查或派发。已保存的审批决定可以复用。 | 审批尚未作答时，等待授权用户处理。 |
| 命令已发出，是否执行不明 | 若执行器支持查询，框架按原执行 ID 或作业号跟踪作业、取回结果。只有执行器保证启动操作幂等时，框架才可能按原标识重试启动。 | 状态仍不明时，开发者或授权人员需核实原操作，避免重复执行。 |
| 执行方已保存结果，Runtime 尚未收到 | 执行方补送原结果，或由 Runtime 通过执行器查询。 | 回传通道中断时恢复连接，保留原作业和执行记录。 |
| Runtime 已保存结果，Agent 尚未使用 | 本轮所需结果到齐后，Agent 将已保存的结果加入上下文。并行调用中已完成的工具无需重跑。 | 若仍在等待，检查其他工具或审批。 |
| 结果已进入上下文，下一轮推理中断 | 从包含工具结果的检查点继续，按模型推理的恢复规则处理新一轮请求。 | 通常无需操作。 |

可用 `turn.getToolCall(callId)` 或 `turn.getToolExecution(executionId)` 区分**工具已完成**和**结果已应用**。例如，`status()` 为 `SUCCEEDED` 且 `applied()` 为 `false` 表示已有成功结果，Agent 还没把它写入自己的上下文。

进程内工具能恢复到哪里，取决于开发者如何[定义工具](/dev/zh/docs/durable/features/tool-execution)。

- **普通原生工具。** 进程退出会丢失函数内存中的进度。已派发但缺少结果时，默认策略 `NEVER` 禁止自动重放。开发者可以为可安全重复的操作声明 `SAFE`。
- **分阶段工具。** 框架从已提交的 `phase` 和工具自己的检查点继续。提交前中断可能再次进入同一阶段，开发者需要保证该阶段的外部操作可安全重试，或能按原标识查证。

<Accordion title="如何核实 UNKNOWN 或缺少结果的工具调用？">

`UNKNOWN` 表示执行结果尚未确认。申请取消也不能证明原操作已经停止。开发者应按原标识查询外部系统，保留可核验的证据，并在宿主中校验操作权限。

**外部工具由 Hands 执行时**，授权宿主通过 `ExecutionStore.reconciliation(request, requestId)` 检查核实回执。若没有回执，调用 `claim(request, owner, lease)` 认领原执行，取得执行权后用 `reconcile(work, command)` 提交 `ExecutionReconciliation(requestId, verifiedTerminalResult, evidenceRef)`。该接口只处理 `UNKNOWN`，将审计回执和待回传结果一起保存，沿原通道交付。它不会自动开放为 HTTP、MQ 或模型工具接口。

**原生工具在 Agent 进程内执行时**，可配置只读证据查询。若仍无法确认，Turn 会等待 `NATIVE_TOOL_RECONCILIATION`。授权宿主需要核实所有待确认的调用。下面假设只有一项调用，且证据已确认它成功。

```java
var result = ToolResultBlock.text(verifiedOutput)
        .withIdAndName(callId, toolName)
        .withState(ToolResultState.SUCCESS);
new NativeToolReconciliation(requestId, evidenceRef, List.of(result))
        .submit(backend, threadKey, turnId);
```

提交重试沿用原请求 ID 和证据。接手实例校验并应用核实结果，随后继续原任务或完成取消处理。普通审批不能替代结果核实。

</Accordion>

## 人工审批、回调和子任务

等待期间，实例可以交还执行权。重启后，Runtime 保留原来的交互 ID、等待条件和期限。**已受理的答复由框架继续处理，尚未收到的决定仍由原来的责任方提供。**

### 在已授权的处理器中回答审批

当[权限规则](/dev/zh/docs/building-blocks/permission-system)要求确认时，应用展示原 Turn 上的待办，用户可以换设备批准或拒绝。应用先校验用户对该会话和操作的权限，再用所选的 `interactionId` 提交决定。`responseRequestId` 标识这一次答复，`approved` 是用户的选择。

```java
var pending = turn.pendingInteractions();
var approval = pending.stream()
        .filter(item -> item.id().equals(interactionId) && !item.automatic()
                && "confirmation".equals(item.kind()))
        .findFirst().orElseThrow();
turn.respond(responseRequestId, approval.id(), approved);
```

- **用户还没作答。** 原审批仍然有效。用户可以重新打开待办。实例重启或租约到期都不会自动批准工具调用。
- **答复已受理，Agent 还没应用决定。** 接手实例读取已保存的决定，继续或拒绝这次工具调用，无需再次询问。应用可以通过 `confirmation.applied` 事件确认决定已应用。
- **提交后回执丢失。** 直接用原 `responseRequestId`、`interactionId` 和相同决定重试 `respond`。此时交互可能已从待办中移除。

同一轮推理可能发起多个工具调用。用户批准其中一项后，可以用 `turn.progress().blockers()` 查看还需要处理哪些审批。

### 其他等待条件

| 等待事项 | 谁提供下一步 | 框架从哪里继续 |
| --- | --- | --- |
| 客户端执行工具 | 应用调用 `turn.respondTool(requestId, interactionId, result)` 提交包含内容和错误标记的 `ToolResponse`。 | 将结果交给原交互。自动执行的工具由执行器回传。 |
| 外部回调或截止时间 | 业务服务核实回调后调用 `turn.signal(requestId, "x.receipt.R42", payload)`。若已设置期限，到期由调度器唤醒。 | 对于 `DurableTool.await`，从登记的下一阶段继续。若匹配信号与到期条件同时可见，优先使用信号。到期且没有匹配信号时，`ctx.timedOut()` 为真。 |
| 子任务 | 子任务完成后，框架按已保存的父子关系交付结果。需要审批时，在相应子 Turn 上作答。 | 父任务继续等待同一个子 Turn。独立 [Job](/dev/zh/docs/durable/applications/super-agent#独立运行的-job) 的等待超时后，作业仍可运行，可用 `get_job` 查询。 |

### 主动暂停和恢复

调用 `turn.pause(requestId)` 后，等状态变为 `PAUSED` 再向用户确认暂停。用户选择继续时，应用读取当前修订号，使用这次恢复操作的请求 ID 提交命令。

```java
import io.agentscope.durable.DurableTypes.TurnStatus;

var paused = turn.status();
if (paused.status() == TurnStatus.PAUSED) {
    turn.resume(resumeRequestId, paused.revision());
}
```

暂停期间已经派发的工具可能继续运行，审批答复和工具结果仍可保存。[恢复操作](/dev/zh/docs/durable/features/multi-client#turn-状态与可用操作)只解除暂停，未满足的条件仍然有效。**进程故障和正常等待都无需调用 `resume`。**

## 最终答复与恢复边界

- **答复已保存，Turn 还没结束。** 接手实例沿用原答复，完成剩余的工作区更新等收尾操作，再提交终态。
- **Turn 已结束，客户端漏收通知。** 用原 Turn ID 找到任务，通过 `turn.status().output()` 读取已保存的最终输出。SSE 客户端可以携带 `Last-Event-ID` [重新订阅](/dev/zh/docs/durable/features/session-events)。游标过期时，从同一范围的最新快照续读。
- **用户请求取消，工具仍在执行。** 框架尝试取消或查询已发出的操作，等工具确认停止或返回实际结果。结果无法确认时仍需核实。
- **调用失败。** 可重试的故障由 Runtime 自动退避并在原 Turn 内重试。遇到不可重试错误或重试次数用尽时，框架停止发起新的 Agent 调用，先处理已发出的工具。Turn 进入 `FAILED` 后，如需再次执行，应先排除故障，再提交新 Turn。

<Accordion title="如何配置重试次数和退避时间？">

默认策略允许额外重试 3 次，间隔依次为 1、2、4 秒。下例的第三个参数是单次退避上限 30 秒。模型客户端内部的请求重试和 Runtime 重新调用 Agent 分别计数。

```java
import io.agentscope.durable.DurableTypes.RecoveryPolicy;

var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("agent", "v1", adapter)
        .recoveryPolicy(new RecoveryPolicy(3, 1000, 30_000))
        .build();
```

Runtime 默认对 I/O、超时及内部 `UNAVAILABLE`、`CONFLICT` 错误执行有限重试。AgentScope 适配器会区分模型服务的临时错误（如 429、503）与无效请求（如 400）。开发者可以通过 `retryableFailure` 调整分类，这项配置不授权重做结果不明的外部操作。

第一次记录调用失败时，Durable 将策略、失败次数和下一次重试时间保存在 Turn 中。重启、恢复暂停或发送信号都不会重置计数或跳过退避。可通过 `turn.status().recovery()` 和 `turn.recovery` 事件检查。若未完成的 Run 连续失去租约且没有取得进展，框架也会限制反复接管的次数。

</Accordion>

## 不同部署如何触发恢复

审批答复、工具结果或回调写入后端，或者等待期限、重试时间、租约到期时，Turn 都可能重新就绪。**Turn 调度器负责让执行实例发现就绪的任务，工具通道负责交付命令和结果。** 两者可以分别配置。客户端 SSE 负责展示进展，关闭它不影响调度。

假设用户已批准工具调用，答复已保存，原实例在应用决定前退出。单实例部署需要先重启应用。多实例部署中，其他兼容实例可以自动接手。

| Turn 调度方式 | 如何发现并领取就绪的 Turn | 事件遗漏或实例失联时 |
| --- | --- | --- |
| 定期扫描（无 MQ） | 调用 `runtime.start()` 后，执行实例定期扫描本地 SQLite 或共享数据库中的就绪记录。`pollInterval` 控制扫描间隔。收到会话变更提示时，Runtime 可以提前检查该会话。 | 提示丢失时，后续扫描仍可发现就绪任务。原实例仍持有租约时，等它释放或到期。 |
| RocketMQ 消息驱动 | 答复提交后，调度器根据就绪时间发布 Turn 派发消息。消费者收到消息后，到后端校验派发是否仍有效并领取租约。 | 认领前中断，未确认的消息可重新投递。认领后中断，由租约到期触发新的恢复派发。调度器用定时器处理已知期限，并扫描持久化的待派发记录补发遗漏。 |

两种方式下，接手实例都要先取得租约，再读取**同一份审批决定**。如果用户还没作答，扫描或消息重投都不会让工具越过审批。

启用 [`RocketMqTurnScheduler`](/dev/zh/docs/durable/deployment/sse-and-mq#配置-turn-调度) 后，Runtime 停止按 `pollInterval` 扫描就绪 Turn。调度器仍会检查到期和未确认的派发。仅用 RocketMQ 传输工具命令和结果时，Turn 可以继续使用默认扫描调度。

### 工具命令和结果如何补送

应用内可以直接执行本地工具或通过 Executor 查询远程作业。采用可选的 [Brain 与 Hands 分离部署](/dev/zh/docs/durable/deployment/brain-and-hands)时，Brain 推进 Turn，Hands 执行工具。两端通过 `executionId` 关联命令与结果。结果持久化后，满足等待条件的 Turn 由上面的调度机制唤醒。

- **SSE/HTTP。** Hands 通过私有 SSE 接收命令，持久受理后用 HTTP POST 确认，再用 POST 回传结果。连接中断后，未确认的命令可在投递租约到期后重投。Hands 从执行记录补送未获确认的结果。
- **RocketMQ。** 命令和结果分别经消息队列交付。发送确认尚未保存时，发送方可能补发。Broker 已确认接收后负责投递和重投。Hands 保存受理记录后确认消费，Brain 保存结果后确认消费。消息重复投递时，双方按原标识识别重复操作。

<Accordion title="查看 RocketMQ 部署中的恢复路径">

![RocketMQ 部署中，API 派发 Turn，Brain 领取任务并向 Hands 发送工具命令。Hands 回传结果，接手实例从持久存储恢复。](/imgs/durable-turn-recovery-zh.svg)

工具命令已被队列接收，只说明消息已交给 Broker。工具是否完成要看执行记录，结果是否已用于推理要看原调用的 `applied()`。详见 [Brain 与 Hands 分离部署](/dev/zh/docs/durable/deployment/brain-and-hands#rocketmq-部署)。

</Accordion>

## 排查任务为什么没有继续

用原来的 Session、Thread 和 Turn 标识读取进度。HTTP 客户端使用 `getTurnProgress`。查询本身不会启动 Agent。

```java
var turn = runtime.getSession(sessionKey).getThread(threadId).getTurn(turnId);
var progress = turn.progress();
System.out.println(progress.turn().status());
System.out.println(progress.blockers());
```

| 读到的阻塞原因 | 下一步 |
| --- | --- |
| `QUEUE_HEAD` | 用 `targetId()` 找到同一 Thread 中排在前面的 Turn，检查它在等什么。 |
| `APPROVAL`、`MANUAL_TOOL_RESULT` | 按原交互 ID 提交审批决定或客户端工具结果。 |
| `SIGNAL`、`JOB`、`MODEL_REPLY` | 检查回调、子任务或模型 Worker 的进度。若有期限，查看 `readyAt()`。 |
| `TOOL_DISPATCH`、`TOOL_EXECUTION` | 按执行 ID 查看派发、受理和结果回传进度。 |
| `TOOL_OUTCOME_UNCONFIRMED`、`NATIVE_TOOL_RECONCILIATION` | 按原执行 ID 或原生调用 ID 核实外部结果。 |
| `RETRY_BACKOFF`、`PAUSED` | 前者等待自动重试，后者由用户决定何时继续。 |

若没有阻塞项但任务一直未推进，先确认 Turn 未结束，再检查 `progress.leaseHeld()` 和 `turn.listRuns(null, 100)`。接手实例需要连接同一持久后端，加载匹配的 Agent 定义和状态版本，并有可用容量。用 `runtime.capabilities(definition)` 可以检查当前实例能否加载指定定义。原租约失效后，后端会拒绝旧实例提交的进度。详见[持久运行](/dev/zh/docs/durable/features/durable-execution)。

<Accordion title="哪些问题需要开发者或运维人员处理？">

- **没有可用实例。** 启动兼容的 Runtime，并按需恢复工具 Worker 或模型 Worker。本地单实例使用 SQLite 时，重启应用后需要重新打开原数据目录并调用 `runtime.start()`。跨机器部署需共享持久存储，例如 PostgreSQL。
- **存储或工作区不可用。** 恢复数据库、对象存储、工作区和工具绑定。原数据永久丢失时，可能无法恢复原任务。
- **队列积压或死信。** 检查消费者、发送确认和重试记录。进入死信队列的消息需要运维核实后按原身份补投。
- **进度与结果不一致。** 用 `turn.listSteps(runId, null, 100)` 和 `turn.taskGraph()` 检查执行记录。若配置了 Harness 验收，`progress.verifications()` 返回已保存的验收结论。Turn 执行成功与产物通过验收是两个独立的判断。

</Accordion>
