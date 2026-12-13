---
title: "持久运行"
description: "了解客户端断线、Agent 实例退出和工具长时间运行时，同一个 Turn 如何继续执行。"
en_link: /dev/en/docs/durable/features/durable-execution
---

`submit` 成功返回后，Durable 已将请求保存为一个 **Turn**。每到一个可恢复的位置，Durable 就把执行进度、等待条件或工具结果写入持久后端。用户可以离线，Agent 实例可以更换，长时间运行的工具也可以在独立环境中完成工作。用户始终通过同一个 `turnId` 查询进度、取回答复。

各框架都可以接管原 Turn。下文以 `AgentScopeAdapter` 为例，其他框架能复用的中间结果见[框架适配对照表](/dev/zh/docs/durable/index#框架适配)。

例如，用户让 Agent 运行一组回归测试并分析失败原因。测试耗时半小时，期间用户关闭了页面，服务也进行了一次滚动发布。

| Turn 状态 | 任务进展 |
| --- | --- |
| `RUNNING` | 用户提交请求后关闭页面。实例 A 继续分析请求，决定运行测试。 |
| `WAITING` | 沙箱独立运行测试。A 交还执行权，随后在滚动发布中下线。 |
| `RUNNING` | 测试结果已保存。实例 B 接手原 Turn，分析失败原因。此时用户仍然离线。 |
| `SUCCEEDED` | B 保存最终答复。用户重新打开页面，直接查看测试结果和分析。 |

## 客户端断开后，任务继续执行

用户关闭页面、SSE 连接断开或 `await(timeout)` 超时，都只会结束这次订阅或等待。正在推理的 Agent 和已启动的独立工具可以继续工作。若要停止任务，应用需要显式请求取消。

应用保存 `SessionKey`、Thread ID 和 Turn ID 后，用户可以在另一台设备上打开原任务。页面通过[会话事件](/dev/zh/docs/durable/features/session-events)读取当前快照，再订阅后续变化。任务已完成时，用户可以直接读取最终答复。任务正在等待审批时，有权限的用户可以处理原审批请求。断线期间的实时输出片段可能无法补播。

如果应用在收到 Turn ID 前断线，可以在同一 Thread 中用原请求 ID 和相同输入重试，找回已受理的 Turn。

## Agent 进程退出后，其他实例自动接管

上例中，实例 A 在等待测试结果时已经交还执行权。如果 A 在推理中突然退出，Durable 则通过**租约**决定 B 何时可以接手。租约是持久后端授予执行实例的限时许可，只有持有当前有效租约的实例才能提交 Agent 的执行进度。

1. **原实例释放租约或租约到期。** A 执行期间定期续约。滚动发布时，应用可以调用 `runtime.drain(timeout)` 停止领取新任务，让当前调用在下一个可恢复的位置交还执行权。如果 A 突然崩溃，续约停止，其他实例需要等原租约到期。
2. **其他实例自动认领就绪任务。** 每个执行实例在启动时调用一次 `runtime.start()`，随后由调度器发现可推进的 Turn。无 MQ 时，Runtime 扫描后端的就绪记录。使用 RocketMQ 时，调度器通过消息通知实例。即使多个副本同时发现该 Turn，也只有一个能取得新租约。后端会拒绝 A 使用旧租约提交的更新。
3. **接手实例从已提交的位置继续。** B 取得租约后，适配器根据原 Thread 的执行日志和[检查点](/dev/zh/docs/durable/internals/checkpoints)恢复 Agent 上下文。如果 A 已保存完整的模型回复，B 可以直接处理回复中的工具调用。如果直连模型只输出了部分文字，B 可能需要重新发起这一轮推理。

**已有副本和新启动的实例都可以接手。** 接手实例需要连接同一持久后端，支持原 Thread 绑定的 Agent 名称、定义版本和状态版本，并能访问所需的工作区、工具和数据。所有执行实例都离线时，下一步会等到兼容实例上线并有空闲容量。如果 API 服务仍然可用，用户仍能查到最后一次提交的进度。

故障接管由 Runtime 自动调度，用户无需重发消息。等待审批或工具结果的 Turn 仍需满足原来的等待条件。只有主动暂停的 Turn（`PAUSED`）才需要调用 `turn.resume(...)`。重试次数和失败处理见[中断与恢复](/dev/zh/docs/durable/features/interruption-recovery)。

## 独立工具完成后，结果回到原 Turn

**Turn 处于 `WAITING` 时，沙箱中的测试可以同时处于 `RUNNING`。** Runtime 在派发前保存工具调用、外部执行 ID（`executionId`）和 Agent 的恢复位置。测试由沙箱独立执行，实例 A 可以结束本次 Agent 调用，处理其他工作或下线。

测试结束后，执行器可以主动回传结果，Runtime 也可以通过支持查询的执行器按原执行 ID 取回结果。Durable 把结果保存到原工具调用上。所需结果到齐后，调度器会再次安排原 Turn 执行，实例 B 将测试结果加入上下文，继续分析。

**保存完整结果后，Agent 可以直接读取记录，无需重新连接沙箱。** 如果结果中只有测试报告的文件引用，还需保留引用指向的文件。

如果工具结果尚未保存，能否继续取决于[工具执行环境](/dev/zh/docs/durable/features/tool-execution)。

| 执行环境 | 中断后能恢复什么 |
| --- | --- |
| 独立沙箱或远程服务 | 如果原环境和执行记录仍可访问，执行器可以重新连接并跟踪原作业，或取回已完成作业的结果。 |
| Agent 进程内的普通函数 | 进程退出时函数随之停止。Turn 和已提交的进度仍在，函数内存中的计算进度会丢失。只有确认可安全重放的操作才适合重试。 |
| 原环境或执行记录丢失 | 若无法确认外部操作是否已经生效，执行状态可能为 `UNKNOWN`。应按原执行 ID 核实结果，避免重复执行有副作用的操作。 |

## 查看原任务的进度和执行历史

使用提交时保存的标识查找原 Turn。以下查询只读取持久状态，不会触发接管或启动 Agent。

```java
var session = runtime.getSession(sessionKey);
var turn = session.getThread(threadId).getTurn(turnId);
var progress = turn.progress();
System.out.println(progress.turn().status());
System.out.println(progress.blockers());
```

`progress.blockers()` 说明任务在等什么。用 `turn.taskGraph()` 可以查看模型调用、工具执行和子任务之间的关系。

接管后，**Session、Thread 和 Turn ID 保持不变**。使用 `AgentScopeAdapter` 时，再次调用 Agent 会创建新的 Run，后续步骤会获得新的 Step ID。用 `turn.listRuns(null, 100)` 查看各次调用，用 `turn.listSteps(runId, null, 100)` 查看某次调用的步骤。

<Accordion title="等待工具时，其他请求能否并行执行？">

同一 Thread 按顺序处理 Turn。队首 Turn 等待时，后续请求继续排队。独立工作可以在另一个 Thread 上并行运行。下面复用[快速开始](/dev/zh/docs/durable/quickstart)注册的 Agent 定义。

```java
var research = session.createThread("research", "quickstart-demo");
research.submit("research-1", "查找相关故障案例");
```

每个 Thread 有独立的上下文、检查点和队列。共享文件和沙箱仍需配置访问权限并协调并发写入。如果父 Agent 需要等待子任务的结果，使用[子任务委派](/dev/zh/docs/durable/applications/super-agent)。

</Accordion>

<Accordion title="本地重启与多实例部署需要保留哪些数据？">

[快速开始](/dev/zh/docs/durable/quickstart)中的 `LocalBackend` 使用 SQLite 保存执行记录。重启时打开原数据目录，并保留其中的对象文件。多个实例可以使用[共享 PostgreSQL 后端](/dev/zh/docs/durable/deployment/in-process#将应用部署为多个副本)。自动接管无需额外部署消息队列。

使用 `AgentScopeAdapter.forHarness` 时，工厂每次返回新的 `HarnessAgent.Builder`，适配器为它接入原 Thread 的日志。使用 Durable 工作区时，检查点会记录当前 Turn 使用的资源版本。外部工作区、对象存储和沙箱仍须对接手实例可用。

在这种接入方式下，Harness 不启动本地文件收件箱和本地后台工具注册表。异步输入应提交到 Durable Thread，外部工具和后台委派通过 Durable 执行器派发，让接手实例能够收到原任务的结果。

</Accordion>
