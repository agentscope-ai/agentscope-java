---
title: Subagent
description: Declare subagents, sync/background calls, auto push-back, remote subagents,
  streaming forwarding
zh_link: /dev/zh/docs/harness/subagent
---

## Role

Let the parent delegate "independent, context-heavy, parallelizable" tasks so it doesn't bloat its own loop. Each subagent is a transient instance (a local `HarnessAgent` or a remote stub), with its own session, returning a result via tool result.

## A minimal example

Simplest path: drop the spec into the workspace. The filename is the `agent_id`:

`workspace/subagents/reviewer.md`:

```markdown
---
description: Code-review specialist. Use when the user wants to review a PR, hunt for code issues, or check code style.
---

You are a subagent focused on code review. Follow this flow:
1. First read_file / grep_files to gather context
2. Give specific suggestions by file and line
3. End with an overall 1–5 score
```

The parent can now call it during reasoning:

```
agent_spawn agent_id="reviewer" task="review every change in this PR" reusable=false
```

No registration step.

## One delegation from start to finish

A request to the parent agent, "review this PR and tell me the risks", can lead to several different outcomes depending on how long the review takes and how the application is wired. Following one task through them shows what the parent, the user and the application each see.

```mermaid
sequenceDiagram
    participant U as User
    participant P as Parent agent
    participant C as reviewer (child)
    participant R as Task records
    U->>P: review this PR
    P->>C: agent_spawn (wait up to 30 s)
    alt child finishes in time
        C-->>P: result, as the tool result
        P-->>U: answer with the review
    else wait expires, or timeout_seconds=0
        P->>R: record task, status RUNNING
        P-->>U: answer: the review is running
        C->>R: result, status COMPLETED
        Note over P,R: later
        U->>P: next message
        R-->>P: result attached to this model request
        P-->>U: answer with the review
    end
```

| Situation | What triggers it | What the parent's model sees | When the user gets the result |
| --- | --- | --- | --- |
| **Synchronous** | `agent_spawn` with a positive `timeout_seconds`, default 30, maximum 600, and the child finishes in time | The child's answer as the tool result | In the same reply |
| **Wait expired, moved to background** | The child is still running when the wait ends | `status: timeout_promoted` with a `task_id` and a note not to start the same task again. The child keeps running. It is not restarted | In a later turn |
| **Started in the background** | `agent_spawn` with `timeout_seconds=0` | `status: accepted` with a `task_id`, immediately | In a later turn |
| **Query** | The model calls `task_output(task_id)` or `task_list` | Current status, and the result once the task is finished | When the model asks |
| **Cancel** | The model calls `task_cancel(task_id)` | Confirmation. The task ends as `CANCELLED` | Not applicable |
| **Result delivered on the next turn** | The task finished, and the parent runs another reasoning step in the same session, for any reason | A reminder with the result is attached to that model request, then kept in the conversation | In the reply to the user's next message |
| **Wait inside the turn** | The model calls `wait_async_results` with `task_ids` or `wait_all=true` | The results, in the tool result | In the same reply, after the wait |
| **Wakeup while idle** | The task finished, nobody is talking to the parent, and the application runs a wakeup dispatcher | A new turn starts on the parent with the result | Without the user sending anything, through whatever channel the application uses to push output |

A background task has one of five statuses: `PENDING`, `RUNNING`, `COMPLETED`, `FAILED` or `CANCELLED`.

A task that ends as `FAILED` or `CANCELLED` is reported to the parent as well, so the parent learns about it on its next reasoning step without having to poll.

### What the application has to provide

Delivery on the next turn needs no wiring. Harness checks the task records at every reasoning step of the parent and attaches finished results that have not been delivered yet.

A wakeup while idle is different, because something has to start a turn that no request asked for. Harness does not do this by itself. The application runs a `WakeupDispatcher` connected to the same message bus as the agent and to a gateway that can start a turn for the session:

```java
MessageBus bus = new WorkspaceMessageBus(new LocalFilesystem(workspaceDir, true, 10), "/bus");

HarnessAgent agent = HarnessAgent.builder()
        .name("orchestrator")
        .model("dashscope:qwen-plus")
        .messageBus(bus)
        .build();

HarnessGateway gateway = HarnessGateway.create();
gateway.bindMainAgent(agent);

WakeupDispatcher dispatcher = new WakeupDispatcher(bus, gateway);
dispatcher.start();
// ... dispatcher.close() on shutdown
```

The output of a woken turn has no waiting HTTP request to return to. Send it to the user through your own push path, for example a [Channel](/dev/en/docs/harness/channel). The complete program is `AsyncSubagentExample` in [`agentscope-examples/documentation`](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/documentation/src/main/java/io/agentscope/examples/documentation2/harness/async), and it needs a model key.

If a task has finished and the parent "did not answer again", check which of the two cases applies. Without a dispatcher, the result is waiting in the task records and appears on the next turn of that session. `task_list` or `task_output` shows it at any time.

### After a restart: three different guarantees

"The subagent survives a restart" can mean three things, and they hold to different degrees.

| Guarantee | Holds? | Condition |
| --- | --- | --- |
| **The task's status and result can be read** | Yes | The records are files in the workspace, at `agents/<agentId>/tasks/<sessionId>.json`. Any process that sees the same workspace files reads them. A finished result that was not delivered yet is delivered on the parent's next reasoning step in the same session |
| **The child agent can be addressed again** | Partly | A reusable child is recorded in the parent's state, and `agent_send` recreates it. Its own conversation continues only when it was declared with a persistent session. A one-shot child cannot be addressed after it returns |
| **A running task continues in another process** | No, for local children | The execution lives in the process that started it. If that process stops, the work is lost. The record stays `RUNNING` until the task has reported no heartbeat for 10 minutes, then a sweep marks it `FAILED` with `executor lost`. Nothing restarts it. A remote child keeps running on its own server, and polling resumes from the stored address |

When delegated work has to continue through a restart, be taken over by another node, or wait for hours, the task itself must be a durable record that a scheduler owns. That is what a Durable Job is. Declare the workers with `SubagentDeclaration.async(...)` on a `HarnessAgent.definition(...)` and run the agent under Durable, as described in [Durable Jobs](/dev/en/docs/durable/super-agent/jobs#detached-jobs). Under Durable the Job tools replace the local task tools on this page.

## Three ways to declare

Declarations come from three sources:

| Way | Use for | How |
|-----|---------|-----|
| Built-in `general-purpose` | Generic fallback (mirrors parent capability) | Always present, no config |
| Workspace spec files | Project-specific, version-controlled | `workspace/subagents/<id>.md` |
| Programmatic declarations | Decided at runtime (remote, dynamic params) | `builder.subagent(SubagentDeclaration.builder()...)` |

`DynamicSubagentsMiddleware` loads the workspace catalog and its manager as a call-scoped snapshot in `RuntimeContext`. Interleaved calls for different users keep their own catalogs; loading one user's declarations does not replace another session's catalog. Supply the authorized `userId` and parent `sessionId` on each call. Declarations are reloaded before reasoning, and the resulting snapshot is shared by that model request and its tool execution.

### Workspace spec files

Non-recursive scan of `workspace/subagents/*.md`; the filename (minus `.md`) **is** the `agent_id` — **do not** also set `name` in the front matter.

```markdown
---
description: Code review specialist     # required, the model uses this to decide whether to delegate
workspace:
  mode: isolated              # default isolated; shared = use parent's workspace
  path: ./defs/reviewer       # optional; if absent, framework auto-creates a subdir
model: openai:gpt-4o-mini     # optional; inherits parent's if absent
steps: 8                      # optional; max iterations per spawn
temperature: 0.2              # optional; overrides parent GenerateOptions
top_p: 0.95                   # optional
hidden: false                 # true = not listed to the model (still callable programmatically)
mode: subagent                # primary / subagent / all (default all); primary can't be spawned
expose_to_user: true          # optional tri-state; force/forbid user exposure (omit = no opinion)
enable_pending_tool_recovery: true # optional; omit to inherit the parent's recovery setting
tools: [read_file, grep_files]   # optional; allowlist over inherited tools
---

You are a subagent focused on code review.
```

### Programmatic declarations

```java
HarnessAgent.builder()
    .name("orchestrator")
    .model(model)
    .workspace(workspace)
    .subagent(SubagentDeclaration.builder()
        .name("reviewer")
        .description("Code review specialist")
        .workspace(Path.of("./defs/reviewer"))
        .workspaceMode(WorkspaceMode.ISOLATED)
        .model("qwen3-max")
        .steps(8)
        .tools(List.of("read_file", "grep_files"))
        .build())
    .subagent(SubagentDeclaration.builder()
        .name("remote-researcher")
        .description("Remote research subagent")
        .url("http://agent-task-server:8080")     // remote subagent
        .headers(Map.of("Authorization", "Bearer xxx"))
        .build())
    .build();
```

Three sources are mutually exclusive: `workspace(...)`, `inlineAgentsBody(...)`, `url(...)` — pick one.

Automatically built local subagents, including `general-purpose`, inherit the parent's
`HarnessAgent.Builder.enablePendingToolRecovery(...)` setting (default `false`). A declaration can
override it with `.enablePendingToolRecovery(true)` or `.enablePendingToolRecovery(false)`; `null`
inherits. Workspace specs accept `enable_pending_tool_recovery` (or `enablePendingToolRecovery`).
When enabled, a new ordinary message repairs orphaned pending tool calls with synthetic error
results, including calls loaded from a failed session. Pending permission confirmations still
require confirmation; empty-input resume and caller-supplied tool results retain their existing
behavior. Remote agents and custom factories configure recovery themselves.

Automatically built local children also inherit the parent's `disableWebTools()` setting. Both the default factory and the declaration-aware factory apply it, including for `general-purpose`, so delegating a task does not restore web tools disabled on the parent. If the task needs web access, resolve that restriction in the authorized parent configuration instead of using a child as a workaround.

### Built-in `general-purpose`

No spec file needed; always available. Its role is "generic fallback" — it mirrors the parent's capability (same model, tools, skills) and shares the parent's workspace. Useful when the parent wants to isolate context for a sub-task without writing a dedicated spec.

## ISOLATED vs SHARED

`workspaceMode` decides what counts as the subagent's workspace:

- **ISOLATED** (default): the subagent has its own workspace (if `workspace.path` is omitted, the framework auto-creates a subdirectory). Subagent runtime state is bucketed per "parent sessionId × user" — so spawning the same subagent across different conversations of the same user doesn't cross-contaminate.
- **SHARED**: the subagent uses the parent's workspace directly. Good for cases where the subagent's output is read by the parent immediately (e.g. `general-purpose`).

## Sync or background?

The parent creates a subagent with `agent_spawn`; the key knob is `timeout_seconds`:

- `timeout_seconds > 0` (default 30, max 600) — **synchronous** call; the parent blocks on this step, result returns as the tool result. By default, when the wait expires the in-flight run is **promoted** to a background task (`status: timeout_promoted` + `task_id`) and keeps running.
- `timeout_seconds = 0` — **background** call; returns a `task_id` immediately, subagent runs in the background.

Both `agent_spawn` and `agent_send` accept the optional boolean `wake_on_completion` per task.

- Omit it to inherit the host's behavior. Existing task records without the field do the same.
- Set it to `true` to request a new turn for an idle parent session when the task finishes. This requires the host to allow completion callbacks and wire the `MessageBus` and `WakeupDispatcher`. If the current turn sees the result on a later reasoning step, the dispatcher skips the wakeup. If the final model call started before the result arrived, the dispatcher can start a follow-up turn once the session is idle.
- Set it to `false` to skip the wakeup. Task status and results remain available through `task_output` and are still eligible for delivery during subsequent reasoning.

When `asyncToolTimeout` offloads a call, a subagent's acceptance or timeout-promotion receipt stays available in the inbox. The subagent's terminal result owns the wakeup. Another tool in the same batch can still wake the session. Custom task repositories using the five-argument completion callback should pass back the task's submission `RuntimeContext`. Repositories restoring tasks can persist the policy and pass it to the six-argument callback.

For Durable execution, list workers with `SubagentDeclaration.async(...)` on a `HarnessAgent.definition(...)` and register the root. The host installs the Job tools and can recover interrupted work. See [Durable Harness](/dev/en/docs/durable/super-agent/jobs#detached-jobs).

With a shared workspace bus, upgrade the dispatchers and the Harness processes that read the completion inbox before upgrading the processes that publish completions. Existing wakeup queue entries are still drained during the upgrade.

The setting also applies when a local task is promoted after a synchronous timeout, or when a remote task keeps running after the synchronous wait expires. The application's `TaskRepository.SUPPRESS_COMPLETION_CALLBACK` runtime context flag takes precedence, suppressing both the inbox hint and the wakeup while keeping the stored result available.

When a local subagent returns `GenerateReason.MAX_ITERATIONS`, its result is marked `status: max_iterations` and explicitly identified as partial, preserving all text and document references. This applies to synchronous replies, background results and timeout-promoted results. The tool result remains successful and the background task lifecycle remains `COMPLETED`; these mean execution returned, not that the requested work is complete. Other replies and inherited iteration budgets are unchanged. Remote tasks without a protocol-provided generation reason are not inferred from reply text.

**Force sync via `RuntimeContext`.** Application code can put `AgentSpawnTool.CTX_FORCE_SYNC = true` on the current call's `RuntimeContext` to override the LLM's async choice, and optionally `CTX_FORCE_SYNC_TIMEOUT_SECONDS` for a hard wait budget (seconds):

```java
RuntimeContext ctx = RuntimeContext.builder()
    .sessionId("s-1")
    .put(AgentSpawnTool.CTX_FORCE_SYNC, true)
    .put(AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS, 120) // optional; overrides LLM timeout_seconds
    .build();
```

When enabled:

1. If `CTX_FORCE_SYNC_TIMEOUT_SECONDS` is set, it **fully replaces** the LLM's `timeout_seconds` (`<= 0` falls back to 30s; max 600s).
2. Without that override, an LLM-supplied `timeout_seconds=0` is coerced to the default sync timeout (30s) — **no** background task is submitted — while a positive LLM timeout is preserved.
3. If the sync wait expires, the tool returns `status: timeout` and interrupts the subagent — it is **not** promoted to a background `task_id`.

`agent_send` honors the same switch. Multiple force-sync `agent_spawn` calls in one turn still run in parallel under the Toolkit default.

If a goal can be split into independent subtasks that do not conflict on resources, the parent can issue multiple synchronous subagent calls in the same reasoning turn. Toolkit defaults to parallel tool execution (`ToolkitConfig.parallel=true`), so those synchronous calls advance in parallel on both `ReActAgent` and `HarnessAgent`; the parent enters the next reasoning step only after that batch of tool results has returned, forming a synchronous fan-out / fan-in barrier. To serialize tool calls, pass a custom `Toolkit` built with `ToolkitConfig.builder().parallel(false).build()`.

Decompose work by independence and dependency graph first: nodes without dependency edges are good candidates for parallel subagents; dependent nodes should wait for upstream results before dispatch or merge. Short or critical-path tasks are good candidates for synchronous waiting or an explicit barrier so the parent can continue reasoning with their results. Long tasks can run in the background while the parent continues other work, then be collected and merged later.

### Background tasks push back automatically

With the default workspace-backed task repository, both static and dynamic subagents deliver terminal results as an aggregate reminder in the parent's next reasoning request:

```
<system-reminder>
1 background subagent task has completed since your last turn. These results are now part of your conversation history.

<task id="xxx" state="completed" agent="research-analyst">
<task_result>
...
</task_result>
</task>
</system-reminder>
```

The message bus signals availability for idle-session wakeups and no-argument `wait_async_results()`. When a bus is configured, the inbox hint carries a copy of the result for older replicas and as a fallback if the terminal result is missing from the task repository. Harness prefers the stored result and includes one copy per task in each request. A pending reminder survives history compaction and overflow retry. After the model receives it in a successful request, Harness saves the reminder in conversation history and acknowledges the tasks delivered from the repository. Custom task repositories that support completion callbacks can deliver results through the inbox.

Automatic delivery and wait barriers include the full output of each result they return. Task status summaries report execution state. Retrieve the task's output when the summary alone cannot answer your question.

`task_output` returns the full result of a completed task.

Message-bus notifications distinguish `FAILED` tasks from successful completion and report a fixed error category (execution failure) instead of the raw exception message, which may contain sensitive data; the full error remains available through the task record via `task_output`. Cancelled tasks are announced as `CANCELLED`, matching the persisted terminal state. When the terminal state could not be persisted, no terminal status is announced: a completed result is still delivered once with a notice that it is not on record, while an unrecorded failure or cancellation is not announced. The five-argument `TaskRepository.TaskCompletionCallback` remains compatible; use `TaskRepository.TaskSettledCallback` with the same `setCompletionCallback` method to receive status, error details and the task's `wake_on_completion` policy. Custom repositories should call `onSettled` after persisting the terminal state; legacy `onCompleted` calls retain their null-result failure convention but cannot supply error details.

### Background task tools

Behind the scenes, subagent lifecycle is split across two groups of tools:

| Tool | Role |
|------|------|
| `agent_spawn` | Create a subagent and optionally run a task (sync or background) |
| `agent_send` | Send a follow-up message to an existing subagent |
| `agent_list` | List active subagent instances |
| `agent_release` | Release an idle reusable subagent and invalidate its handles |
| `task_output` | Retrieve the result of a background task by `task_id` (blocking or non-blocking) |
| `wait_async_results` | Wait for background results; can wait for specific `task_ids` to all finish, or use `wait_all=true` for a snapshot of unfinished tasks in the current session |
| `task_cancel` | Cancel a running background task |
| `task_list` | List all background tasks with their current statuses |

`agent_spawn` / `agent_send` manage subagent **instances** (create, reuse, communicate); `task_output` / `wait_async_results` / `task_cancel` / `task_list` manage background **task results** (check status, fetch output, wait, cancel). The bridge between them is the `task_id` — returned by `agent_spawn` or `agent_send` when `timeout_seconds=0`.

> When automatic delivery supplies the required output, no explicit read is needed. The task tools are useful as escape hatches: checking progress before push-back fires, waiting for a set of results that must be available together, cancelling tasks that are no longer needed, or recovering task state after conversation compaction.

There are three common ways to collect asynchronous results:

- **Automatic push-back**: when delivery is wired, completed child results can arrive as a `<system-reminder>` before a later reasoning step.
- **Targeted task check**: call `task_output(task_id, block=false)` to inspect one task's current state or final result.
- **Wait barrier (preferred for must-collect-all)**: call `wait_async_results(task_ids="id1,id2")` or `wait_async_results(wait_all=true)`. Barrier mode waits until the set is terminal and **embeds each task's result in the tool return**, so you can continue immediately. `wait_all=true` uses a snapshot of unfinished tasks at call start and does not add tasks created while waiting.

> **Legacy inbox-any**: calling `wait_async_results` without `task_ids` and without `wait_all` only waits until *any* inbox message arrives. That is not a wait-all barrier — use `task_ids` or `wait_all=true` when every task in a group must finish.

## Send a follow-up to an existing subagent

`agent_spawn` returns an `agent_key` (runtime instance handle). Use it or a `label` to send follow-up messages:

```
agent_send agent_key="agent:reviewer:abc-123" message="also check the schema changes"
```

If you set a `label` at spawn time, you can use that instead of the `agent_key`:

```
agent_spawn agent_id="reviewer" task="review the PR" label="pr-reviewer" reusable=true
agent_send label="pr-reviewer" message="also check the schema changes"
```

To list active subagents: `agent_list`.

`agent_key`, label-based follow-ups and `agent_list` are scoped to the caller's user and parent session. A handle from another user or parent session cannot be used to inspect or message that instance; an unknown key and an out-of-scope key return indistinguishable errors. If a follow-up cannot resolve its target, use `agent_list` in the original authorized parent session to find the handle rather than try other identities or guess keys.

## Reusable and one-shot subagents

`agent_spawn` requires `reusable`. Use `reusable=true` when the parent may send follow-up messages
with `agent_send`; the instance remains addressable until `agent_release` or the parent agent
closes. Use `reusable=false` for a one-shot task: after the task completes, fails, is cancelled,
or is promoted to a background task and reaches a terminal state, Harness closes the subagent and
removes its `agent_key`, label, and persisted spawn entry.

`reusable=false` requires a task and cannot be combined with `label`, `persistSession`, or
`expose_to_user`; those options all imply later addressing or reuse. For a reusable instance with
no active work, call `agent_release` when it is no longer needed. Release is rejected while work
is in flight.

## Persistent sessions

By default every `agent_spawn` creates a fresh subagent with a new session — no memory of previous calls. Set `persistSession(true)` in the declaration to reuse the same subagent instance across multiple spawns:

```java
.subagent(SubagentDeclaration.builder()
    .name("note-taker")
    .description("Accumulates notes across the conversation")
    .persistSession(true)
    .build())
```

When `persistSession` is on, the framework derives a deterministic key from `(parentSessionId, agentId, label)`. If `agent_spawn` is called again with the same combination, the existing agent instance is reused — its conversation history and state are preserved.

A service host can place a `SubagentExecution` in `RuntimeContext` to own child execution. Its `childSessionId` hook applies to both fresh and persistent spawns; returning `null` keeps the framework's default ID. The host must return a stable ID for the same persistent identity. A `JournalException` from hosted child execution propagates to the parent so durable storage failures or internal suspension cannot become ordinary tool-result text.

The optional `ownsChildState()` method defaults to `false`. A host returning `true` must persist the child's permission and plan state itself; Harness then avoids reading or mutating local prototype state before delegation. Existing hosts retain the default local state propagation.

## Exposing subagents to the user

Normally subagents are invisible to the user — they run behind the scenes as the parent's internal tools. With `expose_to_user=true`, the parent can make a subagent **directly addressable by the user** through the Channel:

```
agent_spawn agent_id="researcher" task="investigate AI trends" expose_to_user=true reusable=true
```

This does two things:

1. **Registers the subagent in the Gateway** as a user-addressable entry point
2. **Emits a `SubagentExposedEvent`** into the streaming event flow, carrying a `subagentId` handle

The user's client receives the `SubagentExposedEvent`, and can then send messages directly to the subagent — bypassing the parent agent entirely:

```java
// Client-side: listen for exposed subagents in the event stream
chat.sendStream(SendOptions.userId("user-1"), "Spawn a researcher to investigate AI trends")
    .doOnNext(event -> {
        if (event instanceof SubagentExposedEvent se) {
            // se.getSubagentId() → use this to talk directly to the subagent
            // se.getAgentId()    → subagent type (e.g. "researcher")
            // se.getLabel()      → optional human-readable name
        }
    })
    .blockLast();

// Send a message directly to the exposed subagent
chat.sendToSubagent(subagentId, "Focus on LLM agents specifically").block();
```

This is useful for "branch-off" scenarios: the parent spawns a specialist, and the user continues the conversation with that specialist independently. See [Channel — Talking to exposed subagents](/dev/en/docs/harness/channel#talking-to-exposed-subagents) for the full Channel-side API.

### How to enable

Use `agent.channel(...)` — the bridge is wired automatically, zero configuration:

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("orchestrator")
    .model("dashscope:qwen-plus")
    .build();

// channel() creates the internal gateway and wires the bridge — expose_to_user just works.
ChatUiChannel chat = agent.channel(ChatUiChannel.create());
```

Without a Channel binding, `expose_to_user=true` in `agent_spawn` is silently ignored — the subagent still works normally, just not exposed to the user. For multi-agent setups with `GatewayBootstrap`, see [Channel — Thread exposure with GatewayBootstrap](/dev/en/docs/harness/channel#thread-exposure-with-gatewaybootstrap).

### Controlling exposure from code

Relying on the LLM to pass `expose_to_user=true` is not always flexible enough. You can override the decision from application code in two ways, and the effective value is resolved with this precedence (highest first):

1. **`RuntimeContext` per-call override** — applies to every `agent_spawn` in the current call
2. **`SubagentDeclaration` per-type policy** — a static default for that subagent type
3. **The LLM's `expose_to_user` tool argument**
4. **`false`** when none of the above expresses an opinion

**Per-call override via `RuntimeContext`.** Put a `Boolean` (or its string form) under the `AgentSpawnTool.CTX_EXPOSE_TO_USER` key:

```java
RuntimeContext ctx = RuntimeContext.builder()
    .userId("user-1")
    .put(AgentSpawnTool.CTX_EXPOSE_TO_USER, true)   // force on; false forbids exposure
    .build();
```

**Per-type policy on the declaration.** Use the tri-state `exposeToUser` — `TRUE` always exposes, `FALSE` never exposes (overriding an LLM `expose_to_user=true`), and `null` (default) defers to the context override and then the LLM argument:

```java
SubagentDeclaration decl = SubagentDeclaration.builder()
    .name("researcher")
    .description("Investigates topics and returns a synthesized report.")
    .exposeToUser(true)   // this subagent type is always user-addressable
    .build();
```

Or in a Markdown subagent spec's front matter (also tri-state — omit the key for "no opinion"):

```markdown
---
name: researcher
description: Investigates topics and returns a synthesized report.
expose_to_user: true
---
```

This lets you force or forbid exposure regardless of what the model decides, while still allowing the LLM to choose when neither code source expresses an opinion.

### Across restarts and multiple replicas

By default the exposure is in-process: the `subagentId` is only valid on the node that created it and is lost on restart. To make an exposed subagent resolvable on **any replica** and **across restarts**, build the agent with a `distributedStore(...)` — the same one-liner used for state and filesystem:

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("orchestrator")
    .model("dashscope:qwen-plus")
    .distributedStore(RedisDistributedStore.fromJedis(jedis))
    .build();

ChatUiChannel chat = agent.channel(ChatUiChannel.create());  // recovery wired automatically
```

The `subagentId` is persisted in the store, and the subagent's own conversation is reloaded from the distributed `AgentStateStore` by session — so the user keeps talking to the *same* subagent even if a later message lands on a different node. For multi-agent `GatewayBootstrap`, pass `.distributedStore(...)` (otherwise it inherits the main agent's). Deployment guidance — including routing a `subagentId` back to its live node (sticky routing) — is in [Going to Production](/dev/en/docs/others/going-to-production).

## Let the agent author new subagent specs

The `agent_generate` tool (**off by default**) lets the LLM draft a new subagent spec and write it to `workspace/subagents/<name>.md`:

```java
// Opt-in (at build time):
// Grab the builder's internal SubagentsMiddleware reference and call enableAgentGenerateTool
```

Useful when "halfway through, the agent realizes it needs a new kind of helper". Use with care in production — usually you'd have the agent draft the spec and have a human review before writing the file.

## Behavior notes

- **Write `description` well**: it's the model's primary signal for delegating. "Code review" is far less useful than "Use when the user wants to review a PR or check code style".
- **Recursion safety**: subagents cannot spawn further subagents (force-marked as leaves); plus a hard cap of 3 levels.
- **userId is propagated**: parent's `RuntimeContext.userId` is forwarded to the child, so the multi-tenant isolation chain stays intact.
- **Permission inheritance**: all DENY permission rules from the parent are automatically propagated to the child. If the parent is denied a tool, the child is also denied — the security boundary cannot be bypassed by delegation. Set `inheritParentPermissions(false)` in the declaration to opt out.
- **Streaming forwarding**: during the parent's `stream()`, intermediate events from synchronous subagents are forwarded back into the parent's `Flux` live (with source tags); see [Subagent streaming](#subagent-streaming) below.

## Remote subagent

For a Standalone parent, keep the Session on the same running instance to preserve its
in-process task handles and Gateway serialization. With a persistent workspace, a subsequent task
lookup can resume polling an already accepted remote `/tasks` task by its saved `task_id`. This
lookup can also recover a completed result. The parent needs an active poller for Gateway wakeup,
and a local child executor is tied to the process that started it. For background reconciliation and
wakeup after parent restarts, use [Durable remote subagent jobs](/dev/en/docs/durable/super-agent/remote-workers#remote-subagent-jobs).

Just set `url` + optional `headers` and the subagent runs through a remote HTTP service (Agent Protocol):

```java
.subagent(SubagentDeclaration.builder()
    .name("remote-researcher")
    .description("Remote research subagent")
    .url("http://agent-task-server:8080")
    .headers(Map.of("Authorization", "Bearer xxx"))
    .remoteStreaming(true)          // default when unset
    .remoteStreamDetail(RemoteStreamDetail.VERBOSE)  // FULL when unset
    .remoteAskPolicy(RemoteAskPolicy.DENY)  // default
    .remoteContextAttributes(Map.of("region", "cn"))
    .build())
```

Same sync (`timeout_seconds>0`) / background (`timeout_seconds=0`) semantics apply.

Declaration knobs specific to remote mode:

| Field | Default | Notes |
|-------|---------|-------|
| `remoteStreaming` | `true` (when unset) | When the parent uses `streamEvents()`, forward remote task SSE events into the parent stream with a `source` tag plus `metadata.taskId` / `metadata.parentSessionId` (same ids as the harness `TaskRecord` / parent session) |
| `remoteStreamDetail` | `FULL` | How much of the remote event stream to forward — see [Remote streaming detail](#remote-streaming-detail) |
| `remoteAskPolicy` | `DENY` | How to resolve remote tool-confirmation (HITL) requests — see [Remote authorization](#remote-authorization) |
| `remoteContextAttributes` | none | Static caller attributes sent as `context.attributes` on every submission. Merge per-call values by putting a map under `AgentSpawnTool.CTX_REMOTE_CONTEXT_ATTRIBUTES` on the parent's `RuntimeContext`; see [Context attributes](/dev/en/integration/protocol/agent-protocol#context-attributes) |

### Remote streaming detail

A local subagent forwards its child's events verbatim. A remote one has to cross the wire, and how much crosses is controlled by `remoteStreamDetail`, sent as `context.detail`:

| Level | Forwards |
|-------|----------|
| `STATUS` | Run lifecycle, tool call boundaries, tool results, confirmation requests |
| `FULL` (default) | `STATUS` plus text and thinking deltas |
| `VERBOSE` | Every event the remote agent emits — block boundaries, tool argument deltas, **tool output deltas**, model calls with token usage, hints, agent results, custom events |

Pick `VERBOSE` when the parent's stream should look the same whether the subagent is local or remote; that is the only level at which the remote subagent's tool output content and token usage reach the parent. It is not the default because the extra events are pure volume for callers that only render text.

Events without a dedicated wire type travel as `AGENT_EVENT` with the original event serialized in the `payload` field, so the parent decodes the exact same class it would have received locally, ids, timestamps and metadata included. A client older than this field still reads the flat per-type fields and simply never sees the passthrough events.

### Remote authorization

Parent DENY permission rules are forwarded in the remote submit `context.deny_rules` (same inheritance as local children; opt out with `inheritParentPermissions(false)`).

When the remote agent pauses for tool confirmation (`awaiting_confirm`):

- **Streaming parent + `remoteAskPolicy=PROPAGATE`**: a `RequireUserConfirmEvent` is forwarded into the parent's `streamEvents()` stream with a non-null `source` tag. Resume the remote task via Agent Protocol [`POST /tasks/{id}/resume`](/dev/en/integration/protocol/agent-protocol) with `decisions[{toolCallId, approved, reason}]`.
- **Non-streaming parent (`call`) or `remoteAskPolicy=DENY` (default)**: pending confirmations are auto-denied. The tool result includes a note: `remote tool confirmation(s) were auto-denied`.

While awaiting confirmation, task status stays `RUNNING` (`awaitingConfirm=true`). Barriers such as `wait_async_results` therefore keep waiting until the task is resumed and reaches a terminal status.

## Background task storage

Background task state is written by default to `workspace/agents/<parentAgentId>/tasks/<sessionId>.json`. So:

- In shared-store mode (multi-replica) any node can read task state;
- Task execution **pins to the creating node**, but any node can read the result and push it back to the parent;
- Cancel from any node via `task_cancel` — the executing node polls the cancel flag and aborts.

## Delegating during Plan Mode

When the parent is in Plan Mode, spawned subagents **automatically inherit the read-only restriction**. The child enters Plan Mode at spawn time, so it cannot perform write operations — the safety boundary is maintained across the delegation chain.

## Subagent streaming

> New code should use `streamEvents()` (returns `Flux<AgentEvent>`). The legacy `stream()` family (`Flux<Event>`) is `@Deprecated(forRemoval = true)` since 2.0.0 — see [Message & Event](/dev/en/docs/building-blocks/message-and-event) and [V1 Migration Guide B.4](/dev/en/docs/change-log).

When the parent calls a synchronous subagent via `agent_spawn` / `agent_send`, the child's intermediate events are **forwarded live** into the parent's `streamEvents()` stream. Each child event carries a `source` field (a `/`-separated path like `"main/researcher"`) so you can tell parent events (`source == null`) from child events. Remote Agent Protocol children additionally set `metadata.taskId` (`AgentEvent.METADATA_TASK_ID`) to the harness task id and `metadata.parentSessionId` (`AgentEvent.METADATA_PARENT_SESSION_ID`) to the parent session, so two concurrent / same-turn calls to the same remote agent remain distinguishable even when they share a `source` path.

```
caller
  └─ parent.streamEvents(msg, ctx)
        │
        ├─ AGENT_START                            ← parent starts
        ├─ TEXT_BLOCK_DELTA …                     ← parent reasoning
        ├─ TOOL_CALL_START "agent_spawn"
        │
        │  [child spawned]
        ├─ AGENT_START          (source="main/researcher")  ← child starts
        ├─ TEXT_BLOCK_DELTA …   (source="main/researcher")  ← child reasoning
        ├─ TOOL_CALL_START …    (source="main/researcher")
        ├─ TOOL_RESULT_END …   (source="main/researcher")
        ├─ AGENT_END            (source="main/researcher")  ← child done
        │  [agent_spawn returns; child result → parent TOOL_RESULT]
        │
        ├─ TOOL_RESULT_END                        ← parent receives tool result
        ├─ TEXT_BLOCK_DELTA …                     ← parent second round
        └─ AGENT_END                              ← parent done
```

### Using `streamEvents()` (recommended)

```java
parent.streamEvents(new UserMessage(message), ctx)
    .doOnNext(event -> {
        String src = event.getSource();
        String prefix = (src != null) ? "[" + src + "] " : "";

        if (event.getType() == AgentEventType.TEXT_BLOCK_DELTA) {
            System.out.print(prefix + ((TextBlockDeltaEvent) event).getDelta());
        } else if (event.getType() == AgentEventType.TOOL_CALL_START) {
            System.out.println(prefix + "[tool] " + ((ToolCallStartEvent) event).getToolCallName());
        } else if (event.getType() == AgentEventType.AGENT_START) {
            if (src != null) System.out.println("── child started: " + src);
        } else if (event.getType() == AgentEventType.AGENT_END) {
            if (src != null) System.out.println("── child finished: " + src);
        }
    })
    .blockLast();
```

Distinguish parent vs child events:

```java
// parent events only
events.filter(e -> e.getSource() == null).subscribe(…);

// child events only
events.filter(e -> e.getSource() != null).subscribe(…);

// events from a specific child
events.filter(e -> e.getSource() != null && e.getSource().contains("researcher")).subscribe(…);
```

### SSE forwarding

```java
@GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<ServerSentEvent<String>> chat(@RequestParam String message,
                                          @RequestParam String sessionId) {
    RuntimeContext ctx = RuntimeContext.builder().sessionId(sessionId).build();
    return agent.streamEvents(new UserMessage(message), ctx)
            .map(event -> {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("type", event.getType().name());
                payload.put("id",   event.getId());
                if (event.getSource() != null) {
                    payload.put("source", event.getSource());
                }
                if (event instanceof TextBlockDeltaEvent delta) {
                    payload.put("delta", delta.getDelta());
                } else if (event instanceof ToolCallStartEvent start) {
                    payload.put("toolName", start.getToolCallName());
                }
                return ServerSentEvent.<String>builder()
                        .data(objectMapper.writeValueAsString(payload))
                        .build();
            });
}
```

### Behavior boundaries

| Scenario | Live forwarding? |
|----------|------------------|
| `streamEvents()` + synchronous local child (`timeout_seconds > 0`) | ✔ |
| `call()` mode (non-streaming) | ✗ (child result returns as `tool_result` string) |
| `timeout_seconds = 0` background task | ✗ (result pushed via reverse notification to parent's next round) |
| Remote subagent (Agent Protocol) + parent `streamEvents()` + `remoteStreaming=true` (default) | ✔ |
| Remote subagent + parent `call()` or `remoteStreaming=false` | ✗ |

### Error handling

When a child throws internally, the framework captures it and writes a `TOOL_RESULT` back to the parent. It **does not** propagate `onError` into the parent stream — child failures don't break the parent. If the parent stream itself errors, use standard Reactor semantics (`onErrorResume`, etc.).

## Related pages

- [Channel](/dev/en/docs/harness/channel) — `expose_to_user`, `SendOptions`, direct user-to-subagent messaging
- [Workspace](/dev/en/docs/harness/workspace) — `subagents/` and `agents/<id>/tasks/` layout
- [Plan Mode](/dev/en/docs/harness/plan-mode) — restrictions on subagents during the plan phase
- [Architecture](/dev/en/docs/harness/architecture) — how parent and child cooperate
- [Agent Protocol](/dev/en/integration/protocol/agent-protocol) — remote task endpoints (SSE + HITL resume)
- [Message & Event](/dev/en/docs/building-blocks/message-and-event) — `AgentEvent` hierarchy (recommended) and the deprecated `Event` / `EventType` / `StreamOptions` types
- [V1 Migration Guide B.4](/dev/en/docs/change-log) — `stream()` → `streamEvents()` deprecation timeline
