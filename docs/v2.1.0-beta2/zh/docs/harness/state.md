---
title: 状态与恢复
description: HarnessAgent 保存哪些状态、每类状态存在哪里、由哪个身份定位，以及重启后或换一个副本后哪些还能继续。
en_link: /v2.1.0-beta2/en/docs/harness/state
---

`HarnessAgent` 保存好几类状态，它们不在同一个地方，遵循的规则也不一样。本页先用一张表把它们列全，再回答最常被问到的四个问题：怎样继续聊天、怎样读取历史、怎样续接一次没有跑完的调用，以及让另一个进程接手需要什么条件。

本页描述的是通过 `agent.call` 和 `agent.streamEvents` 发起的直接调用。Agent 运行在 [Durable](/v2.1.0-beta2/zh/docs/durable/index) 之下时，任务状态和调度归 Durable 的后端所有，适配器会把 Agent 的执行日志也存进这个后端。

## 身份决定加载哪份状态

每次调用指向一个 **Thread**，也就是一条连续的对话线。一个 Thread 由四个值确定，Harness 只为这一组值加载和保存状态。

| 组成 | 来源 | 未设置时的默认值 |
| --- | --- | --- |
| `agentId` | `HarnessAgent.builder().agentId(...)` | Agent 的 `name` |
| `userId` | `RuntimeContext.builder().userId(...)` | 无。此时文件改按会话区分 |
| `sessionId` | `RuntimeContext.builder().sessionId(...)` | Agent 的 `name`，于是所有调用方共用一段会话 |
| `threadId` | `RuntimeContext.builder().threadId(...)` | `main` |

请显式设置 `agentId`，并在每次调用时传入 `userId` 和 `sessionId`。依赖默认值会让已保存的会话和 Agent 的显示名称绑在一起，还会让所有没有传 `sessionId` 的调用方落进同一段会话。

## 每类状态存在哪里

下表的默认位置针对本地工作区，也就是只调用 `.workspace(path)`、不做其他配置时的情况。`<ns>` 是隔离目录，默认为 `userId`。其他隔离范围见[文件系统](/v2.1.0-beta2/zh/docs/harness/filesystem#两个用户两个会话)。

| 状态 | 默认位置 | 由什么定位 | 谁写入、何时写入 | 下一次请求或另一个副本能否用到 | 丢失后的影响 |
| --- | --- | --- | --- | --- | --- |
| **工作状态**：模型看到的会话、压缩摘要、权限规则、Plan Mode 和工具状态（`AgentState`） | 调用期间在内存里 | Thread | Agent 循环，持续更新 | 每次调用开始时，从 Thread 执行日志里最新的检查点恢复 | 可以从日志重建。没有日志时，会话从空开始 |
| **Thread 执行日志**：按顺序记录的每条消息、每次模型调用、每个工具决策和结果 | `<workspace>/<ns>/.agentscope-runtime/` | Thread，位于文件系统的隔离目录之内 | Agent 循环。在调用开始时、每次模型请求之前、模型回复结束时、每次工具执行前后以及调用结束时提交 | 可以，前提是下一次调用访问的是同一份日志存储，并且四个身份值相同。本地磁盘只服务一台机器，另一个副本需要共享存储 | 历史和会话都没有了，下一次调用开启一个新的 Thread |
| **检查点**：工作状态的快照，附带执行到达的位置 | 在 Thread 执行日志内部 | Thread | Agent 循环。在调用开始时、每次模型请求之前、每次工具派发之前以及调用结束时生成，状态没有变化时跳过 | 与日志相同，因为它们就是日志里的条目 | 续接的调用退回到更早的检查点 |
| **状态存储副本**：把最新工作状态存成一份文档（`AgentStateStore`） | `~/.agentscope/state/<agentId>/<userId>/<sessionId>/agent_state.json` | `agentId`、`userId`、`sessionId`，且只针对 `main` Thread | Agent，在每次调用结束时 | 只有当一个 `main` Thread 还没有日志时才会被读取，并且只导入一次，作为它的起点。日志开启时，它不是恢复路径 | 只要日志还在，就没有影响 |
| **工作区文件**：`AGENTS.md`、技能、知识，以及 Agent 写入的文件 | 写入的文件在 `<workspace>/<ns>/…`。工作区根目录和工程目录提供共享的只读模板 | 文件系统的隔离范围，默认按用户，不按会话 | 调用期间的文件工具，以及你自己的代码 | 同一块磁盘上可以。另一个副本需要 `RemoteFilesystemSpec`，或带快照的沙箱 | Agent 找不到这些文件，而会话里仍然提到它们 |
| **长期记忆**：`memory/YYYY-MM-DD.md` 和 `MEMORY.md` | 在工作区文件里，同一个隔离目录 | 与工作区文件相同 | 默认关闭。开启后，每次调用结束时有一个后台任务向当天的文件追加内容，另有一个合并任务重写 `MEMORY.md`，最多每 30 分钟一次 | 与工作区文件相同 | 之前会话里积累的事实不再提供给新会话 |
| **沙箱身份与文件快照**：哪个沙箱属于这个范围，以及如何恢复它的文件 | 身份记录在状态存储里的一个保留键下。文件快照在所配置的 `SandboxSnapshotSpec` 里 | 沙箱的隔离范围 | 沙箱生命周期，在调用获取和释放沙箱时 | 需要共享的状态存储和共享的快照存储。默认配置不保留文件快照 | 下一次调用拿到一个空沙箱 |
| **后台任务记录**：后台子 Agent 任务的状态和结果 | 工作区文件里的 `agents/<agentId>/tasks/<sessionId>.json` | `agentId`、`sessionId` 和隔离目录 | 任务仓库，在任务启动、上报心跳和结束时 | 只要能访问工作区文件，就能读到记录。正在运行的任务本身留在启动它的那个进程里 | 已完成但尚未送达的结果不会展示给父 Agent |

这张表里有两点很容易弄错。

执行日志跟着工作区的文件系统走，不跟着状态存储走。只配置 Redis 或 JDBC 的状态存储，每个副本仍然把日志写在自己的本地磁盘上。[多副本](#多副本)一节给出了把它移到共享存储的配置。

文件按用户分开，会话按 session 分开。同一个用户的两个会话各有各的历史，但共用同一批文件和长期记忆。[文件系统](/v2.1.0-beta2/zh/docs/harness/filesystem#两个用户两个会话)里有一个完整的例子。

### 一次调用在什么时候保存

一次调用并不是只在结束时保存。凡是丢失记录就会让下一步变得不安全的位置，日志都会提交：模型请求发出之前、模型回复完整之后、工具派发之前，以及工具结果确定之后。这些位置之间的事件，例如步骤标记，会缓冲最多一秒，随下一次提交一起写入。[Harness 架构](/v2.1.0-beta2/zh/docs/harness/architecture#跟踪一次请求)在请求流程图上标出了这些位置。

因此，进程在调用中途退出时，留下的日志停在最后一次提交处。这种情况下能做什么，见[续接一次没有跑完的调用](#续接一次没有跑完的调用)。

## 继续聊天

用相同的 `agentId` 和相同的日志存储构建 Agent，再用相同的 `userId`、`sessionId` 和 `threadId` 调用它。实例可以是新的，进程也可以是新的。Harness 从日志的最新检查点恢复工作状态，并在同一个 Thread 上继续追加。

```java
RuntimeContext ctx = RuntimeContext.builder()
        .userId("alice").sessionId("first-session").build();
try (HarnessAgent agent = builder.build()) {
    agent.call(new UserMessage("我之前跟你说过什么？"), ctx).block();
}
```

[快速开始](/v2.1.0-beta2/zh/docs/quickstart#3-换一个进程问第二个问题)用两个 JVM 演示了这件事。

## 读取历史

历史直接从 Thread 执行日志读取，不加载 Agent 的工作状态，也不调用模型。读取时使用与写入时相同的身份。

```java
var transcript = agent.threadTranscript(ctx);   // 完整消息，按顺序
transcript.messages().forEach(m -> System.out.println(m.getRole() + ": " + m.getTextContent()));

var projection = agent.inspectThread(ctx);      // 从日志推导出的状态和执行位置
var journal = agent.threadJournal(ctx);         // 原始事件：journal.readAfter(0, 100)
```

这些读取返回的是已提交的内容，包括后来被压缩从模型输入里移除的消息。它们是阻塞调用，在响应式服务里要放到适合阻塞操作的线程上执行。事件格式、分页工具和导出见 [Thread 执行日志与恢复](/v2.1.0-beta2/zh/docs/harness/session-log)。

## 续接一次没有跑完的调用

没有单独的 resume 方法。在同一个 Thread 上再调用一次 Agent 即可。当日志显示上一次运行没有结束时，新的调用会恢复到最后提交的位置，记录一次恢复，并作为一次新的运行从那里继续。

能继续到什么程度，取决于上一次运行停在哪里。

| 日志停在 | 下一次调用的行为 |
| --- | --- |
| 模型回复提交之前 | 加入新的输入，重新向模型发起请求。进程退出时正在接收的回复不会保留 |
| 工具结果提交之后 | 使用已记录的结果，工具不会再执行一次 |
| 模型要求调用工具之后、工具派发之前 | 用空消息列表调用 `agent.call(List.of(), ctx)`，会执行等待中的工具并继续。如果调用时带的是一条新的用户消息，则以 `Pending tool calls exist without results` 失败，除非构建时设置了 `.enablePendingToolRecovery(true)`，它会用一个错误结果结束等待中的工具调用，让对话可以往下进行 |
| 工具已经派发、但没有记录结果 | 以 `Explicit reconciliation required for unknown tool outcomes` 失败。工具可能已经生效，也可能没有，Harness 不做猜测 |

遇到最后一种情况，先查清这个操作实际发生了什么，把真实结果记录下来，再继续调用。重新执行一遍工具不是查明结果的办法，因为第一次尝试可能已经生效了。

```java
// outcomes：工具调用 id -> 你核实过的结果，需要覆盖每一个未决的调用
agent.reconcileToolOutcomes(ctx, outcomes, "已在订单系统核实");
agent.call(new UserMessage("继续。"), ctx).block();
```

`ThreadInteractions.pending(agent.threadJournal(ctx))` 可以列出正在等待用户确认或外部结果的请求。这些 API 见 [Thread 执行日志与恢复](/v2.1.0-beta2/zh/docs/harness/session-log#显式恢复与工具结果核实)。

## 自动接管

Harness 里没有任何机制会发现一次被打断的调用并把它续上。执行日志是一份记录，没有调度器盯着它。只有当你的应用再次调用 Agent 时，续接才会发生。

自动接管需要四样 Harness 本身不提供的东西：一条不依赖任何请求而存在的任务记录，一个保证同一时间只有一个进程在处理它的租约，一个能找出属主已经消失的任务的扫描过程，以及把等待中的工作交给存活进程的办法。[Durable](/v2.1.0-beta2/zh/docs/durable/index) 提供这些能力，并在其内部运行同一个 `HarnessAgent`。已经有作业调度器的应用，也可以继续使用直接调用，由这个调度器负责再次调用 Agent。

## 同一会话上的并发调用

一个 Thread 同一时间只接受一个写入方。调用运行期间持有该 Thread 执行日志上的写入租约，租约每 30 秒续期一次，有效期两分钟。同一个 Thread 上的第二个调用，不论来自同一个进程，还是来自共享这份日志的另一个进程，都会以 `Thread already has an active writer` 失败。它不会排队。

同一会话的请求需要在应用里排好顺序，例如使用按会话的队列或锁；不同会话可以并行执行。[Channel](/v2.1.0-beta2/zh/docs/harness/channel) 为消息类入口提供按会话的顺序保证，Durable 则为每个 Thread 提供持久队列。

进程在调用中途退出后，它持有的租约会在两分钟内过期。在此之前发起的调用会遇到上面这个写入方冲突的错误。

## 多副本

另一个副本只有读到同一份执行日志，才能继续一段会话。这涉及三项配置，它们彼此独立。

| 需要共享的内容 | 配置 | 效果 |
| --- | --- | --- |
| Thread 执行日志和工作区文件 | `.filesystem(new RemoteFilesystemSpec())` 加上一个存储，例如 `.distributedStore(RedisDistributedStore.fromJedis(jedis))` | 日志、`MEMORY.md`、`memory/`、技能和任务记录都保存在共享存储里 |
| 状态存储副本和沙箱身份 | `.distributedStore(...)` 或 `.stateStore(...)` | 调用结束时的副本和沙箱的登记信息保存在共享存储里 |
| 沙箱里的文件 | 沙箱文件系统加上共享的 `SandboxSnapshotSpec` | 沙箱里写入的文件在下一次调用时恢复 |

`distributedStore(...)` 为你所选的文件系统模式提供存储组件，它不替你选择模式。如果只配置 `.distributedStore(redis)`、文件系统仍是默认的本地模式，每个副本都把日志留在自己的本地磁盘上。请求落到第二个副本时，那里没有日志，于是它把状态存储副本导入一次，带着最新的工作状态继续，但拿不到更早的对话记录。此后这个副本沿着自己的日志往下写，来回切换的副本会越走越远。切换节点后历史丢失时，先检查配置的是哪种文件系统模式，再去查 Redis。

使用沙箱文件系统时，默认的执行日志没有地方可写，因为沙箱不提供日志所需的原子写入，第一次调用会以 `Filesystem does not support durable session storage` 失败。需要用 `.threadJournalStore(...)` 给日志单独指定存储，例如建立在本地或远程文件系统之上的 `WorkspaceThreadJournalStore`，并且要选一个所有副本都能访问的存储。

[上生产](/v2.1.0-beta2/zh/docs/others/going-to-production)把这些配置整理成了部署决策。

## 关闭执行日志

`.journalEnabled(false)` 切换到快照模式。此时 Agent 在调用开始时从状态存储加载工作状态，在调用结束时保存，除此之外不记录任何内容。

- `threadTranscript`、`inspectThread`、`threadJournal` 和 `reconcileToolOutcomes` 会抛出 `Native Thread journal is disabled`，`thread_history` 工具也不会注册。
- 进程在调用期间退出，会丢失上次保存之后的全部内容。下一次调用从被打断的那次调用之前的状态开始。
- 状态存储成为会话的唯一载体，所以多副本使用时它必须是共享的。在这个模式下把 `RemoteFilesystemSpec` 和本地状态存储组合在一起，会在 `build()` 时被拒绝。

只需要最新状态、不需要执行历史时，选择这个模式。

## 之后更换存储或隔离方式

更换状态的存放位置时，已有数据不会被搬过去。把工作区从本地磁盘换成共享存储、更换日志存储、更换隔离范围或更换 `agentId`，都会让 Harness 去一个新的空位置查找。旧会话留在原处，只是不再被找到。

在真实会话积累起来之前，就把文件系统模式、隔离范围和 `agentId` 定下来。如果要把一段会话带过去，用 `ThreadCheckpoints` 从旧的 Thread 导出，再初始化一个新的 Thread，见 [Thread 执行日志与恢复](/v2.1.0-beta2/zh/docs/harness/session-log#初始化导出状态与-fork)。

## 相关文档

- [Harness 架构](/v2.1.0-beta2/zh/docs/harness/architecture)跟踪一次请求，并标出保存发生的位置。
- [Thread 执行日志与恢复](/v2.1.0-beta2/zh/docs/harness/session-log)是执行日志事件、存储后端和恢复 API 的参考文档。
- [文件系统](/v2.1.0-beta2/zh/docs/harness/filesystem)和[沙箱](/v2.1.0-beta2/zh/docs/harness/sandbox)说明文件存储、隔离和执行环境。
- [子 Agent](/v2.1.0-beta2/zh/docs/harness/subagent)说明后台任务在跨请求和重启时的表现。
- [上生产](/v2.1.0-beta2/zh/docs/others/going-to-production)覆盖多副本配置和排障。
