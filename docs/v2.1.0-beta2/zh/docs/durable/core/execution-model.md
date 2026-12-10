---
title: "Session、Thread、Turn 与 Run"
description: "选择业务会话、上下文和排队范围，按 Run 和 Step 定位一次真实执行。"
en_link: /v2.1.0-beta2/en/docs/durable/core/execution-model
---

一个业务工单可以对应一个 Session。客服和财务在同一上下文追加要求时，向同一 Thread 提交 Turn。独立调查需要单独的上下文和队列时，再创建一个 Thread。页面和业务数据库保存 Turn ID；排查模型为何又调用了一次时，再下钻到 Run 和 Step。

## 任务与执行身份

| 对象 | 范围与用途 | 何时保存这个 ID |
| --- | --- | --- |
| Session | namespace 下的一次业务会话，含主 Thread 和公共时间线。 | 用工单号或会话号作为 sessionId，供客户端重开会话。 |
| Thread | 一个固定 Agent 定义、持续上下文和 FIFO 队列。同 Session 的不同 Thread 可并行。 | 主对话用 main；并行调查、独立上下文或子 Agent 使用其他 threadId。 |
| Turn | 一次被持久受理的任务。一个 Turn 可以经历多轮推理和多次接管。 | 保存 turnId 用于观察、审批与取消。提交回执丢失时，凭同一 Thread 的原 requestId 和原输入找回。 |
| Run | 一次真实的 Agent 调用。接管同一 Turn 时，可以产生新的 Run。 | 排查某次调用或统计模型用量时使用 runId。 |
| Step | 一个 Run 中的执行步骤，关联发出的模型请求、工具调用或结果应用。 | 使用 runId 和 stepId 定位具体中断位置。 |

恢复保留 Session、Thread 和 Turn 身份。替换宿主发起调用时创建新的 Run 和 Step，
不会新建用户任务。普通应用使用 Session 的主 Thread 即可；需要独立上下文或持久子 Agent
时再创建其他 Thread，不要为每次重试或重连创建 Thread。

## 用另一个 Thread 执行独立工作

```java
var research = conversation.createThread("research", "assistant");
research.submit("research-1", "查找相关故障案例");
// 后续请求复用这个 Agent 的上下文。
conversation.getThread("research").submit("research-2", "比较这些案例的处理方案");
```

不同 Thread 可在宿主容量范围内并行运行，各自拥有历史、检查点和队列。
能在 Session 事件中观察其他 Thread，不代表其对话会自动进入当前 Agent 的上下文。
父 Agent 需要等待子任务结果时，使用 [Durable 子委派](/v2.1.0-beta2/zh/docs/durable/super-agent/orchestration)。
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

## 查询 Run 和 Step

一个 DurableTurn 对应一次持久逻辑任务。原生 AgentRun 是一次进程内调用，与 Durable 的
RunView 使用同一个 runId；StepView 记录该 Run 内的步骤。恢复保留 turnId，创建新 Run/Step。
通过 `turn.listRuns(cursor, limit)`、`turn.getRun(runId)`、`turn.listSteps(runId, cursor, limit)`
和 `turn.getStep(runId, stepId)` 查询执行历史；这些查询不启动 Agent。
