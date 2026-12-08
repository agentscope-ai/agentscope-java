---
title: "Durable 的组成"
sidebarTitle: "架构"
description: "从两个视角看 Durable：应用操作的对象，以及负责存储、调度和执行它们的角色。最后是同时用到两者的最小接入。"
en_link: /v2.1.0-beta2/en/docs/durable/concepts
---

Durable 可以从两个方向来读。应用开发者看到的是任务：有东西被提交了，它有状态，可以被观察和控制。运维看到的是进程：有东西保存任务，有东西调度任务，有东西运行工具。本页分别说明这两个视角，指出它们在哪里交汇，最后给出最小的接入方式。

## 视角一：你操作的对象

五个对象层层嵌套。外面三层标识这项工作，经过重启也不变。里面两层记录实际运行过什么。

```mermaid
flowchart TB
    subgraph S["Session：一段业务会话，例如一张客服工单"]
        subgraph T1["Thread main：一个 Agent 定义、一份上下文、一个队列"]
            U1["Turn 1<br/>SUCCEEDED"] --> U2["Turn 2<br/>RUNNING"] --> U3["Turn 3<br/>QUEUED"]
            U2 -.- R1["Run 1<br/>LOST"]
            U2 -.- R2["Run 2<br/>RUNNING"]
            R2 -.- P["Step：模型请求、工具调用、应用结果"]
        end
        subgraph T2["Thread research：另一份上下文和队列"]
            V1["Turn 1<br/>WAITING"]
        end
    end
```

| 对象 | 是什么 | 由什么标识 | 应用用它来 |
| --- | --- | --- | --- |
| **Session** | 一个 namespace 里的一段业务会话。创建它的同时会创建 Thread `main` | `SessionKey(namespace, sessionId)`，由你决定 | 重新打开会话，读取它的快照，跟进它的全部事件 |
| **Thread** | 一条工作线，有自己的 Agent 定义、会话上下文和先进先出的队列。同一个 Session 的各个 Thread 独立运行 | Session 内的 thread ID | 为不同的工作保留不同的上下文，例如子 Agent |
| **Turn** | 一项已受理的任务。不论执行被打断多少次，它的 ID 都不变 | `submit` 返回的 turn ID | 观察、插话、暂停、答复、取消和读取结果 |
| **Run** | 执行一个 Turn 期间对 Agent 的一次实际调用。故障后的接管会开始一个新的 Run | run ID | 诊断某一次尝试及其模型用量 |
| **Step** | 一个 Run 内的一个推理、行动或收尾步骤 | Run 内的 step ID | 定位中断发生的确切位置 |

这种嵌套带来两条规则。

一个 Thread 同一时间只执行一个 Turn，按受理顺序进行。正在等待审批或已暂停的 Turn 留在队首，排在它后面的 Turn 跟着等待。不能等的工作应当放到另一个 Thread 上。

Turn 是用户看到的一切的单位，Run 是执行的单位。Brain 发生故障后，同一个 Turn 在新的 Run 里继续。应用里保存 turn ID，run ID 和 step ID 只用于诊断。

这些对象的参考文档是 [Session、Thread、Turn 与 Run](/v2.1.0-beta2/zh/docs/durable/core/execution-model)，Turn 的状态见[任务队列与运行控制](/v2.1.0-beta2/zh/docs/durable/core/turn-controls)。

## 视角二：干活的角色

工作由四个角色完成。它们是角色，不是服务：四个可以都在一个进程里，其中任何一个在需要独立的容量、网络或凭据时，都可以拆到自己的部署里。

```mermaid
flowchart LR
    Client["前端或<br/>业务服务"] -->|"提交、控制、读取"| API["API"]
    API -->|"已提交的事件"| Client
    API <--> Backend[("Backend")]
    Brain["Brain"] <-->|"凭租约认领，<br/>提交检查点和事件"| Backend
    Brain -->|"工具命令"| Hands["Hands"]
    Hands -->|"状态和结果"| Brain
    Brain <--> Model["模型"]
    Hands <--> Tool["沙箱或<br/>业务系统"]
```

| 角色 | 职责 | 在代码里 | 不能丢的东西 |
| --- | --- | --- | --- |
| **API** | 受理提交和控制操作，提供快照和事件。它从不运行 Agent | 用 backend 和定义元数据构建、不调用 `start()` 的 `DurableRuntime`，或者同时充当 Brain 的同一个 Runtime | 自身没有。它无状态，读取 Backend |
| **Backend** | 事实的记录：Session、Thread、Turn、回执、公共事件、检查点和租约 | 单台宿主用基于 SQLite 的 `LocalBackend`，多台宿主用 `PostgresBackend` | 全部。只有提交到这里的内容才可能恢复 |
| **Brain** | 凭租约认领就绪的 Turn，构建 Agent，调用模型，决定工具调用，提交进度 | 带 `.harness(name, version, adapter)` 并调用过 `start()` 的 `DurableRuntime` | 自身没有。租约过期后，另一个 Brain 从 Backend 继续 |
| **Hands** | 在资源所在的地方执行工具命令，并按命令的执行 ID 上报状态和结果 | 直接注册的 `Executor`，或者内嵌、独立部署的 `WorkerRuntime` | 它的已受理命令台账，这样重启后的 worker 不会把同一条命令启动两次 |

Brain 通过租约持有一个 Turn，默认 30 秒，工作期间持续续期。Brain 停止后，租约到期，另一个拥有相同 Agent 定义的 Brain 认领这个 Turn。之前的持有者迟到的写入会被拒绝。这几页文档里说的“接管”就是这个意思，它要求有不止一个 Brain 能访问 Backend，而 SQLite 做不到这一点。[部署拓扑](/v2.1.0-beta2/zh/docs/durable/deployment)比较了几种部署方式。

## 两个视角在哪里交汇

一个调用了一次工具的 Turn 会经过每一个角色。图里标出了写入 Backend 的内容，因为它决定了在每个位置被打断后什么能留下来。

```mermaid
sequenceDiagram
    participant C as 客户端
    participant A as API
    participant B as Backend
    participant R as Brain
    participant H as Hands
    C->>A: submit(requestId, input)
    A->>B: 记录 Turn、输入和回执
    A-->>C: turn ID
    R->>B: 凭租约认领 Turn
    Note over R: Run 1 开始
    R->>R: 模型请求
    R->>B: 提交模型回复和检查点
    R->>B: 提交工具意图及其执行 ID
    R->>H: 工具命令
    H->>H: 执行
    H-->>R: 结果
    R->>B: 提交结果和检查点
    R->>R: 带着结果再次请求模型
    R->>B: 提交最终消息，Turn SUCCEEDED
    B-->>A: 已提交的事件
    A-->>C: 事件、终态
```

从第三个箭头开始，客户端手里就有 turn ID 了，再找回这项任务不需要别的东西。之后每一个指向 Backend 的箭头，都是替补可以接着做下去的位置。两个这样的位置之间，工作可能重复：还没有提交的模型回复会被重新请求。意图已经提交的工具，会按执行 ID 查询，不会被启动第二次，前提是这个工具能回答这次查询。[中断场景与故障恢复](/v2.1.0-beta2/zh/docs/durable/recovery)逐一说明了每个位置。

## 最小接入

应用要让自己的 Agent 运行在 Durable 之下，需要三样东西。它们都不要求消息队列、独立的 worker 或 `HarnessAgent`。

| 你提供 | 用什么 | 说明 |
| --- | --- | --- |
| 一个 Agent 定义 | `ReActAgent` 用 `AgentScopeAdapter.forReAct(factory, tools)`，`HarnessAgent` 用 `forHarness(...)` | 工厂每次调用返回一个新的 builder。模型、指令、工具和权限保持你原来的配置 |
| 一个 Backend | `LocalBackend.open(directory)` | SQLite 加一个对象目录。同一时间一台宿主。需要第二台宿主能够接管时，换成 `PostgresBackend` |
| 一个 Runtime | `DurableRuntime.builder().backend(backend).harness(name, version, adapter).build()`，然后 `start()` | 这一个对象既是 API 也是 Brain。工具在同一个进程里运行，除非你把它们路由给 Hands |

```java
var adapter = AgentScopeAdapter.forReAct(
        binding -> ReActAgent.builder().name("assistant").model(model), Map.of());
var backend = LocalBackend.open(Path.of("./durable"));
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "v1", adapter).build();
runtime.start();

var session = runtime.createSession(new SessionKey("app", "conversation-1"), "assistant");
var turn = session.submit("request-1", "Describe this workspace.");
```

完整的方法（含 import、事件订阅和等待）见[快速开始](/v2.1.0-beta2/zh/docs/durable/quickstart#第-3-步接入自己的-agent)。

对 Agent 本身来说，变化很小。它由工厂在每次调用时构建，不再由你的代码持有。它的会话按 Thread 保存在 Backend 里。要求审批的工具不再阻塞调用方，它让 Turn 停下来，直到有人答复。原来调用 `agent.call(...)` 并等待回复的代码，现在提交一个 Turn，然后在它上面等待，或者直接返回它的 ID。

### 之后再加什么，为什么

| 需要 | 增加 | 文档 |
| --- | --- | --- |
| 故障后由第二台宿主接管 | 各宿主共享的 `PostgresBackend` | [生产存储](/v2.1.0-beta2/zh/docs/durable/deploy/storage) |
| 客户端通过 HTTP 和 SSE 访问 | 一个 Spring Boot starter 和 `publicApi` 路由 | [公共 API](/v2.1.0-beta2/zh/docs/durable/core/public-api) |
| 工具运行在私有网络、沙箱或其他机器上 | Hands worker 和工具绑定 | [长耗时工具](/v2.1.0-beta2/zh/docs/durable/core/async-tools) |
| 用消息队列调度，代替轮询数据库 | RocketMQ | [使用 RocketMQ 部署](/v2.1.0-beta2/zh/docs/durable/deploy/rocketmq) |
| 一个把工作委派给 Worker Agent 的 Router | Job 工具和子 Agent 声明 | [Super Agent](/v2.1.0-beta2/zh/docs/durable/super-agent/index) |

## Durable 不做什么

Durable 记录进度，并从记录处继续。它不能让一个外部动作恰好只发生一次。如果工具发起了一笔付款，而进程在结果被记录之前停止了，Durable 会按执行 ID 询问这个工具。工具答不上来时，结果保持 `UNKNOWN`，直到有人核实。取消 Turn 或 fork Thread 时，它不会撤销已经生效的动作。它也不做用户授权：谁可以看到一个 Session、谁可以答复一次审批，由你的应用决定。
