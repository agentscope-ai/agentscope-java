---
title: "Spring AI Alibaba"
description: "Host a StateGraph or ReactAgent, resume graph checkpoints, accept callbacks and run external tools with DurableGraphTool."
zh_link: /dev/zh/docs/durable/adapters/spring-ai-alibaba
---

`SpringAIAlibabaAdapter` integrates with **Graph checkpoints and interruptions**. Supply an uncompiled `StateGraph` or access the internal graph of a `ReactAgent` through `forAgent`. The adapter registers a checkpoint saver when compiling the graph. It commits node state, the next node, parallel progress and pending interruptions with the original Turn. A replacement host continues from these records.

To run and recover a tool independently, route it through `DurableGraphTool` to a Durable executor. For applications with a `ChatClient` or `ChatModel` alone, see [Spring AI](/dev/en/docs/durable/adapters/spring-ai).

| Entry point | Input and output | Recovery boundary |
| --- | --- | --- |
| `forGraph(stateGraph)` | Text goes into `input` and the result comes from `output`. The three-argument overload accepts custom mappings. | `CHECKPOINT` resumes the committed graph state and next node. |
| `forAgent(reactAgent)` | Text becomes a user message. The last assistant message supplies the answer. | `CHECKPOINT` restores the agent's internal graph progress. |
| Add `withDurableTools()` to either | Mark external tools with `DurableGraphTool`. | `TOOL_BOUNDARY` adds tool dispatch and result delivery to graph recovery. |

## Core feature support

| Core feature | `forGraph` / `forAgent` | With `withDurableTools()` |
| --- | --- | --- |
| [Durable execution](/dev/en/docs/durable/features/durable-execution) | The graph continues after clients disconnect and can release its slot while waiting for a callback. | External operations or child Turns can progress independently and return results to the original graph. |
| [Interruptions and recovery](/dev/en/docs/durable/features/interruption-recovery) | Resume committed nodes and branches from graph checkpoints. Uncommitted nodes may repeat. | Also saves external requests and confirmed results. The graph resumes at the interruption with the result. |
| [Session management and event streams](/dev/en/docs/durable/features/session-events) | Turn, wait, signal and approval events with cursor replay. No per-node events or model deltas. | Adds tool dispatch, events for receiving and applying results. Child Turns are visible for delegated work. |
| [Tool execution environments](/dev/en/docs/durable/features/tool-execution) | Ordinary callbacks run inside nodes with no independent recovery. | Route `DurableGraphTool` to an `Executor` or `DelegationExecutor`. Existing callbacks remain inside nodes. |
| [Multi-client collaboration](/dev/en/docs/durable/features/multi-client) | Clients can observe, queue, pause, resume and cancel work. Use `signal` for an ordinary interruption and `respond` for a single tool approval. Use `submit` for new requests. No `steer` or `inject` support. | Clients can also track external calls and locate child tasks. Send a callback to the Turn that is waiting for it. |
| [Context compaction](/dev/en/docs/durable/features/context-compaction) | No Harness compaction. Manage history or summaries inside the graph and store them in graph state for recovery. | The graph still manages context. Applying tool results does not trigger automatic compaction. |
| [Quotas and usage tracking](/dev/en/docs/durable/features/quotas-and-usage) | Runtime recovery policy only. The application manages model retries, budgets and usage inside the graph. | `turn.usage().tools()` counts managed tool calls. Model calls inside the graph remain unmetered. |

This adapter reports `turn.usage().total().complete() == false`. A Durable model call or token limit fails the Turn before execution. The backend rejects `steer`, `inject` and `convertQueuedToSteer` on an active Turn and preserves the queue.

**Graph progress and the task graph.** `turn.taskGraph()` exposes wait conditions and managed tools. Graph nodes have no corresponding AgentScope Runs, Steps or model call records. Use the graph's own instrumentation for node progress. Read the successful graph output from `turn.status().output()`.

The table covers graphs hosted by Durable. If a standalone parent delegates only one node, this support applies only to the delegated Turn.

## AgentScope Threads and graph thread IDs

**An AgentScope Thread determines where requests are queued. The Spring AI Alibaba thread ID selects the graph checkpoints to read.** With `forGraph` or `forAgent`, the adapter sets the root graph's `RunnableConfig.threadId` to the current **`turn.turnId()`**.

| Identity | Where to read it | Purpose |
| --- | --- | --- |
| AgentScope Durable Thread | `turn.threadKey()` contains the `SessionKey` and `threadId` | A queue within a Session, bound to an agent definition. It processes multiple Turns in order. |
| Durable Turn | `turn.turnId()` | One accepted request. Its ID stays the same across callbacks, pauses and host changes. |
| Spring AI Alibaba graph thread | `config.threadId().orElseThrow()` in a root graph node | Identifies a set of graph checkpoints. A `checkPointId` can select a specific checkpoint in that set. |

The refund example below uses the main Thread of Session `shop/order-42`. Let `T1` and `T2` stand for two Turn IDs returned by Durable.

| Operation | Durable Thread ID | Durable Turn ID | Root graph threadId |
| --- | --- | --- | --- |
| Submit the refund request | `main` | `T1` | `T1` |
| Receive the callback on another host and resume the graph | `main` | `T1` | `T1` |
| Submit a new request on the same Thread | `main` | `T2` | `T2` |

On the same Durable Thread, retrying the same request ID with identical input retrieves the original Turn. New request IDs create new Turns that run in order. The adapter does not automatically carry over graph state or `ReactAgent` messages. Persist any information the application needs across Turns and supply it on the next invocation.

With the [native AgentScope adapter](/dev/en/docs/durable/adapters/agentscope), `RuntimeContext.getThreadId()` corresponds to the Durable Thread ID in the table. The agent can continue the conversation using that Thread's execution journal.

## Add dependencies

Build the adapter from source with the `durable-saa` Maven profile. Resumable tools require Spring AI Alibaba's `AgentTool.Resumable` and matching graph recovery APIs. Release `2.1.0.1` lacks these APIs, so the adapter is currently outside the default build and published BOM.

Run these commands from the AgentScope Java repository root with JDK 17+, Maven 3.9.1+, Bash, curl, tar, and shasum.

```bash
bash agentscope-durable/scripts/install-saa-dependencies.sh
mvn -B -T1C -Pdurable-saa -pl :agentscope-durable-adapter-harness-saa -am clean install
```

The script downloads and verifies pinned commits of Graph Core and Agent Framework and installs both `2.1.0.2-SNAPSHOT` dependencies into the local Maven repository in order. The second command builds, tests, and installs the adapter there. Add `io.agentscope:agentscope-durable-adapter-harness-saa` with an explicit `agentscope.version` matching your build. The adapter uses `json-schema-validator:3.0.1`.

<Accordion title="Maven dependencies including the local SQLite backend">

```xml
<dependencies>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-durable-adapter-harness-saa</artifactId>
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

## Wait for a business callback

Pass an uncompiled `StateGraph`. On the first invocation this node returns a `NodePause`. After the callback, it parses `response` from the feedback and writes `output`. Put the graph builder in a method that can throw `Exception`.

```java
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.NodePause;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.saa.SpringAIAlibabaAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

var flow = new StateGraph()
        .addNode("bank", (state, config) -> {
            var feedback = config.metadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY).orElse(null);
            if (feedback instanceof InterruptionMetadata answer && answer.metadata("response").isPresent()) {
                String json = (String) answer.metadata("response").orElseThrow();
                return CompletableFuture.completedFuture(Map.of("output", DurableJson.parse(json).asText()));
            }
            var pause = InterruptionMetadata.builder("bank", state).interruptionId("bank").build();
            return CompletableFuture.completedFuture(new NodePause(pause).withUpdates(Map.of()));
        })
        .addEdge(StateGraph.START, "bank")
        .addEdge("bank", StateGraph.END);

var backend = LocalBackend.open(Path.of("refund-data"));
var runtime = DurableRuntime.builder().backend(backend)
        .harness("refund", "v1", SpringAIAlibabaAdapter.forGraph(flow))
        .build();
runtime.start();
var key = new SessionKey("shop", "order-42");
var turn = runtime.createSession(key, "refund")
        .submit("refund-42", "order-42");
String durableThreadId = turn.threadKey().threadId();
String turnId = turn.turnId();
```

Persist `key`, `durableThreadId` and `turnId`. Here `refund-42` is the idempotency key for `submit` and `order-42` is the graph's text input. `session.getTurn(turnId)` looks in the main Thread. The explicit Durable Thread lookup below also works for child tasks.

Each ordinary interruption needs a unique `interruptionId`. This example uses `bank`, so the signal key is `x.graph.bank`. Once the Turn is `WAITING`, verify the bank receipt, locate the original Turn and send the signal. The adapter resumes the root graph. The callback handler does not need to build a `RunnableConfig`.

```java
var original = runtime.getSession(key)
        .getThread(durableThreadId)
        .getTurn(turnId);
var waiting = original.status().waiting();
if (waiting != null && "x.graph.bank".equals(waiting.key())) {
    original.signal("bank-receipt-42", waiting.key(), DurableJson.value("paid"));
}
```

Reuse the same request ID on retries of a receipt. If the receipt arrives early, store it and deliver it once the wait matches. The resumed node reads `paid` and the final `original.status().output().asText()` is `paid`. For a single tool approval, find the interaction via `answerableInteractions()` and submit a boolean with `respond(requestId, interactionId, approved)`.

## Connect external tools to a ReactAgent

Register an existing `ReactAgent` with `SpringAIAlibabaAdapter.forAgent(agent)`. For independent recovery of refunds, use the configuration below in a separate service. Reuse the imports and `backend` above. Supply a Spring AI `ChatModel` named `model` and a `bankExecutor` implementing `io.agentscope.durable.Executor`.

```java
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import io.agentscope.durable.saa.DurableGraphTool;
import org.springframework.ai.tool.definition.ToolDefinition;

var definition = ToolDefinition.builder()
        .name("refund")
        .description("Refund an order")
        .inputSchema("""
                {"type":"object","properties":{"order":{"type":"string"}},"required":["order"]}
                """)
        .build();
var refund = new DurableGraphTool(definition, "bank");
var agent = ReactAgent.builder().name("support").model(model).tools(refund).build();
var adapter = SpringAIAlibabaAdapter.forAgent(agent).withDurableTools();

var service = DurableRuntime.builder().backend(backend)
        .executor("bank", bankExecutor)
        .harness("support", "v1", adapter)
        .build();
service.start();
```

Select `support` when creating a Session. When the model requests `refund`, the graph suspends and the executor runs the operation on the `bank` route. A successful result goes back to the original node. A terminal tool failure fails the Turn. Only operations routed through `DurableGraphTool` are tracked independently. Ordinary callbacks run inside the node and can repeat after an interruption before commit.

## Delegate long tasks to a separate Durable Thread

When a refund needs to wait for a callback independently, the parent graph uses `DurableGraphTool.node` to request it. `DelegationExecutor.isolated` creates a child Thread **in the same Durable Session** and submits a child Turn there. Each root graph uses its own Turn ID as its graph `threadId`. An inline `StateGraph` subgraph stays in the original Turn. Internal checkpoint identifiers do not create Durable Threads.

Reuse `flow` and `backend` from the refund example and replace the original runtime with `host`.

```java
import io.agentscope.durable.DelegationExecutor;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.saa.DurableGraphTool;

var child = SpringAIAlibabaAdapter.forGraph(flow);
var orders = new StateGraph()
        .addNode("refund", DurableGraphTool.node("refund", "children",
                state -> DurableJson.value(DurableMessages.Input.text(state.<String>value("input").orElseThrow())),
                "output"))
        .addEdge(StateGraph.START, "refund")
        .addEdge("refund", StateGraph.END);
var binding = new ThreadBinding("refund", "v1", child.capabilities().stateVersion());
var host = DurableRuntime.builder().backend(backend)
        .executor("children", DelegationExecutor.isolated(backend, binding, 1))
        .harness("refund", "v1", child)
        .harness("orders", "v1", SpringAIAlibabaAdapter.forGraph(orders).withDurableTools())
        .build();
host.start();
var parent = host.createSession(new SessionKey("shop", "case-43"), "orders")
        .submit("order-43", "order-43");
```

Depth `1` allows children and prevents further delegation. The waiting parent releases its execution slot. Cancelling the parent requests cancellation of unfinished children.

This example has a single refund call. Once the delegation link is available, use `child()` to locate the child Thread and Turn. Check `refundTurn.status().waiting()` as above and send the bank receipt to `refundTurn`.

```java
var link = parent.taskGraph().tools().stream()
        .filter(tool -> "refund".equals(tool.name()) && tool.child() != null)
        .findFirst().orElseThrow().child();
var refundTurn = host.getSession(link.thread().session())
        .getThread(link.thread().threadId())
        .getTurn(link.turnId());
```

## Run the parent graph independently in Spring AI Alibaba

If your application runs the parent graph and delegates only one node to Durable, add `com.alibaba.cloud.ai:spring-ai-alibaba-starter-durable`. Use `DurableAgent.builder()` to specify a definition and business operation ID, then add the node with `asNode()`.

- **To resume the parent graph**, supply a stable parent graph `threadId` in `RunnableConfig`. Use it to retrieve the parent's own checkpoints.
- **To locate the delegated task**, use the `DurableTask` reference stored in the parent checkpoint. The starter creates or reuses a Durable Session for each logical operation and submits to its main Thread. The reference contains `namespace`, `sessionId`, `threadId` and `turnId`. Its `threadId` identifies the main Durable Thread. Use this reference for queries and callbacks.

Have the host call `DurableWakeup.check` on notifications or poll with `watch` to continue the parent when the delegated Turn finishes.

## Resume on another host

- Connect to the same backend and register the same name and version. The last committed checkpoint restores node state, parallel progress and pending interruptions. Each new Turn starts a fresh execution of the graph. Model output is delivered as a complete result (`COMPLETED`).
- Use inline `StateGraph` subgraphs. The adapter rejects independently compiled subgraphs so that all nodes share one checkpoint owner. Register a new version for incompatible graph or serialization changes.
- If an outcome is uncertain, reconcile it with the external system using the original `executionId`. See [Interruptions and recovery](/dev/en/docs/durable/features/interruption-recovery).

Close the runtime before the backend on shutdown.
