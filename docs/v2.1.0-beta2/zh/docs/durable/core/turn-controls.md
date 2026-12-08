---
title: "任务队列与运行控制"
description: "提交后续任务、给当前任务插话、暂停、恢复和取消。"
en_link: /v2.1.0-beta2/en/docs/durable/core/turn-controls
---

`submit` 创建排队的新 Turn；`steer` 给正在执行的 Turn 补充指令；`cancel` 请求结束指定 Turn。把这些操作分别接到“发送新任务”“给当前任务补充说明”和“取消”按钮。每个业务动作分配独立请求 ID，同一次动作重试沿用原 ID。

```java
var queued = session.submit("report-2", "Prepare a second report.");
queued.cancel("cancel-report-2");
```

## Turn 状态与可用操作

一个 Turn 在任一时刻只处于一种状态。其中六种是活动状态，四种是终态。

```mermaid
stateDiagram-v2
    [*] --> QUEUED: submit
    QUEUED --> RUNNING: Brain 认领 Thread
    RUNNING --> WAITING: 审批、外部工具、重试等待
    WAITING --> RUNNING: 答复或结果到达
    QUEUED --> PAUSING: pause
    RUNNING --> PAUSING: pause
    WAITING --> PAUSING: pause
    PAUSING --> PAUSED: 没有 Brain 在执行该 Turn
    PAUSED --> QUEUED: resume，从未开始
    PAUSED --> WAITING: resume，仍在等待
    PAUSED --> RUNNING: resume
    RUNNING --> SUCCEEDED
    RUNNING --> FAILED
    WAITING --> FAILED
    QUEUED --> CANCELLED: cancel
    PAUSED --> CANCELLED: cancel，从未开始
    QUEUED --> CONVERTED: convertQueuedToSteer
    RUNNING --> CANCELLING: cancel
    WAITING --> CANCELLING: cancel
    PAUSING --> CANCELLING: cancel
    PAUSED --> CANCELLING: cancel
    CANCELLING --> CANCELLED: 未完成的工作已结清
    SUCCEEDED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
    CONVERTED --> [*]
```

之所以有 `PAUSING` 和 `CANCELLING`，是因为请求停止不等于已经停止。正在执行这个 Turn 的 Brain 必须走到一个进度已被记录的位置，已经派发的工具也必须报告它做了什么。没有 Brain 持有这个 Turn 时，`PAUSING` 在同一步里就变成 `PAUSED`。`resume` 让暂停的 Turn 回到它本来该在的位置：从未开始过就是 `QUEUED`，还有工具或答复没到就是 `WAITING`，否则是 `RUNNING`。

Turn 是否“已经开始”，比状态的名字更要紧。某个 Brain 第一次认领之后，这个 Turn 就算开始了。取消一个从未开始的 Turn 会让它立刻结束，而从未开始的 Turn 不能被插话。

### 已受理、已生效、已结束

一个操作有三个要分开看的阶段。它们可以相隔很久，也可以在同一次写入里一起完成。

| 阶段 | 含义 | 怎样看到 |
| --- | --- | --- |
| **已受理** | 操作已经记录到 Backend。它是否已经产生效果，要看是哪一种操作 | 方法返回一份状态为 `accepted` 的 `CommandReceipt` |
| **已生效** | Turn 对它做出了反应：输入到达了 Agent，暂停真的停住了，答复被用上了 | `signal.applied`、`turn.paused`、`interaction.resolved` 这类事件，或者 Turn 的状态 |
| **已结束** | Turn 进入了终态 | `turn.succeeded`、`turn.failed`、`turn.cancelled`，或者 `turn.await(...)` 完成 |

回执不能证明效果。`steer` 可能恰好在 Turn 结束时被受理，那样输入永远不会被应用。`cancel` 被受理时，已经派发的工具可能还在运行，Turn 会停在 `CANCELLING`，直到这个工具报告结果。要等到“已生效”这一步，再告诉用户事情已经发生。

哪些操作在受理时就已经生效，哪些还要等：

| 受理和生效的关系 | 操作 |
| --- | --- |
| 在记录操作的同一个事务里生效，回执返回时已经能读到结果 | `editQueuedInput`、`withdraw`、对从未开始的 Turn 的 `cancel`、没有 Brain 持有 Turn 时的 `pause`。`convertQueuedToSteer` 中源 Turn 变为 `CONVERTED` 这一步也是如此 |
| 受理之后，还要等执行这个 Turn 的 Brain 走到合适的位置 | `steer`、`inject`、转换得到的指导何时被 Agent 接收；有 Brain 持有时的 `pause`；已经开始的 Turn 的 `cancel` |

拿不准属于哪一类时，按第二类处理：等下表“看到什么说明已生效”一列里的事件或状态。

### 各个操作在什么情况下可用

每个控制操作都带一个自己的请求 ID，它不能和同一个 Thread 上 `submit` 用过的请求 ID 相同。用相同的请求 ID 和相同的内容重复一次操作，返回的是原来的回执，所以响应丢失后的重试是安全的。

| 操作 | 什么时候被受理 | 生效后的效果 | 看到什么说明已生效 |
| --- | --- | --- | --- |
| `session.submit(requestId, input)` | Thread 处于打开状态。它创建一个新的 Turn | 一个 `QUEUED` 的 Turn，排在该 Thread 已有的 Turn 之后 | 返回的 Turn 句柄，事件 `turn.queued` |
| `turn.steer(requestId, input)`、`turn.inject(requestId, input)` | 该 Turn 是所在 Thread 的队首、已经开始，并且既不是终态也没有在取消中。还在队列里等待的 Turn 会被拒绝 | 输入在 Agent 下一次接收输入的位置加入。正在进行的模型请求不会被打断 | 事件 `signal.applied` |
| `turn.withdraw(requestId, signalId)` | 这条输入存在、尚未被 Agent 接收，且 Turn 既不是终态也没有在取消中。由宿主程序提交的工具结果核实信号不能撤回 | 这条输入被移除，Agent 不会再收到它 | 事件 `signal.withdrawn` |
| `thread.editQueuedInput(requestId, turnId, inputRevision, input)` | 该 Turn 处于 `QUEUED`、由用户提交、尚未开始，且输入的 revision 是最新的 | 替换输入，保留它的消息 ID 和位置 | 结果里新的 `inputRevision` |
| `thread.convertQueuedToSteer(requestId, sourceTurnId, targetTurnId, inputRevision)` | 源 Turn 满足 `editQueuedInput` 的全部条件：处于 `QUEUED`、尚未开始、由用户提交（不是委派产生的子任务，也不是后台任务完成后的唤醒），并且 `inputRevision` 是最新的。目标 Turn 是 Thread 的队首、已经开始，且既不是终态也没有在取消中 | 排队中的输入变成对目标 Turn 的指导。源 Turn 以 `CONVERTED` 结束 | 事件 `turn.converted` |
| `turn.respond(requestId, interactionId, answer)`、`turn.respondTool(...)` | 这个交互属于该 Turn、仍然待处理、还没有答复。Turn 既不是终态也没有在取消中。审批的答复必须是布尔值 | 记录答复。Turn 暂停期间也可以答复，`resume` 之后才会用上 | 事件 `interaction.resolved` |
| `turn.pause(requestId)` | Turn 既不是终态也没有在取消中。对已经在暂停或已暂停的 Turn 不产生任何变化 | 先 `PAUSING`，再 `PAUSED`。已派发的工具继续运行 | 状态 `PAUSED`，事件 `turn.paused` |
| `turn.resume(requestId, expectedRevision)` | 状态是 `PAUSED`，并且 `expectedRevision` 等于你在这个状态下读到的 revision | Turn 继续。待处理的审批和运行中的工具仍然有效 | 事件 `turn.resumed` |
| `turn.cancel(requestId)` | 任何时候。对已经是终态或已经在取消中的 Turn 不产生任何变化 | 从未开始的 Turn 立刻以 `CANCELLED` 结束。已经开始的 Turn 进入 `CANCELLING`，直到未完成的工具结清 | 状态 `CANCELLED`，事件 `turn.cancelled` |
| `turn.signal(requestId, key, value)` | key 以 `x.` 开头，且 Turn 既不是终态也没有在取消中 | 满足使用该 key 的自定义等待条件 | 事件 `signal.applied` |

`turn.await(timeout)` 不是控制操作。它不带请求 ID，不改变任何东西，返回一个 `CompletionStage<TurnView>`，在 Turn 进入终态时以它的最终视图完成，不论终态是哪一种。超时先到的话，这个 stage 以 `TimeoutException` 结束，Turn 继续运行。

被拒绝的操作会以带错误码的 `DurableException` 失败。

| 错误码 | 常见原因 |
| --- | --- |
| `CONFLICT` | Turn 已经是终态或正在取消。对不是“已开始的队首”的 Turn 调用 `steer`。Turn 不是 `PAUSED` 或 revision 已变化时调用 `resume`。用不同内容复用了请求 ID，或者这个 ID 已经用于某次 `submit`。交互已经有了答复。撤回一条已经被接收的输入。编辑或转换时源 Turn 已经开始，或 `inputRevision` 已变化 |
| `NOT_FOUND` | Session、Thread、Turn、交互或输入不存在 |
| `INVALID` | 审批的答复不是布尔值。自定义信号的 key 不以 `x.` 开头。撤回工具结果核实信号 |

`cancel` 一旦被受理，对这个 Turn 的其他控制操作都会被拒绝，包括 `pause`。操作被拒绝之后，重新读取 Turn，不要原样重试。

### 每种状态下该做什么

| 读到的状态 | 应用可以做什么 |
| --- | --- |
| `QUEUED` | 等待同一 Thread 的队首结清，或编辑、取消尚未开始的输入。 |
| `RUNNING` | 观察事件，发送指导或请求暂停、取消。 |
| `WAITING` | 用 `turn.progress()` 查看条件，对原交互答复，或等待外部工具结果。 |
| `PAUSING` / `PAUSED` | 先等待安全边界。进入 `PAUSED` 后携带观察到的 `revision` 恢复。 |
| `CANCELLING` | 等待外部执行确认终态。工具效果不明时查询原调用。 |
| `SUCCEEDED` / `FAILED` / `CANCELLED` / `CONVERTED` | 读取原 Turn 的终态。`CONVERTED` 表示队列输入已经转成另一个 Turn 的插话。 |

## 重新打开原任务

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
重新建立[观察订阅](/v2.1.0-beta2/zh/docs/durable/core/events)可以获取快照与后续事件。等待超时或流断开不会取消 Turn。

如果提交响应丢失，尚未保存 Turn ID，使用原 requestId 和原输入重试。
requestId 在 Thread 内去重。同一个 ID 改变该 Thread 的操作或输入会产生冲突。
新动作使用新 ID，其他 Thread 上的动作也遵守此规则。

## 排队跟进任务或修改当前任务

观察到调查 Turn 进入 `RUNNING` 后，用已保存的 Turn ID 给调查补充约束。后续总结作为同一 Thread 中的新 Turn 排队。

```java
var investigation = conversation.getTurn(activeTurnId);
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

## 主动暂停和恢复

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

## 操作回执

`submit` 返回持久 Turn 句柄。相同 requestId/输入重试返回原 Turn，内容不同返回 CONFLICT。
`steer/inject/respond/cancel/pause/resume/withdraw` 返回 CommandReceipt，表示命令已原子受理；
`signal.applied`、`interaction.resolved` 或 Turn 终态才表示后续处理结果。
`submit/steer/inject/respond` 同时写入公开用户消息，history 只读公开投影，
不需要私有原生日志；消息携带 requestId/inputKind，响应额外携带 interactionId。
事件清理不删除已投影的历史消息。

`session.call(requestId, input, timeout)` 是 submit + await，返回 CompletionStage。消费事件时应先
订阅或打开事件流，再调用 `submit`，以便接收快速完成的 Agent 的实时预览。
同一 requestId 可安全重试；重复观察原 Turn 不重复提交。超时错误包含 Thread/Turn 身份。
即使状态读取或上一次等待的超时回调仍在进行，另一次等待也可以按截止时间结束。
关闭订阅、取消 Future 或关闭 Runtime 都不会取消持久任务，只有显式 cancel 才会发起取消。
这些短操作可能访问数据库/网络，Web 宿主须在非事件循环线程调用。
