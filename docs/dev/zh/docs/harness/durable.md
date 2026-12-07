---
title: "Durable 持久执行"
description: "将持久 Turn、AgentScope 原生恢复与独立工具执行嵌入现有应用。"
en_link: /dev/en/docs/harness/durable
---

Durable 为已有 Agent 增加持久任务受理与恢复。Agent 保留自己的推理循环、
权限检查、ThreadJournal 和工作区。宿主重启后，可以从兼容的原生恢复点继续原 Turn。

生产部署中各环节由谁接管、用户何时需要重试，可查阅[带工具调用的 Turn 如何从故障中恢复](/dev/zh/docs/harness/durable-recovery)。

当前接口处于源码开发阶段，尚未发布制品。使用以下坐标前，请构建同一版本的源码。

从单 JVM 示例到多副本服务的组件和通信方式见[部署架构](/dev/zh/docs/harness/durable-deployment)。

## 选择任务边界

当任务需要跨越 HTTP 请求、观察连接或执行进程的生命周期时，使用 Durable。
如果调用方自行管理执行和状态持久化，仍可直接调用 `ReActAgent` 或 `HarnessAgent`。

| 资源 | 用途 |
| --- | --- |
| Session | 一次业务会话及其 Thread 目录、公共事件时间线 |
| Thread | 一个 Agent 的持续上下文、固定定义和有序任务队列 |
| Turn | 一次提交的任务；应用保存、观察和控制的对象 |
| Run / Step | 排查一次真实调用及其中的推理、工具处理过程 |

恢复保留 Session、Thread 和 Turn 身份。替换宿主发起调用时创建新的 Run 和 Step，
不会新建用户任务。普通应用使用 Session 的主 Thread 即可；需要独立上下文或持久子 Agent
时再创建其他 Thread，不要为每次重试或重连创建 Thread。

## Java 模块与部署边界

库 JAR 位于 `durable-runtime`、`durable-worker` 和 `durable-adapters`。adapter 聚合模块包含
AgentScope Harness adapter、Claude Managed Agents 事件 adapter 与 AG-UI 事件 adapter；
`agentscope-examples/durable` 是独立示例聚合模块。库由宿主打包，引入依赖不会自动启动服务。
AgentScope adapter 依赖 runtime、Core 和 Harness；
worker 仅依赖 runtime（以上不含测试依赖）。不再有独立的 codec 制品。

- `agentscope-durable-runtime` 独立于 Spring 实现 Durable 协议。提供 HTTP 服务的 Spring Boot 宿主可选用 MVC 或 WebFlux starter，挂载公共 Agent API 或 Hands 私有通道。Brain 使用 `AgentScopeAdapter` 驱动原生 Agent，`DurableRuntime` 管理 Turn 调度与恢复。
- 只处理 checkpoint 的后端使用 `agentscope-durable-adapter-harness-agentscope` 中的
  `io.agentscope.durable.codec.agentscope.AgentScopeCheckpoints` 和
  `AgentScopeCheckpointCodec.STATE_VERSION`。这些 codec 操作不构造或启动 Agent，
  但引入制品会带入 Harness 依赖。codec 准备并校验原生 baseline，
  `SessionBackend` 负责事务安装及目标空闲/位置检查。
- `agentscope-durable-runtime` 的 `QueuedExecutor` 部署在 Brain 或 Backend 服务中，
  持久化命令并将收到的结果交给 Backend。
  `WorkerRuntime` 配合 `ExecutionStore` 部署在 Hands，管理工具执行、恢复、取消和输出。
  `BatchExecutor` 组合子工具执行。引入 worker JAR 不等于启动 Hands。
- 本地宿主可将这些对象放在同一 JVM。独立部署可使用内置 HTTP 通道，也可选用
  RocketMQ 扩展，在两端分别装配 `RocketMqRemoteExecutor` 和 `RocketMqWorker`。

## 嵌入宿主

使用与 Core/Harness 同版本的
`io.agentscope:agentscope-durable-adapter-harness-agentscope` 和
`io.agentscope:agentscope-extensions-durable-jdbc`。
SQLite 是默认本地持久后端；PostgreSQL 为多个兼容宿主提供共享存储。
两种方式都不要求部署 Worker 或消息队列。

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.util.Map;

var backend = LocalBackend.open(Path.of("./durable"));
var adapter = AgentScopeAdapter.forReAct(binding ->
        ReActAgent.builder().name("assistant").model(model), Map.of());
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "definition-v1", adapter).build();
var session = new SessionKey("application", "conversation-1");
runtime.createSession(session, "assistant");
var receipt = runtime.getSession(session).submit("request-1", "Describe this workspace");
runtime.start();
```

应用使用已有配置提供 `model`。在宿主生命周期内保持 Runtime 运行，关闭宿主时调用
`close()`。相同请求 ID 与输入再次提交时返回原 Turn；改变输入会发生冲突。
通过 `receipt.status()` 查询状态。

使用 `AgentScopeAdapter.forHarness` 提供返回全新 `HarnessAgent.Builder` 的工厂，并配置工作区。
两种工厂都返回 Builder；adapter 注入本次调用的 Thread Journal 后构建 Agent。
公开 Binding 只提供定义、运行时上下文和 Durable workspace。Runtime 持有 Durable 租约和任务调度；
ThreadJournal 负责 Agent 原生历史，Durable 调度仍由 Durable Runtime 负责。
namespace 映射为 `RuntimeContext.userId`，身份限定在每次调用内。

Harness 从 Durable 工作区构建上下文时，每个 Turn 读取一个已提交的资源版本。
原生 checkpoint 保存这个版本，接管的 Brain 可据此恢复同一份上下文。
工作区读取使用快照，写入保留受租约保护的幂等回执。 当认领已固定工作区版本时，adapter
将原生启动日志合入首次模型或工具的持久化边界。如果初始化改写了提示词所需的工作区，
使用新版本前先记录 checkpoint。

通过 `forHarness` 接入时，异步输入发送给 Durable Thread。外部工具和后台委派通过
Durable 执行器声明，父 Thread 接管后仍可接收结果。适配器不启动 Harness 本地文件收件箱
和本地后台工具注册表。独立运行的 Harness 仍可使用本地收件箱和后台工具。

若模型实现 `Model.observesProviderAttempts()`，Durable 会在订阅供应商请求前
将 checkpoint、请求意图和首次 attempt 一起提交。后续每次重试在发请求前
各自记录一个新 attempt。实现此能力的模型必须使用调用范围内的请求观察器，
并将供应商 I/O 延迟到订阅阶段。

### 在后台执行 Durable 工具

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

### 通过 Durable Worker 执行模型推理

通过 `withModelExecutions` 将 ReAct 或 Harness Agent 的推理交给 `ModelWorker`。
Brain 先提交恢复位置和模型请求意图。Worker 按路由认领请求，在租约保护下启动 Provider，
并在内存中聚合分片。生成结束后，Worker 保存完整结果，原子提交结果引用、终态和原 Thread 的就绪条件。
Brain 读取一次完整结果，从已保存的位置继续原生循环。同一 Thread 的后续 Turn 等当前 Turn 结束后再执行。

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

## 重连与控制任务

### 重新打开原任务

将 `SessionKey`、Thread ID 和 Turn ID 保存到应用的任务记录中。刷新页面或应用重启后，
用这些身份查询原任务。以下 `runtime` 已连接原 Backend 或公共 HTTP 端点：

```java
var conversation = runtime.getSession(new SessionKey("application", "conversation-1"));
var thread = conversation.getThread("main");
var turn = thread.getTurn(savedTurnId);
var current = turn.status();
var history = thread.history(null, 100);
```

查询不会启动执行；推进未完成任务需要兼容的 Brain Runtime 正在运行。
重新建立[观察订阅](#独立观察任务)可以获取快照与后续事件。等待超时或流断开不会取消 Turn。

如果提交响应丢失，尚未保存 Turn ID，使用原 requestId 和原输入重试。
requestId 在 Thread 内去重。同一个 ID 改变该 Thread 的操作或输入会产生冲突。
新动作使用新 ID，其他 Thread 上的动作也遵守此规则。

### 排队跟进任务或修改当前任务

以故障调查为例，将后续总结提交为新 Turn，用 `steer` 向正在执行的调查补充约束：

```java
var investigation = conversation.submit("investigate-1", "调查导出超时的原因");
var summary = conversation.submit("summary-1", "总结调查结果");
investigation.steer("constraint-1", "重点检查数据库访问，不要修改 API");
```

总结在主 Thread 中排在调查之后。队首 Turn 处于 WAITING 或 PAUSED 时也会阻挡后续任务。
`steer` 和 `inject` 在安全边界向原 Turn 加入输入，不会在模型输出一半时强行打断，
也不会撤销已发出的工具调用。`withdraw` 只能撤回尚未应用的输入。
控制与任务完成发生竞争时，应重新读取 Turn，不能假定控制已生效。

编辑或转换尚未开始的排队输入时，传入客户端读取到的输入版本。

```java
var thread = conversation.mainThread();
var edit = thread.editQueuedInput(
        "edit-summary-1", summary.turnId(), summary.status().inputRevision(),
        Input.text("只总结数据库调查中的发现"));
thread.convertQueuedToSteer(
        "redirect-summary-1", summary.turnId(), investigation.turnId(), edit.inputRevision());
```

编辑保留消息 ID 和历史位置。转换后，来源 Turn 进入 `CONVERTED`，目标 Turn 在模型上下文中
沿用原消息 ID。输入版本过期、来源已开始或目标已完成时返回冲突。响应不确定时，使用同一
操作 ID 和请求内容重试。

控制回执表示已受理；通过 `signal.applied` 或最终 Turn 状态确认后续处理。
排队中的任务可以立即取消；活动任务需要结清外部操作，受理取消不代表远端进程已经停止。

### 主动暂停和恢复

调用 `turn.pause("pause-1")` 后，观察到 PAUSED 才能向用户确认 Agent 已停止推进。
在之后的请求中，使用观察到的版本恢复：

```java
import io.agentscope.durable.DurableTypes.TurnStatus;

var paused = turn.status();
if (paused.status() == TurnStatus.PAUSED) {
    turn.resume("resume-1", paused.revision());
}
```

暂停不会取消已经派发的 Hands 操作；工具结果和交互答案仍可持久化。
恢复只解除显式暂停，不会绕过审批、运行中的工具或 UNKNOWN 结果。
终态 Turn 不能恢复；用户需要再次执行任务时，应提交新 Turn。

### 用另一个 Thread 执行独立工作

```java
var research = conversation.createThread("research", "assistant");
research.submit("research-1", "查找相关故障案例");
// 后续请求复用这个 Agent 的上下文。
conversation.getThread("research").submit("research-2", "比较这些案例的处理方案");
```

不同 Thread 可在宿主容量范围内并行运行，各自拥有历史、检查点和队列。
能在 Session 事件中观察其他 Thread，不代表其对话会自动进入当前 Agent 的上下文。
父 Agent 需要等待子任务结果时，使用 [Durable 子委派](#durable-子委派)。
共享文件、凭据和 Sandbox 需要显式配置与授权；Thread 隔离不会将共享资源写入串行化。
任务结清后再关闭 Thread 或 Session；存在未完成任务时，关闭操作会被拒绝，不会隐式取消任务。

## 统一用户 API

`DurableRuntime` 是线程安全的装配、生命周期和业务入口。会话和任务句柄只保存身份，任意业务实例
都能重新查找；权威状态在 Backend 中，查询不会启动 Agent。

| 对象 | 常用操作 |
| --- | --- |
| Runtime | `createSession(key, definition)`、`getSession(key)`、`listSessions(namespace, cursor, limit)`、`capabilities()` |
| Session | `submit/call` 与 `getTurn/listTurns/history` 默认操作主 Thread；`snapshot()` 聚合会话，`mainThread()`、`createThread(id, definition)`、`getThread(id)`、`listThreads(cursor, limit)` 用于显式 Thread |
| Thread | `submit(requestId, Input)`、`getTurn(turnId)`、`listTurns(cursor, limit)`、`history(cursor, limit)`、`view()`、`close()` |
| Turn | `status()`、`result()`、`await(timeout)`、`steer`、`inject`、`withdraw`、`cancel`、`pendingInteractions`、`respond`、`pause`、`resume` |
| Session / Thread / Turn | `listEvents(cursor, limit)`、`streamEvents(options)`、`subscribeEvents(options, listener)`；Thread 和 Turn 过滤使用所属 Thread 的序号 |
| Thread | `checkpoints(after, limit)`、`restore(position, expectedPosition, requestId)`、`fork(position, targetThreadKey, requestId)`、`forkSession(position, targetSessionKey, requestId)` |

从保留的已结束 checkpoint 分支到独立 Session 时，在源 Thread 上指定同一
namespace 内的新 Session key。

```java
var branch = conversation.mainThread().forkSession(
        checkpointPosition, new SessionKey("demo", "alternate"), "fork-alternate");
branch.submit("alternate-1", "探索另一种方案。");
```

新 Session、主 Thread 和恢复基线一起可见。主 Thread 继承源绑定和 checkpoint 中的
私有资源。响应丢失后，可用同一源 checkpoint、目标 key 和请求 ID 重试。
已由其他请求创建的目标会返回冲突。对已有 Session 中的 Thread 使用 `fork`。
外部文件和 Sandbox 生命周期遵循其配置的存储契约。

一个 DurableTurn 对应一次持久逻辑任务。原生 AgentRun 是一次进程内调用，与 Durable 的
RunView 使用同一个 runId；StepView 记录该 Run 内的步骤。恢复保留 turnId，创建新 Run/Step。
通过 `turn.listRuns(cursor, limit)`、`turn.getRun(runId)`、`turn.listSteps(runId, cursor, limit)`
和 `turn.getStep(runId, stepId)` 查询执行历史；这些查询不启动 Agent。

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
当前原生格式为 `agentscope-thread-journal-v2`；旧开发格式不自动转换。

Core/Harness 升级保留 AgentScope 2.0 的状态契约。缺少 `thread_id` 的状态映射到 `main`。
空的主 Thread 首次执行时，会从配置的 `AgentStateStore` 导入已有 `agent_state`，先提交
`migration/baseline` 再继续运行。命名 Thread 不会导入该状态。主 Thread 已提交状态会
镜像回同一个 `agent_state`，因此回滚后 2.0 runtime 可以读取最近一次已落稳的状态。
2.1.0-BETA1 的 `SessionLog` API 和存储格式不属于升级兼容契约。

Session 创建时原子创建主 Thread；每个 Thread 固定自己的 Agent 定义版本。
同 Thread 按持久化受理顺序执行；当前任务等待时，后续任务不能越过它。同 Session 的不同 Thread 可并行执行。
`turn.pause(requestId)` 先受理暂停意图，活动调用在安全边界从 PAUSING 进入 PAUSED。
暂停也会阻塞同 Thread 的后续任务；外部结果和交互答案可继续落库，但不自动推进。
原生日志通过 run/output、run/end 报告调用结果，任务终态只由 Durable 提交。
排队任务可立即取消。取消活动任务时，Brain 可以中断在途的直连 Executor 调用，
并依据执行器报告的实际结果结清。无法核实的工具效果保留为 `UNKNOWN`。

AgentScope adapter 会结清尚未开始的工具计划，并保留取消前已收到的结果。结果按配置
完成规范化后进入下一 Turn 的上下文。取消与完成由先提交的决定确定 Turn 终态。

```java
var handle = runtime.getSession(new SessionKey("application", "conversation-1"));
var turn = handle.submit("request-2", "继续研究");
var current = turn.status();
var history = handle.history(null, 100);
// 后续请求凭 SessionKey、threadId 和 turn.turnId() 获取原任务。
```

`submit` 返回持久 Turn 句柄。相同 requestId/输入重试返回原 Turn，内容不同返回 CONFLICT。
`steer/inject/respond/cancel/pause/resume/withdraw` 返回 CommandReceipt，表示命令已原子受理；
`signal.applied`、`interaction.resolved` 或 Turn 终态才表示后续处理结果。
`submit/steer/inject/respond` 同时写入公开用户消息，history 只读公开投影，
不需要私有原生日志；消息携带 requestId/inputKind，响应额外携带 interactionId。
事件清理不删除已投影的历史消息。

同一 Turn 可以产生多条 assistant 消息，不同推理轮次分别保留。消息的逻辑 ID 不随
Run/Step 更换而改变；重新调用模型时增加 attempt，重放已提交模型结果时用 revision
替换未完成文本，避免重连后重复拼接。`message.completed` 是权威持久事实；
`message.delta` 与 `tool.arguments.delta` 是由 middleware 处理后展示事实产生的尽力而为
`LiveEvent` 预览，携带本次执行内的顺序以过滤滞后分片。持久游标、history、snapshot 和重放
使用已提交的事实。模型私有推理
仍不公开。history 按首次公共 sequence 排序；直接读取 snapshot 的 messages 映射时也应
使用 sequence 排序。

工具调用统一保存在 snapshot 的 tools 投影中，按 Thread、Turn 和 callId 关联完整参数、
已提交的进度与结果。
本地工具与远程 Hands 共用调用视图，只有真实外部执行携带 executionId。工具执行完成、
结果接收和结果应用分别记录；恢复后仍展示真实工具输出，UNKNOWN 保留到结果被明确核实。

`session.call(requestId, input, timeout)` 是 submit + await，返回 CompletionStage。消费事件时应先
订阅或打开事件流，再调用 `submit`，以便接收快速完成的 Agent 的实时预览。
同一 requestId 可安全重试；重复观察原 Turn 不重复提交。超时错误包含 Thread/Turn 身份。
即使状态读取或上一次等待的超时回调仍在进行，另一次等待也可以按截止时间结束。
关闭订阅、取消 Future 或关闭 Runtime 都不会取消持久任务，只有显式 cancel 才会发起取消。
这些短操作可能访问数据库/网络，Web 宿主须在非事件循环线程调用。

## 独立业务 API 与 HTTP

API-only Runtime 只需访问后端，创建新会话时注册定义元数据或 definitionResolver，
无需本地模型、Agent 工厂或 Executor。已有会话的查询不要求重新注册定义。

```java
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpointCodec;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpoints;

var api = DurableRuntime.builder().backend(backend)
        .definition("assistant", "definition-v1", AgentScopeCheckpointCodec.STATE_VERSION)
        .checkpoints("assistant", AgentScopeCheckpoints::restore)
        .build();
// API-only：不调用 start；这个 Runtime 不认领任务。
```

checkpoint 恢复使用 `agentscope-durable-adapter-harness-agentscope` 内的 codec，不构造 Agent，
但制品仍依赖 Harness。原生状态在内部校验和复制，恢复目标必须空闲且位置匹配；
fork 指向同 namespace 下的其他 Thread，并继承源定义版本；目标 Session 必须已存在。
目标 Thread 的恢复事件进入目标 Session 的时间线；继承的原生对话历史属于私有恢复状态，不伪造历史公开事件。

在提供 HTTP 服务的 Spring Boot 应用中选择一个 Durable starter。Servlet 应用引入
`io.agentscope:agentscope-durable-webmvc-spring-boot-starter`，响应式应用引入
`io.agentscope:agentscope-durable-webflux-spring-boot-starter`。两者分别提供 `DurableWebMvc` 和
`DurableWebFlux` Bean，由应用按需注册路由。嵌入式 Runtime、纯 MQ Brain 和主动连接 Brain 的 Hands 都无需引入这两个 starter。宿主通过
authorizer 校验可信身份、namespace 和 Session，fork 分别授权源与目标。公开路由只接受
用户操作，拒绝 claim、commit 和原生状态访问等内部操作。

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.http.DurableHttpApi.Authorizer;
import io.agentscope.extensions.durable.webflux.DurableWebFlux;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

@Bean
RouterFunction<ServerResponse> durableRoutes(
        DurableWebFlux web, DurableRuntime api, Authorizer<ServerRequest> authorizer) {
    return web.publicApi("/api", "/events", api, authorizer);
}
```

监听地址、端口和 HTTP 服务的生命周期由 Spring Boot 管理。
WebFlux 异步等待 SSE 事件，阻塞式 Backend 调用交给有界 I/O 调度器。MVC 在 Servlet 异步任务上写出 SSE。两者共用 Durable 事件帧和断线重连游标。MVC starter 默认用独立线程池处理最多 64 条并发流，宿主可提供名为 `durableMvcStreamExecutor` 的 `AsyncTaskExecutor` 调整上限。嵌入式 Java 应用可直接调用 Runtime。

```java
import io.agentscope.durable.http.DurableHttp;
import java.net.URI;

var web = DurableRuntime.builder()
        .transport(new DurableHttp(URI.create("http://127.0.0.1:8080/api")))
        .build();
var sameSession = web.getSession(new SessionKey("application", "conversation-1"));
```

本地 Backend 与公共 transport 二选一。`HttpSessionBackend` 是受信任执行宿主使用的
完整内部 Backend 适配，不应作为公网用户操作面。无执行配置的 Runtime 调用 start 会报错。
Brain 另行装配 Harness/Executor 并 start，持续扫描、认领和恢复；MQ 提示可以降低延迟，
提示缺失仍靠持久状态扫描推进。关闭 API 或 SSE 不影响其他 Brain。

## Java 协议与后端选择

公共 Java 契约定义在 `DurableTypes`、`DurableMessages` 和 `DurableProtocol` 中。
Backend/Executor 的 HTTP 调用使用 Runtime JAR 内同一套带版本 JSON Schema 校验，
无效请求在执行前拒绝。损坏的成功响应仍视为结果不确定，使用原请求或提交回执恢复。

私有 Frame 携带检查点元数据：Harness、定义/状态版本、独立字符串位置和规范化摘要。
适配器在原生恢复前校验绑定；公共快照和事件不包含该状态。
已经提交的原生检查点不能通过 null 丢弃。

| 实现 | 持久性与用途 |
| --- | --- |
| `LocalBackend.open(directory)` | 本地持久存储，供同机兼容进程使用 |
| `PostgresBackend.builder().dataSource(dataSource).build()` | 兼容宿主共享 PostgreSQL，应用需引入 optional PostgreSQL 驱动 |
| `HttpSessionBackend(endpoint)` | 远程访问同一后端语义，能力来自服务端 |
| `TransactionalSessionBackend(recordStore)` | 通过 RecordStore 接入自定义原子存储，显式声明持久性与共享范围 |

`runtime.executionCapabilities()` 返回后端保证、Harness 恢复/事件边界及 Executor 查询/取消/输出能力。
动态解析器列在 `resolvedHarnesses`；使用 `runtime.capabilities(definition)` 查询冻结定义的能力，
不会认领任务或调用模型。静态宿主按定义/状态版本索引扫描，其他版本的积压不会阻挡当前任务。
AgentScope 声明原生 TOOL_BOUNDARY 恢复和 DELTA 交付。
它不重放任意 Java 调用栈，也不保证无法查询的本地副作用恰好一次。

可提交字符串，或使用通用 Java 类型构造结构化内容：

```java
import io.agentscope.durable.DurableMessages;
import java.util.List;

var input = new DurableMessages.Input("1", List.of(
        new DurableMessages.Text("描述这张图片"),
        new DurableMessages.Image(
                new DurableMessages.Url("https://example.org/image.png", "image/png"))));
var receipt = runtime.getSession(session).submit("picture-1", input);
```

支持文本、图片、音频、视频及 URL/base64 媒体源。任意原生对象会被拒绝。
最终 Turn 输出使用公共 Message 格式，完成事件和快照保留结构化内容，排除原生推理。
一个 Turn 可以包含多条助手消息；同一消息的恢复版本替换临时文本，不会创建重复消息。
自定义事件使用 `x.<namespace>.<name>`；保留的生命周期、工具、消息和制品事件有载荷约束。

## 展示事件与协议 adapter

Durable 内部区分两类事件存储语义，对 SDK 用户提供一条强类型事件流：

| 交付类型 | 契约 | 常见用途 |
| --- | --- | --- |
| `PublicEvent` | 持久化、有序号、有游标、可重放 | 任务状态、完成消息、工具状态、审计与恢复 |
| 内部 `LiveEvent` | 尽力而为、只在连接期间交付、无游标和重放 | 文本、thinking 与工具参数预览 |

应用统一消费 sealed `SessionStreamEvent`：`Committed` 包装持久 `PublicEvent`，
`PreviewStarted` 表示预览开始，`EventDelta` 携带显式订阅的增量，`SnapshotReset` 用于游标
失效后的状态替换。只有 `Committed` 包含 Durable cursor。每条连接通过
`EventStreamOptions.deltas(...)` 显式启用消息、thinking 或工具参数预览，默认只交付持久事实。

```java
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;

var options = EventStreamOptions.builder()
        .after(savedCursor)
        .deltas(EventDeltaType.MESSAGE)
        .build();

try (var stream = session.streamEvents(options)) {
    stream.forEach(event -> render(event));
}
```

AgentScope Agent 可通过 `withThinking(new AgentScopeAdapter.ThinkingPolicy(true, false))`
启用 thinking 预览，客户端用 `EventDeltaType.THINKING` 订阅。`thinking.delta` 是实时展示帧，
没有持久游标。第二个策略开关控制完成后的公开消息是否包含聚合的 `thinking` 块。
两个开关默认关闭，可独立启用。公开展示策略不改变模型恢复所用的私有 Provider 上下文。

`listEvents(cursor, limit)` 永远只返回持久 `PublicEvent`。Durable 应用不需要消费
Core/Harness 的 `AgentEvent`、`JournalEvent` 或内部实时传输类型。

`agentscope-durable-adapter-claude` 将完成消息和显式订阅的实时消息增量映射为 Claude
Managed Agents 事件格式。为当前连接启用 `EventDeltaType.MESSAGE` 后，可将
`ClaudeEventStreamSink` 传给 `SessionEventStream.forEach`。使用已授权的 Session 句柄调用
`new ClaudeSessionEvents(session).sendMessage(requestId, event)`，可提交包含文本或 URL/base64
图片的 Claude `user.message`。用相同请求 ID 重试会沿用原受理结果。回执包含持久消息 ID，
受理时的 `processed_at` 为空。输入进入 AgentScope 原生检查点后，事件流交付含处理时间的同一消息。
审批时将投影的 `agent.tool_use` ID 作为 `tool_use_id`，
通过 `sendToolConfirmation(requestId, event)` 将 `allow` 或 `deny` 写回原 Thread 和 Turn。
应答应用后，事件流沿用回执 ID 并交付处理时间。使用 `sendToolResult` 发送
`user.custom_tool_result`，为手动工具提交文本、图片和可选的 `is_error`。
使用 `sendInterrupt` 提交 `user.interrupt`，有 `session_thread_id` 时只针对指定 Thread，
省略时选中所有打开 Thread 中已开始的 Turn。相同请求 ID 重试时沿用原目标。
Java 原生入口为 `session.cancelActiveTurns(requestId, threadId)`，全部目标结清后事件流交付处理时间。
使用 `listEvents(page, limit, types)` 按提交顺序读取 Claude 格式的历史。
返回的 `next_page` 延续首屏的历史水位和事件类型筛选条件。
`agentscope-durable-adapter-agui` 通过
`DurableAguiEventStreamSink` 将同一规范化事件流映射到现有 AG-UI 1.0 `AguiEvent` 类型。

### Claude 事件端点

在 JDK `HttpServer` 的 `/v1/sessions/` 挂载
`new ClaudeSessionEventHandler(runtime, recordStore, authorizer)`。授权回调将请求中的 Session
解析为调用者有权访问的命名空间。Handler 在 `managed-agents-2026-04-01` beta 下提供
`POST /v1/sessions/{id}/events`、`GET /v1/sessions/{id}/events` 和
`GET /v1/sessions/{id}/events/stream`。API 副本共享持久 `RecordStore`。
携带 `Idempotency-Key` 可重试发送批次。批次按传入顺序处理，若后续项失败，已受理项的回执
仍可用原键重试取得。

历史支持 `order=asc` 或 `order=desc`、`types[]` 及基于处理时间的 `created_at` 区间筛选。
当各打开的 Thread 停在手动工具应答上时，Session 以 `requires_action` 返回尚待应答的事件 ID。
新流从当前水位开始。断线后可将最后一条已提交 SSE 帧的 `id` 放在 `Last-Event-ID` 中续接。
使用 `event_deltas[]=agent.message` 启用消息预览。预览帧不分配续接 ID。
[Claude 事件流](https://platform.claude.com/docs/en/managed-agents/events-and-streaming)

### 分离部署的实时预览传输

默认 `LiveEvents.local()` 只连接同一个 Runtime 装配内的生产者与观察者。Brain/API 分离部署
而且需要实时预览时，两侧必须配置同一个共享 `LiveEvents` 传输。即使该传输缺失或丢事件，
Durable 执行、历史和最终结果仍保持正确。

可通过 `agentscope-extensions-redis` 的 `RedisLiveEvents` 使用 Redis Pub/Sub。Brain 和各 API
宿主通过 `DurableRuntime.builder().liveEvents(...)` 配置同一个应用专用频道。Brain 使用
`new RedisLiveEvents(channel, redisConnection.sync(), null)`，API 宿主使用
`new RedisLiveEvents(channel, null, redisPubSubConnection)`。为订阅分配专用连接，将频道访问
限制在受信任的应用角色。缓冲区满或单条消息超过 64 KiB 时丢弃预览。关闭时先停止 Runtime
和传输，再关闭应用持有的连接。

### 通过 PostgreSQL 推送已提交事件

无事件 Broker 的部署可以为 API 和 Brain 的 PostgreSQL backend 启用推送。同一部署
的所有写入和读取副本使用同一个 32 字节密钥，对通知载荷进行认证和加密。同数据库
里的不同部署也使用各自的密钥。

```java
var backend = PostgresBackend.builder()
        .dataSource(records)
        .sessionEventPush(listenerDataSource, deploymentKey)
        .build();
```

每个 API 实例使用一条直连或 Session 池化的 PostgreSQL 监听连接。Durable WebFlux 和
Claude 事件入口先订阅，再读初始游标，之后
在内存中按 Session 扇出已提交事件。Session 提交索引固定不同 Thread 写入的顺序，
按 Thread 过滤的连接继续使用原 Thread 游标。事件和提交水位在同一事务保存，
PostgreSQL 在提交后发送通知。

推送正常时，SSE 连接直接收到完整事件，无需查询事件历史。初始化历史、重连或出现
缺口才按持久游标补齐。每次提交都会单独发出水位，最后一条事件帧丢失时可立即触发
补齐。PostgreSQL 监听连接重连后会修复活跃 Session 的尾部。256 KiB 以内的消息拆成
有界的加密通知，更大的消息通过水位触发补读。专用监听连接还会检查数据库连接存活。

此模式适用于启用推送后创建的 Session。既有 Session 继续使用原轮询流。创建推送
Session 前应将所有写入副本接入相同配置。实时 delta 继续使用已配置的 `LiveEvents`
传输，仅用于预览。

## Hands Worker 与分布式执行

Hands 请求的 `call.origin` 保留最初产生工具调用的 Run/Step，重投、换实例和结果回传不会改变它。
`ToolExecution.appliedAt` 与公共工具视图的 `data.appliedAt` 则记录结果进入 Agent 状态的位置，
恢复后可以属于新的 Run/Step；该位置随 checkpoint 一起提交。调用结束后的宿主结清使用空位置，
不会额外创建 Run。视图的 `data.origin` 保留原始来源。
批量子工具和 Sandbox 路由继续携带父请求来源；AgentScope Hands 工具可从 RuntimeContext 的
`durable.origin` 取得 `RunStepRef`，`getRunId()` 对应原始 Brain Run。

Hands 是可嵌入的独立组件，不要求每个应用部署一个工具服务：

`WorkerRuntime` 负责 Hands 的调度、恢复和生命周期，本身不再实现 `Executor`。Brain 与
Hands 同 JVM 部署时，把借入的 `worker.localExecutor()` 注册到 `DurableRuntime`；该端点把
执行协议调用委托给其所属的 WorkerRuntime。
默认本地装配直接接收 Hands 的 `RecordStore`，并在内部创建事务执行账本：

```java
var worker = WorkerRuntime.builder()
        .recordStore(handsRecords)
        .executor("hands", toolExecutor)
        .build();
```

只有自定义 Hands 账本时才使用 `executionStore(customStore)`。Brain 继续接收
`SessionBackend`，底层 JDBC RecordStore 不负责创建该领域对象。

| 部署方式 | 接线与存储 |
| --- | --- |
| 最简本地 | 直接注册 Executor，不启用 Worker 或 MQ |
| 同 JVM Worker | 注册 `worker.localExecutor()`，WorkerRuntime 的执行账本可使用 SQLite |
| HTTP Sidecar / 独立服务 | HttpExecutor → `DurableWebFlux.executor(...)` → `worker.localExecutor()` |
| 独立 MQ Worker | RocketMqRemoteExecutor → 命令队列 → RocketMqWorker → 执行更新队列 |
| Worker 主动连接 HTTP | SseHandsExecutor → 持久命令 → SseHandsWorker → HTTP 结果 |

### Worker 主动连接的 SSE

`agentscope-durable-runtime` 提供 `SseHandsExecutor`，`agentscope-durable-worker` 自带 `SseHandsWorker`。
Worker 建立一条出站命令流，
可以并发执行多个 Session 的工具。Brain 与 Hands 池各自持久化账本，同一侧的多个副本
共享该侧 PostgreSQL 记录。Brain 直接使用数据库发现 Turn，装配时省略
`RocketMqTurnScheduler`。

将 `new SseHandsExecutor()` 注册为 Brain 的 `hands` Executor。在 Brain 或共享其
SessionBackend 的内部服务上挂载
`web.hands("/internal/hands/", remote, authorizer)`。启动 Brain Runtime 后，
它会派发已持久化的工作。配置 TLS，关闭代理响应缓冲，并给每个请求校验 Worker 池身份。
授权回调收到空 Session 时先检查池身份。受理回执和结果还会带目标 Session 调用该回调。

WebFlux 宿主通过 Reactor Netty 异步写出命令流，邮箱读取及回执、结果事务交给有界 I/O 调度器。公共 API 路由
与 Hands 私有路由可独立注册。Hands 进程直接使用 Worker 模块的出站客户端。

在 Hands 侧用 `SseHandsWorker.builder(baseUri, "hands", handsRecords, resolver)` 构建并
调用 `start()`。在 `baseUri` 末尾保留斜杠。通过 `transport(client, headers)` 传递凭据，
通过 `authorize` 验证每条命令，再受理到本地账本。`parallelism(start, recovery)`
分别限制工具启动和恢复并发。Worker 对每项执行调用 resolver，沙箱工具按 Session 解析
绑定，使每个 Session 有独立的沙箱和工作区。

Worker 在该路径下打开 `GET commands/stream`，持久受理后用 `POST receipts` 确认，
执行事件通过 `POST events` 回传。断线后，未获回执的命令可在投递租约到期后重投，
Hands 根据原执行 ID 去重。Hands 从持久账本补发事件，直到 Brain 确认。该私有流与
用户 Session 事件流独立。单条内联命令或执行事件的上限为 16 MiB。批次编码后超限时，
Brain 会将其拆成多条投递，单个工具命令必须能放进一条投递。事件回传失败后，Hands
会在账本中保留事件并安排重试，其他 Session 可以继续回传。

### RocketMQ 执行

Brain 将同一轮模型行动中获准派发、发往同一 Hands 路由的工具放在一条
RocketMQ 消息里。Hands 按各自的 `executionId` 登记全部子调用后才确认消息。
重投会补登记缺失项，复用已有的执行记录。取消、输出和结果继续按调用交付。
Brain 汇齐终态结果后，按模型原有的调用顺序交回结果。

MQ Worker 的 `authorize` 用于校验命令身份和作用域。宿主通过 RocketMqWorker 或
WorkerRuntime 的 `authorizeStart` 检查单项工具的当前业务权限。返回
`Optional.empty()` 允许开始；返回可对调用方展示的理由会持久记录该调用的 `DENIED`
结果，同批其他工具按各自的权限继续。授权服务异常沿用 Worker 重试策略。已开始的
操作继续按原执行身份查询和取消。

`worker.statistics(limit)` 区分可领取的新调用、持租调用、等待 Provider 的调用和退避项。
对比 `oldestReadyAgeMillis` 与结果发布积压年龄，可定位延迟发生在开始前还是结果提交后。
`truncated` 为 true 时，计数和年龄反映本次检查的子集。

所有 Worker 形态复用相同执行内核。进程内线程隔离不能代替进程或 Sandbox 隔离。
Brain 会话状态与 Hands 执行账本可以使用不同数据库；同一池的副本必须共享其账本，
不能使用每个容器独立的 SQLite 文件冒充跨主机共享存储。

引入同版本 `agentscope-extensions-durable-rocketmq`，在 Brain 侧装配：

```java
var executor = RocketMqRemoteExecutor.builder()
        .clientConfiguration(clientConfiguration)
        .build();
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "v1", adapter)
        .executor("hands", executor).build();
runtime.start();
```

AgentScopeAdapter 的工具绑定指向 `"hands"`。在独立 Hands 进程中装配：

```java
var worker = RocketMqWorker.builder()
        .executor("hands", toolExecutor).recordStore(handsRecords)
        .clientConfiguration(clientConfiguration)
        .authorize(command -> policy.check(command))
        .parallelism(4).build();
worker.start();
```

Brain 的传输账本与 ObjectStore 自动复用 SessionBackend 的本地存储，Runtime 负责绑定、
启动和关闭远程 Executor；用户不再重复传入 store、backend 或 route name。Worker 的执行
账本、工具 Executor 和授权策略由宿主提供。命令入库、Worker 受理和 Outbox 事件提交后按
execution 触发处理。每个 RocketMQ Hands 用本地有界 FIFO 发布事件。第一批待发事件与发布租约一起落盘，
事务提交后开始发送。Broker 确认后，Hands 在推进游标的事务中为同一执行预留下一批事件。
排队或发送时间较长时，健康的 Hands 会续租。发布者退出或投递失败后，共享索引负责恢复，
接收方按执行 ID 和事件序号去重。

`publicationSlots` 控制发送至游标确认的并发数，默认 32。`publicationQueueCapacity` 提供额外的本地等候容量，
默认 256 页。槽位和等候容量都用完时，生产者在开启事件写事务之前等待。
索引补漏默认每 2 秒运行。Brain 发送工具命令失败后按
`retryInterval` 安排重试，默认 2 秒。发送确认被记录后，后续投递由 MQ 负责。
Brain 的 `RocketMqRemoteExecutor.Builder.publicationLimit` 分别限制 EXECUTE 和 CANCEL 从发送到确认落盘的在途数，默认各 2,048。调用方先取得额度，再提交派发意图。确认回写独立于恢复扫描。Hands 的首次执行和恢复各有本地 FIFO，分别可等待 256 个已受理工具。槽位归还时，下一个工具立即尝试认领自己的执行记录。

Turn 派发在本地排队期间按需续订发布预留，发送队列满时向调用方施加背压。Brain 执行槽满时保留原 MQ 投递，等待期间续延消息不可见时间，持久认领后才确认。定向控制和子 Thread 结果通知各有发送额度，普通变更提示使用独立通道。

可分别配置 `RocketMqWorker` 的 `discoveryInterval`、`publicationRepairInterval`
和 `providerPollInterval`，控制账本发现、Outbox 补漏及 provider 重试间隔。
用户只需要装配两侧适配；命令待发送记录、结果去重、补发与消费回调由内部管理。
Runtime 和 Worker 会关闭根据 ClientConfiguration 创建的 MQ 客户端；存储、SessionBackend
和底层工具 Executor 仍由宿主持有。

在支持 LiteTopic 的 Broker 和独立 Cluster Proxy 上为 Turn 派发创建 NORMAL Topic，
为信号和工具链配置 LITE 父 Topic。默认 MQ namespace 是 `durable`。

| Topic | 消费组 | 类型或 LiteTopic 作用域 |
| --- | --- | --- |
| `durable-turn-ready` | `durable-turn-ready-runner` | NORMAL |
| `durable-turn-signal` | `durable-turn-signal` | Session + Thread |
| `durable-turn-owner` | `durable-turn-owner` | Brain 实例，显式订阅 |
| `durable-hands-commands` | `durable-hands-worker` | Session |
| `durable-hands-controls` | `durable-hands-worker-controls` | Session |
| `durable-hands-updates` | `durable-hands-brain` | Session + execution |

将 `durable` 替换为部署 namespace，将 `hands` 替换为执行 route。
Turn 派发 Topic 使用 `-a '+message.type=NORMAL'`，其消费组无需 LiteTopic 属性。
对每一组 LITE 父 Topic 和消费组执行以下配置。owner 组使用 `SUBSCRIPTION_MODE=EXPLICIT`，
其他组使用 `WILDCARD`。RocketMQ 5.5.1 的显式订阅组省略 `lite.sub.wildcard` 属性。

```sh
mqadmin updateTopic -n "$NAMESRV" -c "$CLUSTER" -t "$PARENT" -a '+message.type=LITE'
attributes="+lite.bind.topic=$PARENT,+lite.sub.model=Shared"
if [ "$SUBSCRIPTION_MODE" = WILDCARD ]; then
  attributes="$attributes,+lite.sub.wildcard=true"
fi
if [ "$SUBSCRIPTION_MODE" = WILDCARD ] && [ -n "${LITE_CLIENT_EVENT_LIMIT:-}" ]; then
  attributes="$attributes,+lite.sub.client.max.event.cnt=$LITE_CLIENT_EVENT_LIMIT"
fi
mqadmin updateSubGroup -n "$NAMESRV" -c "$CLUSTER" -g "$GROUP" -o true -m true \
  --attributes "$attributes"
```

在 Apache RocketMQ 5.5.1 中，Broker 为通配订阅组的每个消费者维护一个有界的就绪 LiteTopic 集合。
集合填满后，Broker 会安排新一轮分发。若大量 Session 的工具命令会同时就绪，可在创建 Hands 命令消费组时设置
`LITE_CLIENT_EVENT_LIMIT`，例如 `4096`。根据每个 Broker 上单个消费者遇到的突发量选值，并用
`client event set is full` 日志和从发送确认到首次 POP 的耗时验证效果。

每个 Worker 池使用独立命令路由及消费组；同池副本共用该组与执行账本。
Brain 结果消费者使用另一个组，同组副本必须共享 Brain 交付记录和 SessionBackend。
不同部署若使用不同数据库，应使用独立 namespace，避免互相消费无法识别的任务。
派生后的 Topic、消费组、ACL、TLS、凭证和消息保留期由应用部署管理；Worker 的 authorize
在账本访问前执行。
Cluster Proxy 保持 `enableProxyAutoRenew` 开启。Lite PushConsumer 接收消息时使用
Proxy 配置的消息不可见时长。

接入使用 [RocketMQ LiteTopic](https://rocketmq.apache.org/docs/domainModel/03litetopic/)。
Worker 持久受理后才确认命令。Brain 从 outbox 重试未确认的发送。Broker 确认发送后，
由 RocketMQ 投递和重投。重试耗尽时，从消费组的死信队列排查并按需补投。
取消先于执行到达会留下墓碑。
取消命令和 Hands 结果事件也会保留在各自的待发送索引，直至 Broker 确认。
Brain 持久去重并向 SessionBackend 提交后才确认结果事件。

执行消息使用 ExecutionMessages 和随 Runtime 打包的 JSON Schema，包含版本、请求摘要、
命令/事件 ID 和源序号。收件箱只应用连续前缀，重复消息幂等，乱序事件等待 Broker 送达缺失事件后再应用。
Hands 将终态结果和需要裁决的事件可靠地交给所属 Thread。工具输出和进度直接发给观察端。
在 `RocketMqWorker`、`SseHandsWorker` 或 `WorkerRuntime` 的 builder 上配置
`.liveEvents(publisher)`，并让 API Runtime 订阅同一通道。独立部署可使用同一频道的
`RedisLiveEvents`。原生 SSE 使用 `deltas=TOOL_OUTPUT,TOOL_PROGRESS` 订阅。
输出预览包含 Base64 字节范围，两种预览都没有 SSE 恢复 ID。慢客户端或断线期间可能错过预览。
使用最后提交的游标重连可以恢复决策和终态结果。Provider 可在启动调用期间通过 `Executor.Preview`
推送，或在非终态结果中携带展示用进度。需要交付完整日志的工具应保存产物，并在终态中返回引用。
Hands 保留接管所需的外部操作句柄，预览字节不写执行账本。预览缺失不会阻塞结果应用。
不承诺任意外部副作用 exactly-once，不可查询的未知结果保持 UNKNOWN。

信封上限为 1 MiB。Brain 自动使用 SessionBackend 的 ObjectStore，Worker 可通过
`objects(...)` 配置同一可访问的 ObjectStore，将大型信封转为对象引用；引用校验作用域和
摘要，不可访问或无效载荷不会被确认。

要启用 Turn 通道，创建 `RocketMqTurnScheduler` 并通过
`PostgresBackend.builder().notifications(scheduler)` 传入，也可以对本地后端调用
`backend.withWakeups(scheduler)`。执行 Runtime 启动消费，宿主在 Runtime 停止后关闭
scheduler。后端通过 `messageDrivenScheduling` 报告此装配。数据库保留 FIFO 顺序和调度代次。
提交方在事务成功后发布已到期的 dispatch，仅提供 API 的宿主也可以发布。消息携带生成时的
Turn 修订号和调度原因。派发消费者校验 Topic 和消息键，后端在领取事务中校验
具体 Turn 和代次。成功领取在同一个事务内固定日志水位和工作区版本，提交租约后加载 Frame。
AgentScope 适配器复用 Frame，按领取时取得的日志分支和水位读取不可变日志。在推理边界，
适配器一起读取当前控制状态和待应用的用户输入。普通终态提交保留当前 checkpoint，
提交事务会校验同时接收的新输入。Turn 租约续期会推迟恢复时间，保留对应的派发身份。Thread 信号提示读取已提交状态。
Brain 显式订阅自己的 owner LiteTopic。控制提示携带已提交序号、状态、修订号和租约代次。
Brain 忽略过期提示，续租时可以追回遗漏的控制变化。活动调用收到取消后可立即中断。
普通提示和持久派发使用独立的有界队列。持久索引负责在队列溢出、漏发或执行宿主故障后恢复派发。
Steer 在下一原生推理边界应用。排队 Model Worker 使用带 Tag 的消息传递调用身份、代次、
输出水位和终态标记，消费者通过持久模型输出记录追补遗漏。

使用数据库发现待运行任务时，`pollInterval` 配置查询间隔。收到 Session 提示时，只查询该 Session
的待运行工作。`releaseDelay` 控制未完成工作释放租约后的重新调度间隔。调度器为已知
期限设置本地定时器，到期时直接校验并预留该派发。持久索引记录到期租约和遗漏派发。
使用 `RocketMqTopology.turns(namespace).subscriptions()` 和
`RocketMqTopology.route(namespace, executor).subscriptions()` 读取运行时使用的
Topic 类型、消费组和订阅模式，再由部署工具创建资源。

创建调度器时传入 `RocketMqTurnScheduler.Options`，可以配置 Outbox 补漏间隔、
未确认发布的 dispatch 重试间隔、dispatch 容量和 signal 缓存。默认值分别为 2 秒、
5 秒和每个消费者 64 个槽位或 64 条消息。第五个参数 `receiveWait` 默认 1 秒，
需符合 Proxy 的长轮询限制。dispatch 的 `SimpleConsumer` 先预留可用容量，再按批拉取。在所有权
提交或存储确认认领结果之后确认消息。执行者在认领提交后加载认领时固定的恢复状态。
Broker 确认后，相应派发退出待发送索引。租约到期会有独立的恢复派发，
Outbox 按索引有界重试未确认的派发。Hands 可用
`RocketMqWorker.Builder.controlCacheSize` 独立设置控制通道缓存。

Brain 通过 `RocketMqRemoteExecutor.Builder.receiveBatchSize` 设置 Hands 结果消息缓存条数，
默认 128 条。`receiveCacheBytes` 单独控制缓存字节数，默认 32 MiB。
`consumptionThreads` 控制结果消费回调线程数，默认 32 个。并发回调数也受缓存条数约束。
每个 Hands Worker 默认允许 32 个命令回调同时执行，缓存上限为 256 条或 16 MiB，以先达到的为准，
并允许同时发布 32 批结果。

滚动发布时先将宿主摘流，Brain 调用 `runtime.drain(timeout)`，Hands 调用
`worker.drain(timeout)`，再关闭适配器和存储。排空会停止新受理。AgentScope adapter 在
进行中调用的下一个可恢复边界交还租约，Turn 仍可由替换 Brain 从保存的位置继续。已持久化的
重试时间继续生效。
Brain 排空时停止受理新 dispatch，继续续期正在处理的 Turn 租约，保留信号消费和 Outbox 发布。
Hands 还会等待待发送结果。
发布终止窗口需覆盖排空和 SDK 关闭时间。替换实例可在租约到期后接管剩余工作。

通过 `runtime.schedulingStatistics()` 导出 Turn 调度指标。扫描次数按发现来源分组，
取一段时间内的 `total` 增量即可计算扫描 QPS。`emptyRatio()` 以完成的扫描为分母，
排除失败的扫描。领取结果区分新领取、复用租约、队列为空、租约占用、等待外部事件、
未到期和陈旧投递。用同一采样区间内各结果的增量除以全部结果的增量，可计算对应比例。
领取异常单独计数。发现延迟使用存储时钟，统计调度意图到期可领取至取得新租约的毫秒数。
直方图按区间独立计数，最后一档记录超过最大上界的样本。引入该指标前已生成的
调度意图可能缺少时间戳，领取时没有延迟样本。

`activeDispatchDuplicates` 统计同一 Runtime 对正在执行或已排队的相同调度意图的去重次数。
`scheduler.statistics()` 提供 Turn Outbox 补漏扫描次数、已确认补发次数、被发送资格检查
拦下的次数和发送失败次数。计数在进程内累计，标签固定，不包含 Session 或 Turn ID。
尚未出现的来源或结果按零处理。


## SessionBackend 部署适配

应用选择一套完整 Backend，自定义集成才需要了解底层存储 SPI。

`LocalBackend.open(directory)` 创建 `directory/durable.db`，完成 SQLite 初始化和进程内
通知装配。重启时打开同一目录即可恢复原 Session，无需数据库服务或消息队列。

生产 PostgreSQL 接入已有 DataSource：

```java
import io.agentscope.extensions.durable.jdbc.PostgresBackend;

// 部署阶段使用有 DDL 权限的身份初始化，先于应用启动执行：
PostgresBackend.initializeSchema(dataSource);

// 常规启动检查已有表结构，默认不执行 DDL。
var backend = PostgresBackend.builder()
        .dataSource(dataSource)
        .notifications(rocketMqWakeups) // 可选，默认使用进程内提示。
        .build();
```

开发环境也可以在 builder 上显式设置 `initializeSchema(true)`。
数据库/schema 选择和连接池由 DataSource 管理。两种适配均返回 `SessionBackend`，
使用相同 Runtime、AgentScope 工厂和事件回调。切换部署适配不会自动迁移已有数据。

关闭时先关闭订阅和 Runtime，再关闭 Backend。使用 try-with-resources 时，
按 backend、Runtime、subscription 的顺序声明，资源会按相反顺序关闭。
Backend 关闭自己拥有的记录存储访问；PostgreSQL 不关闭传入的 DataSource 或通知传输。
所有使用者停止后，由宿主关闭 `RocketMqWakeups` 和对应 SDK 客户端。

## 扩展基础设施

| 扩展点 | 契约 |
| --- | --- |
| `SessionBackend` | 状态、命令、检查点/意图/结果原子提交、公共快照和事件重放 |
| `RecordStore` | 存储实现 SPI，提供原子 Session 记录及权威存储时间 |
| `Wakeups` | 可选 Session 变更提示，不替代已提交状态和事件重放 |

完整适配负责组合这些组件。高级集成仍可使用 `TransactionalSessionBackend(recordStore)`
和 `backend.withWakeups(transport)`，或为不同物理布局实现完整 `SessionBackend`。
更换存储时，必须保持检查点与意图、结果与恢复条件之间的原子关系。

所有写入口、Runtime 和 HTTP handler 都使用装配后的 Backend。
远程写入也需配置权威服务端；只给某个 HTTP 客户端配置通知，无法观察其他客户端的写入。
`wakeups()` 是本地装配能力，不是 HTTP 操作。

通知在提交成功后发布，通知或错误回调失败不改变已确认的写入。
轮询补偿提交后、发布前丢失的提示，以及被消费组交给其他宿主的提示。
唤醒回调只调度或唤醒工作。RocketMQ 在本机监听者均成功返回后 ACK；
失败允许重投，之前已经成功的监听者也可能再次收到提示。

组合方式参考
[durable-harness](https://github.com/vercel-labs/durable-harness/blob/badd648db763e7d9121917b5c35732cd334e01be/packages/harness-world/src/session-log.ts)
的存储/队列边界，Java 继续使用现有事务与重放契约。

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

通过 `turn.pendingInteractions()` 获取交互，再调用
`turn.respond(requestId, interactionId, response)`；审批 response 为 boolean，手动外部工具为 JSON。
框架原子校验 Turn、交互状态及响应类型，并拒绝代替自动 Hands 写入结果。
`turn.steer`/`inject` 在原生推理安全边界应用，`withdraw` 与应用原子竞争。
自定义适配器可提交 `WaitCondition(key, absoluteDeadlineMillis)`；零表示只等待信号。
观察到 PAUSED 后使用 `turn.resume(requestId, expectedRevision)`，修订号取自该暂停状态。
它只解除显式暂停；未完成的审批、工具和信号条件仍需满足，也不会重启终态任务。
通用扩展信号仅允许 `x.*` key，不能冒充框架内部控制。

### 工具策略与结果 Hooks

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

## 调用失败与自动恢复

需要宿主替换时，让兼容的 Brain 实例连接同一持久 Backend。原所有者租约到期后，
另一实例可以认领未完成的 Thread，从已提交状态继续。宿主必须能解析 Thread 固定的
Agent 定义和状态版本、工具绑定，并访问原工作区与外部操作。
PostgreSQL 可提供跨宿主共享存储，各容器独立的 SQLite 文件不能。
Fencing 拒绝过期所有者提交，定期扫描补偿丢失的唤醒通知，无需用户重新提交任务。
如果所有 Brain 都已停止，需要进程管理器重新启动实例。

调用失败由 Runtime 分类并交给 Backend 记录。默认对 I/O、超时及内部 UNAVAILABLE/CONFLICT
进行有界重试，未知程序错误不自动重试；AgentScope adapter 使用 Core 的模型错误分类，
429/5xx 和网络故障可重试，明确的客户端请求错误不可重试。模型自身的请求重试与这里的新 Run
恢复是两个层次，各自记录实际执行。

```java
import io.agentscope.durable.DurableTypes.RecoveryPolicy;

var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("agent", "v1", adapter)
        .recoveryPolicy(new RecoveryPolicy(3, 1000, 30000))
        .build();
```

上述也是默认策略：最多额外重试 3 次，指数退避从 1 秒开始，上限 30 秒。第一次失败时将策略、
累计失败次数和下一次可重试时间持久化到 Turn；更换 Runtime、修改宿主配置、暂停/继续或收到
新信号都不能重置计数或绕过退避。`turn.status().recovery()` 和 `turn.recovery` 事件提供恢复信息；
没有失败记录时 recovery 为 null。必要时通过 builder 的 `retryableFailure` 配置宿主错误分类，
该判断不能授权重做 UNKNOWN 操作。

重试不依赖用户连接或手工信号。不可重试或预算耗尽后停止新 Agent 调用，已发出的工具仍按原
executionId 查询或取消；UNKNOWN 保持 WAITING，效果结清后才 FAILED。`HarnessAdapter.settle` 统一失败与取消结清；
AgentScope 在同一提交中保存原生清理状态、确认结果应用和 Turn 终态，不启动新的 Run，
同 Thread 的后续任务可使用已清理的上下文。暂停仍优先，取消可
越过退避进入结清。宿主关闭、所有权失效和其他宿主可能提供的 INCOMPATIBLE 定义不消耗此失败
预算。Backend 无法提交失败记录时不能声称已持久化，原租约到期后由新宿主核实最后有效状态。

## 独立观察任务

普通应用直接使用 Runtime 管理的强类型事件订阅：

```java
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventProjection;
import io.agentscope.durable.SessionStreamEvent;

var projection = new EventProjection(session);
var subscription = runtime.getSession(session).subscribeEvents(
        EventStreamOptions.defaults(),
        event -> {
            if (event instanceof SessionStreamEvent.SnapshotReset reset) {
                projection.reset(reset.snapshot());
            } else if (event instanceof SessionStreamEvent.Committed committed) {
                projection.accept(committed.event());
            }
        });
// 无需编写轮询循环或配置观察线程。
// 连接存在期间保留订阅，观察者断开时调用 subscription.close()。
```

默认先重放保留的持久历史，再持续接收新事件。恢复消费进度时传入
`EventStreamOptions.builder().after(savedCursor).build()`，游标过期时交付 `SnapshotReset`。
首次建立投影时，使用 `EventStreamOptions.builder().fromSnapshot().build()` 先读取一致快照，再沿其游标继续。
需要渲染预览的连接可在同一个 options 中启用 delta。

创建和关闭 Session/Thread 会产生持久的 `session.created/closed`、`thread.created/closed`
事件。创建 Session 同时创建主 Thread；重复相同操作不重复追加生命周期事件。
`snapshot.projection.session` 和 `snapshot.projection.threads` 提供同一游标下的资源状态，
事件回放与直接查询一致，日志裁剪后仍可通过快照恢复。

按 Thread、Turn 或 Run 观察时，使用同一 `EventFilter` 读取事件和快照：

```java
import io.agentscope.durable.DurableTypes.EventFilter;

var filter = new EventFilter("main", turnId, runId);
var scopedProjection = new EventProjection(session, filter);
var scoped = runtime.getSession(session)
        .subscribeEvents(filter, EventStreamOptions.defaults(), event -> apply(event));
// 从已有游标继续：EventStreamOptions.builder().after(savedCursor).build()
```

turnId 必须有 threadId，runId 必须有 turnId；错误归属会被拒绝。
`sessionHandle.listEvents(filter, cursor, limit)` 和 `snapshot(filter)` 使用相同范围；
Thread/Turn 句柄的快捷方法也遵守这些规则，Turn 快照不包含其他任务。
Thread 过滤只保留该 Thread 的资源视图；Turn/Run 过滤不包含资源生命周期事件或资源投影。
过滤快照中的 `projection.session` 为 null，需要父资源当前状态时显式调用 `view()`。
Run 快照仍带所属 Turn 的逻辑状态，投影只保留当前关联该 Run 的记录。
每个 Thread 有独立的事件序号、游标、水位和保留边界。Turn 和 Run 过滤扫描所属 Thread，
即使筛选结果为空，游标也可能推进。续读使用同一 Thread 的游标。未指定 Thread 的 Session
订阅在读取时合并各条流，游标分别记录各流的位置，合并保留每个 Thread 内的顺序。
重放和快照恢复使用同一范围的 `EventProjection(session, filter)`。

每个订阅的回调串行运行，使用独立于 Agent 执行的观察线程。Session 变更提示会唤醒
`await()` 和事件订阅。`observationInterval` 控制低频补读，有通知时默认为 2 秒，
纯轮询传输默认为 100 毫秒。`observationRetryInterval` 控制事件读取或回调失败后的重试。
只有回调成功返回才推进游标。错误交给 Runtime 的 `onError`，
订阅提供 `cursor()`、`lastFailure()` 和 `isClosed()`；
错误报告失败不会阻断重试。`observerParallelism` 配置共享回调容量，默认为 2。
容量耗尽时慢回调可能延迟其他观察者，但不占用 Agent 执行线程。

关闭单个订阅只解除该监听，不影响其他观察者，也不取消 Turn。
关闭 Runtime 会关闭全部订阅；已经执行中的回调可能完成，Runtime 关闭会协作式中断观察线程。
订阅立即启动，独立于启动 Agent 调度的 Runtime `start()`。

跨消费进程重启恢复时，在回调中将事件/快照游标与自己的投影一起保存。
交付语义为至少一次，外部副作用需要幂等。
需要自行管理轮询或执行器的高级宿主仍可使用 `SessionEventClient`。

`turn.subscribeEvents(options, listener)` 会在同一串行观察线程交付持久事件和显式订阅的 delta。
只有 `Committed` 会推进 `subscription.cursor()`；delta 断线后不重试，也不能用于更新持久
投影。客户端即使遗漏部分或全部预览，最终 `message.completed` 仍是权威结果。

通过 `runtime.getSession(session)` 重新取得会话句柄，再使用
`mainThread().getTurn(turnId)` 获取主 Thread 的任务；查询、历史和事件均不认领或执行任务。
快照包含 Turn 视图和公共投影，私有原生恢复点保留在后端内部。

Runtime 模块提供 Backend 和 Executor HTTP 客户端。宿主用所选 starter 的 `backend(...)` 和 `executor(...)` 挂载内部服务。两种 starter 共用 Durable 的重放与游标逻辑。
`SseEventWriter(OutputStream)` 可用于其他 Java HTTP 服务器。
写入/flush 失败不确认该事件。初始游标过期返回 HTTP 410，
流中途过期发送 `resync`，客户端重新获取同一过滤范围的快照后连接。
SSE 查询支持 threadId/turnId/runId，Last-Event-ID 优先于 cursor 参数。过滤后的
扫描位置通过 `cursor` 控制帧续传。`durable` 帧是可重放公共事件，可交给 EventProjection；
`live` 帧只携带预览且刻意不设置 SSE `id`，因此 Last-Event-ID 不会确认或请求它。
认证、操作/Session 授权和阻塞 I/O 线程由宿主提供。
租约、原生恢复点、结果接收和全局发现属于特权操作。

## 排查任务为什么没有继续

先调用 `turn.progress()`，HTTP 使用 `getTurnProgress`。它从同一个事务返回 Turn、Session
游标、租约状态和类型化阻塞原因。`QUEUE_HEAD` 指明队首 Turn，`APPROVAL` 和
`MANUAL_TOOL_RESULT` 指明可用 `turn.respond` 回应的交互。`PAUSED` 使用观察到的版本恢复。
等待外部工具时返回 execution ID，`NATIVE_TOOL_RECONCILIATION` 返回待核实的原生调用 ID。
定时阻塞项附有截止或重试时间。

同一查询返回每条验收标准在对应产物版本上最近提交的检查结论。配置了 Harness 检查器时，
通过 `task.verification.completed` 发布检查结果与证据版本。验收投影在事件裁剪后仍可查询，
Turn 的执行终态和验收结论各自独立。

通过 `turn.listRuns` 和 `turn.listSteps` 查看调用明细。

| 现象 | 检查或处理方式 |
| --- | --- |
| QUEUED，前面有 WAITING 或 PAUSED 任务 | 处理或取消队首 Turn；独立工作可以提交到另一个 Thread |
| QUEUED，没有执行记录 | 确认 Brain 已调用 `start()`、有可用容量、能访问存储并解析 Thread 固定的定义 |
| WAITING，等待审批或手动结果 | 读取原 interaction，通过 `turn.respond` 回答；自动 Hands 结果走 Executor 通道 |
| 工具结果到达后仍然 PAUSED | 用户准备继续时，使用观察到的版本显式 resume |
| 正在恢复退避 | 查看 `turn.status().recovery()`；替换宿主或发送信号不会重置重试次数 |
| 外部结果 UNKNOWN 或取消一直未结束 | 查询并核实原 execution 的结果，不要重新提交有副作用的操作来推进队列 |
| 观察连接断开或游标过期 | 重新观察，按需通过快照恢复，不要重新提交任务 |

## 恢复边界

Thread 固定 Harness 和原生状态版本，重启需要匹配的工厂、工具绑定与执行环境。
共享后端不意味着可以切换原生内核。当前提供 Java 实现；其他语言接入需要自己的适配器和协议一致性检查。

恢复需要活动 Runtime 和可访问的存储。关闭 Runtime 不会取消持久任务，
也不会关闭调用方拥有的后端和 Provider。全部宿主停止后，需要外部进程管理器重新启动宿主。

每个 Thread 在独立事务范围内保存租约、Turn 队列、原生日志、checkpoint 和公共事件。
运行中的普通日志追加校验本 Thread 的租约和日志位置。使用 PostgreSQL 时，不同
Thread 可以并行落盘。Session 生命周期及委派受理需要协调多个 Thread 时，使用目录事务。
新布局需要使用新的 Durable 存储，参考后端会拒绝旧版本的存储格式。


## Java 平台接入能力

Agent 工厂返回全新的 `ReActAgent.Builder` 或 `HarnessAgent.Builder`；adapter 自动注入本次调用的 Thread Journal 后构建 Agent。公开的 `Binding` 只提供定义、`RuntimeContext` 和 Durable workspace，不向应用暴露日志存储。adapter 同时在 RuntimeContext 中绑定 `AgentExecutionHost`，统一执行边界检查、输入持久化应用和 finalization 恢复，不再要求安装额外输入 middleware。工具映射会将对应原生工具转为外部执行工具，保留原生权限校验。使用 `DelegationExecutor` 将已声明的子 Agent 工具路由到独立子 Turn；目标解析器必须按父 Thread 冻结的定义版本解析配置。

同一 Harness 名称可注册多个定义版本，或使用 `resolver` 按 `ThreadSpec` 动态解析。已有 Thread 始终使用其固定版本。Runtime 通过就绪索引发现工作，`parallelism` 限制接纳；`drain` 停止接纳并等待当前执行，超时停止本宿主后由新宿主恢复。

原生日志增量、检查点，以及该边界产生的工具和输入记录在同一个 Thread 事务中提交。
宿主可通过 `CommitPolicy` 事务性校验新的模型或工具意图及终态提交，回调内只访问事务存储。

`LocalBackend` 同时装配 SQLite、文件对象存储和本地通知。生产环境可向 PostgreSQL Backend 提供 `ObjectStore`。`agentscope-extensions-durable-objects` 提供 S3/MinIO 与 OSS，采用不可变、按会话隔离的摘要引用并在读取时校验。SDK 依赖为 optional，应用显式选择所用 SDK；客户端由宿主管理。配置外部对象存储时，大检查点、原生日志和私有资源用对象引用保存。使用数据库对象存储时，检查点和原生日志与所属 Thread 在同一事务中持久化。HTTP 支持有界二进制对象读写；MQ 的大消息可配置两侧共享的对象存储，原始内容不进入公共事件。

`binding.workspace()` 实现 Harness `BaseStore`，通过 Backend 执行带版本的 GET/SEARCH/PUT/CAS/DELETE；Brain 不需要数据库凭据。可使用 `new RemoteFilesystem(binding.workspace(), List.of("workspace"))` 接入 Harness。该存储已按 Session 隔离，内部命名空间使用稳定相对名称。外部共享文件或 Sandbox 内容由相应挂载负责，不自动成为私有检查点的一部分。

`AgentScopeCheckpoints.restore` 仅允许恢复已结束执行的原生 baseline，同时复制该检查点的私有资源；fork 重绑定原生身份，要求相同 namespace、Harness 和定义/状态版本。目标必须空闲，使用位置校验防止覆盖并发写入。

模型完成结果在状态应用前持久化。恢复时可重放已完成结果；辅助模型调用、Finalization 阶段和该阶段的工作区 IO 都有稳定回执。工具意图/结果应用继续沿原生 ThreadJournal 边界恢复，不保证任意自定义回调或不可查询外部副作用恰好一次。

每次 Hands 执行的持久决策按序编号，Brain 去重并按序应用。实时输出和进度使用独立的观察通道。

`BatchExecutor` 持久化子调用清单与稳定身份，恢复时查询原操作，取消后不接纳新子调用。`agentscope-extensions-durable-mcp` 的 `McpExecutor` 保留 MCP 内容块和结构化结果；普通 MCP 协议没有可靠的操作查询/取消确认，因此故障时返回 UNKNOWN，由 Worker 账本防止盲目重放。

当前源码树仅提供 Java 实现，没有 TypeScript/Pi 客户端。语言中立协议不代表已经实现其他语言客户端。

## UNKNOWN 的受控核实

`ExecutionStore` 为运维宿主提供核实入口。先查询 `reconciliation(request, requestId)`，
无回执时通过 `claim(request, owner, lease)` 认领原执行，再提交
`ExecutionReconciliation(requestId, verifiedTerminalResult, evidenceRef)`。
`reconcile(work, command)` 仅接受 UNKNOWN，原子保存审计回执并写入原 outbox；
Brain 通过原结果链路继续。核实失败或取消请求不等于已经停止。
宿主负责授权和外部证据核实；此入口没有自动开放为 HTTP/MQ 命令或模型工具。

原生 Harness 工具已派发但结果未知时，当前 Turn 会等待证据。即使收到取消请求，
同一 Thread 的后续 Turn 也会继续排队。授权宿主核实该 Turn 所有待确认调用后，
可通过 AgentScope adapter 提交原调用 ID 和已核实的终态结果。

```java
var result = ToolResultBlock.text("verified output")
        .withIdAndName(callId, toolName)
        .withState(ToolResultState.SUCCESS);
new NativeToolReconciliation(requestId, evidenceRef, List.of(result))
        .submit(backend, threadKey, turnId);
```

重试提交时复用原请求 ID 和证据。执行实例领取后校验证据是否覆盖所有待确认调用，
在原生检查点应用核实结果，随后继续执行 Turn 或结清已受理的取消。原工具调用不会重跑。

通用协议拒绝重复 JSON 字段、多根值正文和规范化后会丢精度的数字，精确大数用字符串。
当前 Java Session 存储格式为 27。后端会拒绝格式不匹配的记录。

## Brain 与 Hands 共用冻结工具

部署时配置工具契约。Brain 给每个 Agent 注册允许使用的工具子集，Hands 安装对应的契约和执行器。请求携带参数和绑定摘要，摘要涵盖工具名、版本、schema、路由和私有目标。独立开发的两个应用可以读取同一份版本化的契约数据。

```java
var agent = AgentScopeAdapter.forReAct(ctx -> agentBuilder(ctx), List.of(runTests, getDiff));
```

在 Hands 安装每个绑定，将解析器交给 SSE 或 RocketMQ Worker。这里的 `runTests` 是 `SandboxOperation.EXEC` 绑定，`getDiff` 由 `McpExecutor.binding(...)` 从 Git MCP Server 的工具描述生成。宿主负责为 Session 选择工作区并从 `McpConnections` 借出已授权的 Git 服务连接。

```java
var mcp = McpExecutor.pooled(getDiff, request -> gitConnectionFor(request.session()),
        Duration.ofSeconds(30));
var resolver = new HandsToolResolver(Map.of(
        runTests, request -> sandboxes.executor(sandboxFor(request.session()), runTests),
        getDiff, request -> mcp));
```

解析器先校验工具名、路由和摘要，再选择资源。宿主在接纳命令时校验命名空间和操作权限。MCP 调用使用绑定的远端工具名和本次参数，并校验服务端实际工具描述。只有沙箱调用会选择工作区。给另一个 Agent 开放已授权的绑定，只需修改 Brain 配置。增加绑定、权限或服务连接时，先由部署方在 Hands 配置生效，再由 Brain 开放给 Agent。

自定义 Java 工具由用户在 Hands 部署实现。用 Hands 的 `Toolkit` 注册方法，通过 `AgentScopeToolExecutor.onHands(toolkit, name, version, route)` 生成契约，用 `new AgentScopeToolExecutor(toolkit, List.of(binding), timeout)` 绑定实现。将版本化契约交给 Brain，由 Agent 注册。Hands 在启动时检查已部署实现的 schema。仅在 Brain Toolkit 注册的普通工具仍在 Brain 本地执行。

原生内容、元数据和显式结果状态在交接中保留；普通已完成返回值遵循 AgentScope 终态判定。
调用异常、空返回或挂起仍表示结果未确认。`ToolCallParam.propagateErrors(true)` 使 Toolkit
和注解工具透传异常，不启用重试，默认行为不变。普通 Java 方法不能跨 Worker 进程存活，
也不会自动获得原操作查询、确认取消或持久进度流。

`BatchExecutor` 支持 ORDERED 与有界 PARALLEL，受理时固定模式、并发上限及子调用身份；
替换实例继续原批次，最终结果按清单顺序标识各子调用和执行。宿主逐项授权冻结清单。

## MCP 连接与显式恢复

`McpConnections` 管理有界连接池，初始化中和退休中的连接也计入容量。发现工具或执行调用
期间持有 Lease；配置轮换后，旧连接等待最后一个使用者释放再关闭，空闲连接自动淘汰。
关闭池后拒绝新借用，已有 Lease 可完成调用。连接身份按租户和服务器隔离，凭据解析由宿主负责。

通过 `McpExecutor.binding(alias, version, route, server, tool, catalog)` 冻结发现结果，
使用 `new McpExecutor(binding, resolver, timeout)`。解析器可以返回
`McpExecutor.Target.leased(pool.borrow(identity, resolvedConfiguration), remoteTool, arguments)`。
连接配置支持 streamable_http 或 sse、headers/queryParams、ISO-8601 格式的 timeout
及 initializationTimeout，以及 propagateMeta。不要在绑定中持久化解析后的凭据。

普通 MCP 不保证原操作查询或取消确认。远端工具可通过
`_meta["io.agentscope.durable/execution"]` 显式声明 Durable 扩展：version 为 1，
queryTool、可选 cancelTool 及明确的 idempotentStart。查询工具须声明 readOnlyHint。
发现时冻结主工具与控制工具描述。调用携带稳定执行身份及请求摘要，控制响应须匹配身份
并通过共用 JSON Schema 校验；无效观察保持 UNKNOWN。取消受理与确认停止分别表达。
主工具发生变化后，原操作仍可使用未变化的控制描述。完整协议位于源码中的
`agentscope-durable/protocol/README.md`。

## 持久 Sandbox 绑定

`agentscope-extensions-durable-sandbox` 的可选组件 `SandboxBindings` 管理现有
`SandboxClient / Sandbox`。绑定包含 namespace、稳定资源标识、定义版本和冻结配置引用。
同一 namespace 的 Session 可经宿主授权共享绑定；调用仍保留独立执行身份和冻结 `ToolBinding` 摘要。

```java
var local = new LocalSandboxClient(Path.of("./data/sandboxes"));
var workspace = new WorkspaceSpec();
workspace.getEntries().put("README.txt", new FileEntry("Durable workspace"));
var environment = new SandboxBindings.Binding(
        "demo", "workspace-1", "v1", DurableJson.value(Map.of("provider", "local")));
var sandboxes = SandboxBindings.builder()
        .stateStore(records)
        .resolver(binding -> local.target(workspace))
        .canDelete(binding -> allRelatedExecutionsSettled(binding))
        .build();
sandboxes.start();
Executor executor = sandboxes.executor(environment, shellBinding);
```

`records` 是宿主的 RecordStore；`shellBinding` 是私有目标包含 `operation: "sandbox.exec"`
的冻结工具。其他操作包括 `fs.upload`、`fs.download` 和 `artifact.publish`。
Executor 可直接注册，也可接入 WorkerRuntime/RocketMqWorker。resolver 只解析配置、凭据并构造
Target，不能创建资源。云供应商可使用 `Target.using(client, workspace, options, physicalIdentity)`，
按需提供 `withKeepAlive` 和 `withDestroy`。resume 必须连接原实例且不能重建工作区；
destroy 必须幂等并确认资源已不存在。

创建身份在调用供应商前持久化，回包丢失不会自动新建替代环境。初始化失败仍会保存已知连接状态；
重连同时校验物理身份和工作区标记。创建结果无法确认时，需要宿主授权的 `reconcileCreation`，
提交原状态及独立核实的证据；该操作不会创建资源或重写身份标记。
`protect(encrypt, decrypt)` 用于连接状态加密，默认直接保存。绑定配置中不要放入明文凭据。

`requestDeletion(binding)` 先持久化删除意图并拒绝新启动。清理等待宿主确认
**所有共享绑定的 Session 和执行均已收尾**，再持有租约进行幂等删除和重试。
默认屏障拒绝删除；等待收尾期间仍可查询与取消原操作。`close()` 仅停止维护并清空连接缓存，
不会销毁资源。保活待办持久化，因此缓存淘汰或宿主替换不会遗弃已有环境。

需要提前准备 Sandbox 时，可在 Session 准入阶段调用 `requestPreparation(binding)`，
也可通过宿主准入 Outbox 补提交。准备请求可在重启后恢复。`start()` 会处理该队列，
宿主管理的 Dispatcher 也可直接调用 `tickPreparation()`。准备期间，使用该绑定的执行
进入 Worker 的重试路径。Worker 在沙箱就绪后才记录工具的首次派发。创建结果未获确认时，
保留原身份供后续核实。

LocalSandboxClient 是显式选择的开发适配，需要 POSIX shell 和 Python 3，命令具有宿主权限。
内联 FileEntry/DirEntry 和环境变量只初始化一次，副本进程必须共享原文件系统。
它拒绝快照恢复、不支持的条目以及重建已丢失目录。生产隔离与独立资源生命周期应使用云 Sandbox。

Worker 的 `drain` 停止受理并等待当前控制调用结束，不等待所有远程工具结束。
RocketMqWorker 还会等待已受理的 MQ 回调和待发布事件。宿主应先 drain，再 close，最后关闭
借用的 SDK 客户端和存储。强制 close 中断自有线程、释放排队容量，并最多等待五秒，不会取消
外部副作用。宿主回调需要响应中断或使用有界 IO；回调关闭自身宿主时不能等待自身线程。


## 运行示例

Java 示例位于 `agentscope-examples/durable`，归属 Examples Maven 聚合模块。
Durable 的 `durable-standalone` profile 也显式纳入这些示例，用于独立构建和检查。
每个场景的启动器位于 `agentscope-examples/durable/{integrated|brain-hands}/{scenario}/run.sh`。
integrated 包含 quickstart、http-server 和 tool-in-sandbox；brain-hands 包含 `sse-sandbox-tests`（通过 SSE 执行沙箱测试）、`tool-in-sandbox`（通过 RocketMQ 或 SSE 恢复沙箱执行）和 `mcp-tool`（通过 RocketMQ Hands 查询 MCP 服务）。
从仓库根目录运行：

```sh
bash agentscope-examples/durable/integrated/quickstart/run.sh
bash agentscope-examples/durable/integrated/http-server/run.sh
bash agentscope-examples/durable/integrated/tool-in-sandbox/run.sh
bash agentscope-examples/durable/brain-hands/mcp-tool/run.sh --compile-only
bash agentscope-examples/durable/brain-hands/tool-in-sandbox/run.sh --compile-only
```

运行 SSE 沙箱测试示例时，在终端一启动 Brain。看到监听地址后，在终端二启动 Hands。模型离线运行，Hands 使用 Python 3 和 POSIX shell 运行工作区 doctest。

```sh
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh brain http://127.0.0.1:8088/hands/
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh hands http://127.0.0.1:8088/hands/
```

一体式 tool-in-sandbox 启动器依次运行 `start`、`resume` 两个 JVM，每个 JVM 内同时装配 Brain 和 Hands。
每个 brain-hands 模块打包 `${artifact}-brain.jar` 与 `${artifact}-hands.jar`，分别使用独立 Java main 和 runner，
Java 入口不接受 role 参数，也不使用角色枚举。启动器接受 `<brain|hands> <endpoint> [data-directory]` 来选择 JAR，
不支持 `worker` 别名；RocketMQ 场景先启动 Hands，再在另一终端启动 Brain。

需要 Java 17+ 与 Maven。正常检查使用 `make -C agentscope-durable check`；隔离依赖检查使用
`make -C agentscope-durable independent`，另需 Python 3。真实队列执行需要 RocketMQ 5 服务及
Topic/消费组配置；`--compile-only` 只打包应用，不连接 Broker 或执行工具。

## 运行 Durable 基础验收测试

修改 Durable 后，在仓库根目录运行功能验收。

```sh
make -C agentscope-durable acceptance
```

验收覆盖 Java 和 HTTP 用户 API、Session 和 Thread 隔离、Turn 排队、steer 和取消、审批、checkpoint fork、
SSE 断线重放，以及 Brain 和 Hands 的故障恢复。API 重启用例通过 Durable Worker 和本地传输，
验证工具执行期间重启 API 后的续接。基础验收使用临时 SQLite 数据库和预设行为的模型与工具，无需模型密钥或 RocketMQ。

修改 RocketMQ 拓扑、调度或传输后，运行扩展验收。它用客户端测试替身验证响应丢失、确认失败和消息重复投递等场景。

```sh
make -C agentscope-durable acceptance-rocketmq
```

任一命令设置 `DURABLE_TEST_JDBC_URL` 后，支持 PostgreSQL 的 JDBC 用例会在指定测试库上运行。
测试账号需要有创建和删除 schema 的权限。

```sh
DURABLE_TEST_JDBC_URL='jdbc:postgresql://localhost:5432/durable_test?user=durable_test' \
  make -C agentscope-durable acceptance
```

## Durable 子委派

子任务需要跨重启恢复、独立观察或接受持续上下文中的后续请求时，使用持久委派。
普通 Core/Harness 子 Agent 调用不会自动创建 Durable 子 Thread；
将声明的工具路由到 `DelegationExecutor`，才能获得持久子任务调度和结果交接。

`DelegationExecutor` 默认按父 executionId 创建同 Session 的独立子 Thread。需要连续复用子 Agent
上下文时，用目标解析器显式指定已有 Thread；其 ThreadBinding 必须一致：

```java
var children = new DelegationExecutor(backend, request ->
        new DelegationTarget(
                new ThreadSpec(
                        new ThreadKey(request.session(), "research"),
                        new ThreadBinding("research", "v1", AgentScopeCheckpointCodec.STATE_VERSION)),
                DurableJson.value("research request")));
```

将该 Executor 注册到 Runtime，并把父 Agent 的委派工具路由到它；子 Agent 按普通 Harness 注册。
创建 Thread、受理子 Turn 和保存映射共享一次 Backend 事务。重复执行及重启后读取已冻结的映射，
不会重新解析目标，也不会新增子任务。`TurnView.parent` 记录父 Thread/Turn/executionId 与原始 Run/Step；
父工具投影 `data.child`、内部 `ToolExecution.delegation` 指向对应子 Thread/Turn。

父任务暂停不会暂停子任务；父任务取消只取消映射中的子 Turn，不影响复用 Thread 中的其他任务。
取消先于受理时只保存取消记录，后续迟到的 start 不会创建子任务。事务内拒绝跨 Session、父 Thread
自身及未完成委派形成的 Thread 依赖环。`turn.delegated`、`tool.delegated` 和
`tool.delegation.cancel_requested` 是统一公开事件。子 Thread 在提交终态时一并保存待投递的结果。
父 Thread 以子 Turn ID 幂等写入收件箱，提交成功后才确认子 Thread 的待投递记录。
RocketMQ 向父 Thread 的 LiteTopic 发通知，漏投后从持久待投递索引补偿。
嵌入式后端使用本地通知，重启后通过同一索引补投。

### 独立运行的 Job

Super Agent 示例用两个 JVM 接力处理客服工单 CS-0317，四个 Worker 分别复现 CSV 漏行、确认旧表头、修复查询、评审指定版本。从仓库根目录运行即可。

```sh
bash agentscope-examples/super-agent/run.sh
```

在 Router 的静态定义上列出允许委派的 Worker，然后向 Durable 注册一次根定义。下面的工厂在每次执行时返回新的 Harness builder，模型、工具和工作区都在工厂中配置。

```java
Supplier<HarnessAgent.Builder> fixFactory = () -> HarnessAgent.builder()
        .name("csv-fix").model(codingModel);
var fix = SubagentDeclaration.async("csv-fix", "Repair CSV exports and report the PR", fixFactory);
Supplier<HarnessAgent.Builder> routerFactory = () -> HarnessAgent.builder()
        .name("orders-router").model(routerModel);
var router = HarnessAgent.definition("orders-router", "v1", routerFactory)
        .subagents(List.of(fix));
var runtime = DurableRuntime.builder().backend(backend)
        .harness(AgentScopeAdapter.forHarness(router)).build();
runtime.start();
var ticketNo = "CS-0317";
var ticket = runtime.createSession(new SessionKey("customer-service", ticketNo), "orders-router");
ticket.submit("support:ticket-created:" + ticketNo, "Fix the missing order in the CSV export.");
```

Worker 沿用根定义的版本。运行时安装六个 Job 工具和对应执行器，受理 Job 时固定 Worker 定义和状态格式。部署新版本时，为尚未完成的 Job 保留旧版根定义，兼容副本即可接手。

Worker 默认收到委派任务和适用的权限限制。声明上设置 `.includeParentContext(true)` 会附带有长度限制的父会话摘录。声明式 Worker 默认请求唤醒空闲父 Thread，`.wakeOnCompletion(false)` 可改变单个 Worker 的默认值。工具调用显式传入的 `wake_on_completion` 优先。宿主可用 `DurableRuntime.builder().allowCompletionWakeups(false)` 关闭新受理 Job 的自动唤醒。Job 在受理时保存最终策略，完成通知仍会进入父 Thread 收件箱。

宿主也可以直接注册 `DelegatedJobExecutor`，自行提供 Schema 和子任务输入。启动目标使用
`DelegationExecutor.childThread(request)` 作为固定 Thread。

| 工具 | 输入和结果 |
| --- | --- |
| `start_job` | `agent`、`task` 和可选的 `wake_on_completion`。返回已提交的回执，包含 `jobId`、`child` 和 `status: ACCEPTED`。 |
| `get_job` | `jobId` 和可选的 `turnId`。默认读取最近受理的子 Turn，包含已有结果、错误、等待条件及交互 ID。通过对应子 Turn 提交确认。 |
| `list_jobs` | 可选的 `status`、`cursor` 和 `limit`。列出归属当前父 Thread 的任务摘要。过滤后即使当前页为空，也可继续使用返回的游标。 |
| `cancel_job` | `jobId` 和可选的 `turnId`。默认选取子队列中属于该 Job 的队首 Turn，否则选取最近受理的 Turn。回执确认已受理取消命令。 |
| `update_job` | `jobId`、`message` 和 `mode`。`STEER` 指导活动子 Turn，`INTERRUPT` 原子提交对活动子 Turn 的取消和替代 Turn，两者都要求 `turnId`。`ENQUEUE` 按 FIFO 添加续办。 |
| `await_job` | `jobId` 和正整数 `timeoutMillis`。等待登记时选定的子 Turn 结清，或返回等待超时。 |

发起 Thread 的后续 Turn 可以继续使用同一个 Job ID，子 Thread 排入续办时也沿用 Job ID。
中断后，旧 Turn 结清并关闭未完成的审批，再继续处理子 Thread 的队列。
续办回执携带新 Turn ID，可以分别读取各轮结果。
每个子 Turn 分别交付完成通知。Brain 接管后沿用原先选定的子 Turn 和等待期限。
结果交付在发起 Thread 的事务中更新等待结果和调度记录。等待工具的进度包含 Job ID 和毫秒时间戳格式的期限。
受理后的 Job 独立运行，取消调用方 Turn 或等待只结束调用方的工作。使用 `cancel_job` 或直接取消目标子 Turn 来停止子任务。

高级接入若自行安装 `DelegatedJobExecutor`，可在其构造器里指定宿主唤醒策略，在委派目标上设置默认值。

父 Thread 的自动通知包含 Job ID、子 Thread 和 Turn、终态和限长预览。通过 `get_job` 读取完整
输出。若 `await_job` 已应用同一终态结果，该提交同时确认通知。等待超时后仍可收到通知。
其他等待和审批沿用各自的条件。

开启唤醒后，父 Thread 在下一次推理读取通知，或在队列空闲时启动后台 Turn。已排队的用户 Turn
优先。取消该用户 Turn 后仍可触发唤醒。后台 Turn 无用户输入，其 `turn.queued` 事件使用
`data.source = "background"`。取消后台 Turn 后，下一次用户 Turn 仍可读取尚未消费的结果。
后台汇报 Turn 最终失败时，未消费的通知可以再次触发一次唤醒。

默认冻结父 Agent 在派发时的 DENY 规则和 Plan Mode 限制。子 Agent 仍需通过自己的权限规则，
Plan Mode 继承时只授予只读工具。将 `Child` 的 `includeParentContext` 设为 `true` 可附带
最近 12 条用户和助手文本，每条最多 1000 个 Unicode 字符。子 Agent 在自己的 Thread
执行，workspace、Sandbox 和共享资源按子定义在宿主上授权。带委派策略的 Thread 保留冻结
策略，公共 checkpoint 恢复和 fork 对这类 Thread 返回冲突。

客户端通过父 `DurableThread` 的 `listJobs`、`getJob` 和 `commandJob` 读取或控制 Job。
`getJob` 返回子 Turn 的交互 ID，用户在相应子 Turn 上调用 `respond`。AG-UI 适配器将委派、
审批、Turn 状态和远端回执输出为 `agentscope.*` 自定义事件，事件数据携带原始 Turn ID 和游标。
可在 HTTP Server 示例的 `/jobs.html` 查看 Job、切换子 Turn 和提交审批。该页面读取同一
Durable Backend 上运行的 Agent 创建的 Job。

#### 远端子 Agent Job

子 Agent 运行在独立的 Durable 部署时，在远端挂载 `DurableWebFlux.operations(...)`，启动远端
执行 Runtime，为每个调用方部署分配独立的委派 Session namespace，并通过 authorizer 授权。
需要 SSE 时也可挂载 `DurableWebFlux.events(...)`。由远端注册并运行 `code-review`。父端用
`agentscope-durable-runtime` 中的 `RemoteSubagentAdapter` 配好远端连接后，Router 即可按名称
引用远端 Worker，和本地的 `fix` 一起声明。

```java
var remote = DurableRuntime.builder()
        .transport(new DurableHttp(remoteApiUri, httpClient, Duration.ofSeconds(5),
                request -> request.header("Authorization", serviceAuthorization)))
        .build();
var engineering = new AgentScopeAdapter.Deployment(name ->
        new RemoteSubagentAdapter(remote, "engineering", "orders-delegation", name, Duration.ofSeconds(1)));
var review = SubagentDeclaration.async("review", "Review a specific commit",
        engineering.agent("code-review"));
var router = HarnessAgent.definition("orders-router", "v1", routerFactory)
        .subagents(List.of(fix, review));
var runtime = DurableRuntime.builder().backend(backend)
        .harness(AgentScopeAdapter.forHarness(router)).build();
runtime.start();
```

远端创建 Job Session 时解析已发布的定义，父端代理将实际受理的 Thread 绑定写入检查点。接管节点使用相同的端点 ID 和 namespace，父端停止后再关闭远端客户端。`start_job` 确认本地受理。子任务为该 Job 建立独立的远端
Session，续办沿用其主 Thread。HTTP 响应丢失时以原请求身份重试。子任务按持久游标分页读取
已提交事件，游标过期时加载快照。Durable 调度后续读取，因此父端节点更换后仍可完成对账，并向
空闲父 Thread 交付结果。

用户通过本地子 Turn 的映射交互提交审批。本地控制回执确认父端已受理。通过
`x.remote-subagent.control` 查询远端是否受理转发的指导或审批，通过 `x.remote-subagent.admitted`
查询远端身份。取消会等待确认远端终态。远端若先于取消完成，`x.remote-subagent.outcome`
会保留远端实际终态，本地取消状态依旧可查。

已有显式注册的宿主也可从配置加载 `RemoteSubagentAdapter.Config`，再调用 `config.register(builder, httpClient,
authenticate, recordStore)`。返回的 `ThreadBinding` 用于 `DurableSubagentTools.Child`。
服务端凭据由宿主通过 `authenticate` 提供。远端 Job 的 `remote.confirmed` 标记最近状态是否
完成对账。

要启用 Webhook，将共享的 `RecordStore` 作为上例 `RemoteSubagentAdapter` 构造器的最后一个参数，再在父端用 `DurableWebFlux.webhook(...)` 挂载 `RemoteSubagentWebhookHandler`。用相同的端点 ID
和记录存储配置 Adapter 与接收端。远端用 `CommittedEventOutbox` 和 `DurableWebhookPublisher`
投递签名事件，父端验签并按事件 ID 幂等触发对账。结果、审批与状态仍从远端公共 API
确认，漏投时由持久轮询补偿。
