---
title: "快速开始"
description: "运行两个离线示例，看 Durable 跨进程保留了什么，然后接入自己的 Agent、订阅事件并控制任务。"
en_link: /v2.1.0-beta2/en/docs/durable/quickstart
---

本页分三部分。前两部分运行仓库里的示例，不需要模型 Key、数据库服务或 Docker。它们分别展示 Durable 跨进程保留的两样东西：一个已经受理的请求，以及一项还在进行中的工作。第三部分接入你自己的 Agent。

## 开始之前

需要 JDK 17 或以上版本、Maven，以及 POSIX shell。检出发布标签，让示例和本版本文档保持一致：

```sh
git clone --branch v2.1.0-beta2 --depth 1 https://github.com/agentscope-ai/agentscope-java.git
cd agentscope-java
```

两个示例都使用脚本化的离线模型，并把所有数据存放在本地 SQLite 目录里。首次构建需要下载依赖，会花几分钟。

<span id="先运行离线示例" />

## 第 1 步：在两个进程里提交同一个请求

```sh
bash agentscope-examples/durable/integrated/quickstart/run.sh
```

脚本构建示例，然后在同一个数据目录上先后启动两个 JVM。每个 JVM 都创建或重新打开 Session `demo/conversation`，并提交一个 ID 为 `request-1` 的请求。每个进程打印一行：

```text
quickstart verified turn=turn_fa9c1e50-… status=SUCCEEDED cursor=session-events.… modelInvocations=1 runs=1 modelCalls=1
quickstart verified turn=turn_fa9c1e50-… status=SUCCEEDED cursor=session-events.… modelInvocations=0 runs=1 modelCalls=1
```

对比这两行。

| 字段 | 第一个进程 | 第二个进程 | 说明了什么 |
| --- | --- | --- | --- |
| `turn` | `turn_fa9c1e50-…` | 同一个 ID | 第二次 `submit` 没有创建任务，它找到了 `request-1` 已经创建的那个 Turn |
| `modelInvocations` | `1` | `0` | 第二个进程没有调用模型，它读取了已保存的结果 |
| `runs`、`modelCalls` | `1`、`1` | `1`、`1` | 执行记录属于 Turn，不属于进程 |

这就是请求去重。客户端没有收到 `submit` 的响应时，可以用同样的请求 ID 和输入再发一次，拿到的是原来的任务，不论它是否已经完成。请求 ID 的作用范围是一个 Thread。

第一个进程在退出之前已经把工作做完了，所以这一步并没有展示未完成工作的恢复。下一步会展示。

脚本结束时会删除它的临时目录。想保留数据库，可以自己运行 JAR，并加上 `--durable.quickstart.data-directory=./durable-demo`。

## 第 2 步：在工具运行期间停掉进程

```sh
bash agentscope-examples/durable/integrated/tool-in-sandbox/run.sh
```

这个示例给 Agent 提供了一个工具，用来在沙箱里执行一条 shell 命令。这里的沙箱是一个本地目录，权限与你的用户相同，并不是容器。脚本在同一个数据目录上启动应用两次，每次使用不同的阶段。

```text
tool-in-sandbox verified phase=START turn=turn_a0e5cd3a-… turnStatus=WAITING executionState=RUNNING resource=adec3cba-… deleted=false modelInvocations=1 answer=null
tool-in-sandbox verified phase=RESUME turn=turn_a0e5cd3a-… turnStatus=SUCCEEDED executionState=SUCCEEDED resource=adec3cba-… deleted=true modelInvocations=2 answer=Sandbox result applied: recovered
```

| 阶段 | 进程做了什么 | 输出说明了什么 |
| --- | --- | --- |
| `START` | 提交一个 Turn。模型要求调用工具。命令在沙箱里启动，进程在命令仍在运行时退出 | `turnStatus=WAITING` 和 `executionState=RUNNING`：Turn 停在一个还没有上报结果的工具上。到这里调用了一次模型，还没有回答 |
| `RESUME` | 打开同一个目录并启动 Runtime。它找到未完成的 Turn，按执行 ID 查到原来那条命令，取回结果，让 Agent 继续 | `turn` 相同，沙箱 `resource` 也相同。`modelInvocations=2` 是这个 Turn 的总数：`START` 期间记录的回复被复用，工具结果到达后又发起了一次请求。沙箱在最后被删除 |

这条命令在完成时把 `once` 这个词写入名为 `count` 的文件，第一个进程退出时这个文件还不存在。示例要求最后文件里恰好只有一个 `once`，否则失败。第二个进程没有再次启动这条命令，它重新连上了已经存在的那一条。

要清楚这次运行覆盖了什么、没有覆盖什么。第一个进程是正常关闭的，第二个进程运行在同一台机器上，用的是同一个数据目录。这是重启。进程被强制杀掉，或者由另一个节点接管，还要多等上一个持有者的租约过期，并且需要一个两个节点都能访问的 Backend。这些情况在[中断场景与故障恢复](/v2.1.0-beta2/zh/docs/durable/recovery)里说明，本示例没有演示。

这正是第 1 步无法展示的性质：一个做到一半的 Turn 在另一个进程里从最后记录的位置继续，工具没有被执行第二次。它在这里成立，是因为沙箱可以按执行 ID 查询一条命令。[中断场景与故障恢复](/v2.1.0-beta2/zh/docs/durable/recovery)列出了进程可能停下的其他每个位置会发生什么，包括需要你来做决定的情况。

## 第 3 步：接入自己的 Agent

<span id="把自己的-agent-接入-runtime" />

添加两个依赖，版本与 AgentScope 的其他模块保持一致：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-durable-adapter-harness-agentscope</artifactId>
    <version>2.1.0-beta2</version>
</dependency>
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-durable-jdbc</artifactId>
    <version>2.1.0-beta2</version>
</dependency>
```

适配器把你已经在构建的 Agent 变成 Runtime 可以调用的对象。普通的 `ReActAgent` 通过 `forReAct` 接入，`HarnessAgent` 通过 `forHarness` 接入。下面的方法接收应用里已经配置好的 `Model`。

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.Model;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

static void runLocal(Path directory, Model model) {
    var adapter = AgentScopeAdapter.forReAct(
            binding -> ReActAgent.builder().name("assistant").model(model), Map.of());
    try (var backend = LocalBackend.open(directory);
            var runtime = DurableRuntime.builder().backend(backend)
                    .harness("assistant", "v1", adapter).build()) {
        var key = new SessionKey("demo", "workspace-review");
        var session = runtime.createSession(key, "assistant");
        try (var events = session.subscribeEvents(
                EventStreamOptions.builder().fromSnapshot().build(),
                event -> {
                    if (event instanceof SessionStreamEvent.SnapshotReset reset) {
                        System.out.println("Turns in snapshot: " + reset.snapshot().turns().size());
                    } else if (event instanceof SessionStreamEvent.Committed committed) {
                        System.out.println(committed.event().type());
                    }
                })) {
            var turn = session.submit("review-1", "Reply with a short greeting.");
            runtime.start();
            var outcome = turn.await(Duration.ofSeconds(60)).toCompletableFuture().join();
            System.out.println(turn.turnId() + " " + outcome.status());
        }
    }
}
```

每一行都对应 [Durable 的组成](/v2.1.0-beta2/zh/docs/durable/concepts)里讲到的一个部分。

| 代码 | 作用 |
| --- | --- |
| `AgentScopeAdapter.forReAct(factory, Map.of())` | 注册 Agent 的构建方式。工厂每次调用都返回一个新的 builder，适配器才能挂上该 Thread 的执行日志。`Map.of()` 表示没有工具被路由到独立的执行器 |
| `LocalBackend.open(directory)` | 打开保存任务、事件和检查点的 SQLite 存储。同一时间只供一台宿主使用 |
| `.harness("assistant", "v1", adapter)` | 为 Agent 定义命名并指定版本。Thread 会固定在创建它时使用的定义上 |
| `runtime.createSession(key, "assistant")` | 创建会话及其主 Thread |
| `session.subscribeEvents(...)` | 先送达一份快照，再送达之后每一个已提交的事件 |
| `session.submit("review-1", ...)` | 记录任务并返回 Turn 句柄。这时还没有任何东西在运行 |
| `runtime.start()` | 启动调度器，它认领就绪的 Turn 并驱动 Agent |
| `turn.await(...)` | 等待终态。超时结束的是这次等待，不是 Turn |

把 `SessionKey` 和 `turn.turnId()` 与你自己的任务记录保存在一起，之后的请求才能找到它。在服务里，Runtime 在启动时构建并启动一次，在关闭时释放。关闭 Runtime 不会取消已经受理的工作。

<span id="排队插话和取消" />

### 排队、插话和取消

下面的代码用在之后的请求处理里。`session` 属于仍在运行的服务，`savedTurnId` 对应一个尚未结束的长任务。上面那段代码里的短回答，通常在有人来得及插话之前就已经完成了。

```java
var active = session.getTurn(savedTurnId);
var followUp = session.submit("summary-2", "Write a follow-up report.");
active.steer("scope-2", "Cover only the failing checks.");
followUp.cancel("cancel-summary-2");
```

第二次 `submit` 在同一个 Thread 上、在活动 Turn 之后排入一个新的 Turn。`steer` 在 Agent 下一次可以接收输入的位置，为活动 Turn 补充指令。这里的 `cancel` 取消的是排队中的报告。每个操作都带自己的请求 ID，并返回一份回执，确认操作已被记录。哪个操作在哪个状态下被接受、怎样确认它生效，见[任务队列与运行控制](/v2.1.0-beta2/zh/docs/durable/core/turn-controls)。

## 接下来读什么

- [把已有的 Agent 接入 Durable](/v2.1.0-beta2/zh/docs/durable/integrate)把一个原本直接调用的 Agent 接入 Durable，并说明已有会话和生命周期怎么处理。
- [Durable 的组成](/v2.1.0-beta2/zh/docs/durable/concepts)解释上面代码背后的对象和角色。
- [任务队列与运行控制](/v2.1.0-beta2/zh/docs/durable/core/turn-controls)覆盖 Turn 的状态和针对它的每一个操作。
- [事件流与 SSE](/v2.1.0-beta2/zh/docs/durable/core/events)说明前端怎样跟进任务并重连。
- [Super Agent](/v2.1.0-beta2/zh/docs/durable/super-agent/index) 在一张客服工单上运行一个 Router 和四个 Worker。
- [中断场景与故障恢复](/v2.1.0-beta2/zh/docs/durable/recovery)说明哪些会继续、哪些可能重复、哪些需要你核实。
