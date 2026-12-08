---
title: "Quick Start"
description: "Run two offline examples that show what Durable keeps across processes, then connect your own agent, subscribe to events and control a task."
zh_link: /v2.1.0-beta2/zh/docs/durable/quickstart
---

This page has three parts. The first two run examples from the repository, without a model key, a database server or Docker. They show two different things Durable keeps across processes: an accepted request, and a piece of work that was still running. The third part connects your own agent.

## Before you start

You need JDK 17 or newer, Maven, and a POSIX shell. Check out the release tag so that the examples match this version of the documentation:

```sh
git clone --branch v2.1.0-beta2 --depth 1 https://github.com/agentscope-ai/agentscope-java.git
cd agentscope-java
```

Both examples use a scripted offline model and store everything in a local SQLite directory. The first build downloads dependencies and takes a few minutes.

<span id="run-the-offline-example" />

## Step 1: submit the same request from two processes

```sh
bash agentscope-examples/durable/integrated/quickstart/run.sh
```

The script builds the example and starts it twice, one JVM after the other, on the same data directory. Each JVM creates or reopens the Session `demo/conversation` and submits a request with the ID `request-1`. Each prints one line:

```text
quickstart verified turn=turn_fa9c1e50-… status=SUCCEEDED cursor=session-events.… modelInvocations=1 runs=1 modelCalls=1
quickstart verified turn=turn_fa9c1e50-… status=SUCCEEDED cursor=session-events.… modelInvocations=0 runs=1 modelCalls=1
```

Compare the two lines.

| Field | First process | Second process | What it tells you |
| --- | --- | --- | --- |
| `turn` | `turn_fa9c1e50-…` | The same ID | The second `submit` did not create a task. It found the Turn that `request-1` had already created |
| `modelInvocations` | `1` | `0` | The second process did not call the model. It read the stored result |
| `runs`, `modelCalls` | `1`, `1` | `1`, `1` | The record of what was executed belongs to the Turn, not to the process |

This is request deduplication. A client that never received the response to a `submit` can send the same request ID and input again and gets the original task, finished or not. The scope of a request ID is one Thread.

The first process finished its work before it exited, so this step does not show recovery of unfinished work. The next step does.

The script deletes its temporary directory when it ends. To keep the database, run the JAR yourself with `--durable.quickstart.data-directory=./durable-demo`.

## Step 2: stop a process while a tool is running

```sh
bash agentscope-examples/durable/integrated/tool-in-sandbox/run.sh
```

This example gives the agent one tool that runs a shell command in a sandbox. The sandbox here is a local directory with the permissions of your user, not a container. The script starts the application twice on the same data directory, with a different phase each time.

```text
tool-in-sandbox verified phase=START turn=turn_a0e5cd3a-… turnStatus=WAITING executionState=RUNNING resource=adec3cba-… deleted=false modelInvocations=1 answer=null
tool-in-sandbox verified phase=RESUME turn=turn_a0e5cd3a-… turnStatus=SUCCEEDED executionState=SUCCEEDED resource=adec3cba-… deleted=true modelInvocations=2 answer=Sandbox result applied: recovered
```

| Phase | What the process does | What the output shows |
| --- | --- | --- |
| `START` | Submits a Turn. The model asks for the tool. The command is started in the sandbox, and the process exits while it is still running | `turnStatus=WAITING` and `executionState=RUNNING`: the Turn is parked on a tool that has not reported a result. One model call so far, no answer |
| `RESUME` | Opens the same directory and starts the runtime. It finds the unfinished Turn, looks up the original command by its execution ID, takes its result and lets the agent continue | The same `turn` and the same sandbox `resource`. `modelInvocations=2` is the total for the Turn: the reply recorded during `START` was reused, and one more request was made after the tool result arrived. The sandbox is deleted at the end |

The command writes the word `once` to a file named `count` when it completes, and the file does not exist yet when the first process exits. The example fails unless the file contains exactly one `once` at the end. The second process did not start the command again. It reconnected to the one that was already there.

Keep in mind what this run does and does not cover. The first process shuts down in an orderly way and the second one runs on the same machine with the same data directory. That is a restart. A process that is killed, and a different node taking over, add a wait for the earlier owner's lease to expire and need a Backend both nodes can reach. Those cases are described in [Interruptions and recovery](/v2.1.0-beta2/en/docs/durable/recovery) and are not exercised by this example.

That is the property Step 1 could not show: a Turn that was in the middle of its work continues in another process, from the last recorded point, and the tool is not executed a second time. It holds here because the sandbox can be asked about a command by its execution ID. [Interruptions and recovery](/v2.1.0-beta2/en/docs/durable/recovery) lists what happens at every other point where a process can stop, including the cases that need a decision from you.

## Step 3: connect your own agent

<span id="connect-your-agent-to-the-runtime" />

Add two dependencies at the same version as the rest of AgentScope:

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

The adapter turns an agent you already build into something the runtime can invoke. It works with a plain `ReActAgent` through `forReAct` and with a `HarnessAgent` through `forHarness`. The method below takes your application's configured `Model`.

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

Each line maps to one of the parts described in [How Durable fits together](/v2.1.0-beta2/en/docs/durable/concepts).

| Code | What it does |
| --- | --- |
| `AgentScopeAdapter.forReAct(factory, Map.of())` | Registers how to build the agent. The factory returns a fresh builder for every invocation, so the adapter can attach the Thread's journal. `Map.of()` means no tool is routed to a separate executor |
| `LocalBackend.open(directory)` | Opens the SQLite store that holds tasks, events and checkpoints. One host uses it at a time |
| `.harness("assistant", "v1", adapter)` | Names the agent definition and its version. A Thread is pinned to the definition it was created with |
| `runtime.createSession(key, "assistant")` | Creates the conversation and its main Thread |
| `session.subscribeEvents(...)` | Delivers a snapshot first, then each new committed event |
| `session.submit("review-1", ...)` | Records the task and returns a Turn handle. Nothing runs yet |
| `runtime.start()` | Starts the scheduler that claims ready Turns and drives the agent |
| `turn.await(...)` | Waits for a final state. A timeout ends the wait, not the Turn |

Save the `SessionKey` and `turn.turnId()` with your own record of the task, so that a later request can find it. In a service, build and start the runtime once at startup and close it at shutdown. Closing the runtime does not cancel accepted work.

<span id="queue-steer-and-cancel-work" />

### Queue, steer and cancel

Use this in a later request handler. `session` belongs to the running service, and `savedTurnId` identifies a long task that is still active. The short answer of the snippet above will usually have finished before anyone could steer it.

```java
var active = session.getTurn(savedTurnId);
var followUp = session.submit("summary-2", "Write a follow-up report.");
active.steer("scope-2", "Cover only the failing checks.");
followUp.cancel("cancel-summary-2");
```

The second `submit` queues a new Turn behind the active one on the same Thread. `steer` adds instructions to the active Turn at the next point where the agent accepts input. `cancel` here removes the queued report. Every operation carries its own request ID, and each returns a receipt that confirms the operation was recorded. [Turn queues and controls](/v2.1.0-beta2/en/docs/durable/core/turn-controls) lists which operation is accepted in which state and how to confirm its effect.

## Where to go next

- [Add Durable to an existing agent](/v2.1.0-beta2/en/docs/durable/integrate) moves an agent you already call directly to Durable, and covers existing conversations and lifecycles.
- [How Durable fits together](/v2.1.0-beta2/en/docs/durable/concepts) explains the objects and the roles behind the code above.
- [Turn queues and controls](/v2.1.0-beta2/en/docs/durable/core/turn-controls) covers the Turn states and every operation on them.
- [Event streams and SSE](/v2.1.0-beta2/en/docs/durable/core/events) shows how a frontend follows a task and reconnects.
- [Super Agent](/v2.1.0-beta2/en/docs/durable/super-agent/index) runs a router with four workers on one support ticket.
- [Interruptions and recovery](/v2.1.0-beta2/en/docs/durable/recovery) states what continues, what may repeat and what you must verify.
