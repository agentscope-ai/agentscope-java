---
title: Build your first Super Agent
sidebarTitle: 'Tutorial: first Super Agent'
description: One Router and two Workers, built in steps. The Router delegates and waits, then delegates in the background, keeps answering users, is woken by the result, and continues after the application restarts.
zh_link: /dev/zh/docs/durable/super-agent/tutorial
---

A Super Agent is a Router that hands work to Workers as Jobs. The Router talks to the user. Each Worker is an agent of its own with its own tools, and it works in a Thread of its own. By default that Thread is a child Thread in the Router's Session, not a separate Session. A Worker's work is a task recorded in the Durable backend, so it does not depend on the Router's request or on one process.

This tutorial builds a front desk for a support team with two Workers, `billing` and `shipping`, and runs it four times.

| Run | What happens | Shows |
| --- | --- | --- |
| 1 | The Router delegates to `billing` and waits | The Router's Turn goes to `WAITING` until the child task completes |
| 2 | The Router delegates to `shipping` in the background, and the user asks something else | The Router answers at once and stays available. The result wakes it later |
| 3 | The Router delegates, then the process exits | The Job is recorded before any Worker has run |
| 4 | A new process starts on the same data | The Worker runs, and the result wakes the Router |

The program uses a real model, and the outputs on this page are from runs against `2.1.0-beta2` with `qwen-plus`. The model words its answers differently each time. The sequence of events is what to compare. The same program was also run against a build of `main` (`2.1.0-SNAPSHOT`), with the same sequence of events in all four runs.

## Prerequisites

Use the Maven project with the two Durable dependencies from [Add Durable to an existing agent](/dev/en/docs/durable/integrate#add-the-dependencies), and the `DASHSCOPE_API_KEY` from the [Quickstart](/dev/en/docs/quickstart). Every run calls the model and is billed by the provider. The program writes to `super-agent-data/` in the project directory.

## The program

Save this class as `src/main/java/demo/SuperAgentTutorial.java`.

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

### The Router and the Workers

`router()` is the whole Super Agent.

- `HarnessAgent.definition("front-desk", "v1", factory)` names the Router and gives the factory that builds it. This is the same idea as the factory in [Add Durable to an existing agent](/dev/en/docs/durable/integrate): the agent is built for each invocation.
- `SubagentDeclaration.async(name, description, factory)` declares a Worker. The description is what the Router's model reads when it chooses a Worker. The factory builds the Worker, here with one tool each.
- `AgentScopeAdapter.forHarness(router())` registers the Router and both Workers with the runtime in one call.

The Router receives the Job tools automatically: `start_job`, `await_job`, `get_job`, `list_jobs`, `cancel_job` and `update_job`. You do not write them. The `agent(...)` helper allows each agent only the tools it needs and denies the rest without asking, which keeps the demo from stopping for a confirmation.

`check_invoice` takes 3 seconds and `trace_parcel` takes 20, so the difference between waiting and not waiting is visible.

### What the output shows

The program prints one line for each state change of a Turn, with the seconds since start and whether it belongs to the Router's Thread or to a Worker's Thread. A Worker runs in a child Thread of the same Session.

## Run 1: delegate and wait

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

Read it from the top.

1. At 2 s the Router's model called `start_job`. The backend created a child Thread for `billing` and a Turn in it, in the same transaction that recorded the call. That is the `worker turn.queued` line. The Router's Turn went to `WAITING` for an instant while the Job was recorded and then went on. The `turn.resumed` line marks the end of that wait. It is unrelated to the `PAUSED` status that follows an explicit `pause`.
2. At 4 s the Router's model called `await_job`. The Router's Turn went to `WAITING`. Nothing runs for the Router now, and no model request is open.
3. At 7 s the Worker finished. Its result was delivered to the Router, whose Turn resumed and produced the answer at 9 s.

The user got the result in the reply to the same message. The price is that the Router's Thread was busy for those seconds. A second message from the user would have queued behind this Turn.

`await_job` takes a timeout. When it expires, the wait ends with an error for the Router's model to handle, and the Worker keeps running.

## Run 2: delegate in the background and keep answering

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

The same `start_job`, without `await_job` after it, gives a different shape.

```mermaid
sequenceDiagram
    participant U as User
    participant R as Router Thread
    participant W as shipping Thread
    U->>R: trace the parcel, do not wait
    R->>W: start_job
    R-->>U: 3 s: started
    U->>R: what are your support hours?
    R-->>U: 4 s: 09:00–18:00 CET
    Note over W: trace_parcel runs for 20 s
    W-->>R: 25 s: result delivered
    Note over R: no Turn is active:<br/>a background Turn is queued
    R-->>U: 26 s: held at customs in Leipzig
```

- **The Router's first Turn ended at 3 s.** The Job went on without it. The two lines at 3 s come from different threads of the program and are printed in the reverse order: the second question is submitted only after the first Turn has ended.
- **The Router answered another question at 4 s**, while the Worker was still tracing.
- **At 25 s the result woke the Router.** No user message arrived. The line `turn.queued source=background` is a Turn that the backend created because a Job finished and the Router was idle. The Router read the result and reported it.

The third answer has no request to return to. In an application it reaches the user through the Session's event stream, which the frontend follows, see [Event streams and SSE](/dev/en/docs/durable/core/events).

Whether a finished Job wakes the Router is decided per Job. Workers declared with `SubagentDeclaration.async` wake it by default, the Router's model can pass `wake_on_completion=false` to `start_job`, and the application can turn wakeups off for the whole runtime with `allowCompletionWakeups(false)` on the runtime builder. Without a wakeup the result waits, and the Router sees it in its next Turn or asks with `get_job`.

## Run 3: stop the application after delegating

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

This mode drives only the Router's Thread and then lets the process end. The Worker's Turn exists and nobody has run it. The last line reads the Job back from the backend: it is `QUEUED`.

Nothing about the Job lives in memory. The Router's answer, the Worker's task and the link between them are rows in `super-agent-data/backend/durable.db`.

## Run 4: start again

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.SuperAgentTutorial -Dexec.args="resume t3"
```

```text
[ 24s] worker   turn.succeeded: The parcel with tracking number JD014600 is currently held at customs in Leipzig ...
[ 24s] router   turn.queued source=background
[ 25s] router   turn.succeeded: The parcel JD014600 is held at customs in Leipzig since December 6, 2026.
```

The new process submits nothing. It opens the Session and calls `runtime.start()`. The runtime finds the queued Worker Turn, runs it, and the result wakes the Router as in run 2.

This is a restart at a clean point: the first process ended before the Worker had started. It shows that accepted work is not lost. It does not show what happens when a process is killed while a Worker's tool is running. That case depends on the tool, and [Interruptions and recovery](/dev/en/docs/durable/recovery) and [Failover lab](/dev/en/docs/durable/failover) describe it.

## Which kind of delegation to use

| You need | Use | What the user experiences | Survives a restart |
| --- | --- | --- | --- |
| A helper inside one request of a `HarnessAgent` that is called directly | A Harness [subagent](/dev/en/docs/harness/subagent) with `agent_spawn` | The answer in the same reply, or on a later message | The record does. Running local work does not |
| The Worker's result before the Router can answer | `start_job`, then `await_job`, as in run 1 | One reply, after the Worker is done. The Router's Thread is busy meanwhile | Yes. Router and Worker are both recorded Turns |
| An answer now and the result later | `start_job` alone, as in run 2 | An immediate reply, then a follow-up when the Job finishes | Yes |
| A tool call that always blocks on a child, decided by you and not by the model | A joined delegation, see [Joined or detached](/dev/en/docs/durable/super-agent/index#joined-or-detached) | Like `await_job` | Yes |

Start with background Jobs for anything that takes longer than a user is willing to watch, and add `await_job` where an answer is useless without the result. Under Durable the local subagent tools of Harness are not available. The Job tools take their place.

## Clean up

```bash
rm -rf super-agent-data
```

## Where to go next

- [Super Agent](/dev/en/docs/durable/super-agent/index) — the parts and how a Job travels between Threads
- [Job tools](/dev/en/docs/durable/super-agent/jobs) — every Job tool, steering and cancelling a running Job
- [Remote workers](/dev/en/docs/durable/super-agent/remote-workers) — Workers that are services of their own
- [Support ticket example](/dev/en/docs/durable/examples/support-ticket) — a Router with four Workers and a scripted model, runnable without a key
