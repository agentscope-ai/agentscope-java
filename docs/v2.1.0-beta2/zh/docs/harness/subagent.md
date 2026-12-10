---
title: 子 Agent（Subagent）
description: 把可以独立完成的工作交给子 Agent。跟着一次委派从发起走到拿到结果，再按需要进入各个专题页。
en_link: /v2.1.0-beta2/en/docs/harness/subagent
---

主 Agent 为了评审一个 PR 读了四十个文件，这四十个文件就全留在它自己的对话里。子 Agent 用来把这部分工作拿走：主 Agent 交出一个任务，子 Agent 在自己的会话里完成，只有结论作为工具结果回到主 Agent。一项工作能独立完成、需要大量上下文，或者可以和别的事情同时进行时，适合交给子 Agent。

子 Agent 可以是为这个任务创建的本地 `HarnessAgent`，也可以是另一个进程里提供服务的 Agent。本页从最小的例子开始，跟着一次委派走过所有可能的结果。这一组的其他页面各讲其中一部分。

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

被唤醒的这一轮没有等待中的 HTTP 请求可以返回输出。请通过你自己的推送路径把它发给用户，例如 [Channel](/v2.1.0-beta2/zh/docs/harness/channel)。完整程序是 [`agentscope-examples/documentation`](https://github.com/agentscope-ai/agentscope-java/tree/v2.1.0-beta2/agentscope-examples/documentation/src/main/java/io/agentscope/examples/documentation2/harness/async) 里的 `AsyncSubagentExample`，运行它需要模型的 key。

任务已经结束而父 Agent “没有再回答”时，先确认属于上面哪一种情况。没有分发器时，结果在任务记录里等着，会在该会话的下一轮出现。随时可以用 `task_list` 或 `task_output` 看到它。

### 重启之后：三种不同的保证

“子 Agent 能扛过重启”可以指三件事，它们成立的程度并不相同。

| 保证 | 是否成立 | 条件 |
| --- | --- | --- |
| **任务的状态和结果可以读到** | 是 | 记录是工作区里的文件，位于 `agents/<agentId>/tasks/<sessionId>.json`。任何能看到同一批工作区文件的进程都能读到。已经结束但还没有送达的结果，会在父 Agent 在同一会话里的下一个推理步骤送达 |
| **子 Agent 可以再次被寻址** | 部分成立 | 可复用的子 Agent 记录在父 Agent 的状态里，`agent_send` 会重新创建它。只有声明了持久会话，它自己的对话才会延续。一次性子 Agent 返回之后就无法再寻址 |
| **运行中的任务在另一个进程里继续** | 本地子 Agent 不成立 | 执行留在启动它的那个进程里。这个进程停止，工作就丢失了。记录会一直停在 `RUNNING`，直到任务连续 10 分钟没有上报心跳，之后由一次清扫把它标记为 `FAILED`，原因是 `executor lost`。没有任何机制会重新启动它。远程子 Agent 在它自己的服务器上继续运行，轮询会从保存的地址恢复 |

委派出去的工作必须扛过重启、被另一个节点接管，或者要等上几个小时时，任务本身必须是一条由调度器负责的持久记录。Durable Job 就是这样的记录。在 `HarnessAgent.definition(...)` 上用 `SubagentDeclaration.async(...)` 声明 worker，并让 Agent 运行在 Durable 之下，见 [Durable Jobs](/v2.1.0-beta2/zh/docs/durable/super-agent/jobs#独立运行的-job)。在 Durable 之下，Job 工具会取代本页的本地任务工具。

<span id="作用" />
<span id="几种声明方式" />
<span id="工作区-spec-文件" />
<span id="编程式声明" />
<span id="内置-general-purpose" />
<span id="isolated-vs-shared" />
<span id="同步还是后台" />
<span id="后台任务自动反向通知" />
<span id="后台任务工具" />
<span id="给已存在的子-agent-补一条消息" />
<span id="复用与一次性子-agent" />
<span id="持久会话" />
<span id="向用户暴露子-agent" />
<span id="怎么开启" />
<span id="用代码控制是否暴露" />
<span id="跨重启与多副本" />
<span id="让-agent-自己写新的子-agent-spec" />
<span id="一些行为细节" />
<span id="远程子-agent" />
<span id="远程流式详细度" />
<span id="远程授权" />
<span id="异步任务的存储位置" />
<span id="在-plan-mode-下委派子-agent" />
<span id="子-agent-流式" />
<span id="使用-streamevents推荐" />
<span id="sse-转发" />
<span id="行为边界" />
<span id="错误处理" />

## 接下来读哪一页

| 你想做的事 | 阅读 |
| --- | --- |
| 声明一个子 Agent，选择模型和工具，控制它能看到什么、能做什么 | [定义子 Agent](/v2.1.0-beta2/zh/docs/harness/subagent/define) |
| 让耗时的工作在后台运行、收集结果，在等待和继续之间做选择 | [后台任务](/v2.1.0-beta2/zh/docs/harness/subagent/background-tasks) |
| 给子 Agent 追加消息、保留它的对话，或者让用户直接和它对话 | [追加消息、复用与暴露给用户](/v2.1.0-beta2/zh/docs/harness/subagent/reuse) |
| 委派给运行在另一个服务里的 Agent | [远程子 Agent](/v2.1.0-beta2/zh/docs/harness/subagent/remote) |
| 在主 Agent 的事件流里展示子 Agent 的进度 | [子 Agent 流式](/v2.1.0-beta2/zh/docs/harness/subagent/streaming) |
| 让委派出去的工作在重启后、跨节点继续运行 | [Durable Job](/v2.1.0-beta2/zh/docs/durable/super-agent/jobs) |

## 相关文档

- [Channel](/v2.1.0-beta2/zh/docs/harness/channel) — `expose_to_user`、`SendOptions`、用户直接与子 Agent 交互
- [工作区](/v2.1.0-beta2/zh/docs/harness/workspace) — `subagents/` 与 `agents/<id>/tasks/` 的目录布局
- [计划模式](/v2.1.0-beta2/zh/docs/harness/plan-mode) — 计划阶段对子 Agent 的限制
- [架构](/v2.1.0-beta2/zh/docs/harness/architecture) — 委派在一次请求里处于什么位置
- [Agent Protocol](/v2.1.0-beta2/zh/integration/protocol/agent-protocol) — 远程子 Agent 使用的协议
