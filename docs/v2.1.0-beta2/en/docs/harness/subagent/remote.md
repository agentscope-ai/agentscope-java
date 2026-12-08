---
title: Remote subagents
description: Delegate to an agent served by another process over the Agent Protocol, and control streaming detail and tool confirmation.
zh_link: /v2.1.0-beta2/zh/docs/harness/subagent/remote
---

A subagent does not have to live in the parent's process. Give a declaration a `url`, and the parent delegates to an agent served elsewhere over the [Agent Protocol](/v2.1.0-beta2/en/integration/protocol/agent-protocol). The parent's model uses the same `agent_spawn` call as for a local child.

## Declare a remote subagent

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
| `remoteContextAttributes` | none | Static caller attributes sent as `context.attributes` on every submission. Merge per-call values by putting a map under `AgentSpawnTool.CTX_REMOTE_CONTEXT_ATTRIBUTES` on the parent's `RuntimeContext`; see [Context attributes](/v2.1.0-beta2/en/integration/protocol/agent-protocol#context-attributes) |

## Remote streaming detail

A local subagent forwards its child's events verbatim. A remote one has to cross the wire, and how much crosses is controlled by `remoteStreamDetail`, sent as `context.detail`:

| Level | Forwards |
|-------|----------|
| `STATUS` | Run lifecycle, tool call boundaries, tool results, confirmation requests |
| `FULL` (default) | `STATUS` plus text and thinking deltas |
| `VERBOSE` | Every event the remote agent emits — block boundaries, tool argument deltas, **tool output deltas**, model calls with token usage, hints, agent results, custom events |

Pick `VERBOSE` when the parent's stream should look the same whether the subagent is local or remote; that is the only level at which the remote subagent's tool output content and token usage reach the parent. It is not the default because the extra events are pure volume for callers that only render text.

Events without a dedicated wire type travel as `AGENT_EVENT` with the original event serialized in the `payload` field, so the parent decodes the exact same class it would have received locally, ids, timestamps and metadata included. A client older than this field still reads the flat per-type fields and simply never sees the passthrough events.

## Remote authorization

Parent DENY permission rules are forwarded in the remote submit `context.deny_rules` (same inheritance as local children; opt out with `inheritParentPermissions(false)`).

When the remote agent pauses for tool confirmation (`awaiting_confirm`):

- **Streaming parent + `remoteAskPolicy=PROPAGATE`**: a `RequireUserConfirmEvent` is forwarded into the parent's `streamEvents()` stream with a non-null `source` tag. Resume the remote task via Agent Protocol [`POST /tasks/{id}/resume`](/v2.1.0-beta2/en/integration/protocol/agent-protocol) with `decisions[{toolCallId, approved, reason}]`.
- **Non-streaming parent (`call`) or `remoteAskPolicy=DENY` (default)**: pending confirmations are auto-denied. The tool result includes a note: `remote tool confirmation(s) were auto-denied`.

While awaiting confirmation, task status stays `RUNNING` (`awaitingConfirm=true`). Barriers such as `wait_async_results` therefore keep waiting until the task is resumed and reaches a terminal status.

## After a parent restart

For a Standalone parent, keep the Session on the same running instance to preserve its
in-process task handles and Gateway serialization. With a persistent workspace, a subsequent task
lookup can resume polling an already accepted remote `/tasks` task by its saved `task_id`. This
lookup can also recover a completed result. The parent needs an active poller for Gateway wakeup,
and a local child executor is tied to the process that started it. For background reconciliation and
wakeup after parent restarts, use [Durable remote subagent jobs](/v2.1.0-beta2/en/docs/durable/super-agent/remote-workers#remote-subagent-jobs).

## Related pages

- [Agent Protocol](/v2.1.0-beta2/en/integration/protocol/agent-protocol) — task endpoints, SSE and confirmation resume
- [Subagent streaming](/v2.1.0-beta2/en/docs/harness/subagent/streaming) — telling parent and child events apart
- [Remote workers under Durable](/v2.1.0-beta2/en/docs/durable/super-agent/remote-workers) — reconciliation and wakeup after restarts
