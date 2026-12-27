---
title: "Quick start"
description: "Connect HarnessAgent to DurableRuntime, follow one message as it runs, and recover the same Turn after a restart."
zh_link: /dev/zh/docs/durable/quickstart
---

## Add dependencies

This example uses `LocalBackend` to save progress in a local SQLite database. Use JDK 17+ and Maven, and add the Harness adapter and JDBC extension to your project.

<Accordion title="Maven dependencies (pom.xml)">

Set `agentscope.version` to the AgentScope version your project uses.

```xml
<dependencies>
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
</dependencies>
```

</Accordion>

<Accordion title="Java imports and offline model (no API key required)">

```java
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import reactor.core.publisher.Flux;
```

Define `model` in your `main` method, then run steps 1 through 4 in order.

```java
Model model = new Model() {
    @Override
    public String getModelName() {
        return "offline-quickstart-demo";
    }

    @Override
    public Flux<ChatResponse> stream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        var reply = TextBlock.builder().text("Durable hello").build();
        return Flux.just(ChatResponse.builder().content(List.of(reply)).build());
    }
};
```

</Accordion>

## 1. Define the agent and start the runtime

At application startup, pass `AgentScopeAdapter.forHarness` a factory that returns a fresh `HarnessAgent.Builder` each time. For `model`, use the offline model above or an existing model in your application.

```java
var dataDir = Path.of("durable-quickstart-data").toAbsolutePath();
var backend = LocalBackend.open(dataDir);
var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder()
                .name("quickstart-demo")
                .workspace(dataDir.resolve("workspace"))
                .model(model),
        List.of());

var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("quickstart-demo", "v1", adapter)
        .build();
runtime.start();
```

`harness` registers the agent definition as `quickstart-demo`, version `v1`. Calling `runtime.start()` lets the runtime begin claiming ready tasks.

## 2. Create a Session

When the user opens a conversation for the first time, combine the namespace `demo` and session ID `conversation` into a `SessionKey`. Specify which agent will handle the messages.

```java
var key = new SessionKey("demo", "conversation");
var session = runtime.createSession(key, "quickstart-demo");
```

`createSession` binds the main Thread to `quickstart-demo`. Reuse this Session for subsequent messages in the same conversation.

## 3. Submit a request

The user sends `hello`. Assign the message a request ID, `request-1`, and call `submit`.

```java
var turn = session.submit("request-1", "hello");
String turnId = turn.turnId();
System.out.println("turn=" + turnId);
```

When `submit` returns, Durable has saved the request. Save the printed `turnId` and use it with the `SessionKey` to find this request after a restart.

If the receipt is lost, retry with the same request ID and input on the same Thread to get the original Turn. Use a new request ID for each new message.

## 4. Subscribe to events and track progress

Use `turn.subscribeEvents` to follow just this request. The default subscription reads retained events for the Turn before delivering new ones. This lets you see when the request entered the queue even if you subscribe after submission.

```java
var subscription = turn.subscribeEvents(EventStreamOptions.defaults(), event -> {
    if (event instanceof SessionStreamEvent.Committed committed) {
        System.out.println(committed.event().type());
    }
});
```

The key events for a successful request are `turn.queued` (accepted into the queue), `turn.started` (execution started) and `turn.succeeded` (completed). Closing the subscription stops event delivery without cancelling the Turn.

Use `await` to confirm the outcome. Callbacks run asynchronously, so the example may exit before the callback prints `turn.succeeded`. The line `status=SUCCEEDED` confirms that the request succeeded.

```java
try (backend; runtime; subscription) {
    var result = turn.await(Duration.ofSeconds(15)).toCompletableFuture().join();
    System.out.println("status=" + result.status());
}
```

## 5. Recover the same Turn after a restart

In a new process, repeat step 1 with **the same data directory**, agent name and version. Pass the Turn ID printed in step 3 as the first command-line argument. Use `getSession` and `getTurn` to look up the request without calling `submit` again.

```java
String savedTurnId = args[0];
try (backend; runtime) {
    var key = new SessionKey("demo", "conversation");
    var session = runtime.getSession(key);
    var turn = session.getTurn(savedTurnId);
    var result = turn.await(Duration.ofSeconds(15)).toCompletableFuture().join();
    System.out.println("turn=" + result.turnId() + " status=" + result.status());
    if (result.output() != null) {
        System.out.println(result.output().path("content").path(0).path("text").asText());
    }
}
```

If you wait for step 4 to finish before restarting, you’ll see **the same Turn ID** and the offline model’s reply, `Durable hello`. The runtime reads the saved result without calling the model again.

If the request was still queued when the process exited, the new runtime picks it up. Run the script below to try this case. For other scenarios, see [Interruption and recovery](/dev/en/docs/durable/features/interruption-recovery).

<Accordion title="Run the full example to verify recovery">

Run the script from the root of the AgentScope Java repository.

```sh
bash agentscope-examples/durable/integrated/quickstart/run.sh
```

The script exits just after submitting the request on the first launch. On the second launch the runtime processes the queued request. On the third launch the application reads the saved answer, `Durable hello`. All three launches print the same `turn` and report `modelInvocations` of `0`, `1` and `0`, respectively.

</Accordion>

[View the complete example on GitHub](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/integrated/quickstart)
