---
title: 子 Agent（Subagent）
description: 声明子 agent、同步/后台调用、自动反向通知、远程子 agent、流式转发
en_link: /dev/en/docs/harness/subagent
---

## 作用

让主 agent 把"可独立处理、上下文重、可并行"的任务委派出去，避免主线程膨胀。每个子 agent 都是一个临时实例（本地的 `HarnessAgent` 或远程 stub），跑自己的会话，结果通过工具返回给父 agent。

## 一个最小例子

最简单的用法：把子 agent 的 spec 写到工作区里就行。文件名就是 `agent_id`：

`workspace/subagents/reviewer.md`：

```markdown
---
description: 代码审查专家。当用户需要 review PR、找代码问题、检查代码规范时使用。
---

你是一个专注代码评审的子 agent。请按以下流程工作：
1. 先 read_file / grep_files 收集上下文
2. 给出按文件 / 行号的具体建议
3. 末尾给一个 1-5 的总体评分
```

然后主 agent 就能在推理时调用：

```
agent_spawn agent_id="reviewer" task="review 这次 PR 的所有改动" reusable=false
```

不需要做任何注册。

## 一次委派的完整过程

用户对父 Agent 说“评审这个 PR，告诉我有哪些风险”。评审花多长时间、应用怎样接线，会让这个请求走向几种不同的结果。跟着一个任务走完这些结果，可以看清父 Agent、用户和应用各自看到什么。

```mermaid
sequenceDiagram
    participant U as 用户
    participant P as 父 Agent
    participant C as reviewer（子 Agent）
    participant R as 任务记录
    U->>P: 评审这个 PR
    P->>C: agent_spawn（最多等待 30 秒）
    alt 子 Agent 及时完成
        C-->>P: 结果，作为工具结果返回
        P-->>U: 回答评审结论
    else 等待到期，或 timeout_seconds=0
        P->>R: 记录任务，状态 RUNNING
        P-->>U: 回答：评审正在进行
        C->>R: 结果，状态 COMPLETED
        Note over P,R: 之后
        U->>P: 下一条消息
        R-->>P: 结果附在这次模型请求里
        P-->>U: 回答评审结论
    end
```

| 情形 | 由什么触发 | 父 Agent 的模型看到什么 | 用户什么时候拿到结果 |
| --- | --- | --- | --- |
| **同步** | `agent_spawn` 带正数的 `timeout_seconds`（默认 30，最大 600），并且子 Agent 及时完成 | 子 Agent 的回答，作为工具结果 | 在同一次回复里 |
| **等待到期，转入后台** | 等待结束时子 Agent 还在运行 | `status: timeout_promoted`，带一个 `task_id` 和一条不要再次启动同一任务的说明。子 Agent 继续运行，不会被重新启动 | 在之后的某一轮 |
| **直接在后台启动** | `agent_spawn` 带 `timeout_seconds=0` | 立即返回 `status: accepted` 和一个 `task_id` | 在之后的某一轮 |
| **查询** | 模型调用 `task_output(task_id)` 或 `task_list` | 当前状态，任务结束后还有结果 | 模型查询的时候 |
| **取消** | 模型调用 `task_cancel(task_id)` | 确认信息。任务以 `CANCELLED` 结束 | 不适用 |
| **下一轮送达结果** | 任务已经结束，并且父 Agent 在同一个会话里又运行了一个推理步骤，不论原因是什么 | 一条带结果的提醒附在那次模型请求里，之后保留在对话中 | 在回复用户下一条消息的时候 |
| **在本轮内等待** | 模型调用 `wait_async_results`，带 `task_ids` 或 `wait_all=true` | 结果，在工具结果里 | 等待结束后，在同一次回复里 |
| **空闲时唤醒** | 任务已经结束，没有人在和父 Agent 对话，并且应用运行了唤醒分发器 | 父 Agent 上开始新的一轮，带着结果 | 用户不需要发送任何内容，通过应用用来推送输出的通道收到 |

后台任务有五种状态：`PENDING`、`RUNNING`、`COMPLETED`、`FAILED` 和 `CANCELLED`。

以 `FAILED` 或 `CANCELLED` 结束的任务同样会通知父 Agent，所以父 Agent 在下一个推理步骤就能知道，不需要轮询。

### 应用需要提供什么

下一轮送达不需要任何接线。Harness 在父 Agent 的每个推理步骤检查任务记录，把已经结束、还没有送达的结果附上去。

空闲时唤醒则不同，因为需要有东西去启动一轮没有任何请求发起的执行。Harness 自己不做这件事。应用需要运行一个 `WakeupDispatcher`，把它连到 Agent 使用的同一个消息总线，以及一个能为该会话启动一轮执行的 gateway：

```java
MessageBus bus = new WorkspaceMessageBus(new LocalFilesystem(workspaceDir, true, 10), "/bus");

HarnessAgent agent = HarnessAgent.builder()
        .name("orchestrator")
        .model("dashscope:qwen-plus")
        .messageBus(bus)
        .build();

HarnessGateway gateway = HarnessGateway.create();
gateway.bindMainAgent(agent);

WakeupDispatcher dispatcher = new WakeupDispatcher(bus, gateway);
dispatcher.start();
// ... 关闭应用时调用 dispatcher.close()
```

被唤醒的这一轮没有等待中的 HTTP 请求可以返回输出。请通过你自己的推送路径把它发给用户，例如 [Channel](/dev/zh/docs/harness/channel)。完整程序是 [`agentscope-examples/documentation`](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/documentation/src/main/java/io/agentscope/examples/documentation2/harness/async) 里的 `AsyncSubagentExample`，运行它需要模型的 key。

任务已经结束而父 Agent “没有再回答”时，先确认属于上面哪一种情况。没有分发器时，结果在任务记录里等着，会在该会话的下一轮出现。随时可以用 `task_list` 或 `task_output` 看到它。

### 重启之后：三种不同的保证

“子 Agent 能扛过重启”可以指三件事，它们成立的程度并不相同。

| 保证 | 是否成立 | 条件 |
| --- | --- | --- |
| **任务的状态和结果可以读到** | 是 | 记录是工作区里的文件，位于 `agents/<agentId>/tasks/<sessionId>.json`。任何能看到同一批工作区文件的进程都能读到。已经结束但还没有送达的结果，会在父 Agent 在同一会话里的下一个推理步骤送达 |
| **子 Agent 可以再次被寻址** | 部分成立 | 可复用的子 Agent 记录在父 Agent 的状态里，`agent_send` 会重新创建它。只有声明了持久会话，它自己的对话才会延续。一次性子 Agent 返回之后就无法再寻址 |
| **运行中的任务在另一个进程里继续** | 本地子 Agent 不成立 | 执行留在启动它的那个进程里。这个进程停止，工作就丢失了。记录会一直停在 `RUNNING`，直到任务连续 10 分钟没有上报心跳，之后由一次清扫把它标记为 `FAILED`，原因是 `executor lost`。没有任何机制会重新启动它。远程子 Agent 在它自己的服务器上继续运行，轮询会从保存的地址恢复 |

委派出去的工作必须扛过重启、被另一个节点接管，或者要等上几个小时时，任务本身必须是一条由调度器负责的持久记录。Durable Job 就是这样的记录。在 `HarnessAgent.definition(...)` 上用 `SubagentDeclaration.async(...)` 声明 worker，并让 Agent 运行在 Durable 之下，见 [Durable Jobs](/dev/zh/docs/durable/super-agent/jobs#独立运行的-job)。在 Durable 之下，Job 工具会取代本页的本地任务工具。

## 几种声明方式

子 Agent 声明支持下面三类来源：

| 方式 | 适用 | 怎么配 |
|------|------|--------|
| 内置 `general-purpose` | 通用兜底（镜像主 agent 能力） | 总是有，不需要配 |
| 工作区 spec 文件 | 项目特有的、能版本控制的 | `workspace/subagents/<id>.md` |
| 编程式声明 | 跑时才能确定（远程、动态参数） | `builder.subagent(SubagentDeclaration.builder()...)` |

`DynamicSubagentsMiddleware` 将工作区中的子 Agent 目录及对应 manager 作为调用级快照放入 `RuntimeContext`。不同用户的调用交错执行时，各自保留自己的子 Agent 目录；加载一个用户的声明不会替换另一会话的目录。每次调用应传入已授权的 `userId` 和父 `sessionId`。声明在推理前重新加载，该次模型请求与随后的工具执行共用同一快照。

### 工作区 spec 文件

非递归扫 `workspace/subagents/*.md`，文件名（去掉 `.md`）就是 `agent_id`，**不要**在 front matter 里再写 `name`。

```markdown
---
description: 代码评审专家     # 必填，agent 选择是否委派的关键依据
workspace:
  mode: isolated              # 默认 isolated；shared 表示和父共享工作区
  path: ./defs/reviewer       # 可选；不写就用默认子目录
model: openai:gpt-4o-mini     # 可选；不写就继承父 agent
steps: 8                      # 可选；这个子 agent 单次最多迭代次数
temperature: 0.2              # 可选；覆盖父的 GenerateOptions
top_p: 0.95                   # 可选
hidden: false                 # true 时不出现在 agent 可见列表（仍可程序化 spawn）
mode: subagent                # primary / subagent / all，默认 all；primary 不允许被 spawn
expose_to_user: true          # 可选三态；强制/禁止向用户暴露（不写表示不表态）
enable_pending_tool_recovery: true # 可选；不写则继承父 agent 的恢复配置
tools: [read_file, grep_files]   # 可选；继承工具的白名单
---

你是一个专注代码评审的子 agent。
```

### 编程式声明

```java
HarnessAgent.builder()
    .name("orchestrator")
    .model(model)
    .workspace(workspace)
    .subagent(SubagentDeclaration.builder()
        .name("reviewer")
        .description("代码审查专家")
        .workspace(Path.of("./defs/reviewer"))
        .workspaceMode(WorkspaceMode.ISOLATED)
        .model("qwen3-max")
        .steps(8)
        .tools(List.of("read_file", "grep_files"))
        .build())
    .subagent(SubagentDeclaration.builder()
        .name("remote-researcher")
        .description("远端调研子 agent")
        .url("http://agent-task-server:8080")     // 远程子 agent
        .headers(Map.of("Authorization", "Bearer xxx"))
        .build())
    .build();
```

三种来源互斥：`workspace(...)`、`inlineAgentsBody(...)`、`url(...)` **三选一**。

框架自动构建的本地子 agent（包括 `general-purpose`）会继承父级
`HarnessAgent.Builder.enablePendingToolRecovery(...)` 配置，默认关闭。声明中可用
`.enablePendingToolRecovery(true)` 或 `.enablePendingToolRecovery(false)` 显式覆盖，
`null` 表示继承。工作区 spec 支持 `enable_pending_tool_recovery`，也兼容
`enablePendingToolRecovery` 写法。开启后，新的普通消息会为悬空工具调用补充错误结果，
也适用于从失败会话中重新加载的工具调用。等待人工审批的工具仍须提供审批结果；空输入恢复执行、
调用方补交工具结果的行为保持原有语义。远端 agent 和自定义工厂需自行配置恢复策略。

框架自动构建的本地子 Agent 也继承父级 `disableWebTools()` 配置。默认工厂和按声明构建的工厂都会应用该设置，`general-purpose` 也不例外，因此委派任务不会重新启用父级关闭的 Web 工具。若任务需要联网，应在已授权的父级配置中解决限制，而不是通过子 Agent 绕过。

### 内置 `general-purpose`

不需要写声明文件，总是可用。它的角色是"通用兜底"——能力和主 agent 一致（同样的模型、工具、技能），共享主工作区。适合"主 agent 想隔离上下文跑一个子任务但又懒得专门写 spec"。

## ISOLATED vs SHARED

`workspaceMode` 决定子 agent 的工作区怎么算：

- **ISOLATED**（默认）：子 agent 有自己独立的工作区（如果声明里 `workspace.path` 没写，框架会自动开一个子目录）。子 agent 的运行时状态按"父 sessionId × 用户"分桶——同一用户在不同对话里 spawn 同名子 agent 也互不污染。
- **SHARED**：子 agent 直接用主工作区。适合子 agent 的输出会被父立即读到的情况（例如 `general-purpose`）。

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

消息总线通知会区分 `FAILED` 任务和正常完成，并报告固定的错误类别（执行失败），而非可能包含敏感数据的原始异常消息；完整错误仍可通过 `task_output` 从任务记录中获取。取消的任务会按持久化的终态播报为 `CANCELLED`。终态未能持久化时不播报任何终态：已完成任务的结果仍会附带"未落盘"提示送达一次，未落盘的失败或取消则不播报。五参数 `TaskRepository.TaskCompletionCallback` 保持兼容；通过同一个 `setCompletionCallback` 方法注册 `TaskRepository.TaskSettledCallback` 可获取状态、错误详情及任务的 `wake_on_completion` 策略。自定义任务仓库应在持久化终态后调用 `onSettled`；旧的 `onCompleted` 调用保留 null 结果表示失败的约定，但无法提供错误详情。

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

## 给已存在的子 agent 补一条消息

`agent_spawn` 返回值里有一个 `agent_key`（运行时实例句柄），用它或 `label` 就能后续追加消息：

```
agent_send agent_key="agent:reviewer:abc-123" message="顺便也看下 schema 变更"
```

如果 spawn 时设了 `label`，也可以用 label 来寻址：

```
agent_spawn agent_id="reviewer" task="review 这次 PR" label="pr-reviewer" reusable=true
agent_send label="pr-reviewer" message="顺便也看下 schema 变更"
```

要列当前活跃的子 agent：`agent_list`。

`agent_key`、按 label 追加消息和 `agent_list` 都受调用方用户与父会话的范围限制。其他用户或父会话的句柄不能用于查看或联系该实例；未知 key 与越权 key 返回不可区分的错误。追加消息时若无法定位目标，应在原来已授权的父会话中使用 `agent_list` 查找句柄，而不是切换身份或猜测 key。

## 复用与一次性子 Agent

`agent_spawn` 必须传入 `reusable`。如果父 agent 后续可能用 `agent_send` 继续追问，传
`reusable=true`；实例会保持可寻址，直到调用 `agent_release` 或父 agent 关闭。如果只是一
次性任务，传 `reusable=false`：任务完成、失败、取消，或超时提升为后台任务并进入终态后，
Harness 会关闭子 agent，并删除它的 `agent_key`、label 和持久化 spawn entry。

`reusable=false` 必须携带 `task`，且不能与 `label`、`persistSession` 或 `expose_to_user`
组合；这些选项都意味着后续寻址或复用。对于没有正在执行工作的可复用实例，不再需要时
调用 `agent_release`。有任务在执行时，释放会被拒绝。

## 持久会话

默认每次 `agent_spawn` 都创建新的子 agent 实例和会话——不保留之前调用的上下文。在声明里设 `persistSession(true)` 可以让同一子 agent 在多次 spawn 之间复用：

```java
.subagent(SubagentDeclaration.builder()
    .name("note-taker")
    .description("跨对话轮次积累笔记")
    .persistSession(true)
    .build())
```

开启后，框架会根据 `(parentSessionId, agentId, label)` 生成确定性的 key。如果再次 spawn 同样的组合，就会复用已存在的 agent 实例——对话历史和状态都保留。

服务宿主可以在 `RuntimeContext` 中注入 `SubagentExecution` 来接管子执行。其 `childSessionId` 钩子同时适用于新建和持久 spawn；返回 `null` 时保留框架默认 ID。对于同一持久身份，宿主应返回稳定的 ID。宿主子执行抛出的 `JournalException` 会继续传递给父调用，避免持久存储失败或内部挂起被转换成普通工具结果文本。

可选的 `ownsChildState()` 默认返回 `false`。返回 `true` 的宿主负责持久化子 Agent 的权限与计划状态；Harness 在委派前不会读取或修改本机原型的状态。已有宿主继续使用默认的本机状态传播行为。

## 向用户暴露子 Agent

通常子 agent 对用户是不可见的——它们在幕后作为父 agent 的内部工具运行。通过 `expose_to_user=true`，父 agent 可以把子 agent 暴露为**用户可直接交互的入口**：

```
agent_spawn agent_id="researcher" task="调研 AI 趋势" expose_to_user=true reusable=true
```

这做了两件事：

1. **在 Gateway 里注册子 agent**，使其成为用户可寻址的入口
2. **发出一个 `SubagentExposedEvent`** 到流式事件流中，携带 `subagentId` 句柄

用户客户端收到 `SubagentExposedEvent` 后，就可以直接向子 agent 发消息——完全绕过父 agent：

```java
// 客户端：在事件流中监听暴露的子 agent
chat.sendStream(SendOptions.userId("user-1"), "派一个研究员调查 AI 趋势")
    .doOnNext(event -> {
        if (event instanceof SubagentExposedEvent se) {
            // se.getSubagentId() → 用来直接和子 agent 对话
            // se.getAgentId()    → 子 agent 类型（如 "researcher"）
            // se.getLabel()      → 可选的人类可读名称
        }
    })
    .blockLast();

// 直接向暴露的子 agent 发消息
chat.sendToSubagent(subagentId, "重点关注 LLM agent").block();
```

适合"分支对话"场景：父 agent spawn 一个专家，用户独立地和那个专家继续交流。完整的 Channel 侧 API 见 [Channel — 与暴露的子 Agent 对话](/dev/zh/docs/harness/channel#与暴露的子-agent-对话)。

### 怎么开启

用 `agent.channel(...)` —— bridge 自动接好，零配置：

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("orchestrator")
    .model("dashscope:qwen-plus")
    .build();

// channel() 创建内部 gateway 并自动接好 bridge——expose_to_user 直接可用。
ChatUiChannel chat = agent.channel(ChatUiChannel.create());
```

没有绑定 Channel 时，`agent_spawn` 里的 `expose_to_user=true` 会被静默忽略——子 agent 照常工作，只是不会暴露给用户。多 agent 场景用 `GatewayBootstrap` 的接法见 [Channel — GatewayBootstrap 下暴露子 Agent](/dev/zh/docs/harness/channel#gatewaybootstrap-下暴露子-agent)。

### 用代码控制是否暴露

完全依赖 LLM 传 `expose_to_user=true` 有时不够灵活。你可以从应用代码侧覆盖这个决策，有两种方式，最终生效值按以下优先级解析（从高到低）：

1. **`RuntimeContext` 按调用覆盖** —— 作用于当前这次调用里的所有 `agent_spawn`
2. **`SubagentDeclaration` 按类型策略** —— 该子 agent 类型的静态默认值
3. **LLM 传入的 `expose_to_user` 工具参数**
4. 以上都没有表态时，默认为 **`false`**

**通过 `RuntimeContext` 按调用覆盖。** 在 `AgentSpawnTool.CTX_EXPOSE_TO_USER` 这个 key 下放一个 `Boolean`（或其字符串形式）：

```java
RuntimeContext ctx = RuntimeContext.builder()
    .userId("user-1")
    .put(AgentSpawnTool.CTX_EXPOSE_TO_USER, true)   // 强制开启；传 false 则禁止暴露
    .build();
```

**通过声明设置按类型策略。** 使用三态的 `exposeToUser` —— `TRUE` 总是暴露，`FALSE` 永不暴露（即使 LLM 传了 `expose_to_user=true` 也会被覆盖），`null`（默认）则交给 context 覆盖、再交给 LLM 参数决定：

```java
SubagentDeclaration decl = SubagentDeclaration.builder()
    .name("researcher")
    .description("调研主题并返回汇总报告。")
    .exposeToUser(true)   // 这个子 agent 类型始终对用户可直接寻址
    .build();
```

或在 Markdown 子 agent spec 的 front matter 里（同样是三态——不写这个 key 表示"不表态"）：

```markdown
---
name: researcher
description: 调研主题并返回汇总报告。
expose_to_user: true
---
```

这样你就能不管模型怎么决定，都能强制或禁止暴露；同时在代码两侧都不表态时，仍然让 LLM 自行选择。

### 跨重启与多副本

默认情况下，暴露只存在于创建它的进程里：`subagentId` 只在那个节点有效，重启即失效。要让暴露的子 agent 在**任意副本**、**重启之后**都能解析，给 agent 配上 `distributedStore(...)` 即可——和配 state、filesystem 是同一行：

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("orchestrator")
    .model("dashscope:qwen-plus")
    .distributedStore(RedisDistributedStore.fromJedis(jedis))
    .build();

ChatUiChannel chat = agent.channel(ChatUiChannel.create());  // 恢复能力自动接好
```

`subagentId` 会持久化到后端，子 agent 自己的对话会按 session 从分布式 `AgentStateStore` 重新加载——即使后续消息落到不同节点，用户面对的仍是*同一个*子 agent。多 agent 的 `GatewayBootstrap` 传 `.distributedStore(...)`（不传则继承 main agent 的）。部署建议——包括把某个 `subagentId` 路由回它的活实例所在节点（粘性路由）——见 [上生产](/dev/zh/docs/others/going-to-production)。

## 让 agent 自己写新的子 agent spec

`agent_generate` 工具（**默认关闭**）可以让 LLM 起草一份新的子 agent spec 并直接写到 `workspace/subagents/<name>.md`：

```java
// 开启方法（构建期）：
// 拿到 builder 内部的 SubagentsMiddleware 引用，调一下 enableAgentGenerateTool
```

适合"agent 跑到一半发现自己需要一类新的助手"。生产环境慎用——通常先让 agent 把方案写出来人工 review 再写文件。

## 一些行为细节

- **`description` 要写好**：这是模型决定要不要委派的关键依据。"代码评审"远不如"当用户要 review PR、找代码风格问题时使用"有效。
- **递归保护**：子 agent 不能再 spawn 子 agent（被强制标为"叶子"）；同时还有一个硬上限 3 层。
- **userId 透传**：父的 `RuntimeContext.userId` 会自动透到子，所以多租户隔离链不会断。
- **权限继承**：父的所有 DENY 权限规则会自动传给子。如果父被禁用了某个工具，子也一样被禁——安全边界不会因为委派被绕过。在声明里设 `inheritParentPermissions(false)` 可以关闭这个行为。
- **流式转发**：父 agent `stream()` 时，同步子 agent 的中间事件会实时流回父的 `Flux`（带来源标记），见下文 [子 Agent 流式](#子-agent-流式)。

## 远程子 agent

Standalone 父端将 Session 固定在同一个持续运行的实例上，可保留进程内任务句柄和 Gateway
的会话串行控制。使用持久工作区时，后续查询能按保存的 `task_id` 恢复轮询已经受理的远程
`/tasks` 任务，并找回结果。Gateway 唤醒依赖父端正在轮询，本地子任务也依赖发起时的进程。
需要父端重启后自动对账和唤醒时，可使用 [Durable 远端子 Agent Job](/dev/zh/docs/durable/super-agent/remote-workers#远端子-agent-job)。

声明里只填 `url` + 可选 `headers`，子 agent 就走远程 HTTP 服务（Agent Protocol）执行：

```java
.subagent(SubagentDeclaration.builder()
    .name("remote-researcher")
    .description("远端调研子 agent")
    .url("http://agent-task-server:8080")
    .headers(Map.of("Authorization", "Bearer xxx"))
    .remoteStreaming(true)          // 未设置时默认 true
    .remoteStreamDetail(RemoteStreamDetail.VERBOSE)  // 未设置时为 FULL
    .remoteAskPolicy(RemoteAskPolicy.DENY)  // 默认
    .remoteContextAttributes(Map.of("region", "cn"))
    .build())
```

同样支持同步（`timeout_seconds>0`）和后台（`timeout_seconds=0`）。

远程模式专用声明字段：

| 字段 | 默认 | 说明 |
|------|------|------|
| `remoteStreaming` | `true`（未设置时） | 父代理使用 `streamEvents()` 时，把远程任务的 SSE 事件转发进父流，并带 `source` 标记与 `metadata.taskId` / `metadata.parentSessionId`（与 harness `TaskRecord` / 父 session 一致） |
| `remoteStreamDetail` | `FULL` | 回传多少远程事件——见[远程流式详细度](#远程流式详细度) |
| `remoteAskPolicy` | `DENY` | 如何处理远程工具确认（HITL）请求——见 [远程授权](#远程授权) |
| `remoteContextAttributes` | 无 | 每次提交都携带的静态调用方属性，写入 `context.attributes`。按次追加时，在父代理的 `RuntimeContext` 上用 `AgentSpawnTool.CTX_REMOTE_CONTEXT_ATTRIBUTES` 放一个 map；见[上下文属性](/dev/zh/integration/protocol/agent-protocol#上下文属性contextattributes) |

### 远程流式详细度

本地子 agent 会把孩子的事件原样转发给父流。远程子 agent 的事件要过一趟网络，过多少由 `remoteStreamDetail` 决定，以 `context.detail` 发送：

| 档位 | 回传内容 |
|------|----------|
| `STATUS` | 运行生命周期、工具调用起止、工具结果、确认请求 |
| `FULL`（默认） | `STATUS` 之外再加文本与思考增量 |
| `VERBOSE` | 远程 agent 发出的每一个事件——块边界、工具入参增量、**工具输出增量**、带 token usage 的模型调用、hint、agent 结果、自定义事件 |

如果希望父流在子 agent 是本地还是远程时表现一致，选 `VERBOSE`——这是唯一能让远程子 agent 的工具输出内容和 token 用量到达父代理的档位。它不作为默认，是因为对只渲染文本的调用方来说这些事件纯粹是额外流量。

没有专属 wire 类型的事件以 `AGENT_EVENT` 传输，原始事件完整序列化在 `payload` 字段里，父代理解出来的就是本地场景下同一个类，id、时间戳和 metadata 都在。不认识该字段的旧客户端仍读扁平字段，只是看不到这些透传事件。

### 远程授权

父代理的 DENY 权限规则会随远程提交的 `context.deny_rules` 一并转发（与本地子 agent 的权限继承一致；可用 `inheritParentPermissions(false)` 关闭）。

远程 agent 因工具确认而暂停（`awaiting_confirm`）时：

- **父代理流式 + `remoteAskPolicy=PROPAGATE`**：向父的 `streamEvents()` 转发带非空 `source` 标记的 `RequireUserConfirmEvent`。通过 Agent Protocol [`POST /tasks/{id}/resume`](/dev/zh/integration/protocol/agent-protocol) 恢复，请求体为 `decisions[{toolCallId, approved, reason}]`。
- **父代理非流式（`call`）或 `remoteAskPolicy=DENY`（默认）**：自动拒绝待确认项。工具结果中会附注：`remote tool confirmation(s) were auto-denied`。

等待确认期间任务状态保持 `RUNNING`（`awaitingConfirm=true`）。因此 `wait_async_results` 等 barrier 会继续等待，直到任务被 resume 并进入终态。

## 异步任务的存储位置

后台任务的状态默认写到 `workspace/agents/<parentAgentId>/tasks/<sessionId>.json`。这意味着：

- 在共享存储模式（多副本）下，任意节点都能读到任务状态；
- 任务执行**粘在创建节点**，但完成结果会被任意节点读到、并能正常推送回父 agent；
- 想取消可以从任意节点调 `task_cancel`——执行节点轮询取消标记后中止。

## 在 Plan Mode 下委派子 agent

父 agent 在 Plan Mode 时 spawn 的子 agent 会**自动继承只读限制**——子 agent 在 spawn 时就会被置入 Plan Mode，无法执行写操作，安全边界在委派链上不会断。

## 子 Agent 流式

> 新代码请用 `streamEvents()`（返回 `Flux<AgentEvent>`）。旧 `stream()` 系列（`Flux<Event>`）在 2.0.0 起 `@Deprecated(forRemoval = true)` —— 详见 [消息与事件](/dev/zh/docs/building-blocks/message-and-event) 与 [V1 迁移指南 B.4](/dev/zh/docs/change-log)。

父 agent 通过 `agent_spawn` / `agent_send` 同步调用子 agent 时，子 agent 的中间事件会**实时转发**到父的 `streamEvents()` 流中。每个子事件都带一个 `source` 字段（`/` 分隔的路径，如 `"main/researcher"`），父事件的 `source` 为 `null`。远程 Agent Protocol 子 agent 还会写入 `metadata.taskId`（`AgentEvent.METADATA_TASK_ID`，harness 侧任务 id）与 `metadata.parentSessionId`（`AgentEvent.METADATA_PARENT_SESSION_ID`，父 session），因此同一轮里对同一远程 agent 的多次调用即使 `source` 相同也能区分，并能回溯到发起方会话。

```
caller
  └─ parent.streamEvents(msg, ctx)
        │
        ├─ AGENT_START                            ← 父 agent 启动
        ├─ TEXT_BLOCK_DELTA …                     ← 父推理
        ├─ TOOL_CALL_START "agent_spawn"
        │
        │  [子 agent 创建]
        ├─ AGENT_START          (source="main/researcher")  ← 子启动
        ├─ TEXT_BLOCK_DELTA …   (source="main/researcher")  ← 子推理
        ├─ TOOL_CALL_START …    (source="main/researcher")
        ├─ TOOL_RESULT_END …   (source="main/researcher")
        ├─ AGENT_END            (source="main/researcher")  ← 子结束
        │  [agent_spawn 返回，子结果作为 TOOL_RESULT 传给父]
        │
        ├─ TOOL_RESULT_END                        ← 父收到工具结果
        ├─ TEXT_BLOCK_DELTA …                     ← 父第二轮推理
        └─ AGENT_END                              ← 父结束
```

### 使用 `streamEvents()`（推荐）

```java
parent.streamEvents(new UserMessage(message), ctx)
    .doOnNext(event -> {
        String src = event.getSource();
        String prefix = (src != null) ? "[" + src + "] " : "";

        if (event.getType() == AgentEventType.TEXT_BLOCK_DELTA) {
            System.out.print(prefix + ((TextBlockDeltaEvent) event).getDelta());
        } else if (event.getType() == AgentEventType.TOOL_CALL_START) {
            System.out.println(prefix + "[tool] " + ((ToolCallStartEvent) event).getToolCallName());
        } else if (event.getType() == AgentEventType.AGENT_START) {
            if (src != null) System.out.println("── 子 agent 启动: " + src);
        } else if (event.getType() == AgentEventType.AGENT_END) {
            if (src != null) System.out.println("── 子 agent 结束: " + src);
        }
    })
    .blockLast();
```

区分父子事件：

```java
// 只看父事件
events.filter(e -> e.getSource() == null).subscribe(…);

// 只看子事件
events.filter(e -> e.getSource() != null).subscribe(…);

// 只看特定子 agent 的事件
events.filter(e -> e.getSource() != null && e.getSource().contains("researcher")).subscribe(…);
```

### SSE 转发

```java
@GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<ServerSentEvent<String>> chat(@RequestParam String message,
                                          @RequestParam String sessionId) {
    RuntimeContext ctx = RuntimeContext.builder().sessionId(sessionId).build();
    return agent.streamEvents(new UserMessage(message), ctx)
            .map(event -> {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("type", event.getType().name());
                payload.put("id",   event.getId());
                if (event.getSource() != null) {
                    payload.put("source", event.getSource());
                }
                if (event instanceof TextBlockDeltaEvent delta) {
                    payload.put("delta", delta.getDelta());
                } else if (event instanceof ToolCallStartEvent start) {
                    payload.put("toolName", start.getToolCallName());
                }
                return ServerSentEvent.<String>builder()
                        .data(objectMapper.writeValueAsString(payload))
                        .build();
            });
}
```

### 行为边界

| 场景 | 是否实时流转发？ |
|------|-----------------|
| `streamEvents()` + 同步本地子 agent（`timeout_seconds > 0`） | ✔ |
| `call()` 模式（非流式） | ✗（子结果以 `tool_result` 字符串返回） |
| `timeout_seconds = 0` 后台任务 | ✗（终态会通过反向通知给父 agent 下一轮） |
| 远程子 agent（Agent Protocol）+ 父 `streamEvents()` + `remoteStreaming=true`（默认） | ✔ |
| 远程子 agent + 父 `call()` 或 `remoteStreaming=false` | ✗ |

### 错误处理

子 agent 内部出错时，框架会把错误捕获并写成一条 `TOOL_RESULT` 给父，**不会**把 `onError` 传播到父流——父流不会被子 agent 的失败打断。如果父流本身出错（比如模型调用失败），按标准 Reactor 语义处理（`onErrorResume` 等）。

## 相关文档

- [Channel](/dev/zh/docs/harness/channel) — `expose_to_user`、`SendOptions`、用户直接与子 agent 交互
- [工作区](/dev/zh/docs/harness/workspace) — `subagents/` 与 `agents/<id>/tasks/` 的目录布局
- [计划模式](/dev/zh/docs/harness/plan-mode) — plan 阶段对子 agent 的限制
- [架构](/dev/zh/docs/harness/architecture) — 主/子 agent 怎么协作
- [Agent Protocol](/dev/zh/integration/protocol/agent-protocol) — 远程任务端点（SSE + HITL resume）
- [消息与事件](/dev/zh/docs/building-blocks/message-and-event) — `AgentEvent` 体系（推荐）以及已弃用的 `Event` / `EventType` / `StreamOptions`
- [V1 迁移指南 B.4](/dev/zh/docs/change-log) — `stream()` → `streamEvents()` 弃用时间线
