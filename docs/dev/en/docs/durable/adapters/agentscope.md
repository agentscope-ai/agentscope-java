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

A native tool can use the invocation's `binding.workspace()` to update a versioned resource. Supply a stable operation ID, the namespace and key, the value, and the version last read. Version zero means create only.

```java
long position = binding.workspace().putIfVersion(
        callId, List.of("notes"), "draft", Map.of("content", text), expectedVersion);
```

A positive position is the committed version. Zero means the condition failed. Retrying the same operation in the same Turn returns the original position or conflict, even after another write. Reusing the ID with different arguments raises a conflict. A tool that performs another external effect needs its own recovery contract.

When the Harness assembles a prompt, its remote filesystem pins a workspace version. The transactional Durable backend loads file bodies for each namespace on first access. A full snapshot for export or restore still includes every namespace. Backends that implement only the full snapshot API can supply the same pinned view by filtering it.

Over HTTP, `resourceSnapshot` accepts an optional `namespace` array. A client requesting one namespace from an older server may need to download the full snapshot at the pinned version.

If that server rejects the namespace field, a pinned workspace view reuses its first full snapshot across namespaces. It checks the lease before serving another namespace. During cancellation or when the older server lacks that lease check, the client requests the snapshot again.
