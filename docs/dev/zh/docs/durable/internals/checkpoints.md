---
title: "Harness 上下文与 Checkpoint"
description: "从 Thread 的私有日志重建 AgentState，区分自动接管、历史恢复和分叉。"
en_link: /dev/en/docs/durable/internals/checkpoints
---

一轮工具调用完成后，客户端能看到结果，Agent 进程却在下一次推理前退出。新实例怎样知道模型已经说过什么、该把结果交给谁、是否还要执行工具？

**Durable 记录任务进行到哪里，Harness 解释在这个位置怎样继续推理。** 连接两者的是适配器。下面以 `AgentScopeAdapter.forHarness(...)` 为例。其他框架能恢复哪些状态，取决于[适配器提供的恢复边界](/dev/zh/docs/durable/index#框架适配)。

## 日志与检查点的存储格式

使用 `RecordObjectStore` 时，序列化后超过 8 KiB 的日志条目和检查点按内容分块。同一 Session 内可以复用相同的块。追加日志或恢复检查点时，新块与引用在同一事务中提交，回滚不会留下新块。冷回放时，同一页的多条记录按层批量读取缺失的索引和数据块。页内分块记录的序列化内容合计超过 64 MiB 时，分组处理。文件、S3 和 OSS 对象存储仍使用原有的整对象路径。

新版本可读取旧数据。旧版本无法读取分块记录，升级时应先停止旧写入端，升级所有读写节点后再恢复写入。回滚到旧版本前需恢复升级前的备份。清理历史记录时，只有确认没有其他日志或检查点引用某个块后才能删除它。

## 同一次执行留下哪些状态

`HarnessAgent` 在内存中维护 `AgentState`。其中的 `context` 包含当前保留的消息，状态还包括摘要、迭代位置、权限和工具上下文。每次请求模型前，Harness 根据预算、指令、工具定义和可用材料组装本次输入。模型看到的内容可能比会话历史短，也可能包含临时加入的材料。

```mermaid
flowchart TB
    H["HarnessAgent · AgentState"] -->|"记录推理、工具与状态"| A["AgentScopeAdapter"]
    A -->|"BackendThreadJournal"| C["一次 Commit"]
    C --> J["原生 Journal<br/>状态快照与执行事件"]
    C --> R["Thread 与 Turn<br/>恢复位置、工具与等待"]
    C --> E["公开事件<br/>消息、进度和待办"]
    J -->|"重建上下文"| N["接手实例"]
    R -->|"判断下一步"| N
    E -->|"快照与游标"| UI["客户端"]
```

| 记录 | 保存的内容 | 用来回答什么问题 |
| --- | --- | --- |
| 原生 Journal | 每个 Thread 的有序执行记录，包括已应用输入、模型回复、工具派发与结果、原生状态快照 | 哪些执行事实已经提交？ |
| 原生 Checkpoint | Journal 中的 `state/checkpoint` 事件携带序列化的 `stateJson`，以及适用的 `executionPosition` | 上一次保存的 Agent 状态和推理位置是什么？ |
| Durable 的 Thread 检查点 | 适配器写入格式、日志位置、提交标识和适用的工作区版本。后端另存绑定、摘要和定位原生日志的锚点 | 该用哪个版本的适配器，去哪里找原生状态？ |
| Turn 的执行记录 | 原输入、Run、Step、未消费的信号、工具结果及其应用状态 | 当前任务为什么停下，还缺少什么？ |
| 会话快照与事件 | 可公开的消息、任务、工具和交互投影 | 客户端重连后应显示什么？ |

因此，直接读取 Thread 的检查点元数据看不到完整对话。真正的 `AgentState` 保存在原生日志的状态事件中。`session.snapshot()` 用来恢复页面，不能据此还原模型执行现场。工具私有的阶段检查点和应用自己的 `ThreadState` 另有用途，见[工具执行与结果应用](/dev/zh/docs/durable/internals/tool-recovery)。

## Harness 怎样写入 Durable

应用注册一个创建 Harness builder 的工厂。每次调用时，适配器启用原生日志，并安装与当前 Thread 绑定的 `ThreadJournalStore`。Harness 仍通过自己的 `InvocationRecorder` 记录执行过程，写入目标由 `BackendThreadJournal` 接到 Durable 的存储事务。

例如，Harness 保存一条包含工具结果的状态快照。适配器找到上下文中对应 `callId` 的有效结果，将原生日志追加、检查点位置、结果已应用标记和本批公开事件一起交给后端。**只追加执行事件的批次可以保留原检查点。** 因此日志末尾可能还有检查点之后的新事实。详见[原子提交与执行租约](/dev/zh/docs/durable/internals/commits-and-leases)。

跨实例部署时，新实例需要连接同一持久后端并提供兼容的 Agent 工厂。使用该适配器时，无需再从普通 `AgentStateStore` 手工加载同一段对话，也不要把 `session.history(...)` 里的消息重新作为用户输入提交。

## 新实例从哪里读起

1. **取得本次执行视图。** Runtime 认领队首 Turn，读取 Thread 绑定、输入、检查点、日志分支和上界，以及未消费的信号、工具记录和阶段进度。这组数据称为 `Frame`。Runtime 先核对未完成的外部执行。
2. **读取原生日志。** 适配器校验状态格式，按认领时确定的范围分页读取日志，并检查序号连续性。前一 Turn 成功结束且有原生锚点时，后端可以把下次读取起点推进到该状态事件之前。这样仍会读到基线，无需从第一条消息开始重放。
3. **重建工作状态。** `JournalProjection` 读取最近的状态基线，恢复 `AgentState` 和执行位置，并核对日志里的工具事实。如果已有 `action/end`，但上下文里仍有对应的未完成调用，投影可以补入缺失的有效结果。结果不确定时要先核实。
4. **交回尚未应用的输入。** 适配器检查 `input/applied`、待办和已提交的答复。已应用的请求无需再次注入。需要继续调用 Agent 时，工厂创建新的 Agent 实例，在原 Thread 和 Turn 上开始新的 Run。

假设日志中先有包含工具调用 `C1` 的检查点，随后记录了 `C1` 的成功结果，进程在写入下一份快照前退出。接手时，模型仍能拿到这条结果。若日志只到 `tool/dispatch`，框架只知道调用已经派发，此时要按[工具恢复规则](/dev/zh/docs/durable/internals/tool-recovery)确认实际结果。

## 为什么有几个不同的“位置”

一次提交可以写入多条原生事件，也可以只追加事件而不更新检查点。以一次包含工具审批的 Turn 为例，下面三个数字可以同时成立。

| 位置 | 示例值 | 使用者 |
| --- | --- | --- |
| `CheckpointMetadata.position()` | `7` | 这是 Thread 的第七个历史检查点。显式 `restore` 和 `fork` 使用这个值 |
| `journalAnchor` | `52` | 原生 `state/checkpoint` 位于日志第 52 条，读取基线要包含这条事件 |
| `journalPosition` | `55` | 这份检查点所关联的日志范围截至第 55 条。基线之后还有三条执行事件 |

新实例根据锚点找到保存的状态，再处理后续事实。客户端重连则使用[会话事件游标](/dev/zh/docs/durable/features/session-events)。这些位置分别计数，不能用 Run 编号、Turn 修订号或 SSE 游标代替检查点位置。

## 上下文压缩会影响恢复吗

[上下文压缩](/dev/zh/docs/durable/features/context-compaction)改变后续推理使用的材料。已写入原生状态的摘要和保留消息会一起恢复。只在某次请求组装时裁剪的内容，由下一次请求按预算重新选择。压缩不会撤销已提交的工具调用，也不会把公开会话历史改写成一条摘要。

大结果若只在上下文中保留引用，接手实例仍需访问对应的对象或工作区。恢复一条文件路径无法恢复已删除的文件。

## 主动选择历史位置

故障接管由 Runtime 继续原 Turn。只有应用希望回到过去的对话状态或探索另一条路径时，才需要显式选择历史检查点。

| 操作 | API | 条件和影响 |
| --- | --- | --- |
| 查找位置 | `thread.checkpointHistory(after, limit)` | 按位置列出元数据、结清标记和当前宿主上的恢复条件 |
| 在原 Thread 恢复 | `thread.restore(position, expectedPosition, requestId)` | 目标空闲且当前位置等于预期值。遇到并发冲突时重新读取位置 |
| 在已有 Session 分叉 | `thread.fork(position, targetThreadKey, requestId)` | 目标在同一命名空间，使用源 Thread 的绑定和新的原生基线 |
| 分叉到新 Session | `thread.forkSession(position, targetKey, requestId)` | 新会话、主 Thread 和恢复基线一起创建 |

显式恢复会验证检查点摘要、版本、已结清标记及原生状态中的工具结果。带委派权限限制的子 Thread 拒绝公共恢复与分叉。

**自动接管与显式恢复的注册方式不同。** `.harness(...)` 注册的适配器可以继续中断的 Turn。若要调用 `restore`、`fork` 或 `forkSession`，受理请求的 Runtime 还要用同一个 Harness 名称注册 `.checkpoints(...)`。仅提供 API 的进程也要[注册检查点处理器](/dev/zh/docs/durable/applications/managed-agents/custom-service)，无需构造 Agent。

沿用[快速开始](/dev/zh/docs/durable/quickstart)的 `backend` 和 `adapter`，导入 `io.agentscope.durable.codec.agentscope.AgentScopeCheckpoints`，把 Runtime 初始化改为以下写法。

```java
var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("quickstart-demo", "v1", adapter)
        .checkpoints("quickstart-demo", AgentScopeCheckpoints::restore)
        .build();
runtime.start();
```

**怎样选择恢复点？** `thread.checkpointHistory(after, limit)` 按位置递增返回历史记录。第一页从 `0` 开始，下一页用上一页最后一条的 `metadata().position()` 转成 `long` 作为 `after`。原有的 `thread.checkpoints(...)` 仍只返回元数据。两个接口都不会向客户端返回私有状态。

`settled()` 表示执行是否已在该位置结清。终态提交可能沿用原位置，收到终态事件后请刷新最后一页。`eligibility()` 说明能否将该位置作为显式恢复或分叉的候选。

| 值 | 含义 |
| --- | --- |
| `CANDIDATE` | 可以尝试。实际恢复时仍要校验原生状态、权限、目标绑定和位置 |
| `UNSETTLED` | 执行尚未结清。自动接管可以继续原任务，显式分叉会返回 `CONFLICT` |
| `RESTRICTED` | 子任务受委派策略限制，即使结清也不能恢复或分叉 |
| `INCOMPATIBLE_BINDING` | 检查点版本或绑定与源 Thread 不匹配 |
| `RESTORER_UNAVAILABLE` | 受理查询的 Runtime 未注册对应 Harness 的恢复处理器 |

下面沿用快速开始的 `session`，假设所有位置都在第一页，选择最新的候选位置创建分支。没有候选时，界面应禁用分叉操作。

```java
import io.agentscope.durable.DurableTypes.CheckpointEligibility;

var thread = session.mainThread();
var checkpoints = thread.checkpointHistory(0, 100);
long checkpointPosition = checkpoints.stream()
        .filter(cp -> cp.eligibility() == CheckpointEligibility.CANDIDATE)
        .mapToLong(cp -> Long.parseLong(cp.metadata().position()))
        .max().orElseThrow();
var branch = thread.forkSession(
        checkpointPosition, new SessionKey("demo", "alternate"), "fork-alternate");
branch.submit("alternate-1", "探索另一种方案。");
```

这里 `session` 属于 `demo` 命名空间。创建回执丢失时，沿用源位置、目标标识和请求号重试。若目标已由其他请求创建，则返回冲突。新分支继承原生上下文和检查点关联的私有资源。源会话的公开事件、Turn 队列和业务 `ThreadState` 不会复制到新会话。在原 Thread 上恢复也不会把业务键回滚到历史值。已经完成的付款、发送的邮件和外部文件修改仍然有效。
