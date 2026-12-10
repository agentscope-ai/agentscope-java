---
title: 'Failover lab: a running Brain exits abnormally'
sidebarTitle: Failover lab
description: Make the process that runs a task exit abnormally, once during a model request and once inside a tool, and watch another process take over. See which identities stay, which change, and what can happen twice.
zh_link: /dev/zh/docs/durable/failover
---

"The task survives a failure" covers three different situations, and they give different guarantees.

| Situation | What happens to the process | Who continues | Covered on this page |
| --- | --- | --- | --- |
| **Orderly restart** | It stops between steps, for a deployment or a shutdown with `drain` | The next process on the same backend | No. The [Quickstart](/dev/en/docs/durable/quickstart) and the [Super Agent tutorial](/dev/en/docs/durable/super-agent/tutorial) show it |
| **Abnormal exit** | It exits in the middle of a step, with no chance to save anything | The next process on the same backend, after the previous owner's lease has expired | Yes, run here with SQLite on one machine |
| **Takeover by another node** | The same, while other Brains are running on other hosts | Another Brain that shares the PostgreSQL backend | Not run here. The mechanism is the same lease in a shared database, see [the limits](#what-this-lab-does-not-show) |

An orderly restart loses nothing, because every step had reached a saved point. An abnormal exit is different: the step that was running has no recorded end, and what Durable can do about it depends on what that step was. This lab makes a Brain exit abnormally at the two places that matter, inside a model request and inside a tool.

The outputs are from runs against `2.1.0-beta2` with `qwen-plus`. The same program was also run against a build of `main` (`2.1.0-SNAPSHOT`), with the same status changes in both experiments.

## The program

Use the project from [Add Durable to an existing agent](/dev/en/docs/durable/integrate#add-the-dependencies). Save this class as `src/main/java/demo/FailoverLab.java`. It writes to `failover-data/`.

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

The parts to notice:

- **`issue_refund` has an effect outside Durable.** It appends a line to `effects.log`. The number of lines in that file is the number of refunds that really happened, whatever any record says.
- **The process terminates itself with `Runtime.halt`**, which ends the JVM at once, without shutdown hooks or `close()`. The effect is that of `kill -9`, at an exact place.
- **The lease is 5 seconds**, down from the default 30, so the lab does not have to wait. A Brain that holds a Turn renews its lease while it runs. When the Brain is gone, nobody else may touch the Turn until that lease has expired.
- **Each run of the program is a new Brain** with a new owner ID. It shares only the data directory with the one before.

## Experiment 1: process failure during a model request

Submit a task. This process only records it and runs nothing:

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FailoverLab \
  -Dexec.args="submit m1 req-1 Summarize in one sentence why refunds need an invoice number."
```

```text
submitted turn_d497da22-afd2-490e-923d-b5aed799de1d QUEUED
```

Start a Brain that exits abnormally as soon as the model request has started:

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

Maven reports a failed build because the JVM exited with code 17. Look at what the backend holds now:

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FailoverLab -Dexec.args="inspect m1"
```

```text
turn turn_d497da22 RUNNING
  run run_c85797c0 owner=045b1306 epoch=1 RUNNING
refunds in effects.log: 0
```

The record still says `RUNNING`. Nothing can tell from the record alone that the owner is gone. Only the lease, which is no longer renewed, will show it.

Start a second Brain, without a failure point:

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

By the time the second process was up, the 5-second lease had run out, so it claimed the Turn at once. With the default lease the claim would have come up to 30 seconds after the failure.

| | Before the failure | After the takeover |
| --- | --- | --- |
| Turn | `turn_d497da22` | The same Turn. The client's handle and request ID stay valid |
| Run | `run_c85797c0`, `RUNNING` | Marked `LOST` with `ownership_lost`. A new Run `run_1b85c47e` did the work |
| Owner and epoch | `045b1306`, epoch 1 | `877da796`, epoch 2. If the first process were still alive, its writes would now be rejected as `FENCED` |
| Model request | Started, no reply recorded | **Sent again.** The provider was called twice and billed twice. The second reply is the one on record |

A repeated model request is the expected cost of this failure. It has two consequences. Text that a client saw streaming from the first request may differ from the final message, so treat streamed text as provisional until `message.completed`. And if the first reply had been committed before the failure, the new Run would have reused it without calling the model again.

## Experiment 2: process failure during tool execution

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

The refund was written, and the process exited before the tool could return. Durable recorded that the tool was dispatched. It has no result.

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

The second Brain took the Turn over and did **not** run the tool again. `effects.log` still has one line. The tool call is marked `UNKNOWN`, and the Turn is `WAITING` for someone to say what happened. Starting more Brains changes nothing: the Turn stays where it is.

This is deliberate. The record says the tool started and does not say whether the refund went out. Running it again might pay the customer twice, and skipping it might pay nothing. Durable cannot know, so it stops and asks.

### Resolve the unknown outcome

Someone, a person or a program with access to the real system, checks whether the effect happened. Here that means reading `effects.log`: the refund for INV-7 is there. The `reconcile` mode of the program records that finding:

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FailoverLab -Dexec.args="reconcile t1 INV-7"
```

```text
unknown call: {"callId":"call_d53030e7857d49d1860b0a","status":"UNKNOWN","reason":"execution_outcome_unconfirmed"}
evidence submitted for call call_d53030e7857d49d1860b0a
```

It builds a `NativeToolReconciliation` with a request ID, a reference to the evidence and one verified result for the original call ID, and submits it through the backend. This is an operation for the application's operators, not for end users, and it goes through the backend and not through the public API.

Now a Brain can continue:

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

| | Before the failure | After takeover and reconciliation |
| --- | --- | --- |
| Turn | `turn_7ebb9af9` | The same Turn |
| Run | `run_b197a037` | `LOST`. A new Run finished the Turn |
| Tool call | `call_d53030e7...`, dispatched | The same call ID. Its result is the one supplied by the operator |
| The tool itself | Ran once | **Not run again.** One refund in `effects.log` |
| First model reply, with the tool call | Committed before the failure | Reused. Only the final answer needed a new model request |

If the check had shown that the refund did not go out, the operator would supply a failed result, and the model would decide what to do next with that information.

## What may repeat

| The process failed during | Durable repeats | Durable does not repeat | You may need to act |
| --- | --- | --- | --- |
| A model request without a committed reply | The model request | Anything committed before it | No |
| A tool that runs inside the agent | Nothing | The tool | Yes. Supply the outcome |
| A tool routed to Hands | A lookup of the original execution by its ID | The tool, when Hands can find the execution | Only if the outcome is reported as unknown |
| Between steps | Nothing | Nothing | No |

The second row is the reason to route a tool with important effects to Hands. A Hands worker keeps its own ledger of executions, so a replacement Brain can ask for the result of the original call. A tool inside the agent's process has no such ledger. [Tool bindings](/dev/en/docs/durable/core/tool-bindings) shows how to route a tool. The third row is described from the design and the repository's tests, and was not run for this page.

**Requires the development version.** On `main` (not in `2.1.0-beta2`), a tool that is safe to repeat can be declared so with `AgentScopeAdapter.withNativeToolRecovery(...)`, and the Turn then continues without an operator. The default stays as shown here: no automatic replay. See [Interruptions and recovery](/dev/en/docs/durable/recovery).

## What this lab does not show

- **Takeover between hosts.** Both Brains ran on one machine, one after the other, on a SQLite file. SQLite serves one host. With PostgreSQL the second Brain is already running on another node and claims the Turn when the lease expires, without anyone starting a process. The claim, the `LOST` Run and the fencing are the same code. The repository tests this path against the backend contract. It was not run for this page.
- **Two Brains alive at once.** The first process had exited. A Brain that is alive but slow, or cut off from the database, loses its lease in the same way, and its late writes are rejected as `FENCED`.
- **Hands and RocketMQ.** The tool here ran inside the agent.
- **The Docker regression.** The repository's `agentscope-durable/scripts/docker-regression/run.py` runs PostgreSQL, RocketMQ and several Brains in containers and terminates one of them. It needs Docker and was not run for this page.

## Clean up

```bash
rm -rf failover-data
```

## Related pages

- [Interruptions and recovery](/dev/en/docs/durable/recovery) — every phase of a Turn, and what each deployment recovers
- [Takeover, retries and reconciliation](/dev/en/docs/durable/core/retry) — retry policy and unknown outcomes
- [Deployment topologies](/dev/en/docs/durable/deployment) — from one process to separate Brains and Hands
