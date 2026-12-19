---
title: "LangChain4j"
description: "Use HarnessAdapter to host synchronous LangChain4j text calls in Durable, submit a request and retrieve its result after reconnecting."
zh_link: /dev/zh/docs/durable/adapters/langchain4j
---

Keep your LangChain4j [`ChatModel`](https://docs.langchain4j.dev/tutorials/chat-and-language-models/) and host one text call as a Turn. The `LangChain4jAdapter` below is an example class you add to your application. The dev version has no separately packaged LangChain4j adapter.

**The integration point is one synchronous `model.chat(prompt)` call.** The adapter reads the Turn input and commits the complete reply together with the successful status. This works for summarization, classification and other requests safe to retry as a whole. The table describes this sample adapter. Other LangChain4j integrations require their own adapter logic.

## Core feature support

| Core feature | Sample support | Scope |
| --- | --- | --- |
| [Durable execution](/dev/en/docs/durable/features/durable-execution) | Supported | Clients can disconnect after admission. A compatible host can take over the original Turn. Committed results are available for repeated reads. |
| [Interruptions and recovery](/dev/en/docs/durable/features/interruption-recovery) | Whole call only | No checkpoint inside model generation. A pause or failure before commit may cause another call on resume. |
| [Session management and event streams](/dev/en/docs/durable/features/session-events) | Turn status only | Replay queue, start and completion events by cursor. Read `turn.status().output()` on success. No assistant message event, model deltas, Runs or Steps. |
| [Tool execution environments](/dev/en/docs/durable/features/tool-execution) | Unsupported | The sample has no tool routes. Durable cannot approve, retry or reconcile individual tools called inside a wrapped service. |
| [Multi-client collaboration](/dev/en/docs/durable/features/multi-client) | Partial | View, queue, pause, resume and cancel from multiple devices. No `steer`, `inject`, approvals or callback waits. Submit follow-up requests with `submit`. |
| [Context compaction](/dev/en/docs/durable/features/context-compaction) | Unsupported | Only the current Turn’s text is sent. The application manages ChatMemory, cross-Turn history and compaction. |
| [Quotas and usage tracking](/dev/en/docs/durable/features/quotas-and-usage) | Execution recovery only | The runtime applies `recoveryPolicy` to retryable failures. The application manages model retries, call and token budgets and usage reporting. |

This adapter reports `turn.usage().total().complete() == false`. A Durable model call or token limit fails the Turn before execution. The backend rejects `steer`, `inject` and `convertQueuedToSteer` on an active Turn and preserves the queue.

The five-argument `HarnessAdapter.Capabilities` constructor leaves both capabilities off. Pass `new HarnessAdapter.Features(true, false)` as the sixth argument only if your adapter consumes and commits supplemental input. The second flag requires budget checks before each model call and usage reporting.

## Add dependencies

Use the `HarnessAdapter` interface from `io.agentscope:agentscope-durable-runtime`. Set `agentscope.version` to your project's AgentScope version. The example uses `langchain4j-core:1.1.0`. Supply the model implementation and keep your LangChain4j modules aligned with the version of your model integration.

<Accordion title="Maven dependencies including the local SQLite backend">

```xml
<dependencies>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-durable-runtime</artifactId>
        <version>${agentscope.version}</version>
    </dependency>
    <dependency>
        <groupId>dev.langchain4j</groupId>
        <artifactId>langchain4j-core</artifactId>
        <version>1.1.0</version>
    </dependency>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-extensions-durable-jdbc</artifactId>
        <version>${agentscope.version}</version>
    </dependency>
</dependencies>
```

</Accordion>

## Implement the text adapter

Save this class as `LangChain4jAdapter.java`. The runtime can share one adapter across concurrent sessions. Supply a model that supports concurrent calls. Keep the current Turn's input and output local to the method.

```java
import dev.langchain4j.model.chat.ChatModel;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.HarnessContext;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

public record LangChain4jAdapter(ChatModel model) implements HarnessAdapter {
    @Override
    public Capabilities capabilities() {
        return new Capabilities("lc4j-text-v1", RecoveryBoundary.NONE,
                EventDelivery.COMPLETED, false, List.of("text"));
    }

    @Override
    public void execute(HarnessContext context) {
        var frame = context.initialFrame();
        var input = DurableJson.convert(frame.input(), DurableMessages.Input.class);
        String prompt = input.content().stream()
                .map(part -> {
                    if (part instanceof DurableMessages.Text text) return text.text();
                    throw new IllegalArgumentException("Expected text input");
                })
                .collect(Collectors.joining("\n"));

        var control = context.verifyControl();
        if (control.cancellationRequested() || control.status() == TurnStatus.PAUSING) {
            return;
        }
        String reply = Objects.requireNonNull(model.chat(prompt), "Missing text response");
        long revision = context.commitRevision();
        context.commit(new Commit(
                "lc4j:" + revision, revision, frame.checkpoint(),
                List.of(), List.of(), List.of(), List.of(),
                TurnStatus.SUCCEEDED, null, DurableJson.value(reply), null));
    }
}
```

`capabilities()` declares text input, complete output, no internal recovery point and no external tool routing. `execute` checks cancellation and pause requests before calling the model, then commits the complete reply together with the successful status. Model exceptions propagate to the runtime's recovery policy.

## Register and submit a request

Pass your configured `ChatModel` instance as `model`. This example persists requests and results in local SQLite storage.

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;

var backend = LocalBackend.open(Path.of("langchain4j-data"));
var runtime = DurableRuntime.builder().backend(backend)
        .harness("summary", "v1", new LangChain4jAdapter(model))
        .build();
runtime.start();

var key = new SessionKey("demo", "report-42");
var turn = runtime.createSession(key, "summary")
        .submit("summary-1", "Summarize: Revenue grew 8% and costs fell 3%.");
String turnId = turn.turnId();
```

Save `key` and `turnId`. The application can return the task ID to the client immediately and look up the result later. Close the runtime before the backend on shutdown.

## Reconnect and recover

Use the original Session and Turn when reconnecting. After a process restart, start the runtime with the same data directory, definition name and version before running the query below.

```java
var original = runtime.getSession(key).getTurn(turnId);
var result = original.await(Duration.ofSeconds(60)).toCompletableFuture().join();
System.out.println(result.status());
if (result.output() != null) {
    System.out.println(result.output().asText());
}
```

| Interruption point | What happens on recovery |
| --- | --- |
| Request accepted, model call pending | The runtime picks up the original Turn. The adapter builds the prompt from the stored input. |
| Request sent, result still uncommitted | The recovery boundary is `NONE`. Takeover or retry may call `chat` again and incur additional usage. |
| Result committed | The original result is available for repeated reads without another model call. |
