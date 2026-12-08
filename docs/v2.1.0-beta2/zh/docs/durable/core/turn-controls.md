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
    RUNNING --> PAUSING: pause
    WAITING --> PAUSING: pause
    QUEUED --> PAUSING: pause
    PAUSING --> PAUSED: 到达安全边界
    PAUSED --> RUNNING: resume
    PAUSED --> WAITING: resume
    PAUSED --> QUEUED: resume
    RUNNING --> SUCCEEDED
    RUNNING --> FAILED
    QUEUED --> CANCELLED: cancel
    QUEUED --> CONVERTED: convertQueuedToSteer
    RUNNING --> CANCELLING: cancel
    WAITING --> CANCELLING: cancel
    PAUSED --> CANCELLING: cancel
    CANCELLING --> CANCELLED: 未完成的工作已结清
    SUCCEEDED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
    CONVERTED --> [*]
```

之所以有 `PAUSING` 和 `CANCELLING`，是因为请求停止不等于已经停止。Brain 必须走到一个进度已被记录的位置，已经派发的工具也必须报告它做了什么。没有人在执行的 Turn 会立刻从 `PAUSING` 进入 `PAUSED`。`resume` 让暂停的 Turn 回到它本来应处的状态。

### 各个操作在什么状态下可用

每个操作都带一个自己的请求 ID。返回的是回执：它确认操作已被记录，不代表已经生效。最后一列说明观察什么来确认效果。

| 操作 | Turn 处于什么状态时被接受 | 效果 | 怎样确认 |
| --- | --- | --- | --- |
| `session.submit(requestId, input)` | 任意。它创建一个新的 Turn | 一个 `QUEUED` 的 Turn，排在该 Thread 已有的 Turn 之后 | 返回的 Turn 句柄，事件 `turn.queued` |
| `turn.steer(requestId, text)`、`turn.inject(...)` | 活动状态，且没有在取消中 | 输入在 Agent 下一次可以接收的位置加入。正在进行的模型请求不会被打断 | 事件 `signal.applied` |
| `turn.withdraw(...)` | 活动状态，且该输入尚未被应用 | 移除等待中的输入 | 事件 `signal.withdrawn` |
| `thread.editQueuedInput(requestId, turnId, inputRevision, input)` | `QUEUED` | 替换输入，保留它的消息 ID 和位置 | 结果里新的 `inputRevision` |
| `thread.convertQueuedToSteer(requestId, sourceTurnId, targetTurnId, inputRevision)` | 源 Turn 为 `QUEUED`，目标 Turn 处于活动状态 | 排队中的输入变成对目标 Turn 的指导。源 Turn 以 `CONVERTED` 结束 | 事件 `turn.converted` |
| `turn.respond(requestId, interactionId, answer)` | `WAITING`、`PAUSING` 或 `PAUSED`，且该交互待处理 | 记录对审批或提问的答复 | 事件 `interaction.resolved` |
| `turn.respondTool(...)` | 正在等待由客户端提供的结果 | 记录工具结果 | 事件 `tool.result.accepted` |
| `turn.pause(requestId)` | 活动状态 | 先 `PAUSING`，到达安全边界后 `PAUSED`。已派发的工具继续运行 | 状态 `PAUSED`，事件 `turn.paused` |
| `turn.resume(requestId, expectedRevision)` | `PAUSED`，且 revision 是你观察到的那一个 | Turn 继续。待处理的审批和运行中的工具仍然有效 | 事件 `turn.resumed` |
| `turn.cancel(requestId)` | 任意活动状态 | `QUEUED` 立刻以 `CANCELLED` 结束。其他状态先进入 `CANCELLING`，直到未完成的工具结清 | 状态 `CANCELLED`，事件 `turn.cancelled` |
| `turn.await(timeout)` | 任意 | 等待终态。超时结束的是这次等待，Turn 不受影响 | 返回的 `TurnView` |

不适用的操作会以带错误码的 `DurableException` 失败。`CONFLICT` 涵盖 Turn 已经是终态、revision 已经不是最新，以及用不同内容复用了请求 ID。`NOT_FOUND` 表示 Session、Thread 或 Turn 不存在。用相同的请求 ID 和相同的内容再发一次，返回的是原来的回执，所以响应丢失后的重试是安全的。

控制操作可能和任务完成发生竞争。`steer` 恰好在 Turn 结束时被受理的话，回执存在，输入却不会被应用。请重新读取 Turn，不要假定它已经生效。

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
