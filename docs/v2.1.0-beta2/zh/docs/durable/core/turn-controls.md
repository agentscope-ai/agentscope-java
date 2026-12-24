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
