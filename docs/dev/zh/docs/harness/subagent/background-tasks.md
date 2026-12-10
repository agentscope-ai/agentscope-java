---
title: 后台任务
description: 在等待子 Agent 和让它后台运行之间做选择，收集结果，并在任务完成时唤醒空闲的主 Agent。
en_link: /dev/en/docs/harness/subagent/background-tasks
---

同步委派会让主 Agent 的回复一直等到子 Agent 给出答案。三十秒的查询适合这样做，十分钟的分析就不适合。本页说明一次委派怎样变成后台任务、结果怎样回到主 Agent，以及主 Agent 的模型用哪些工具查看进展。

概览里[跟着一个任务走过了所有可能的结果](/dev/zh/docs/harness/subagent#一次委派的完整过程)。还没看过那张表的话，先看它。

## 同步还是后台？
主 agent 通过 `agent_spawn` 创建子 agent，关键是 `timeout_seconds`：

- `timeout_seconds > 0`（默认 30，最大 600）—— **同步**调用，主 agent 在这一步 block 等待结果，结果作为工具结果返回。默认超时后会 **promote** 成后台任务（`status: timeout_promoted` + `task_id`），子 agent 继续跑。
- `timeout_seconds = 0` —— **后台**调用，立即返回一个 `task_id`，子 agent 在后台跑。

`agent_spawn` 和 `agent_send` 都支持按任务设置可选布尔参数 `wake_on_completion`。

- 省略参数时沿用宿主的行为。没有该字段的旧任务记录也一样。
- 设为 `true` 时，任务结束后可为处于空闲状态的父会话开启新一轮。宿主需要允许完成回调，并接入 `MessageBus` 和 `WakeupDispatcher`。当前轮次如果在后续推理中已读取结果，调度器会跳过唤醒。若最后一次模型调用已先开始，调度器可在会话空闲后启动后续轮次。
- 设为 `false` 时跳过唤醒。任务状态和结果仍可通过 `task_output` 查询，后续推理也仍可接收结果。

当 `asyncToolTimeout` 将调用转入后台时，子 Agent 的受理回执或同步超时转后台回执仍可从收件箱读取，由子任务终态结果决定是否唤醒。同一批次里的其他工具仍可唤醒会话。使用五参数完成回调的自定义仓库应传回任务提交时的 `RuntimeContext`。支持任务恢复的仓库可持久化策略，并通过六参数回调传入。

在 Durable 模式下，用 `SubagentDeclaration.async(...)` 在 `HarnessAgent.definition(...)` 上声明 Worker，向运行时注册根定义即可安装 Job 工具并支持恢复。参见 [Durable Harness](/dev/zh/docs/durable/super-agent/jobs#独立运行的-job)。

使用共享工作区总线时，先升级调度器和读取完成收件箱的 Harness 进程，再升级发布完成结果的进程。升级期间仍会处理旧唤醒队列中的记录。

本地任务同步超时后转入后台，或远程任务在同步等待超时后继续运行时，此设置同样生效。应用在运行上下文中设置的 `TaskRepository.SUPPRESS_COMPLETION_CALLBACK` 优先级更高，会抑制入箱提示和唤醒，已保存的结果仍可读取。

本地子代理返回 `GenerateReason.MAX_ITERATIONS` 时，结果标注 `status: max_iterations`，明确说明已有内容只是部分结果，保留全部文本和文档引用。这同时适用于同步回复、后台结果以及超时转后台的结果。工具结果仍为成功，后台任务生命周期仍为 `COMPLETED`，表示执行已返回，不代表请求的工作全部完成。其他回复和继承的轮数预算不变。远程任务若协议未提供生成原因，不从回复文本猜测终止原因。

**通过 `RuntimeContext` 强制同步。** 应用侧可在当前调用的 `RuntimeContext` 里放入 `AgentSpawnTool.CTX_FORCE_SYNC = true`，覆盖 LLM 的异步选择；可选再放 `CTX_FORCE_SYNC_TIMEOUT_SECONDS` 指定硬超时（秒）：

```java
RuntimeContext ctx = RuntimeContext.builder()
    .sessionId("s-1")
    .put(AgentSpawnTool.CTX_FORCE_SYNC, true)
    .put(AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS, 120) // 可选；覆盖 LLM 的 timeout_seconds
    .build();
```

开启后：

1. 若设置了 `CTX_FORCE_SYNC_TIMEOUT_SECONDS`，它会**完全覆盖** LLM 的 `timeout_seconds`（`<=0` 回退到 30s，上限 600s）。
2. 未设置时，LLM 传的 `timeout_seconds=0` 会被改写成默认同步超时（30s），**不会**提交后台任务；LLM 传的正数超时仍生效。
3. 同步等待超时后返回 `status: timeout` 并中断子 agent，**不会** promote 成后台 `task_id`。

`agent_send` 同样遵守该开关。同一轮里多个强制同步的 `agent_spawn` 仍可按 Toolkit 默认并行推进。

如果一个目标可以拆成多个互不依赖、资源不冲突的子任务，主 agent 可以在同一轮 reasoning 里发起多个同步子 agent 调用。Toolkit 默认启用工具并行（`ToolkitConfig.parallel=true`），因此在 `ReActAgent` 与 `HarnessAgent` 上这些同步调用都会并行推进；主 agent 会等这一批工具结果都返回后再进入下一轮推理，相当于一次同步 fan-out / fan-in。若需串行执行工具，可传入 `ToolkitConfig.builder().parallel(false).build()` 构建的自定义 `Toolkit`。

任务拆解时先画清楚独立性和依赖图：没有依赖边的节点适合交给多个子 agent 并行；有依赖关系的节点要等上游结果后再派发或合并。短任务、关键路径任务适合同步等待或先用 barrier 等齐，用于继续推理；长任务可以用后台模式先跑，主 agent 继续处理其他工作，后续再取结果合并。

### 后台任务自动反向通知

使用默认的工作区任务仓库时，静态和动态子 agent 的终态结果都会在父 agent 的下一次推理请求中以聚合提醒交付：

```
<system-reminder>
1 background subagent task has completed since your last turn. These results are now part of your conversation history.

<task id="xxx" state="completed" agent="research-analyst">
<task_result>
...
</task_result>
</task>
</system-reminder>
```

消息总线发出结果就绪信号，用于唤醒空闲会话和无参数的 `wait_async_results()`。配置了消息总线时，收件箱提醒携带一份结果正文，供旧节点读取，也可在任务仓库缺少终态结果时兜底。Harness 优先使用仓库结果，同一次请求中每个任务只注入一份结果。历史压缩和超窗重试会保留待交付的提醒。模型成功处理包含提醒的请求后，Harness 将提醒保存到会话历史，并确认从仓库交付的任务。支持完成回调的自定义任务仓库可以通过收件箱交付结果。

自动交付和等待屏障会附上此次返回的完整结果。任务状态摘要用于查看执行状态。需要实际输出时，可以用 `task_output` 获取完整结果。

消息总线通知会区分 `FAILED` 任务和正常完成，并报告固定的错误类别（执行失败），而非可能包含敏感数据的原始异常消息；完整错误仍可通过 `task_output` 从任务记录中获取。取消的任务会按持久化的终态播报为 `CANCELLED`。终态未能持久化时不播报任何终态：已完成任务的结果仍会附带"未落盘"提示送达一次，未落盘的失败或取消则不播报。五参数 `TaskRepository.TaskCompletionCallback` 保持兼容；通过同一个 `setCompletionCallback` 方法注册 `TaskRepository.TaskSettledCallback`（需要开发版本，`2.1.0-beta2` 中没有）可获取状态、错误详情及任务的 `wake_on_completion` 策略。自定义任务仓库应在持久化终态后调用 `onSettled`；旧的 `onCompleted` 调用保留 null 结果表示失败的约定，但无法提供错误详情。

### 后台任务工具

子 agent 的生命周期背后由两组工具配合完成：

| 工具 | 职责 |
|------|------|
| `agent_spawn` | 创建子 agent，可选地执行任务（同步或后台） |
| `agent_send` | 向已存在的子 agent 追加消息 |
| `agent_list` | 列出当前活跃的子 agent 实例 |
| `agent_release` | 释放空闲的可复用子 agent，并使其句柄失效 |
| `task_output` | 通过 `task_id` 获取后台任务结果（阻塞或非阻塞） |
| `wait_async_results` | 等待后台结果到达；可按 `task_ids` 等指定任务全部完成，或用 `wait_all=true` 等待当前 session 未完成任务快照全部完成 |
| `task_cancel` | 取消正在运行的后台任务 |
| `task_list` | 列出所有后台任务及其当前状态 |

`agent_spawn` / `agent_send` 管理子 agent **实例**（创建、复用、通信）；`task_output` / `wait_async_results` / `task_cancel` / `task_list` 管理后台**任务结果**（查状态、取结果、等待、取消）。两者的桥梁是 `task_id`——在 `agent_spawn` 或 `agent_send` 使用 `timeout_seconds=0` 时返回。

> 自动交付已提供所需结果时，无需额外读取。它们主要用作逃生口：在反向通知触发前主动检查进度、等待一组必须同时拿齐的结果、取消不再需要的任务、或者在对话压缩后恢复任务状态。

自动交付和等待工具会返回各结果的完整正文。任务状态摘要用于说明执行状态，需要实际结果时可通过 `task_output` 读取。

`task_output` 返回已完成任务的完整结果。

异步结果有三种常用收集方式：

- **主动通知**：接入自动交付时，子任务完成后的结果可在后续 reasoning 前通过 `<system-reminder>` 注入。
- **指定任务检查**：用 `task_output(task_id, block=false)` 主动查看某个任务的当前状态或终态结果。
- **等待 barrier（必须等齐时优先）**：用 `wait_async_results(task_ids="id1,id2")` 或 `wait_async_results(wait_all=true)`。barrier 模式会等到集合终态，并**把各任务结果直接写进本次工具返回**，主 agent 可立刻继续推理。`wait_all=true` 以调用开始时的未完成任务快照为准，等待期间新创建的任务不会加入 wait set。

> **遗留 inbox-any**：不传 `task_ids` 且不传 `wait_all` 时，`wait_async_results` 只等到 inbox 中**任意一条**消息到达就返回，这不是 wait-all。需要一组任务全部完成时，请用 `task_ids` 或 `wait_all=true`。

## 异步任务的存储位置
后台任务的状态默认写到 `workspace/agents/<parentAgentId>/tasks/<sessionId>.json`。这意味着：

- 在共享存储模式（多副本）下，任意节点都能读到任务状态；
- 任务执行**粘在创建节点**，但完成结果会被任意节点读到、并能正常推送回父 agent；
- 想取消可以从任意节点调 `task_cancel`——执行节点轮询取消标记后中止。

## 唤醒与重启

后台任务有两件事由应用决定，不由本页的工具决定。

- **唤醒空闲的主 Agent。** 已完成的结果会在主 Agent 的下一个推理步骤送达，不需要任何接线。没有人和主 Agent 对话时要主动开始一个新的轮次，就需要 `WakeupDispatcher`，见[应用需要提供什么](/dev/zh/docs/harness/subagent#应用需要提供什么)。
- **重启。** 本地后台任务在发起它的进程里运行，不会换一个进程继续。[重启之后：三种不同的保证](/dev/zh/docs/harness/subagent#重启之后三种不同的保证)列出了哪些内容能保留下来。必须在重启后继续的工作，应当交给 [Durable Job](/dev/zh/docs/durable/super-agent/jobs)。

## 相关文档

- [子 Agent 概览](/dev/zh/docs/harness/subagent) — 一次委派的完整过程
- [追加消息、复用与暴露给用户](/dev/zh/docs/harness/subagent/reuse) — `agent_send` 与可复用的子 Agent
- [Durable Job](/dev/zh/docs/durable/super-agent/jobs) — 重启后仍能继续的委派工作
