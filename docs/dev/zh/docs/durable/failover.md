---
title: 故障接管实验：运行中的 Brain 异常退出
sidebarTitle: 故障接管实验
description: 让正在执行任务的进程异常退出，一次在模型请求期间，一次在工具执行期间，再看另一个进程接管。看清哪些标识不变、哪些会变，以及什么可能发生两次。
en_link: /dev/en/docs/durable/failover
---

“任务在故障后还能继续”其实包含三种不同的情况，它们给出的保证并不一样。

| 情况 | 进程发生了什么 | 谁来继续 | 本页是否覆盖 |
| --- | --- | --- | --- |
| **正常重启** | 在两个步骤之间停下，比如发布，或者带 `drain` 的停机 | 同一个后端上的下一个进程 | 否。[快速开始](/dev/zh/docs/durable/quickstart)和 [Super Agent 教程](/dev/zh/docs/durable/super-agent/tutorial)演示了这种情况 |
| **异常退出** | 在一个步骤执行到一半时退出，来不及保存任何东西 | 同一个后端上的下一个进程，要等原持有者的租约过期 | 是。本页在一台机器上用 SQLite 实际运行 |
| **由另一个节点接管** | 同上，但其他主机上还有别的 Brain 在运行 | 共用同一个 PostgreSQL 后端的另一个 Brain | 本页没有运行。机制是共享数据库里的同一套租约，见[这个实验没有覆盖什么](#这个实验没有覆盖什么) |

正常重启不会丢任何东西，因为每个步骤都已经走到了一个保存过的位置。异常退出不一样：正在执行的那个步骤没有留下结束记录，Durable 能做什么取决于那是一个什么步骤。这个实验在最关键的两个位置让 Brain 异常退出：模型请求进行中，以及工具执行中。

输出来自针对 `2.1.0-beta2`、使用 `qwen-plus` 的实际运行。同样的程序也在 `main`（`2.1.0-SNAPSHOT`）的构建上重新运行过，两个实验的状态变化相同。

## 程序

使用[把已有的 Agent 接入 Durable](/dev/zh/docs/durable/integrate#添加依赖)里的工程。把下面的类保存为 `src/main/java/demo/FailoverLab.java`。它会写入 `failover-data/`。

```java
package demo;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSession;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.durable.agentscope.NativeToolReconciliation;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.HarnessAgent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public class FailoverLab {

    static final Path DATA = Path.of("failover-data");
    static final Path EFFECTS = DATA.resolve("effects.log");
    static String dieAt = "";

    public static class RefundTools {
        @Tool(name = "issue_refund", description = "Issue the refund for an invoice")
        public String issueRefund(
                @ToolParam(name = "invoice", description = "Invoice number") String invoice)
                throws IOException {
            // The external effect: one line per refund that really happened.
            Files.writeString(EFFECTS, "refund " + invoice + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (dieAt.equals("tool")) {
                System.out.println("[lab] effect written, process dies inside the tool");
                Runtime.getRuntime().halt(17);
            }
            return "Refund issued for " + invoice;
        }
    }

    static HarnessAgent.Builder agent() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new RefundTools());
        return HarnessAgent.builder()
                .name("refund-assistant")
                .sysPrompt("You issue refunds with issue_refund when asked, then confirm in one sentence.")
                .model("dashscope:qwen-plus")
                .toolkit(toolkit)
                .workspace(DATA.resolve("workspace"))
                .disableFilesystemTools()
                .disableShellTool()
                .disableWebTools();
    }

    // Usage: FailoverLab submit  <sessionId> <requestId> <message...>
    //        FailoverLab brain   <sessionId> [model|tool]   (where this process should die)
    //        FailoverLab inspect <sessionId>
    //        FailoverLab reconcile <sessionId> <invoice>   (after checking effects.log)
    public static void main(String[] args) throws Exception {
        Files.createDirectories(DATA);
        SessionKey key = new SessionKey("lab", args[1]);
        try (var backend = LocalBackend.open(DATA.resolve("backend"));
                var runtime = DurableRuntime.builder()
                        .backend(backend)
                        .leaseDuration(Duration.ofSeconds(5))
                        .harness("refund-assistant", "v1",
                                AgentScopeAdapter.forHarness(binding -> agent(), Map.of()))
                        .build()) {
            switch (args[0]) {
                case "submit" -> {
                    DurableSession session = runtime.createSession(key, "refund-assistant");
                    var turn = session.submit(args[2],
                            String.join(" ", Arrays.copyOfRange(args, 3, args.length)));
                    System.out.println("submitted " + turn.turnId() + " " + turn.status().status());
                }
                case "brain" -> {
                    dieAt = args.length > 2 ? args[2] : "";
                    brain(runtime, runtime.getSession(key));
                }
                case "inspect" -> inspect(runtime.getSession(key));
                case "reconcile" -> {
                    // An operator has checked effects.log and confirms the refund happened.
                    DurableSession session = runtime.getSession(key);
                    TurnView turn = session.listTurns(null, 10).items().get(0);
                    String callId = null;
                    for (var e : session.getTurn(turn.turnId()).listEvents(null, 200).events()) {
                        if (e.type().equals("tool.call.updated")
                                && e.data().path("status").asText().equals("UNKNOWN")) {
                            System.out.println("unknown call: " + e.data());
                            callId = e.data().path("callId").asText();
                        }
                    }
                    var proof = ToolResultBlock.text("Refund issued for " + args[2])
                            .withIdAndName(callId, "issue_refund")
                            .withState(ToolResultState.SUCCESS);
                    new NativeToolReconciliation("operator-check-1", "file:effects.log#1", List.of(proof))
                            .submit(backend, turn.thread(), turn.turnId());
                    System.out.println("evidence submitted for call " + callId);
                }
                default -> throw new IllegalArgumentException(args[0]);
            }
        }
    }

    static void brain(DurableRuntime runtime, DurableSession session) throws Exception {
        long start = System.nanoTime();
        try (var events = session.subscribeEvents(
                EventStreamOptions.builder().fromSnapshot().build(),
                event -> {
                    if (!(event instanceof SessionStreamEvent.Committed committed)) {
                        return;
                    }
                    var e = committed.event();
                    String type = e.type();
                    if (type.startsWith("turn.") || type.startsWith("run.")
                            || type.startsWith("model.call.") || type.equals("tool.call.updated")) {
                        String status = e.data().path("status").asText("");
                        System.out.printf("[%2ds] %s %s%n",
                                (System.nanoTime() - start) / 1_000_000_000L, type, status);
                    }
                    if (dieAt.equals("model") && type.equals("model.call.started")) {
                        System.out.println("[lab] process dies while the model request is open");
                        Runtime.getRuntime().halt(17);
                    }
                })) {
            runtime.start();
            // Stop when the Turn has ended, or has been waiting for ten seconds.
            long waitingSince = -1;
            while (System.nanoTime() - start < Duration.ofMinutes(2).toNanos()) {
                TurnView turn = session.listTurns(null, 10).items().get(0);
                if (turn.status().terminal()) {
                    break;
                }
                if (turn.status() == TurnStatus.WAITING) {
                    if (waitingSince < 0) {
                        waitingSince = System.nanoTime();
                    } else if (System.nanoTime() - waitingSince > Duration.ofSeconds(10).toNanos()) {
                        break;
                    }
                } else {
                    waitingSince = -1;
                }
                Thread.sleep(200);
            }
        }
        inspect(session);
    }

    static void inspect(DurableSession session) throws IOException {
        for (TurnView turn : session.listTurns(null, 10).items()) {
            System.out.println("turn " + turn.turnId().substring(0, 13) + " " + turn.status()
                    + (turn.waiting() == null ? "" : " waiting=" + turn.waiting().key()));
            session.getTurn(turn.turnId()).listRuns(null, 10).items().forEach(run ->
                    System.out.println("  run " + run.runId().substring(0, 12)
                            + " owner=" + run.owner().substring(0, 8) + " epoch=" + run.epoch()
                            + " " + run.status() + (run.reason() == null ? "" : " reason=" + run.reason())));
            if (turn.status() == TurnStatus.SUCCEEDED) {
                System.out.println("  answer: "
                        + turn.output().path("content").path(0).path("text").asText());
            }
        }
        long effects = Files.exists(EFFECTS) ? Files.readAllLines(EFFECTS).size() : 0;
        System.out.println("refunds in effects.log: " + effects);
    }
}
```

需要注意的几处：

- **`issue_refund` 会产生 Durable 之外的效果。** 它往 `effects.log` 里追加一行。不管任何记录怎么写，这个文件有几行，就是实际发生了几次退款。
- **进程用 `Runtime.halt` 终止自己**，JVM 立刻结束，不执行 shutdown hook，也不调用 `close()`。效果相当于在一个精确的位置执行 `kill -9`。
- **租约是 5 秒**，比默认的 30 秒短，这样实验不用等太久。持有 Turn 的 Brain 在运行期间不断续约。Brain 没了之后，在这份租约过期之前，谁都不能碰这个 Turn。
- **程序每运行一次就是一个新的 Brain**，有新的持有者 ID。它和上一个 Brain 之间只共用数据目录。

## 实验 1：模型请求期间发生进程故障

提交一个任务。这个进程只负责记录，不执行任何东西：

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FailoverLab \
  -Dexec.args="submit m1 req-1 Summarize in one sentence why refunds need an invoice number."
```

```text
submitted turn_d497da22-afd2-490e-923d-b5aed799de1d QUEUED
```

启动一个 Brain，它会在模型请求一开始就异常退出：

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FailoverLab -Dexec.args="brain m1 model"
```

```text
[ 0s] turn.started
[ 0s] run.prepared PREPARED
[ 0s] run.started RUNNING
[ 0s] model.call.started
[lab] process dies while the model request is open
```

Maven 会报告构建失败，因为 JVM 以退出码 17 结束。看看后端里现在是什么：

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FailoverLab -Dexec.args="inspect m1"
```

```text
turn turn_d497da22 RUNNING
  run run_c85797c0 owner=045b1306 epoch=1 RUNNING
refunds in effects.log: 0
```

记录里仍然是 `RUNNING`。只看记录，没有办法知道持有者已经不在了，只有不再续约的租约能说明这一点。

启动第二个 Brain，这次不带自杀开关：

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FailoverLab -Dexec.args="brain m1"
```

```text
[ 0s] run.lost LOST
[ 0s] run.prepared PREPARED
[ 0s] run.started RUNNING
[ 0s] model.call.started
[ 2s] model.call.ended COMPLETED
[ 2s] run.ended COMPLETED
[ 2s] turn.succeeded
turn turn_d497da22 SUCCEEDED
  run run_c85797c0 owner=045b1306 epoch=1 LOST reason=ownership_lost
  run run_1b85c47e owner=877da796 epoch=2 COMPLETED reason=MODEL_STOP
  answer: Refunds require an invoice number to uniquely identify the original transaction, ...
refunds in effects.log: 0
```

第二个进程启动起来的时候，5 秒的租约已经过期，所以它立刻认领了这个 Turn。用默认租约的话，认领最晚会发生在进程被杀之后 30 秒。

| | 被杀之前 | 接管之后 |
| --- | --- | --- |
| Turn | `turn_d497da22` | 同一个 Turn。客户端手里的句柄和请求 ID 仍然有效 |
| Run | `run_c85797c0`，`RUNNING` | 被标记为 `LOST`，原因是 `ownership_lost`。新的 Run `run_1b85c47e` 完成了工作 |
| 持有者和 epoch | `045b1306`，epoch 1 | `877da796`，epoch 2。如果第一个进程还活着，它现在的写入会被拒绝，错误码是 `FENCED` |
| 模型请求 | 已发起，没有记录到回复 | **重新发送。** 模型服务商被调用了两次，也计费两次。记录下来的是第二次的回复 |

模型请求重复一次，是这种故障的预期代价。它带来两点影响。客户端在第一次请求期间看到的流式文本，可能和最终的消息不一样，所以在 `message.completed` 之前，流式文本都应当视为临时内容。另外，如果第一次的回复在进程被杀之前已经提交，新的 Run 会直接复用它，不会再调用模型。

## 实验 2：工具执行期间发生进程故障

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FailoverLab \
  -Dexec.args="submit t1 req-1 Issue the refund for invoice INV-7."
mvn -q compile exec:java -Dexec.mainClass=demo.FailoverLab -Dexec.args="brain t1 tool"
```

```text
submitted turn_7ebb9af9-a98b-4746-b33a-3908f84e91f4 QUEUED
[ 0s] turn.started
[ 0s] run.prepared PREPARED
[ 0s] run.started RUNNING
[ 0s] model.call.started
[ 1s] model.call.ended COMPLETED
[ 1s] tool.call.updated REQUESTED
[lab] effect written, process dies inside the tool
[ 1s] tool.call.updated RUNNING
```

退款已经写入，进程在工具返回之前退出了。Durable 记录了工具已经派发，但没有拿到结果。

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FailoverLab -Dexec.args="brain t1"
```

```text
[ 0s] run.lost LOST
[ 0s] tool.call.updated UNKNOWN
[ 0s] turn.waiting
turn turn_7ebb9af9 WAITING waiting=native-tool-reconciliation
  run run_b197a037 owner=f044de8d epoch=1 LOST reason=ownership_lost
refunds in effects.log: 1
```

第二个 Brain 接管了这个 Turn，但**没有**再执行一次工具。`effects.log` 里仍然只有一行。这次工具调用被标记为 `UNKNOWN`，Turn 处于 `WAITING`，等着有人来说明到底发生了什么。再启动多少个 Brain 都不会改变这一点，Turn 会一直停在这里。

这是有意为之。记录只说明工具开始执行了，没有说明退款有没有发出去。再执行一次可能让客户收到两笔退款，跳过它则可能一笔都没有。Durable 无从判断，所以停下来询问。

### 处理结果未知的调用

需要有人去核实效果有没有发生，可以是一个人，也可以是一个能访问真实系统的程序。在这个实验里就是查看 `effects.log`：INV-7 的退款记录在里面。程序的 `reconcile` 模式把这个核实结果记录下来：

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FailoverLab -Dexec.args="reconcile t1 INV-7"
```

```text
unknown call: {"callId":"call_d53030e7857d49d1860b0a","status":"UNKNOWN","reason":"execution_outcome_unconfirmed"}
evidence submitted for call call_d53030e7857d49d1860b0a
```

它构造了一个 `NativeToolReconciliation`，其中包含一个请求 ID、一个指向证据的引用，以及针对原来那个调用 ID 的一份已核实的结果，然后通过后端提交。这是给应用运维人员用的操作，不面向终端用户，走的是后端而不是公开 API。

现在 Brain 可以继续了：

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FailoverLab -Dexec.args="brain t1"
```

```text
[ 0s] tool.call.updated SUCCEEDED
[ 0s] turn.resumed
[ 0s] run.prepared PREPARED
[ 0s] run.started RUNNING
[ 0s] model.call.started
[ 1s] model.call.ended COMPLETED
[ 1s] run.ended COMPLETED
[ 1s] turn.succeeded
turn turn_7ebb9af9 SUCCEEDED
  run run_b197a037 owner=f044de8d epoch=1 LOST reason=ownership_lost
  run run_c4543970 owner=8999290c epoch=3 COMPLETED reason=MODEL_STOP
  answer: The refund for invoice INV-7 has been successfully issued.
refunds in effects.log: 1
```

| | 被杀之前 | 接管并核实之后 |
| --- | --- | --- |
| Turn | `turn_7ebb9af9` | 同一个 Turn |
| Run | `run_b197a037` | `LOST`。一个新的 Run 完成了这个 Turn |
| 工具调用 | `call_d53030e7...`，已派发 | 同一个调用 ID。它的结果是运维人员提供的那一份 |
| 工具本身 | 执行了一次 | **没有再执行。**`effects.log` 里只有一笔退款 |
| 带有工具调用的第一次模型回复 | 在被杀之前已经提交 | 被复用。只有最终回答需要一次新的模型请求 |

如果核实的结论是退款没有发出去，运维人员提供的就是一份失败的结果，模型会根据这个信息决定下一步怎么做。

## 什么可能重复

| 进程故障发生在 | Durable 会重复 | Durable 不会重复 | 是否需要你介入 |
| --- | --- | --- | --- |
| 回复还没有提交的模型请求期间 | 模型请求 | 在它之前已经提交的任何内容 | 不需要 |
| 在 Agent 内部执行的工具期间 | 什么都不重复 | 工具 | 需要，由你提供结果 |
| 路由到 Hands 的工具期间 | 按 ID 查询原来那次执行 | 工具，前提是 Hands 能找到那次执行 | 只有结果被报告为未知时才需要 |
| 两个步骤之间 | 什么都不重复 | 什么都不重复 | 不需要 |

第二行就是把有重要效果的工具路由到 Hands 的理由。Hands Worker 有自己的执行台账，所以接替的 Brain 可以去问原来那次调用的结果。在 Agent 进程内部执行的工具没有这样的台账。[工具绑定](/dev/zh/docs/durable/core/tool-bindings)说明了怎样路由一个工具。第三行是根据设计和仓库里的测试写的，没有为本页实际运行。

**需要开发版本。** 在 `main` 上（`2.1.0-beta2` 中没有），可以用 `AgentScopeAdapter.withNativeToolRecovery(...)` 声明某个工具重复执行是安全的，这样 Turn 不需要运维人员介入就能继续。默认行为仍然是这里展示的：不自动重放。见[中断场景与故障恢复](/dev/zh/docs/durable/recovery)。

## 这个实验没有覆盖什么

- **跨主机接管。** 两个 Brain 是在同一台机器上、先后在同一个 SQLite 文件上运行的。SQLite 只服务一台主机。使用 PostgreSQL 时，第二个 Brain 本来就在另一个节点上运行，租约过期后由它认领 Turn，不需要有人去启动进程。认领、把 Run 标记为 `LOST` 以及隔离旧持有者，用的是同一套代码。仓库里针对后端契约测试了这条路径，本页没有实际运行。
- **两个 Brain 同时存活。** 实验里第一个进程已经退出。一个还活着但很慢、或者和数据库断开的 Brain，会以同样的方式失去租约，它迟到的写入会被拒绝，错误码是 `FENCED`。
- **Hands 和 RocketMQ。** 这里的工具是在 Agent 内部执行的。
- **Docker 回归。** 仓库里的 `agentscope-durable/scripts/docker-regression/run.py` 会在容器里运行 PostgreSQL、RocketMQ 和多个 Brain，并强制终止其中一个。它需要 Docker，本页没有实际运行。

## 清理

```bash
rm -rf failover-data
```

## 相关文档

- [中断场景与故障恢复](/dev/zh/docs/durable/recovery) — Turn 的每个阶段，以及每种部署能恢复什么
- [接管、重试与结果核实](/dev/zh/docs/durable/core/retry) — 重试策略与结果未知的调用
- [部署拓扑](/dev/zh/docs/durable/deployment) — 从单进程到 Brain 与 Hands 分离
