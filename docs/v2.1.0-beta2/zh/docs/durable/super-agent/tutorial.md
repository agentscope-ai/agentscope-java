---
title: 搭建第一个 Super Agent
sidebarTitle: 教程：第一个 Super Agent
description: 一个 Router 加两个 Worker，分步搭建。Router 先委派并等待，再改成后台委派，同时继续回答用户，被结果唤醒，并在应用重启后继续。
en_link: /v2.1.0-beta2/en/docs/durable/super-agent/tutorial
---

Super Agent 是一个把工作作为 Job 交给 Worker 的 Router。Router 负责和用户对话。每个 Worker 都是一个独立的 Agent，有自己的工具，在自己的 Thread 里工作。默认情况下，这个 Thread 是 Router 所在 Session 下的子 Thread，不是另一个 Session。Worker 的工作是记录在 Durable 后端里的任务，所以既不依赖 Router 的那次请求，也不依赖某一个进程。

本教程为一个客服团队搭一个前台，带两个 Worker：`billing` 和 `shipping`，然后运行四次。

| 运行 | 发生了什么 | 说明什么 |
| --- | --- | --- |
| 1 | Router 委派给 `billing` 并等待 | Router 的 Turn 进入 `WAITING`，等待子任务完成 |
| 2 | Router 把任务后台委派给 `shipping`，用户接着问了别的 | Router 立刻回答并保持可用，稍后被结果唤醒 |
| 3 | Router 委派之后，进程退出 | Job 在任何 Worker 运行之前就已经记录下来 |
| 4 | 一个新进程在同一份数据上启动 | Worker 运行，结果唤醒 Router |

程序使用真实的模型，本页的输出来自针对 `2.1.0-beta2`、使用 `qwen-plus` 的实际运行。模型每次的措辞都不一样，需要对照的是事件的先后顺序。

## 准备

使用带有两个 Durable 依赖的 Maven 工程，见[把已有的 Agent 接入 Durable](/v2.1.0-beta2/zh/docs/durable/integrate#添加依赖)，以及[快速开始](/v2.1.0-beta2/zh/docs/quickstart)里的 `DASHSCOPE_API_KEY`。每次运行都会调用模型，由模型服务商计费。程序会写入工程目录下的 `super-agent-data/`。

## 程序

把下面的类保存为 `src/main/java/demo/SuperAgentTutorial.java`。

```java
package demo;

import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSession;
import io.agentscope.durable.DurableTurn;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class SuperAgentTutorial {

    static final Path DATA = Path.of("super-agent-data");
    static final long START = System.nanoTime();

    public static class BillingTools {
        @Tool(name = "check_invoice", description = "Return the payment state of an invoice")
        public String checkInvoice(
                @ToolParam(name = "invoice", description = "Invoice number") String invoice)
                throws InterruptedException {
            Thread.sleep(3_000);
            return invoice + ": paid twice on 2026-12-03, refund of 49.00 EUR is due";
        }
    }

    public static class ShippingTools {
        @Tool(name = "trace_parcel", description = "Trace a parcel with the carrier. Takes a while")
        public String traceParcel(
                @ToolParam(name = "tracking", description = "Tracking number") String tracking)
                throws InterruptedException {
            Thread.sleep(20_000);
            return tracking + ": held at customs in Leipzig since 2026-12-06";
        }
    }

    /** The Router and its two Workers. Each Worker is a HarnessAgent of its own. */
    static HarnessAgent.Definition router() {
        return HarnessAgent.definition("front-desk", "v1", () -> agent("front-desk", new Toolkit(),
                        "start_job", "await_job", "get_job", "list_jobs")
                .sysPrompt("You are the front desk of a support team. Support hours are 09:00-18:00 CET. "
                        + "Give invoice questions to the billing worker and parcel questions to the "
                        + "shipping worker with start_job. Call await_job only when the user asks you "
                        + "to wait for the result. When a job result reaches you, report it in one sentence."))
                .subagents(List.of(
                        SubagentDeclaration.async("billing", "Checks invoices and payments",
                                () -> agent("billing", toolkit(new BillingTools()), "check_invoice")
                                        .sysPrompt("Check the invoice with check_invoice and report the result.")),
                        SubagentDeclaration.async("shipping", "Traces parcels with the carrier",
                                () -> agent("shipping", toolkit(new ShippingTools()), "trace_parcel")
                                        .sysPrompt("Trace the parcel with trace_parcel and report the result."))));
    }

    static HarnessAgent.Builder agent(String name, Toolkit toolkit, String... allowedTools) {
        var permissions = PermissionContextState.builder().mode(PermissionMode.DONT_ASK);
        for (String tool : allowedTools) {
            permissions.addAllowRule(tool, new PermissionRule(tool, null, PermissionBehavior.ALLOW, "tutorial"));
        }
        return HarnessAgent.builder()
                .name(name)
                .model("dashscope:qwen-plus")
                .toolkit(toolkit)
                .workspace(DATA.resolve("workspaces").resolve(name))
                .disableFilesystemTools()
                .disableShellTool()
                .disableWebTools()
                .permissionContext(permissions.build());
    }

    static Toolkit toolkit(Object tools) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tools);
        return toolkit;
    }

    // Usage: SuperAgentTutorial <wait|background|dispatch|resume> <sessionId>
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        SessionKey key = new SessionKey("demo", args[1]);
        try (var backend = LocalBackend.open(DATA.resolve("backend"));
                var runtime = DurableRuntime.builder()
                        .backend(backend)
                        .harness(AgentScopeAdapter.forHarness(router()))
                        .build()) {
            DurableSession session = mode.equals("resume")
                    ? runtime.getSession(key)
                    : runtime.createSession(key, "front-desk");
            Set<String> active = ConcurrentHashMap.newKeySet();
            try (var events = session.subscribeEvents(
                    EventStreamOptions.builder().fromSnapshot().build(),
                    event -> print(session, event, active))) {
                switch (mode) {
                    case "wait" -> {
                        ask(runtime, session, "wait-1",
                                "Ask billing to check invoice INV-7. Then call await_job for that job "
                                        + "and answer only when you have the result.");
                    }
                    case "background" -> {
                        ask(runtime, session, "background-1",
                                "Ask shipping to trace parcel JD014600 in the background. Do not wait for it.");
                        ask(runtime, session, "background-2", "While that runs: what are your support hours?");
                    }
                    case "dispatch" -> {
                        DurableTurn turn = session.submit("restart-1",
                                "Ask shipping to trace parcel JD014600 in the background. Do not wait for it.");
                        // Run only the Router's Thread, so the process can stop before the Worker starts.
                        while (!turn.status().status().terminal()) {
                            runtime.tick(turn.threadKey());
                        }
                        session.mainThread().listJobs(null, null, 10).items().forEach(job ->
                                System.out.println("job " + job.jobId() + " " + job.status()));
                        return;
                    }
                    case "resume" -> runtime.start();
                    default -> throw new IllegalArgumentException(mode);
                }
                waitUntilIdle(active);
            }
        }
    }

    static void ask(DurableRuntime runtime, DurableSession session, String requestId, String text) {
        System.out.printf("[%3ds] user     %s%n", seconds(), text);
        DurableTurn turn = session.submit(requestId, text);
        runtime.start();
        turn.await(Duration.ofMinutes(3)).toCompletableFuture().join();
    }

    static void print(DurableSession session, SessionStreamEvent event, Set<String> active) {
        if (event instanceof SessionStreamEvent.SnapshotReset reset) {
            reset.snapshot().turns().stream()
                    .filter(turn -> !turn.status().terminal())
                    .forEach(turn -> active.add(turn.turnId()));
            return;
        }
        if (!(event instanceof SessionStreamEvent.Committed committed)) {
            return;
        }
        var e = committed.event();
        String thread = e.threadId() == null ? "" : e.threadId().equals("main") ? "router" : "worker";
        switch (e.type()) {
            case "turn.queued" -> {
                active.add(e.turnId());
                String source = e.data().path("source").asText("");
                System.out.printf("[%3ds] %-8s turn.queued %s%n", seconds(), thread,
                        source.isEmpty() ? "" : "source=" + source);
            }
            case "turn.waiting", "turn.resumed", "turn.delegated" ->
                    System.out.printf("[%3ds] %-8s %s%n", seconds(), thread, e.type());
            case "turn.succeeded", "turn.failed", "turn.cancelled" -> {
                active.remove(e.turnId());
                TurnView view = session.getThread(e.threadId()).getTurn(e.turnId()).status();
                String text = view.output() == null ? String.valueOf(view.error())
                        : view.output().path("content").path(0).path("text").asText();
                System.out.printf("[%3ds] %-8s %s: %s%n", seconds(), thread, e.type(),
                        text.replace('\n', ' '));
            }
            default -> { }
        }
    }

    /** Returns when no Turn of the Session has been active for five seconds. */
    static void waitUntilIdle(Set<String> active) throws InterruptedException {
        long quietSince = System.nanoTime();
        long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
        while (System.nanoTime() < deadline) {
            if (!active.isEmpty()) {
                quietSince = System.nanoTime();
            } else if (System.nanoTime() - quietSince > Duration.ofSeconds(5).toNanos()) {
                return;
            }
            Thread.sleep(200);
        }
    }

    static long seconds() {
        return (System.nanoTime() - START) / 1_000_000_000L;
    }
}
```

### Router 和 Worker

`router()` 就是整个 Super Agent。

- `HarnessAgent.definition("front-desk", "v1", factory)` 给 Router 命名，并提供构建它的工厂。这和[把已有的 Agent 接入 Durable](/v2.1.0-beta2/zh/docs/durable/integrate)里的工厂是同一个思路：每次执行都重新构建 Agent。
- `SubagentDeclaration.async(name, description, factory)` 声明一个 Worker。Router 的模型选择 Worker 时读的就是这段描述。工厂负责构建 Worker，这里每个 Worker 只有一个工具。
- `AgentScopeAdapter.forHarness(router())` 一次调用就把 Router 和两个 Worker 注册到 Runtime。

Router 会自动获得 Job 工具：`start_job`、`await_job`、`get_job`、`list_jobs`、`cancel_job` 和 `update_job`，不需要你来写。辅助方法 `agent(...)` 只允许每个 Agent 使用它需要的工具，其余的直接拒绝而不询问，这样演示不会停下来等确认。

`check_invoice` 耗时 3 秒，`trace_parcel` 耗时 20 秒，等待和不等待的差别因此看得出来。

### 输出里有什么

程序为 Turn 的每一次状态变化打印一行，包括从启动算起的秒数，以及它属于 Router 的 Thread 还是某个 Worker 的 Thread。Worker 运行在同一个 Session 的子 Thread 里。

## 运行 1：委派并等待

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.SuperAgentTutorial -Dexec.args="wait t1"
```

```text
[  0s] user     Ask billing to check invoice INV-7. Then call await_job for that job and answer only when you have the result.
[  0s] router   turn.queued
[  2s] router   turn.waiting
[  2s] worker   turn.queued
[  2s] worker   turn.delegated
[  2s] router   turn.resumed
[  4s] router   turn.waiting
[  7s] worker   turn.succeeded: The invoice INV-7 has been paid twice on 2026-12-03, and a refund of €49.00 is due. ...
[  8s] router   turn.resumed
[  9s] router   turn.succeeded: The invoice INV-7 has been paid twice on 2026-12-03, and a refund of €49.00 is due.
```

从上往下读。

1. 第 2 秒，Router 的模型调用了 `start_job`。后端在记录这次调用的同一个事务里，为 `billing` 创建了一个子 Thread 和其中的一个 Turn，也就是 `worker turn.queued` 那一行。Router 的 Turn 在 Job 被记录时短暂进入 `WAITING`，随即继续。输出里的 `turn.resumed` 表示这次等待结束，和显式 `pause` 之后的 `PAUSED` 状态无关。
2. 第 4 秒，Router 的模型调用了 `await_job`，Router 的 Turn 进入 `WAITING`。这时没有任何东西在为 Router 运行，也没有未结束的模型请求。
3. 第 7 秒，Worker 完成。结果送达 Router，它的 Turn 恢复执行，在第 9 秒给出回答。

用户在同一条消息的回复里就拿到了结果。代价是 Router 的 Thread 在这几秒里被占用，用户这时发来的第二条消息会排在这个 Turn 后面。

`await_job` 带有超时。超时后等待以一个错误结束，交给 Router 的模型处理，Worker 继续运行。

## 运行 2：后台委派，同时继续回答

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.SuperAgentTutorial -Dexec.args="background t2"
```

```text
[  0s] user     Ask shipping to trace parcel JD014600 in the background. Do not wait for it.
[  0s] router   turn.queued
[  2s] router   turn.waiting
[  2s] worker   turn.queued
[  2s] worker   turn.delegated
[  2s] router   turn.resumed
[  3s] user     While that runs: what are your support hours?
[  3s] router   turn.succeeded: Parcel JD014600 tracing has been initiated with shipping in the background.
[  3s] router   turn.queued
[  4s] router   turn.succeeded: Our support hours are 09:00–18:00 CET.
[ 25s] worker   turn.succeeded: The parcel with tracking number JD014600 is currently held at customs in Leipzig ...
[ 25s] router   turn.queued source=background
[ 26s] router   turn.succeeded: The parcel JD014600 is held at customs in Leipzig since December 6, 2026.
```

同样是 `start_job`，后面不跟 `await_job`，过程就完全不同了。

```mermaid
sequenceDiagram
    participant U as 用户
    participant R as Router Thread
    participant W as shipping Thread
    U->>R: 追踪包裹，不用等
    R->>W: start_job
    R-->>U: 第 3 秒：已开始
    U->>R: 你们的服务时间是？
    R-->>U: 第 4 秒：09:00–18:00 CET
    Note over W: trace_parcel 运行 20 秒
    W-->>R: 第 25 秒：结果送达
    Note over R: 当前没有活动的 Turn：<br/>一个后台 Turn 进入队列
    R-->>U: 第 26 秒：包裹滞留在莱比锡海关
```

- **Router 的第一个 Turn 在第 3 秒就结束了。** Job 不依赖它继续运行。第 3 秒的那两行来自程序里不同的线程，打印顺序是反的：第二个问题是在第一个 Turn 结束之后才提交的。
- **第 4 秒，Router 回答了另一个问题**，这时 Worker 还在追踪包裹。
- **第 25 秒，结果唤醒了 Router。** 这时并没有用户消息。`turn.queued source=background` 这一行是后端创建的 Turn，原因是有一个 Job 完成了，而 Router 正好空闲。Router 读取结果并汇报。

第三个回答没有可以返回的请求。在应用里，它通过 Session 的事件流到达用户，前端跟进的就是这个流，见[事件流与 SSE](/v2.1.0-beta2/zh/docs/durable/core/events)。

Job 完成后要不要唤醒 Router，是按 Job 决定的。用 `SubagentDeclaration.async` 声明的 Worker 默认会唤醒；Router 的模型可以在 `start_job` 里传 `wake_on_completion=false`；应用也可以在 Runtime builder 上用 `allowCompletionWakeups(false)` 对整个 Runtime 关闭唤醒。不唤醒时结果会留在那里，Router 在下一个 Turn 里看到它，或者用 `get_job` 主动查询。

## 运行 3：委派之后停掉应用

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.SuperAgentTutorial -Dexec.args="dispatch t3"
```

```text
[  0s] router   turn.queued
[  2s] router   turn.waiting
[  2s] worker   turn.queued
[  2s] worker   turn.delegated
[  2s] router   turn.resumed
[  3s] router   turn.succeeded: Parcel JD014600 tracing has been initiated with shipping in the background.
job exec_a0fa419b75c1c4a0... QUEUED
```

这个模式只推进 Router 的 Thread，然后让进程结束。Worker 的 Turn 已经存在，但还没有人运行它。最后一行是从后端读回来的 Job，状态是 `QUEUED`。

和这个 Job 有关的内容没有一样只在内存里。Router 的回答、Worker 的任务以及两者之间的关联，都是 `super-agent-data/backend/durable.db` 里的记录。

## 运行 4：再次启动

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.SuperAgentTutorial -Dexec.args="resume t3"
```

```text
[ 24s] worker   turn.succeeded: The parcel with tracking number JD014600 is currently held at customs in Leipzig ...
[ 24s] router   turn.queued source=background
[ 25s] router   turn.succeeded: The parcel JD014600 is held at customs in Leipzig since December 6, 2026.
```

新进程没有提交任何东西，只是打开 Session 并调用 `runtime.start()`。Runtime 找到排队中的 Worker Turn 并运行它，结果像运行 2 那样唤醒了 Router。

这是一次在干净位置上的重启：第一个进程在 Worker 开始之前就结束了。它说明已经接受的工作不会丢。它没有说明进程在 Worker 的工具执行到一半时异常退出会怎样。那种情况取决于工具本身，见[中断与恢复](/v2.1.0-beta2/zh/docs/durable/recovery)和[故障接管实验](/v2.1.0-beta2/zh/docs/durable/failover)。

## 该用哪一种委派

| 你需要 | 使用 | 用户的体验 | 重启后是否还在 |
| --- | --- | --- | --- |
| 直接调用的 `HarnessAgent` 在一次请求里找个帮手 | Harness 的[子 Agent](/v2.1.0-beta2/zh/docs/harness/subagent)，用 `agent_spawn` | 在同一个回复里拿到答案，或者在之后的消息里拿到 | 记录还在，运行中的本地工作不在 |
| Router 必须先拿到 Worker 的结果才能回答 | `start_job` 之后调用 `await_job`，如运行 1 | 一次回复，在 Worker 完成之后。这段时间 Router 的 Thread 被占用 | 在。Router 和 Worker 都是有记录的 Turn |
| 现在先回答，结果稍后再说 | 只用 `start_job`，如运行 2 | 立刻得到回复，Job 完成后再收到一条跟进 | 在 |
| 某个工具调用总是要阻塞在子任务上，由你而不是模型决定 | 等待式委派，见[等待结果还是独立运行](/v2.1.0-beta2/zh/docs/durable/super-agent/index#等待结果还是独立运行) | 和 `await_job` 类似 | 在 |

凡是耗时超过用户愿意盯着看的工作，先用后台 Job；只有没有结果就没法回答的地方，再加上 `await_job`。在 Durable 下，Harness 的本地子 Agent 工具不可用，由 Job 工具代替。

## 清理

```bash
rm -rf super-agent-data
```

## 接下来

- [Super Agent](/v2.1.0-beta2/zh/docs/durable/super-agent/index) — 组成部分，以及 Job 怎样在 Thread 之间传递
- [Job 工具](/v2.1.0-beta2/zh/docs/durable/super-agent/jobs) — 每一个 Job 工具，以及对运行中的 Job 补充要求和取消
- [远端 Worker](/v2.1.0-beta2/zh/docs/durable/super-agent/remote-workers) — 自身就是独立服务的 Worker
- [客服工单示例](/v2.1.0-beta2/zh/docs/durable/examples/support-ticket) — 一个 Router 加四个 Worker，使用脚本化的模型，不需要 key 就能运行
