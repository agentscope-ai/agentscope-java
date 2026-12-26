---
title: Context & AgentState
description: Stateless agent engine, AgentState lifecycle, state persistence, and
  RuntimeContext
zh_link: /dev/zh/docs/building-blocks/context
---

<span id="how-this-page-relates-to-harness-context-construction" />

## How this page relates to context management

This page explains **where session state lives, how it is persisted and restored, and how tools
access the current call's state**. For preparing each model request, adding business information,
tracking tasks, and compacting history, see [Context management](/dev/en/docs/harness/context).

| Concept | Responsibility | Sent directly to the model? |
| --- | --- | --- |
| AgentState | Conversation history, task state, plan mode and permissions | Not as a whole; request construction selects content |
| RuntimeContext | Current call identity, attributes and AgentState reference | Arbitrary attributes are not automatically prompt content |
| Model request context | Instructions, messages, state projections, references and tool schemas for one inference | Yes; not a raw serialization of persisted state |

Harness projects task state into transient TASK_STATE and loads MEMORY.md as reference data.
These generated messages are not thereby appended to durable history. Plain ReActAgent does
not automatically enable the Harness material and budget policies.

## Limit the history sent by a standalone ReActAgent

If a follow-up question only needs the previous turn, use `modelRequestPreparer` to select the
messages for each model request. The example keeps system instructions, the previous turn and
the current turn. It leaves the full history in `AgentState` intact.

Build the agent with `RecentTurns.builder(model).build()`. Start each new user turn with
`agent.call(List.of(RecentTurns.question(text)), ctx)`, using the same user and session IDs
across turns. The application sets `app.turnStart` only on that first message,
so a tool result, a confirmation or a framework reminder cannot start a new turn by accident.
The `main` method demonstrates the selection locally with no model credentials.

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.Model;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Mono;

class RecentTurns {
    static UserMessage question(String text) {
        return UserMessage.builder().textContent(text)
                .metadata(Map.of("app.turnStart", true)).build();
    }

    static List<Msg> window(List<Msg> messages) {
        int turns = 0;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            if (msg.getRole() == MsgRole.USER && msg.getMetadata() != null
                    && Boolean.TRUE.equals(msg.getMetadata().get("app.turnStart"))) {
                if (++turns == 2) {
                    var kept = new ArrayList<>(messages);
                    kept.subList(0, i).removeIf(m -> m.getRole() != MsgRole.SYSTEM);
                    return kept;
                }
            }
        }
        return messages;
    }

    static ReActAgent.Builder builder(Model model) {
        return ReActAgent.builder().name("assistant").model(model)
                .modelRequestPreparer((agent, context, input, id, purpose) ->
                        Mono.just(new ModelCallInput(window(input.messages()),
                                input.tools(), input.options(), input.model())));
    }

    public static void main(String[] args) {
        List<Msg> history = List.of(
                new SystemMessage("Answer briefly."),
                question("Hello"), new AssistantMessage("Hi"),
                question("Which city?"), new AssistantMessage("Paris"),
                question("Weather there?"),
                new AssistantMessage(new ToolUseBlock("w1", "weather", Map.of("city", "Paris"))),
                new ToolResultMessage("w1", "weather", "Sunny"));
        System.out.println(window(history).stream().map(Msg::getRole).toList());
    }
}
```

The output is `[SYSTEM, USER, ASSISTANT, USER, ASSISTANT, TOOL]`. The greeting drops out.
The model still sees which city “there” refers to, the weather question, the tool call and its
matching result. Cutting at a fixed message count could separate a result from its call.

A single large tool result can still exceed the model's token limit. Paginate large results and
reserve space for instructions, tool schemas and the reply. If you use `HarnessAgent`, tune its
built-in [request budget](/dev/en/docs/harness/context#budgets-and-diagnostics) with `contextPolicy`
when the model window is unknown. Use `compaction(CompactionConfig)` to adjust when earlier history
is summarized. Enable [long-term memory](/dev/en/docs/harness/memory) separately with
`enableLongTermMemory()` to retain facts across sessions.

## Stateless Agent Engine

`ReActAgent` and `HarnessAgent` separate model/tool configuration from conversation state. Configure a shared Builder at startup and build and close an independent Agent per request. Stable identity and storage continue a conversation without retaining the previous request's Java object. Lifecycle guidance and the shared-instance option are centralized in [Agent](/dev/en/docs/building-blocks/agent#instance-lifecycle).

```mermaid
flowchart LR
    B["Shared Builder: model, tools, storage"] --> A["Request A: new Agent + RuntimeContext"]
    B --> C["Request B: new Agent + RuntimeContext"]
    A <--> S["Persisted state addressed by session identity"]
    C <--> S
```

Instances still own execution gates, caches and background resources, and should be closed after execution. A new instance restores committed state. If a plain Core Agent has no log or state store configured, history held only in the old instance is not transferred.

Tools and middleware access the current session through the injected `RuntimeContext.getAgentState()`, without a global current-state field. Creating an Agent does not copy all business dependencies or replace authorization. Shared dependencies must support concurrent access. The application coordinates execution of the same conversation across instances; see [Concurrent usage](#concurrent-usage).

## AgentState

An [`AgentStateStore`](/dev/en/integration/session/index) persists an **`AgentState`** (`io.agentscope.core.state.AgentState`) — a complete snapshot of everything that makes the agent restartable:

| `AgentState` field | Content |
|---|---|
| `getSessionId()` | The business Session this state belongs to |
| `getThreadId()` | The continuing Agent context within that Session; defaults to `main` |
| `getUserId()` | The user identifier (nullable for anonymous sessions) |
| `getContext()` / `contextMutable()` | Current conversation history (user / assistant / tool calls / tool results) |
| `getSummary()` | Compacted summary (when compaction is enabled) |
| `getPermissionContext()` | Tool permission rules — see [Permissions](/dev/en/docs/building-blocks/permission-system) |
| `getPlanModeContext()` | Whether Plan Mode is active, current plan file path |
| `getTasksContext()` | Todo, revision, and optional objective, requirements, evidence-binding versions and verification summaries |
| `getToolContext()` | Active toolkit groups (`activatedGroups`) |

Execution controls are separate from `AgentState`: each invocation owns an independent interrupt signal. See [Per-session interrupt](#per-session-interrupt) below.

In snapshot mode or Core agents without native logging, the end of each call writes the entire `AgentState` into the store's `(userId, sessionId)` bucket. The entry is `agent.threadKey(context).stateEntry("agent_state")`, which includes the Agent and Thread identity. The next call with the same Thread identity restores it; sibling Threads have independent history, permissions and plan state. Set `RuntimeContext.builder().threadId("research")` to select a Thread, or omit it for `main`. The public sessionId remains unchanged. A shared store lets other instances load successfully persisted state. It does not guarantee real-time consistency between concurrent calls or recover unsaved progress and external side effects.

### Task state is not automatic business acceptance

Todo is updated by todo_write or the application; the application sets task identity and objective
through beginTask. The optional proposal tool only creates candidates; a trusted caller confirms
or rejects through decide. The application maintains subject versions, and explicit
VerificationService calls produce verification summaries.

Persisting fields does not automatically infer them from user messages, PLAN.md or tool text.
Progress completion, confirmed requirements and passed checks have different meanings; none
automatically establishes overall completion. Harness taskContext options control projection.
See [Optional task information](/dev/en/docs/harness/context#optional-task-information)
for the field/writer mapping and display configuration.

### Thread journal and AgentStateStore

Durable tasks use `turn.pause(requestId)`, then `turn.resume(requestId, revision)` after observing PAUSED. Cancellation uses `turn.cancel`. These persistent controls differ from interruption of one native invocation; see [Durable](/dev/en/docs/durable/index).

HarnessAgent defaults to journal mode: existing native checkpoints plus applicable facts restore AgentState, and saves commit checkpoints to the log. AgentStateStore is no longer that session's recovery authority. snapshot mode and Core agents without native logging use the state-store flow below.

Native history follows Workspace Filesystem, including distributed backends, or an explicit threadJournalStore. Keep stable agentId, userId, sessionId, threadId, namespace and storage consistent. See [Session logs](/dev/en/docs/harness/session-log) for inspection, reconciliation and continuation. StateStore-only examples below explicitly select snapshot mode; default journal mode also needs shared native history.

### The auto-persistence and recovery flow

```
call(msgs, RuntimeContext(userId, sessionId, threadId))
  │
  ├─ per-Thread gate: serialise the same Thread, siblings can run in parallel
  │
  ▼
  reload from store on each call if configured; otherwise use slot cache
  │   inject onto RuntimeContext: rc.setAgentState(state)
  │
  ▼
  reasoning loop
  │   messages update context; Plan, Todo and permissions update their own substate
  │   Harness builds transient model views; validates before committing compacted history
  │
  ▼
  save AgentState
  │   stateStore.save(userId, sessionId, threadKey.stateEntry("agent_state"), state)
  │
  ▼
  return result
```

This wiring lives in `ReActAgent` itself; `HarnessAgent` inherits it for free. The agent instance holds no fixed session — each call reads / writes the slot named by its `RuntimeContext` (falling back to the builder-time `defaultSessionId`).

> Reasoning mainly updates in-memory state. Normal completion, controlled failure/interruption and shutdown paths attempt to save agent_state; forced process termination may prevent saving. Administrative operations such as clearContext can also save explicitly. Execution observations and verification reports write separate state keys, so the store does not necessarily receive only one write per call.

### Built-in and extension implementations

Anything implementing `io.agentscope.core.state.AgentStateStore` works. Pick by deployment shape:

| Implementation | Module | Use case |
|---|---|---|
| `InMemoryAgentStateStore` | `agentscope-core` | Unit tests / single-process demos; lost on exit |
| `JsonFileAgentStateStore` | `agentscope-core` | Local dev with file persistence; not cross-node. **`HarnessAgent` snapshot mode default**, rooted at `~/.agentscope/state/<agentId>/` (override the base via the `agentscope.state.home` system property); **single-host** |
| `RedisAgentStateStore` | `agentscope-extensions-redis` | **Production default** for multi-replica deployments; supports Jedis / Lettuce / Redisson (Standalone / Cluster / Sentinel) |
| `JdbcAgentStateStore` | `agentscope-extensions-jdbc` | When state needs to flow into a relational store (audit, reporting) |

Switching is one call at builder time:

```java
// Default (single host) — omit .stateStore(...); a local JsonFileAgentStateStore is used automatically
HarnessAgent agent = HarnessAgent.builder()
    .journalEnabled(false)
    .name("MyAgent")
    .model(model)
    .workspace(workspace)
    .build();

// Production multi-replica — use DistributedStore
JedisPooled jedis = new JedisPooled("redis://redis.prod:6379");
HarnessAgent agent = HarnessAgent.builder()
    .journalEnabled(false)
        .name("MyAgent")
        .model(model)
        .workspace(workspace)
        .stateStore(new RedisAgentStateStore(jedis))
        .distributedStore(RedisDistributedStore.fromJedis(jedis))
        .build();
```


<Warning>

The built-in `JsonFileAgentStateStore` / `InMemoryAgentStateStore` are single-host only. If you've already chosen `filesystem(SandboxFilesystemSpec)` or `filesystem(RemoteFilesystemSpec)` (distributed workspace), HarnessAgent in snapshot mode mode **rejects** a local state store at build time with `IllegalStateException` — sandbox state must be shared across replicas. Configure a distributed store via `.distributedStore(...)` (e.g. `RedisDistributedStore`) or `.stateStore(...)`.

</Warning>


### Resume saved sessions across processes and machines

With a shared store, each call reloads the slot's persisted state. This example assumes node A has finished saving before node B continues, not concurrent execution of the same session:

```java
// Node A — start a conversation
HarnessAgent agentA = HarnessAgent.builder()
    .journalEnabled(false)
    .stateStore(redisStore)
    /* ... */ .build();
agentA.call(msg, RuntimeContext.builder()
    .sessionId("alice-2026-06-02-001")
    .userId("alice")
    .build()).block();

// Node B — different physical machine, separate JVM
HarnessAgent agentB = HarnessAgent.builder()
    .journalEnabled(false)
    .stateStore(redisStore)
    /* same state store */ .build();

// Node B's first call() with the same (userId, sessionId) loads the AgentState node A left in Redis
agentB.call(nextMsg, RuntimeContext.builder()
    .sessionId("alice-2026-06-02-001")
    .userId("alice")
    .build()).block();
```

This buys you:

- **Recovery**: another node can load the last successfully saved snapshot. Unsaved progress may be lost; reconcile external tool effects before replaying work.
- **Rolling deploys**: graceful shutdown attempts to save, and a new instance loads persisted state. Allow shutdown time and verify that state formats and business configuration remain suitable.
- **Cross-surface continuity**: Web UI and CLI can continue saved sessions with the same store and identity slot; the application must authorize access.

The identity pair selects the state slot. Anonymous/single-tenant calls may omit userId; multi-tenant applications must obtain it from trusted authentication, not arbitrary client input.

Cross-instance concurrency also needs session routing or distributed coordination. Versioned stores use CAS on save, with ConflictPolicy determining conflict handling; unversioned stores lack this protection. CAS does not undo external tool side effects.

### Multi-user isolation

`sessionId` and `userId` solve different problems:

- **`sessionId`** — which conversation this is; independent `AgentState` snapshot.
- **`userId`** — which user owns this conversation; also drives which user's namespace files land in, see [Filesystem](/dev/en/docs/harness/filesystem).

```java
agent.call(msg, RuntimeContext.builder()
    .sessionId("alice-1").userId("alice").build()).block();

agent.call(msg, RuntimeContext.builder()
    .sessionId("bob-1").userId("bob").build()).block();
```

Different identity pairs select different state slots; filesystem sharing separately depends on IsolationScope. Set RuntimeContext.userId after authentication and authorization: the store addresses each slot by `(userId, sessionId)` (with `RedisAgentStateStore` the `userId` becomes part of the Redis key) rather than relying on filesystem path bucketing.

### Reading and writing `AgentState` directly

For out-of-loop reads such as administration or auditing, address state by identity. Do not mutate it concurrently with an active call. Obtaining or changing the object does not itself persist it or provide a transaction or authorization check:

```java
import io.agentscope.core.state.AgentState;

AgentState state = agent.getAgentState("alice", "session-001");
System.out.println("messages: " + state.getContext().size());

String json = state.toJson();
AgentState restored = AgentState.fromJsonString(json);
```

| Method | Description |
|------|------|
| `getContext()` | Current conversation history (immutable view) |
| `contextMutable()` | Writable view, use with care |
| `setSummary(...)` / `getSummary()` | Custom compaction summary (for your own compaction middleware) |
| `toJson()` / `fromJsonString(String)` | Serialize / deserialize |

### Clearing a session's conversation context

In journal mode mode, `getAgentState()` returns a detached native projection. `clearContext()`, permission changes and `saveAgentState()` commit a native checkpoint with writer leases and version checks. Existing get→mutate→save calls remain supported, but stale snapshots are rejected; prefer `updateAgentState(rc, reason, mutation)` for atomic administration. Clearing working context retains full history. Direct AgentStateStore edits do not affect native sessions.

To let a user start a fresh topic without creating a new session, call `clearContext`. It keeps the
same `(userId, sessionId)` and preserves non-conversation state such as permissions, tools, tasks,
and Plan Mode. It clears the historical message buffer and compaction summary, then immediately
persists a native checkpoint in journal mode mode, or saves the configured AgentStateStore in snapshot mode mode.

```java
agent.clearContext("alice", "session-001");

// Or use the same RuntimeContext used by calls.
agent.clearContext(RuntimeContext.builder()
    .userId("alice")
    .sessionId("session-001")
    .build());
```

Call it after the session's current request has completed; it does not cancel an in-flight call.
The next request can still load System, workspace references and retained task/plan projections.
It is not a complete model-input reset. For a fresh session, use a new sessionId rather than merely clearing history.


<Note>

The 1.0 `Memory` interface (`InMemoryMemory` / `LongTermMemory`, etc.) is `@Deprecated(forRemoval = true)` in 2.0. New code should use `AgentState.getContext()` + an `AgentStateStore`; `Memory` remains only as a source-compat shim.

</Note>


### Per-session interrupt

Each execution owns a runtime-only `InterruptControl`. It is neither stored on `AgentState` nor persisted with conversation history. A session-targeted interrupt resolves the currently admitted execution:

```java
agent.interrupt("alice", "session-001");
agent.interrupt("alice", "session-001", new UserMessage("Please stop."));
```

Durable tasks use `turn.pause(requestId)`, then `turn.resume(requestId, revision)` after observing PAUSED. Cancellation uses `turn.cancel`. These persistent controls differ from interruption of one native invocation; see [Durable](/dev/en/docs/durable/index).

The reasoning loop checks its execution's signal at cooperative checkpoints. A user interrupt produces an interrupted recovery reply and saves conversation state. The deprecated no-argument `interrupt()` targets the default session's current execution, never the most recently used context.

`AgentState.shutdownInterrupted` is a separate, persisted recovery marker. Graceful shutdown binds both the execution control and the state resolved for that call; queued calls have no state to save. No interrupt flag is carried into the next run or loaded on another node.

### Concurrent usage

Configure this Builder at startup, then build separate instances for Alice and Bob. The workspace must persist between requests; replicas also need access to the same native log backend.

```java
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.harness.agent.HarnessAgent;
import reactor.core.publisher.Mono;

HarnessAgent.Builder agentBuilder = HarnessAgent.builder()
        .name("Assistant").agentId("assistant")
        .model(model).workspace(workspace);

Mono<Msg> aliceCall = Mono.using(
        agentBuilder::build,
        agent -> agent.call(aliceMsg, RuntimeContext.builder()
                .userId("alice").sessionId("s1").build()),
        HarnessAgent::close);
Mono<Msg> bobCall = Mono.using(
        agentBuilder::build,
        agent -> agent.call(bobMsg, RuntimeContext.builder()
                .userId("bob").sessionId("s2").build()),
        HarnessAgent::close);

Mono.zip(aliceCall, bobCall).block();
```

Applications coordinate concurrent direct calls on one Thread; Durable provides persistent FIFO and autonomous takeover. Native journal fencing prevents conflicting writes without providing a background task scheduler.

Interrupting from another request requires the currently executing instance; a new Agent does not hold the old call's interrupt signal. Close request Agents after execution to release their caches and runtime resources. Close application-owned model clients and pools at application shutdown.

---

## `RuntimeContext` — per-call metadata

`RuntimeContext` (in `io.agentscope.core.agent`) is a lightweight per-call carrier passed to `agent.call(msgs, ctx)`; hooks and tools share it for the duration of one call. Its free-form / typed attributes are **not automatically persisted or included in model messages**; its `sessionId` / `userId` fields select which `AgentState` slot the state store loads and saves for this call. At call entry, the framework injects the call-scoped `AgentState` onto the `RuntimeContext` so that middleware, tools, and hooks can access the correct per-call state via `ctx.getAgentState()`.

```java
import io.agentscope.core.agent.RuntimeContext;

RuntimeContext ctx = RuntimeContext.builder()
        .userId("alice")
        .sessionId("s-001")
        .put("request_id", "req-2026-06-01-abc")
        .put(MyTenantInfo.class, new MyTenantInfo("tenant-7"))
        .build();

Msg result = agent.call(List.of(new UserMessage("Hi")), ctx).block();
```

Available accessors:

| Method | Description |
|------|------|
| `getSessionId()` / `getUserId()` | Built-in fields used to route the state slot and tenant |
| `getThreadId()` / `getTurnId()` | Continuing context and optional host-supplied logical task |
| `getRunId()` | Actual invocation identity; unset on a request context, bound inside execution |
| `getAgentState()` / `setAgentState(AgentState)` | Call-scoped `AgentState`, injected by the framework at call entry. Middleware and tools should read state from here, not from `agent.getAgentState()` |
| `resolveAgentState(ctx, agent)` | Static helper: returns `ctx.getAgentState()` if available, falls back to `agent.getAgentState()`. Ensure the current call has injected its state; fallback does not guarantee the intended business session |
| `get(String)` / `put(String, Object)` | String-keyed get/put |
| `get(Class<T>)` / `put(Class<T>, T)` | Typed singleton get/put |
| `getExtra()` | Direct access to the string-attribute map (mutable view) |
| `RuntimeContext.empty()` | Empty context |

### runId correlation

A request context identifies a user, Session and Thread without creating an execution. Its `getRunId()` is null unless a host explicitly supplies an invocation ID. `prepareRun` / `prepareCall` allocate an ID for their single-use handle; direct calls allocate one when execution starts. Middleware and tools receive an invocation context whose runId matches the handle, native events and journal.

```java
RuntimeContext request = RuntimeContext.builder()
    .userId("alice").sessionId("s-001").threadId("research").build();
AgentRun<Msg> run = agent.prepareCall(msgs, request);
String invocationId = run.runId();
run.stream().blockLast();
```

An unbound request context can be reused for another call: each invocation receives a new Run ID. A host can supply `builder().runId("invocation-1")`; it must supply a fresh ID for every actual invocation. Null clears an inherited ID; blank IDs are rejected. A native journal rejects reusing an explicitly supplied Run ID.

Subagents receive distinct invocation IDs. Parent linkage records the originating Run/Thread separately; use a separate tracing attribute when a business trace spans multiple invocations. A resumed logical task keeps its Turn identity and starts a new Run.


<Tip>

**The `AgentStateStore` is bound at builder time and cannot be switched per call via `RuntimeContext`.** What *does* vary per call is the `(userId, sessionId)` slot it addresses — set `userId` for per-user isolation (or a custom `keyPrefix` on the store); do not try to hand each call a different state store instance.

</Tip>



<Tip>

**Accessing `AgentState` from middleware and tools:** Always use `RuntimeContext.resolveAgentState(ctx, agent)` rather than `agent.getAgentState()` during call execution. The deprecated no-argument agent.getAgentState() returns the anonymous default-session slot, not the last active session. ctx.getAgentState() is the current call's state. resolveAgentState still falls back when it is absent; fallback is not a session-routing guarantee.

</Tip>


---

## Related pages

- [Context management](/dev/en/docs/harness/context) — organize model input, track task progress, and bound context through summarization and tool-result offloading
- [Agent](/dev/en/docs/building-blocks/agent) — full `ReActAgent` API and builder fields
- [Memory](/dev/en/docs/harness/memory) — long-term memory, background maintenance
- [Permissions](/dev/en/docs/building-blocks/permission-system) — persistence of permission rules

<span id="session-log-and-agentstatestore" />
