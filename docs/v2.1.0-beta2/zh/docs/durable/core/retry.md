---
title: "接管、重试与结果核实"
description: "设置失败预算、检查任务阻塞原因并核实不确定的工具结果。"
en_link: /v2.1.0-beta2/en/docs/durable/core/retry
---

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
