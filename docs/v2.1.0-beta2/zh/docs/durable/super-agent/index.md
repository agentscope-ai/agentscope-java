---
title: "Super Agent"
sidebarTitle: "概览"
description: "一个面向用户的 Router，加上它委派工作的 Worker Agent。这个模式是什么，由 Durable 的哪些部分构成，以及一个委派出去的 Job 怎样在它们之间流转。"
en_link: /v2.1.0-beta2/en/docs/durable/super-agent/index
---

Super Agent 是一种应用模式，不是一个类。用户只和一个 Agent 对话，也就是 Router。Router 把需要独立上下文、独立权限或较长时间的工作交给有名字的 Worker Agent，并在它们工作期间保持可用。本页说明这个模式由什么组成，[客服工单示例](/v2.1.0-beta2/zh/docs/durable/examples/support-ticket)把它运行起来。

第一次接触 Super Agent 的话，先看[搭建第一个 Super Agent](/v2.1.0-beta2/zh/docs/durable/super-agent/tutorial)，它用真实的模型一步步搭出一个 Router 和两个 Worker。

## 组成部分

这个模式的每个部分，都是 [Durable 的组成](/v2.1.0-beta2/zh/docs/durable/concepts)里讲过的某个 Durable 对象。没有新增任何存储。

```mermaid
flowchart TB
    User["用户和业务系统"] -->|"submit"| Main
    subgraph Session["Session：一张工单"]
        Main["Thread main<br/>Router Agent"]
        W1["Thread child-…<br/>Worker：reproduce"]
        W2["Thread child-…<br/>Worker：compatibility"]
        W3["Thread child-…<br/>Worker：fix"]
        Main -->|"start_job"| W1
        Main -->|"start_job"| W2
        Main -->|"start_job"| W3
        W1 -.->|"完成通知"| Main
        W2 -.->|"完成通知"| Main
        W3 -.->|"完成通知"| Main
    end
```

| 模式中的部分 | Durable 对象 | 带来的结果 |
| --- | --- | --- |
| Router | Session 主 Thread 的 Agent 定义 | 用户像对待其他 Agent 一样向它提交 Turn。它回答、委派，然后再回答 |
| Worker | 在 Router 的定义上声明的子 Agent，有自己的模型、工具和工作区 | 每个 Worker 有自己的指令和权限。评审者可以是只读的 |
| Job | 同一个 Session 里的一个子 Thread，以及上面的一个 Turn。Job ID 就是创建它的那次 `start_job` 调用的执行 ID | Job 有自己的状态、历史和事件，并且像其他 Turn 一样被恢复 |
| 委派 | 工具 `start_job`。创建子 Thread、受理它的 Turn、记录它属于哪一次父调用，在同一个事务里完成 | 被重试或被接管的父任务，找到的是它已经启动的那个 Job。它无法为同一次调用启动第二个 |
| 取回结果 | 子任务的终态作为完成通知送达父 Thread。Router 用 `get_job` 读取完整输出 | 即使子任务结束时父子双方都没有在运行，结果也能到达 Router |
| 唤醒 Router | 通知到达、而 Router 的队列为空时，Runtime 可以在父 Thread 上启动一个后台 Turn | Router 不需要用户发消息，就能对完成的工作做出反应 |

Router 不在内存里持有它的 Worker，Worker 也不回调 Router 所在的进程。双方都只读写 Backend，所以委派它的进程不在了，Job 仍然继续。

## 一个 Job 从委派到结果

```mermaid
sequenceDiagram
    participant U as 用户
    participant R as Router（Thread main）
    participant B as Backend
    participant W as Worker（子 Thread）
    U->>R: Turn 1：调查导出问题
    R->>B: start_job(agent, task)
    B-->>R: 回执：jobId，状态 ACCEPTED
    R-->>U: Turn 1 结束：调查已开始
    U->>R: Turn 2：另一个问题
    R-->>U: Turn 2 结束：回答
    Note over W: 某个 Brain 认领子 Turn
    W->>B: 子 Turn SUCCEEDED，结果进入它的发件箱
    B->>R: 完成通知进入父 Thread 的收件箱
    Note over R: 队列为空且允许唤醒：<br/>启动一个后台 Turn
    R->>B: get_job(jobId)
    B-->>R: 完整输出
    R-->>U: Turn 3（后台）：结果
```

在设计 Router 之前，这个流程里有三点值得了解。

**回执不是结果。** Job 一被记录，`start_job` 就返回。Router 的 Turn 可以结束，用户可以继续和它对话。另一种做法是 `await_job`，它让父 Turn 等待子任务直到截止时间，排在这个 Turn 后面的队列也跟着等待。

**每个子 Turn 送达一次通知，怎样处理由 Router 决定。** 开启唤醒时，Router 在下一个推理步骤处理通知；队列里没有任务时，则在一个后台 Turn 里处理。已经在排队的用户 Turn 优先。关闭唤醒时，通知一直等到下一个用户 Turn。

**停止父任务不会停止 Job。** 取消 Router 的 Turn，或者等待超时，Job 都继续运行。要停止 Job，使用 `cancel_job`。暂停父任务同样不会暂停它的子任务。

## 等待结果还是独立运行

| Router 需要 | 使用 | 父 Turn | 文档 |
| --- | --- | --- | --- |
| 拿到子任务的结果才能回答 | 等待式委派 | 等待子任务。双方都可以恢复，结果回到原来的调用 | [Router 与持久子 Agent](/v2.1.0-beta2/zh/docs/durable/super-agent/orchestration) |
| 现在就回答，之后再跟进 | 用 `start_job` 启动独立运行的 Job | 结束。之后的 Turn 读取 Job，完成时可以唤醒 Router | [Job 工具](/v2.1.0-beta2/zh/docs/durable/super-agent/jobs) |
| Worker 是一个已有的远端 Agent 服务 | 远端子 Agent 适配器 | 与独立运行的 Job 相同。本地 Job 保留远端身份，用于重连 | [远端 Worker](/v2.1.0-beta2/zh/docs/durable/super-agent/remote-workers) |

## 声明一个 Router

Worker 在 Router 的定义上声明，定义只注册一次。工厂在每次执行时返回一个新的 builder。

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
```

注册这个定义会在 Router 上安装六个工具：`start_job`、`get_job`、`list_jobs`、`await_job`、`update_job` 和 `cancel_job`。在 Durable 之下，它们取代普通 `HarnessAgent` 的本地子 Agent 工具，后者的后台任务留在启动它的进程里。每个工具的说明、唤醒开关，以及 Worker 从父任务继承什么，见 [Job 工具](/v2.1.0-beta2/zh/docs/durable/super-agent/jobs)。

## 相关文档

- [示例应用：跟进客服工单](/v2.1.0-beta2/zh/docs/durable/examples/support-ticket)跨两个进程运行一个 Router 和四个 Worker。
- [子 Agent](/v2.1.0-beta2/zh/docs/harness/subagent#重启之后三种不同的保证)比较了本地后台任务和 Durable Job。
- [中断场景与故障恢复](/v2.1.0-beta2/zh/docs/durable/recovery)覆盖父任务或子任务在中途停止的情况。
