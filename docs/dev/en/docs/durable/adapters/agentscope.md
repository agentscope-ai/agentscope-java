---
title: "AgentScope"
description: "Connect a HarnessAgent or ReActAgent to DurableRuntime, restore Thread context and track model output and tool calls."
zh_link: /dev/zh/docs/durable/adapters/agentscope
---

`AgentScopeAdapter` connects to the **native reasoning loop** of `HarnessAgent` and `ReActAgent`. It attaches the Thread journal to the agent and records progress as the agent calls models, requests tools and applies results. Applications can inspect the whole Turn or drill down to a specific Run, Step or model call.

## Choose an entry point

| Existing agent | Factory | When to use it |
| --- | --- | --- |
| `HarnessAgent` | `forHarness` | Run in a workspace with Harness context management, skills or subagents. |
| `ReActAgent` | `forReAct` | Configure the model, Toolkit and middleware directly and keep the native ReAct loop. |

## Core feature support

| Core feature | Support | Scope |
| --- | --- | --- |
| [Durable execution](/dev/en/docs/durable/features/durable-execution) | Supported | Work continues after clients disconnect. A compatible host restores the same Thread from its journal and checkpoint. It also needs access to workspace files. |
| [Interruptions and recovery](/dev/en/docs/durable/features/interruption-recovery) | Supported | Reuse committed replies and resume tool calls and approvals. Uncommitted inference may repeat. Choose safe retries or manual reconciliation for uncertain local tool outcomes. |
| [Session management and event streams](/dev/en/docs/durable/features/session-events) | Supported | Subscribe to Runs, Steps, model calls, complete messages and tool events. Streaming models can provide live deltas. Replay committed events after reconnecting. |
| [Tool execution environments](/dev/en/docs/durable/features/tool-execution) | Configurable | Use local tools, client tools or external executors. Describe external tools with `ToolBinding` and register each route with `executor` on the runtime for MCP, sandboxes or separate Hands workers. |
| [Multi-client collaboration](/dev/en/docs/durable/features/multi-client) | Supported | Clients can observe, queue, approve, pause, resume and cancel. The agent reads `steer` and `inject` at the next reasoning boundary that accepts input. |
| [Context compaction](/dev/en/docs/durable/features/context-compaction) | Depends on the agent | `forHarness` restores committed summaries and retained messages. `forReAct` uses its own context configuration and does not enable Harness compaction automatically. |
| [Quotas and usage tracking](/dev/en/docs/durable/features/quotas-and-usage) | Supported | Set model call and token budgets with `DurableSettings`. `turn.usage()` aggregates model usage across Runs and reports tool usage separately. Missing token counts remain unknown. |

**To save progress inside a tool**, register tools created with `defineTool` via `withDurableTools`. Use `defineTask` for reusable stages and `ThreadState` for business data shared across Turns. Ordinary local methods have no automatic stage checkpoints.

The adapter accepts text, images, audio and video subject to model support.

## Add dependencies

Add `io.agentscope:agentscope-durable-adapter-harness-agentscope`. Set `agentscope.version` to your project's AgentScope version. The example uses local storage and an existing `io.agentscope.core.model.Model` named `model`. The offline model in the [quick start](/dev/en/docs/durable/quickstart) also works.

<Accordion title="Maven dependencies including the local SQLite backend">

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

## Register an agent and submit a request

Return a fresh builder from the factory on each invocation. The adapter attaches the Thread journal before building the agent. An empty `List.of()` routes no tools to external executors. The Harness can still use its local tools.

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.util.List;

var data = Path.of("support-data").toAbsolutePath();
var backend = LocalBackend.open(data);
var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder()
                .name("support")
                .workspace(data.resolve("workspace"))
                .model(model),
        List.of());

var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("support", "v1", adapter)
        .build();
runtime.start();

var key = new SessionKey("demo", "case-42");
var session = runtime.createSession(key, "support");
var turn = session.submit("message-1", "Summarize the request");
String turnId = turn.turnId();
```

For a `ReActAgent`, replace the declaration of `adapter` above. Both factories use the same Session and Turn APIs.

```java
import io.agentscope.core.ReActAgent;

var adapter = AgentScopeAdapter.forReAct(
        binding -> ReActAgent.builder().name("support").model(model),
        List.of());
```

The name `support` and version `v1` identify this agent definition. Keep definitions compatible with their bound Threads. When switching agent types or changing the state format, register a new version for new Threads and keep the original available for existing work.

## Select structured output per Turn

The adapter can select a platform-validated JSON Schema for each Turn. The selection is written to the current Turn's native Durable journal before the model call, so normal execution and recovery use the same Schema. Return `Optional.empty()` for a plain-output Turn.

```java
import java.util.Optional;

var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder().name("support").workspace(data.resolve("workspace")).model(model),
        List.of())
    .withStructuredOutput((thread, turnId) ->
        Optional.ofNullable(schemaRegistry.schemaFor(thread, turnId)));
```

After a structured Turn succeeds, `TurnView.output` and `Turn.status().output()` preserve the original message and add `structuredOutput` and `schemaDigest`. A missing Schema, a result without the structured marker, or a result that fails Schema validation settles the Turn as failed.

`withStructuredOutput` works with both `forHarness` and `forReAct`. Recovery does not recreate the Agent or resolve the Schema again to decide the contract for the current Turn.

## Reconnect to the same Turn

Save `key` and `turnId`. After a restart, reopen the same data directory, register the same definition and start the runtime. The following code retrieves the original Turn on the main Thread. For other Threads use `session.getThread(threadId).getTurn(turnId)`.

```java
import java.time.Duration;

var original = runtime.getSession(key).getTurn(turnId);
var result = original.await(Duration.ofSeconds(30)).toCompletableFuture().join();
System.out.println(result.status());
if (result.output() != null) {
    System.out.println(result.output().path("content"));
}
```

`await` waits for a result. The runtime automatically picks up ready Turns. Turns waiting for approval or a signal still need the matching response. Submit follow-up questions with new request IDs on the same Session to keep the Thread context. Close the runtime before the backend on shutdown.

## Conditional workspace writes

A native tool can use the invocation's `binding.workspace()` to update a versioned resource. Use the version last read for this key on the current workspace branch. A position is local to its branch: after a checkpoint restore, read the key again instead of using a pre-restore position for compare-and-set (CAS). The same number can identify a different write on the restored branch. Version zero means create only.

Use the example below only if the provider's tool call ID (`providerCallId`) stays the same on retry and is unique to one logical tool call across **all model responses in the same Turn**. An ID unique only within one response is not enough: a later call could reuse the earlier write's receipt. Within a call, give each logical write its own stable slot (such as `"write-draft"`) and reuse that slot on retry.

```java
import io.agentscope.durable.DurableJson;
import java.util.Map;

String operationId = DurableJson.hash(List.of(providerCallId, "write-draft"));
long position = binding.workspace().putIfVersion(
        operationId, List.of("notes"), "draft", Map.of("content", text), expectedVersion);
```

A positive position is the committed version. Zero means the condition failed. Retrying the same operation in the same Turn returns the original position or conflict, even after another write. Reusing the ID with different arguments raises a conflict. A tool that performs another external effect needs its own recovery contract.
