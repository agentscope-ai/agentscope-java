---
title: "Spring AI"
description: "Connect an existing ChatClient or use a ChatModel to put tool approvals, execution and result delivery under Durable control."
zh_link: /dev/zh/docs/durable/adapters/spring-ai
---

`SpringAIAdapter` has two integration points. **To retrieve the result of an entire exchange**, wrap an existing client with `forChatClient`. Durable saves the input before the call and commits the result when it returns.

**To approve tools before dispatch or reconcile their results**, pass a `ChatModel` and tool definitions to `forTools`. The adapter builds a dedicated client. Its `ToolCallingAdvisor` pauses each batch before execution. Durable executors handle approved operations. Once the results are confirmed, `ToolCallingManager` returns them to the current Turn's conversation so the model can continue.

For applications using `StateGraph` or `ReactAgent`, see [Spring AI Alibaba](/dev/en/docs/durable/adapters/spring-ai-alibaba).

## Core feature support

| Core feature | `forChatClient` · Whole call | `forTools` · Managed tools |
| --- | --- | --- |
| [Durable execution](/dev/en/docs/durable/features/durable-execution) | Supports queueing, takeover and retrieval of the committed result. | Also releases the execution slot while the same Turn waits for approval or a tool. |
| [Interruptions and recovery](/dev/en/docs/durable/features/interruption-recovery) | Whole call only (`NONE`). An interruption or pause before commit can repeat the call. | Resumes at `TOOL_BOUNDARY` with saved requests, approvals and tool results. An uncommitted inference round may repeat. |
| [Session management and event streams](/dev/en/docs/durable/features/session-events) | Turn events and cursor replay. The adapter aggregates `STREAM` fragments internally. Clients get no model deltas. | Adds approvals, tool dispatch, events for receiving and applying results. Model output is still delivered as a complete result. |
| [Tool execution environments](/dev/en/docs/durable/features/tool-execution) | No independent tool recovery. Keep client callbacks idempotent. | Supports registered `Tool` and `Executor` routes. Reconcile by `executionId` and inspect `turn.taskGraph().tools()`. |
| [Multi-client collaboration](/dev/en/docs/durable/features/multi-client) | View, queue, pause, resume and cancel. No steering or Durable approval of internal tools. | Also supports cross-device approval via `respond`. No additional input for the active Turn. |
| [Context compaction](/dev/en/docs/durable/features/context-compaction) | No built-in compaction. The client manages cross-Turn memory and compaction. | No built-in compaction. Only text and tool history in the current Turn are restored. New Turns start with fresh input. |
| [Quotas and usage tracking](/dev/en/docs/durable/features/quotas-and-usage) | Runtime recovery policy only. The application handles model retries, budgets and usage. | No model metering. `turn.usage().tools()` counts managed tool calls. |

**When building a UI**, read `turn.status().output()` after `turn.succeeded`. Neither factory records AgentScope Runs, Steps or model call details. A `message.completed` event can represent user input or an approval response. It cannot establish that the model has finished.

Both entry points reject `steer`, `inject` and `convertQueuedToSteer` and leave the queue intact. Use `submit` for follow-ups and `respond` for approvals. Model totals report `complete() == false`. Setting a Durable model call or token limit fails the Turn before any model request.

## Add dependencies

Add `io.agentscope:agentscope-durable-adapter-harness-spring-ai` and set `agentscope.version` to your project's AgentScope version. The dev adapter depends on `spring-ai-client-chat:2.1.0` and `json-schema-validator:3.0.1`. Configure your model provider in the application.

<Accordion title="Maven dependencies including the local SQLite backend">

```xml
<dependencies>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-durable-adapter-harness-spring-ai</artifactId>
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

## Option 1. Reuse a ChatClient

Pass your configured `org.springframework.ai.chat.client.ChatClient` instance as `client`. The default for `forChatClient(client)` is `CALL`.

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.springai.SpringAIAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;

var adapter = SpringAIAdapter.forChatClient(client, SpringAIAdapter.Mode.CALL);
try (var backend = LocalBackend.open(Path.of("spring-chat"));
     var runtime = DurableRuntime.builder().backend(backend)
             .harness("chat", "v1", adapter).build()) {
    runtime.start();
    var session = runtime.createSession(new SessionKey("demo", "chat-1"), "chat");
    var turn = session.submit("message-1", "Summarize the refund policy");
    var result = turn.await(Duration.ofSeconds(60)).toCompletableFuture().join();
    if (result.output() != null) {
        System.out.println(result.output().asText());
    }
}
```

Each Turn passes the current text request and returns a JSON string in `output()` on success. The application manages memory, advisors and tools inside the client. Make any effects inside that call safe to repeat.

## Option 2. Manage tool calls

This alternative reuses the Java imports above. Supply a Spring AI `ChatModel` named `model` with `ToolCallingChatOptions` and no default tool callbacks. Supply `bankExecutor` implementing `io.agentscope.durable.Executor`. The model requests the refund and the executor starts and queries it at the bank.

```java
import java.util.List;
import org.springframework.ai.tool.definition.ToolDefinition;

var definition = ToolDefinition.builder()
        .name("refund")
        .description("Refund an order")
        .inputSchema("""
                {"type":"object","properties":{"order":{"type":"string"}},"required":["order"]}
                """)
        .build();
var refund = new SpringAIAdapter.Tool(definition, "bank", true, false);
var adapter = SpringAIAdapter.forTools(model, SpringAIAdapter.Mode.STREAM, List.of(refund));

var backend = LocalBackend.open(Path.of("spring-tools"));
var runtime = DurableRuntime.builder().backend(backend)
        .executor("bank", bankExecutor)
        .harness("support", "v1", adapter)
        .build();
runtime.start();

var key = new SessionKey("shop", "order-42");
var turn = runtime.createSession(key, "support").submit("refund-42", "Refund order 42");
String turnId = turn.turnId();
```

The last two `Tool` arguments are `confirmation` and `returnDirect`. This example requires approval and sends the result back to the model for a reply. For a single tool, `returnDirect=true` can return its result without another inference.

### Handle approval

When the model requests `refund`, the Turn enters `WAITING`. Show the arguments when the [`interaction.requested` event](/dev/en/docs/durable/features/session-events) arrives. No refund is dispatched before approval.

Save `key`, `turnId` and the interaction ID. Verify the reviewer’s permissions and the displayed arguments in your approval endpoint, then find the matching `interactionId`. Pass the decision as `approved` and reuse `responseRequestId` for retries of the same answer.

```java
var original = runtime.getSession(key).getTurn(turnId);
var approval = original.answerableInteractions().stream()
        .filter(item -> item.id().equals(interactionId))
        .filter(item -> "refund".equals(item.call().path("name").asText()))
        .filter(item -> "confirmation".equals(item.kind()))
        .findFirst().orElseThrow();
original.respond(responseRequestId, approval.id(), approved);
```

Approval dispatches the operation through the `bank` route. Denial skips that call and Spring AI returns the decision to the model. Inspect dispatched operations with `original.taskGraph().tools()`.

### Recovery and limits

- **Recovery.** Connect the new host to the same backend and register the same definition, tools and executor routes. If the bank accepted a refund but the response was lost, the executor reconciles it by `executionId`. Deduplicate by refund ID in the business system. The adapter passes confirmed results back to the model. [Connect an executor](/dev/en/docs/durable/features/tool-execution)
- **Model configuration.** Both `CALL` and `STREAM` are supported. Each Turn allows up to 64 tool calls. Avoid `MemoryAdvisor`, additional `ToolAdvisor` instances and model-side tool execution.
- **Lifecycle.** Keep the host running to handle callbacks. Close the runtime before the backend on shutdown.
