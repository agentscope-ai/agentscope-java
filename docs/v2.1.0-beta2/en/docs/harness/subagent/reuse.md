---
title: Follow-ups, reuse and user exposure
description: Send a second message to a subagent, keep its conversation across spawns, and let the user talk to it directly.
zh_link: /v2.1.0-beta2/zh/docs/harness/subagent/reuse
---

By default a child answers one task and is gone. This page covers the cases where it stays: the parent sends it a second message, its conversation is kept across spawns, or the user talks to it directly.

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

This is useful for "branch-off" scenarios: the parent spawns a specialist, and the user continues the conversation with that specialist independently. See [Channel — Talking to exposed subagents](/v2.1.0-beta2/en/docs/harness/channel#talking-to-exposed-subagents) for the full Channel-side API.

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

Without a Channel binding, `expose_to_user=true` in `agent_spawn` is silently ignored — the subagent still works normally, just not exposed to the user. For multi-agent setups with `GatewayBootstrap`, see [Channel — Thread exposure with GatewayBootstrap](/v2.1.0-beta2/en/docs/harness/channel#thread-exposure-with-gatewaybootstrap).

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

The `subagentId` is persisted in the store, and the subagent's own conversation is reloaded from the distributed `AgentStateStore` by session — so the user keeps talking to the *same* subagent even if a later message lands on a different node. For multi-agent `GatewayBootstrap`, pass `.distributedStore(...)` (otherwise it inherits the main agent's). Deployment guidance — including routing a `subagentId` back to its live node (sticky routing) — is in [Going to Production](/v2.1.0-beta2/en/docs/others/going-to-production).

## Related pages

- [Subagent overview](/v2.1.0-beta2/en/docs/harness/subagent) — one delegation from start to finish
- [Channel](/v2.1.0-beta2/en/docs/harness/channel) — `sendToSubagent` and the Channel side of exposure
- [Going to production](/v2.1.0-beta2/en/docs/others/going-to-production) — routing with several replicas
