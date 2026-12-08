---
title: Background tasks
description: Choose between waiting for a subagent and letting it run in the background, collect results, and wake an idle parent when a task finishes.
zh_link: /dev/zh/docs/harness/subagent/background-tasks
---

A synchronous delegation holds the parent's reply until the child answers. That suits a thirty-second lookup and does not suit a ten-minute analysis. This page covers how a delegation becomes a background task, how its result gets back to the parent, and the tools the parent's model uses to check on it.

The overview [follows one task through every outcome](/dev/en/docs/harness/subagent#one-delegation-from-start-to-finish). Read that table first if you have not seen it.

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

Message-bus notifications distinguish `FAILED` tasks from successful completion and report a fixed error category (execution failure) instead of the raw exception message, which may contain sensitive data; the full error remains available through the task record via `task_output`. Cancelled tasks are announced as `CANCELLED`, matching the persisted terminal state. When the terminal state could not be persisted, no terminal status is announced: a completed result is still delivered once with a notice that it is not on record, while an unrecorded failure or cancellation is not announced. The five-argument `TaskRepository.TaskCompletionCallback` remains compatible; use `TaskRepository.TaskSettledCallback` (requires the development version, not in `2.1.0-beta2`) with the same `setCompletionCallback` method to receive status, error details and the task's `wake_on_completion` policy. Custom repositories should call `onSettled` after persisting the terminal state; legacy `onCompleted` calls retain their null-result failure convention but cannot supply error details.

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

## Background task storage
Background task state is written by default to `workspace/agents/<parentAgentId>/tasks/<sessionId>.json`. So:

- In shared-store mode (multi-replica) any node can read task state;
- Task execution **pins to the creating node**, but any node can read the result and push it back to the parent;
- Cancel from any node via `task_cancel` — the executing node polls the cancel flag and aborts.

## Wakeups and restarts

Two things about background tasks are decided by the application and not by the tools on this page.

- **Waking an idle parent.** A finished result is delivered on the parent's next reasoning step without any wiring. Starting a new turn when nobody is talking to the parent needs a `WakeupDispatcher`, shown in [What the application has to provide](/dev/en/docs/harness/subagent#what-the-application-has-to-provide).
- **Restarts.** A local background task runs in the process that started it and does not continue elsewhere. [After a restart: three different guarantees](/dev/en/docs/harness/subagent#after-a-restart-three-different-guarantees) lists what survives. Work that has to continue through a restart belongs in a [Durable Job](/dev/en/docs/durable/super-agent/jobs).

## Related pages

- [Subagent overview](/dev/en/docs/harness/subagent) — one delegation from start to finish
- [Follow-ups, reuse and user exposure](/dev/en/docs/harness/subagent/reuse) — `agent_send` and reusable children
- [Durable Jobs](/dev/en/docs/durable/super-agent/jobs) — delegated work that survives restarts
