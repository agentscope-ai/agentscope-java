---
title: "Quick Start"
description: "Create an agent and a Session, submit a Turn, subscribe to events and control queued or running work."
zh_link: /v2.1.0-beta2/zh/docs/durable/quickstart
---

## Run the offline example

This example uses local mode with SQLite and an offline model so you can run it without setting up a database server or model credentials. From the repository root, run the following commands with JDK 17 or later and Maven. Start with an empty data directory and reuse it for both launches.

```sh
mvn -B -T1C -pl :agentscope-durable-example-quickstart -am package -DskipTests
quickstart_jar=agentscope-examples/durable/integrated/quickstart/target/agentscope-durable-example-quickstart.jar
for run in 1 2; do
  java -jar "$quickstart_jar" --durable.quickstart.data-directory=./durable-demo
done
```

Both runs should print the same `turn` ID and `status=SUCCEEDED`. The first prints `modelInvocations=1` and the second prints `0`. The second submission retrieves an already completed Turn. For a failure during active work, see [failure recovery](/v2.1.0-beta2/en/docs/durable/recovery).

## Connect your agent to the runtime

Add `io.agentscope:agentscope-durable-adapter-harness-agentscope` and `io.agentscope:agentscope-extensions-durable-jdbc` at the same version as your source checkout. This method accepts your application's configured `Model`. The factory returns a fresh Agent builder per invocation so the adapter can inject the Thread's native journal. `Map.of()` leaves the Hands tool routing table empty.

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

`createSession` creates the conversation and its main Thread. `submit` persists the task and `start()` starts the Brain scheduler. The subscriber gets an initial snapshot followed by new events. Save the `SessionKey` and `turn.turnId()` to look up the same task on a later request. A wait timeout ends only that wait. In a long-running service, build and start the Runtime once and close it at service shutdown.

## Queue, steer and cancel work

Use this code in a subsequent request handler. Here `session` belongs to the running service and `savedTurnId` identifies a long-running task that has started and is still active. The offline example's short answer will typically have completed before anyone can steer it.

```java
var active = session.getTurn(savedTurnId);
var followUp = session.submit("summary-2", "Write a follow-up report.");
active.steer("scope-2", "Cover only the failing checks.");
followUp.cancel("cancel-summary-2");
```

The second `submit` queues a new Turn on the same Thread. `steer` adds instructions at the next native reasoning boundary that accepts input. This example cancels the queued report. Cancelling active work also requires settling outstanding tools. If a control races with completion, read `active.status()` again. Retry a lost submission receipt with the original request ID and input. [Turn controls](/v2.1.0-beta2/en/docs/durable/core/turn-controls) · [SSE and reconnection](/v2.1.0-beta2/en/docs/durable/core/events)
