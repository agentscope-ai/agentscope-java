---
title: "后台 Job 与父任务唤醒"
description: "声明 Worker，让 Router 查询、指导、等待和取消独立 Job。"
en_link: /dev/en/docs/durable/super-agent/jobs
---

需要让 Router 在子任务完成前继续回复时，使用独立 Job。`start_job` 返回受理回执，Router 可结束当前 Turn；同一父 Thread 的后续 Turn 都可以按 Job ID 查进度。

## 独立运行的 Job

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
审批、Turn 状态和远端回执在 AG-UI 终帧之前输出为 `agentscope.*` 自定义事件，事件数据
携带原始 Turn ID 和游标。Run 结束后的变化可通过 Durable 事件流或 Job 查询接口读取。
可在 HTTP Server 示例的 `/jobs.html` 查看 Job、切换子 Turn 和提交审批。该页面读取同一
Durable Backend 上运行的 Agent 创建的 Job。
