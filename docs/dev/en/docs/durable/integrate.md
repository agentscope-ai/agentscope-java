---
title: Add Durable to an existing agent
sidebarTitle: Integrate an existing agent
description: Take an agent you already call directly and run it as persistent tasks. See what code stays, what changes, what happens to existing conversations, and who owns each object's lifetime.
zh_link: /dev/zh/docs/durable/integrate
---

You have an agent that works. A request handler builds it, calls it and returns the reply. Now a task has to survive the request: the user closes the page, the service restarts, or a second message arrives while the first is still running. This page moves one such agent to Durable without rewriting it. The agent is a `HarnessAgent`. The last section shows the one line that differs for a `ReActAgent`.

The program on this page was run against `2.1.0-beta2`, and the outputs are from those runs. The same program was also run against a build of `main` (`2.1.0-SNAPSHOT`), with the same results.

## The starting point

The application's agent answers questions about orders. It has one custom tool, the built-in file tools and a workspace. Everything that defines it is in one method.

`src/main/java/demo/SupportAgent.java`:

```java
package demo;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;

/** The agent of the application. Both entry points build it from here. */
public final class SupportAgent {

    public static class OrderTools {
        @Tool(name = "lookup_order", description = "Return the status of an order")
        public String lookupOrder(
                @ToolParam(name = "order_id", description = "Order number, e.g. 1042")
                        String orderId) {
            return "Order " + orderId + ": shipped on 2026-12-05 with DHL, tracking JD014600";
        }
    }

    public static HarnessAgent.Builder builder() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new OrderTools());
        return HarnessAgent.builder()
                .name("support-assistant")
                .agentId("support-assistant")
                .sysPrompt("You answer customer questions about orders. "
                        + "Keep notes about a customer as Markdown files under notes/. Keep answers short.")
                .model("dashscope:qwen-plus")
                .toolkit(toolkit)
                .disableShellTool()
                .workspace(Path.of("support-workspace"));
    }

    private SupportAgent() {}
}
```

Today the application calls it directly.

`src/main/java/demo/DirectCall.java`:

```java
package demo;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import java.util.Arrays;

public class DirectCall {

    // Usage: DirectCall <userId> <sessionId> <message...>
    public static void main(String[] args) {
        String message = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(args[0])
                .sessionId(args[1])
                .build();

        try (HarnessAgent agent = SupportAgent.builder().build()) {
            Msg reply = agent.call(new UserMessage(message), ctx).block();
            System.out.println(reply.getTextContent());
        }
    }
}
```

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.DirectCall \
  -Dexec.args="alice s1 Tell me where order 1042 is. Also save a note that I prefer DHL."
```

```text
Order 1042 is shipped with DHL (tracking JD014600). I've saved your DHL preference in notes/alice.md.
```

The call belongs to the process that made it. If the process stops before the reply, the work stops, and it continues only when the application calls again.

## What stays and what changes

| | Direct call | Under Durable |
| --- | --- | --- |
| Model, instructions, tools, middleware, permissions | `SupportAgent.builder()` | The same method, unchanged |
| Workspace and filesystem | As configured on the builder | As configured on the builder |
| Who builds the agent | Your request handler | The adapter, once for every invocation, from a factory you give it |
| Identity | You build a `RuntimeContext` with `userId` and `sessionId` | You name a `SessionKey(namespace, sessionId)`. The adapter builds the `RuntimeContext`: `namespace` becomes `userId`, `sessionId` stays `sessionId` |
| Where the conversation is stored | The Thread journal in the workspace files | The Durable backend. The adapter installs its own journal store on the builder and overrides any you set |
| How you get the result | The `Msg` that `call()` returns | A `TurnView` from the Turn, or events from the Session |
| Live output | `streamEvents()` | `session.subscribeEvents(...)` |
| Local subagents declared on the builder | Run in the same process | Not accepted. Delegation under Durable uses Jobs, see [Super Agent](/dev/en/docs/durable/super-agent/index) |

The business code is the part that does not move. What changes is the entry point: who starts the agent, and where its history lives.

## Add the dependencies

Use the same version as the rest of AgentScope, through the `agentscope.version` property the project already has. The programs on this page ran on `2.1.0-beta2`. [Quickstart](/dev/en/docs/quickstart#versions) explains the version convention of the development documentation:

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-durable-adapter-harness-agentscope</artifactId>
    <version>${agentscope.version}</version>
</dependency>
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-durable-jdbc</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

The first contains the runtime and the adapter for AgentScope agents. The second contains the SQLite and PostgreSQL backends.

## The Durable entry point

`src/main/java/demo/DurableCall.java`:

```java
package demo;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSession;
import io.agentscope.durable.DurableTurn;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;

public class DurableCall {

    // Usage: DurableCall <userId> <sessionId> <requestId> <message...>
    public static void main(String[] args) {
        String message = String.join(" ", Arrays.copyOfRange(args, 3, args.length));

        // 1. The adapter builds the same agent for every invocation.
        var adapter = AgentScopeAdapter.forHarness(binding -> SupportAgent.builder(), Map.of());

        // 2. The backend stores tasks, events and checkpoints. 3. The runtime schedules them.
        try (var backend = LocalBackend.open(Path.of("support-durable"));
                var runtime = DurableRuntime.builder()
                        .backend(backend)
                        .harness("support-assistant", "v1", adapter)
                        .build()) {

            // 4. namespace becomes the agent's userId, sessionId its sessionId.
            SessionKey key = new SessionKey(args[0], args[1]);
            DurableSession session = openSession(runtime, key);

            try (var events = session.subscribeEvents(
                    EventStreamOptions.builder().fromSnapshot().build(),
                    event -> {
                        if (event instanceof SessionStreamEvent.Committed committed) {
                            System.out.println("[event] " + committed.event().type());
                        }
                    })) {
                // 5. Submitting records the task. 6. start() lets this process execute it.
                DurableTurn turn = session.submit(args[2], message);
                runtime.start();

                TurnView result = turn.await(Duration.ofMinutes(2)).toCompletableFuture().join();
                System.out.println("[turn] " + turn.turnId() + " " + result.status());
                System.out.println(result.output().path("content").path(0).path("text").asText());
            }
        }
    }

    private static DurableSession openSession(DurableRuntime runtime, SessionKey key) {
        try {
            return runtime.getSession(key);
        } catch (DurableException e) {
            if (e.code() != DurableException.Code.NOT_FOUND) {
                throw e;
            }
            return runtime.createSession(key, "support-assistant");
        }
    }
}
```

The numbers in the comments mark the six things every integration does.

1. **Adapter.** `forHarness` takes a factory, not an agent. The runtime calls it each time it needs to run a step of a task, builds the agent, runs it and closes it. Return a fresh builder every time, and keep the factory cheap. The second argument routes tools to separate executors. `Map.of()` keeps every tool inside the agent.
2. **Backend.** `LocalBackend.open(directory)` is a SQLite file plus a directory of large objects. It suits one host. A shared deployment uses PostgreSQL, see [Deployment](/dev/en/docs/durable/deployment).
3. **Runtime.** `.harness("support-assistant", "v1", adapter)` registers the agent under a name and a version. A conversation is pinned to the definition it was created with.
4. **Session.** A Session is one conversation. The helper looks the Session up and creates it only when it does not exist yet. Choose the key so that it gives the agent the identity it had before: here `alice` and `s1`.
5. **Submit.** `submit(requestId, input)` writes the task to the backend and returns. The request ID is yours. Use a value that identifies this user action, so that a retried HTTP request does not create a second task.
6. **Start.** `runtime.start()` makes this process execute tasks. A process that only accepts requests can leave it out and let another process do the work.

`await` waits for the Turn to end. A timeout ends the wait and leaves the Turn running.

## Run it

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.DurableCall \
  -Dexec.args="alice s1 req-1 Tell me what I asked you a moment ago, and which carrier I prefer. Check the notes."
```

```text
[event] turn.queued
[event] message.completed
[event] turn.started
[event] run.started
[event] step.started
[event] model.call.started
...
[event] tool.call.updated
...
[event] message.completed
[event] step.ended
[event] run.ended
[turn] turn_a98b1212-dc3e-4216-9563-c361f8c12776 SUCCEEDED
You asked me a moment ago: "Tell me what I asked you a moment ago, and which carrier I prefer. Check the notes."
Your preferred carrier is **DHL**.
```

The events are the record of the task: it was queued, a process claimed it, the model was called, a tool ran, and the Run ended. A frontend follows a task through the same stream, see [Event streams and SSE](/dev/en/docs/durable/core/events).

The answer shows two different things about state, and the next section explains them.

## What happens to existing conversations

The same user and the same session ID were used for the direct call and for the Durable Turn. The result:

- **The agent did not remember the earlier conversation.** Asked what the user had said a moment ago, it quoted the current message. The question about order 1042 was in the journal of the direct call, in the workspace files. The Durable Session keeps its conversation in the backend and started empty.
- **The agent did find the note.** `notes/alice.md` is a workspace file under `alice/`. The workspace is still the one configured on the builder, and the namespace `alice` became the `userId`, so the Durable Turn read the same directory.

There is no automatic migration of a conversation from direct calls into Durable, and no supported tool to import one. Plan for it:

- **Let old conversations finish where they are.** Route new sessions to Durable and keep serving existing ones through the direct path until they end. This needs a rule that decides by session which path to use.
- **Carry over what matters as content.** Files in the workspace are already shared, as the note shows. For the conversation itself, a summary passed in the first Durable Turn is usually enough.
- **Do not run one conversation through both paths.** Each path appends to its own history, and neither sees the other's messages.

Long-term memory, skills, `AGENTS.md` and other workspace material are files and behave like the note: they are found again as long as the workspace and the user identity are the same.

## Submit the same request again

Run the same command a second time, with the same `req-1`:

```text
[turn] turn_a98b1212-dc3e-4216-9563-c361f8c12776 SUCCEEDED
You asked me a moment ago: "Tell me what I asked you a moment ago, and which carrier I prefer. Check the notes."
Your preferred carrier is **DHL**.
```

The Turn ID is the same and no event follows the snapshot. The backend recognized the request ID, returned the recorded Turn, and the model was not called. Submitting the same request ID with different text is rejected with `CONFLICT`.

A new request ID on the same Session continues the conversation:

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.DurableCall \
  -Dexec.args="alice s1 req-2 Tell me where order 1042 is."
```

```text
...
[turn] turn_36ecd8c8-26a8-4002-9590-43de6a42eb55 SUCCEEDED
Order 1042 was shipped on December 5, 2026, with DHL. Tracking number: JD014600.
```

## Who owns what, and for how long

The demo opens and closes everything in one `main`. A service keeps the long-lived objects for its whole life.

| Object | Lifetime | Who closes it |
| --- | --- | --- |
| `SessionBackend` | The application | You, after the runtime. The runtime does not close it |
| `DurableRuntime` | The application. Build it once at startup | You, at shutdown |
| Adapter and its factory | The application | Nothing to close |
| The agent | One invocation | The adapter. It builds the agent from your factory and closes it when the invocation ends |
| `Model`, HTTP clients, data sources used by tools | The application | You. Closing an agent does not close the model, so share one instance through the factory |
| `DurableSession`, `DurableTurn` | None. They are handles that hold an identity and no state | Nothing to close. Create them again from the key and the Turn ID in any request |
| Event subscription | As long as you want events | You, with `close()` |

At shutdown, stop taking work before closing:

```java
runtime.drain(Duration.ofSeconds(30)); // stop claiming, let running steps reach a saved point
runtime.close();
backend.close();
```

`drain` returns `false` if the time runs out. `close` does not cancel accepted work. Tasks that were queued or in progress stay in the backend, and the next process that starts a runtime on the same backend continues them. What exactly continues, and what may run twice, is listed in [Interruptions and recovery](/dev/en/docs/durable/recovery).

In a request handler, the pattern becomes: look up or create the Session, `submit` with a request ID from the client, store the `SessionKey` and `turn.turnId()` with your own record, and return. Do not block the request on `await` for long tasks. A later request reads the state with `session.getTurn(turnId).status()` or follows the events.

## If your agent is a ReActAgent

Only the adapter line differs:

```java
var adapter = AgentScopeAdapter.forReAct(
        binding -> ReActAgent.builder().name("assistant").model(model).toolkit(toolkit),
        Map.of());
```

A `ReActAgent` has no workspace, so there are no shared files to find again. The rest of this page applies unchanged.

## Where to go next

- [How Durable fits together](/dev/en/docs/durable/concepts) — Session, Thread, Turn, Run and the roles behind them
- [Turn queues and controls](/dev/en/docs/durable/core/turn-controls) — queue, steer, pause and cancel a running task
- [Interactions](/dev/en/docs/durable/core/interactions) — approvals that wait for a person
- [Build your first Super Agent](/dev/en/docs/durable/super-agent/tutorial) — delegate to workers as Jobs
