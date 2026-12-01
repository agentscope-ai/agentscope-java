---
title: Agent Protocol
zh_link: /dev/zh/integration/protocol/agent-protocol
---

`agentscope-extensions-agent-protocol` exposes AgentScope's [Harness Agent](/dev/en/docs/harness/architecture) as a standard [Agent Protocol](https://agentprotocol.ai/) HTTP API, letting external systems (CI, other agent platforms, automation jobs) submit "tasks" using a uniform contract — no need to know the implementation details.

## When to use

- You want the Agent to be remotely scheduled like a cloud function.
- An existing team uses an Agent Protocol client and you'd like to plug in directly.
- You're embedding a Harness Agent in a Spring Boot service and want auto-exposed `/tasks` REST endpoints.
- You're hosting a [remote subagent](/dev/en/docs/harness/subagent#remote-subagent) that another Harness parent calls over HTTP.

## Protocol layering

AgentScope uses different protocols for different trust / UX boundaries:

| Layer | Role |
| --- | --- |
| **AG-UI** | User-facing chat UI event stream (browser ↔ app) |
| **Agent Protocol** | Internal remote-subagent / task HTTP API (parent harness ↔ remote agent service) |
| **A2A** | External agent-to-agent interop (separate extension; not part of this remote-subagent streaming/HITL work) |

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-agent-protocol</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## Enable

The module is delivered as a Spring Boot auto-configuration. In a Spring Boot app:

1. Provide a `HarnessAgent` bean (or a custom `AgentFactory`).
2. Enable in `application.yml`:

```yaml
agentscope:
  agent-protocol:
    enabled: true
    # optional — control-plane TaskRecord directory (not an execution agent's workspace)
    # task-store-path: ${user.dir}/.agentscope/agent-protocol
```

The `/tasks` REST endpoints are then registered automatically.

### Control-plane vs execution workspace

`AgentProtocolTaskStore` persists protocol task metadata (`TaskRecord` for submit / resume /
snapshot) through a dedicated `ProtocolTaskRepository`. By default that repository is rooted at
`agentscope.agent-protocol.task-store-path` (`${user.dir}/.agentscope/agent-protocol`), under the
synthetic bucket `agents/_agentscope_protocol/tasks/`.

This path is **independent** of each `HarnessAgent`'s own `WorkspaceManager` (MEMORY, sessions,
skills). Multi-agent factories may give each agent a different `.workspace(...)`; protocol
`task_id` lookup always goes through the control-plane repository.

You may supply your own `ProtocolTaskRepository` bean to override the default. Construct
`AgentProtocolTaskStore` with a `ProtocolTaskRepository` only — do not pass an execution agent's
`WorkspaceManager`.

### Hand-wired beans and `enabled`

With `enabled=true` every auto-configured component carries `@ConditionalOnMissingBean`: declare your
own and the framework steps aside. Replacing one collaborator therefore does not mean copying the
whole bean graph:

```java
@Configuration
class ProtocolConfig {

    // Only the repository changes; store, endpoints and sweeper stay auto-configured.
    @Bean
    ProtocolTaskRepository protocolTaskRepository(BaseStore protocolStore) {
        return new BaseStoreProtocolTaskRepository(protocolStore);
    }
}
```

`BaseStoreProtocolTaskRepository` is the framework's shared-store implementation. Prefer declaring a
`ProtocolStores` bean (`ProtocolStores.on(protocolStore)`) instead, which switches the task records,
submission metadata and session registry to shared storage together — declaring the repository alone
leaves the other two process-local. See [Wiring the three state collaborators](#wiring-the-three-state-collaborators-to-one-shared-store).
A deployment can also supply its own `ProtocolTaskRepository`, for example a JDBC-backed one; the
framework does not ship a `DataSource`-based implementation.

The same holds for `AgentProtocolTaskStore` and `AgentProtocolController`: a hand-declared instance
replaces the framework's instead of producing a second one (two controllers would map the same
paths and fail at startup). `AgentProtocolSweeper` follows the rule too, and always binds to the
single `AgentProtocolTaskStore` in the context — including a hand-wired one, so that store needs no
extra sweeper declaration.

The reverse matters just as much: with `enabled=false` the **entire auto-configuration is skipped**,
not just the endpoints. No default component exists, so the application has to wire all of them; if
it wants the timer, it declares `new AgentProtocolSweeper(store, properties)` itself.

## Concurrent execution

This adapter uses a Spring-managed `HarnessAgent` Bean whose lifetime covers protocol execution and recovery, ending at application shutdown. Each task supplies its identity through `RuntimeContext`. For ordinary web handlers, use a shared Builder and a new Agent per request; see [Instance lifecycle](/dev/en/docs/building-blocks/agent#instance-lifecycle). Do not close the adapter-owned Agent when task submission returns:

```java
@Bean
public HarnessAgent harnessAgent() {
    return HarnessAgent.builder()
            .name("protocol-agent")
            .model("dashscope:qwen-plus")
            .build();
}
```

Different sessions run in parallel. A session admits one running turn: a submission that targets a
session with a live turn is rejected with HTTP 409 and the body reports the busy `session_id`, so the
caller waits for that turn instead of starting a second writer.

## Agent selection (`AgentFactory`)

Which agent runs a task is decided by an `AgentFactory` bean. Without one, the default factory returns the single `HarnessAgent` bean for every task.

Define your own bean to route by `agent_id`, tenant, or any custom submission-context key:

```java
@Bean
AgentFactory agentFactory(Map<String, HarnessAgent> agentsByName) {
    return request -> {
        String tenant = request.contextString("tenant");
        log.info("task {} agent_id={} tenant={} resume={}",
                request.taskId(), request.agentId(), tenant, request.resume());
        return agentsByName.getOrDefault(request.agentId(), agentsByName.get("default"));
    };
}
```

`AgentRequest` fields:

| Field | Notes |
| --- | --- |
| `taskId()` | Task identifier for this turn; the conversation is `sessionId()` |
| `agentId()` | Requested `agent_id` from the submission |
| `input()` | User input; empty on a resume run |
| `userId()` / `parentSessionId()` | Parsed from `context.user_id` / `context.parent_session_id` |
| `sessionId()` | Session the run executes in: `context.session_id` when supplied, otherwise `taskId()` |
| `resume()` | `true` when re-running a task that was awaiting tool confirmation |
| `context()` | The submission `context` map exactly as received, including custom keys; `contextValue(key)` / `contextString(key)` are convenience accessors |
| `attributes()` | Just the `context.attributes` map; `attributeString(key)` is a convenience accessor |

The factory is invoked once per run — on submit and again on every `/resume` — with the original submission context, so routing decisions stay stable across HITL pauses.

Return a distinct instance per call (for example a prototype-scoped bean) when tasks run concurrently. Returning `null` fails the task with an error status.

## Context attributes

Callers pass their own data in `context.attributes`, nested so it never mixes with the protocol's own context fields. Besides being visible to the `AgentFactory`, attributes reach the running agent through its `RuntimeContext`.

They arrive as **one map under a single namespaced key**, `AgentProtocolConstants.RUNTIME_CONTEXT_ATTRIBUTES_KEY` (`agentprotocol.context.attributes`):

```java
Map<String, Object> attributes = ctx.get(AgentProtocolConstants.RUNTIME_CONTEXT_ATTRIBUTES_KEY);
String tenant = attributes != null ? (String) attributes.get("tenant") : null;
```

Attributes are namespaced rather than written as top-level keys because the framework itself reads a few plain runtime-context keys — `agentId` drives async tool wakeup routing, `outboundAddress` carries the gateway reply address. A caller naming an attribute after one of those would otherwise change how the agent behaves. Attributes are never rendered into the system prompt, so they do not affect what the model sees.

### Promoting attributes to their own keys

Register `RuntimeContextCustomizer` beans when a tool expects a plain key such as `ctx.get("tenant")`, or to turn attributes into typed values. `RuntimeContextCustomizer.flatten` copies an explicit allow-list, silently skipping framework-reserved names:

```java
@Bean
RuntimeContextCustomizer promoteTenantKeys() {
    return RuntimeContextCustomizer.flatten("tenant", "ticket_id");
}

@Bean
RuntimeContextCustomizer tenantContext(TenantService tenants) {
    return (request, builder) -> {
        String tenant = request.attributeString("tenant");
        if (tenant != null) {
            builder.put(TenantInfo.class, tenants.load(tenant));
        }
    };
}
```

Every customizer bean is applied to every run, in `@Order`, after the namespaced injection — a later customizer overrides an earlier one. Hand-written customizers are trusted and may write any key, including reserved ones.

### Sending attributes from a parent agent

A parent agent delegating to a remote subagent supplies attributes in two ways, merged with the per-call ones winning:

```java
// Static, per subagent
SubagentDeclaration.builder()
        .name("researcher")
        .description("Remote researcher")
        .url("http://remote:8080")
        .remoteContextAttributes(Map.of("region", "cn"))
        .build();

// Per call, on the parent's RuntimeContext
RuntimeContext.builder()
        .sessionId("sess-1")
        .put(AgentSpawnTool.CTX_REMOTE_CONTEXT_ATTRIBUTES, Map.of("tenant", "acme"))
        .build();
```

Values must be JSON-serializable.

## Endpoints

### Submit a task

`POST /tasks`

```json
{
  "task_id": "task_123",
  "agent_id": "researcher",
  "input": "Summarize the latest release notes",
  "context": {
    "user_id": "u-1",
    "parent_session_id": "sess-parent",
    "stream": true,
    "detail": "full",
    "deny_rules": [
      {
        "tool_name": "bash",
        "behavior": "DENY",
        "source": "parent"
      }
    ],
    "attributes": {
      "tenant": "acme",
      "ticket_id": "INC-1001"
    }
  }
}
```

Optional `context` fields:

| Field | Notes |
| --- | --- |
| `user_id` | Forwarded into the remote agent's `RuntimeContext` |
| `parent_session_id` | Parent session identity (for tracing / correlation) |
| `parent_agent_id` | Submitting agent's id — the caller's journal namespace (`name` when the agent has one, otherwise its `agentId`; an explicitly configured `journalAgentId` wins over both), so an agent configured by name reports that name; recorded on the task record when `agentscope.agent-protocol.use-caller-parent-identity` is enabled |
| `session_id` | Conversation this submission runs in. Repeat the same value for every follow-up turn — see [Continue an existing session](#continue-an-existing-session) |
| `stream` | Whether the caller intends to consume SSE events |
| `detail` | `status` (default), `full` or `verbose` — see [Stream detail levels](#stream-detail-levels) |
| `deny_rules` | Parent DENY permission rules. The protocol run adds them to the target session's permission context before the first model/tool step; malformed rules return HTTP 400 |
| `attributes` | Caller-defined key/values for routing and for the run's `RuntimeContext`; see [Context attributes](#context-attributes) |

Response on success: `{ "task_id", "status": "accepted" }`. `accepted` only claims the submission was taken: the task may already be running (a repeated id does not restart it), so read the real status from `GET /tasks/{taskId}` or the event stream.

### Continue an existing session

A submission runs in `context.session_id` when the caller supplies one, so a caller can choose between
an isolated task and a further turn of the same conversation:

| Goal | Submission | Agent session |
| --- | --- | --- |
| Dispatch an unrelated task | new `task_id`, no `session_id` | new session, named after the new `task_id` |
| Continue a conversation | new `task_id` + the same `"session_id": "sub-7f3a"` | `sub-7f3a` |

```json
{
  "task_id": "task_456",
  "agent_id": "researcher",
  "input": "Now expand the security section",
  "context": {
    "session_id": "sub-7f3a"
  }
}
```

The new task keeps its own record, result and event stream — `/tasks/task_456` reports only this
turn's reply — while the remote agent loads the stored conversation and treats `input` as the next
user turn. The session is named by the caller and never derived from a task, so continuing does not
require remembering a previous task id.

Four rules apply:

- **First use registers the owner pair.** The server records `(user_id, agent_id)` on first use and
  verifies it afterwards; naming an existing session with a different `user_id` or `agent_id` is
  rejected with HTTP 400 instead of silently opening an empty conversation elsewhere. A `user_id` is
  therefore fixed once registered. This pair is the only ownership check; `created_by` (the
  submitting agent id) is stored for diagnostics and is not a security boundary. In a multi-tenant
  deployment, `user_id` must come from a trusted authentication context at the ingress layer — the
  registry trusts the value it receives.
- **One running turn per session.** A submission for a session with a live turn is rejected with
  HTTP 409 and the body carries `session_id`. The guard is per session because two task ids can share
  one.
- **The task id stays per turn.** Reusing a `task_id` reuses its record, so ids must be unique per
  submission. A repeat that names a `task_id` still paused for confirmation is rejected with
  `409 awaiting_confirm` (`pending_task_id` names the paused turn itself) instead of overwriting its
  record, which would drop the confirmations it is waiting for. A repeat that names a `task_id` whose
  record is terminal is rejected with `409 task_finished`; neither case can be retried into success.
- **Reachability.** The session is stored through the configured state store, so a continuation can
  be served by another instance only when that store — and the session registry — are shared.

**The session identity has one source: the submission.** The runtime context carries a field of the
same name, but that is execution-phase state, not the way to select a conversation. The framework
writes the session id again after every context customizer has run, so a customizer cannot change it:
ownership was registered and the round lease was taken on `context.session_id` at submission time,
and changing it later would point the lock at one session while the run writes another.

Do not do this:

```java
// Wrong: submit without session_id, then try to change it at run time
store.submit(taskId, agentId, input, Map.of());                 // session = taskId
RuntimeContextCustomizer c =
        (request, builder) -> builder.sessionId("sub-7f3a");    // ignored
```

The run does not land in `sub-7f3a`; it lands in the session named after the task id. The write is
overwritten with no log line. To continue a conversation, name it in the submission:
`Map.of("session_id", "sub-7f3a")`.

Without `session_id` the session is the submitted `task_id`, which keeps every submission isolated.

From the harness side, `agent_spawn` generates the child session once and stores it on the child
entry, so `agent_send` with that child's `agent_key` or `label` repeats the same `session_id` whether
the child runs locally or remotely. `agent_send` has no `task_id` route: subagents are only created by
`agent_spawn`.

### Poll / wait / cancel

| Method | Path | Notes |
| --- | --- | --- |
| `GET` | `/tasks/{taskId}` | Snapshot (`task_id`, `session_id`, `status`, result, error, `pending_confirms`) |
| `GET` | `/tasks/{taskId}/wait?timeout_seconds=7200` | Block until terminal (or `awaiting_confirm`) |
| `POST` | `/tasks/{taskId}/cancel` | Request cancellation |

While the remote agent waits for tool confirmation, the snapshot reports `status: awaiting_confirm` together with `confirm_expires_at`, while the stored `TaskStatus` remains `RUNNING` so parent barriers keep waiting.

**A paused turn owns its session.** The confirm decisions were produced against the state it paused in, so letting a new turn advance that state first would apply them to a conversation that moved on. A submission naming the same `session_id` therefore returns `409`:

```json
{
  "error": "session conv-1 has a turn awaiting confirmation (task t-1); resume or cancel it before submitting again",
  "status": "awaiting_confirm",
  "session_id": "conv-1",
  "pending_task_id": "t-1",
  "confirm_expires_at": "2026-11-20T18:00:00Z"
}
```

Resume or cancel that task to free the session; both paths release it. Other sessions are unaffected.

A `409` carries a `status` that distinguishes three conflicts, and they need different actions:

| `status` | Meaning | Fields | What the caller must do |
| --- | --- | --- | --- |
| `awaiting_confirm` | The previous turn is paused for a tool-confirmation decision and will not finish on its own | `session_id`, `pending_task_id`, `confirm_expires_at` | `/resume` that task with decisions, or `/cancel` it. Waiting with `task_output` does not help. |
| `session_busy` | The previous turn is still running | `session_id` | Wait for that turn with `task_output` / `wait_async_results`, then submit again. |
| `task_finished` | The submitted `task_id` already reached a terminal state | `task_id` | Nothing can revive a spent id: submit under a new `task_id`. |

A `409` without a `status` (for example from an older server, or a generic task conflict) is treated as a busy session. From the harness side, `agent_send` reports these as `status: awaiting_confirm`, `status: still_running` and `status: task_finished` respectively; none echoes the child session in the result text.

A pause is written before the run hands its leases back, so a new submission always gets exactly one
answer: `session_busy` while the lease is still held, `awaiting_confirm` once it is released.
Accordingly, a `/resume` that arrives while the previous run is still unwinding waits for it briefly
(at most `resume-lease-wait-ms`, two seconds by default) instead of failing.

**The wait is bounded.** A turn still paused after `confirm-timeout-ms` (one day by default, configurable to any length — no upper bound is applied, only values below one second are raised to one second) is settled as `FAILED` with `confirm_timeout: no /resume within <n> ms`, its event stream is closed and the session is released. Settlement happens on the next snapshot, wait or submission — no background task is involved. The same read-side repair settles a task left `running` or `pending` by an instance that died with no live lease. Consequently a task nobody queries stays non-terminal until it is read; if a deployment requires every task to converge on its own, enable the convergence timer `sweep-interval-ms`, which enumerates non-terminal records in batches and settles them with the same repair — it never deletes.

### Stream events (SSE)

`GET /tasks/{taskId}/events`

Server-Sent Events of agent progress. Requires `agentscope.agent-protocol.streaming-enabled=true` (default).

Reconnect / resume:

- Query param `from_seq` — start after this sequence number
- Header `Last-Event-ID` — used when `from_seq` is omitted (same meaning)

Each SSE message uses the event seq as `id`, the remote event type as `event`, and a JSON body as `data`.

#### Stream detail levels

`context.detail` on submission decides how much of the run reaches subscribers. Each level is a superset of the previous one:

| `detail` | Event types on the stream |
|----------|---------------------------|
| `status` (default) | `RUN_STARTED`, `RUN_FINISHED`, `RUN_ERROR`, `TOOL_CALL_START`, `TOOL_CALL_END`, `TOOL_RESULT`, `REQUIRE_CONFIRM`, `STATUS` |
| `full` | plus `TEXT_DELTA`, `THINKING_DELTA` |
| `verbose` | plus `AGENT_EVENT` — every remaining agent event, including block boundaries, tool argument and tool output deltas, model calls with token usage, agent results and custom events |

Only `verbose` reproduces the agent's own event stream in full. An unrecognized value is treated as `status`.

Every event body also carries two fields beyond its type-specific ones:

| Field | Meaning |
|-------|---------|
| `eventType` | Name of the source `AgentEventType`, e.g. `MODEL_CALL_END`. Lets a client filter or log without parsing `payload` |
| `payload` | The source `AgentEvent` serialized in full. Restores the original event with its id, timestamp and metadata intact, and is the only representation of an `AGENT_EVENT` |

Both are additive: a client that ignores them keeps reading the flat fields (`text`, `toolCallId`, `status`, …) exactly as before, and one that predates `AGENT_EVENT` simply skips those messages.

### Resume after HITL

`POST /tasks/{taskId}/resume`

```json
{
  "decisions": [
    { "toolCallId": "call-1", "approved": true },
    { "toolCallId": "call-2", "approved": false, "reason": "not allowed in production" }
  ]
}
```

`tool_call_id` is also accepted as an alias for `toolCallId`. Requires `agentscope.agent-protocol.hitl-enabled=true` (default). On success returns `{ "task_id", "status": "running" }`.

How remote HITL interacts with a calling parent harness is documented under [Remote authorization](/dev/en/docs/harness/subagent#remote-authorization).

## Configuration

| Property | Type | Default | Notes |
| --- | --- | --- | --- |
| `agentscope.agent-protocol.enabled` | boolean | `false` | Whether to enable the module: register the `/tasks` REST endpoints and wire the default components (repository, leases, session table, task store, sweeper) |
| `agentscope.agent-protocol.streaming-enabled` | boolean | `true` | Expose SSE `GET /tasks/{id}/events` |
| `agentscope.agent-protocol.hitl-enabled` | boolean | `true` | Pause tasks for tool confirmation and accept `/resume` |
| `agentscope.agent-protocol.confirm-timeout-ms` | long | `86400000` | How long a confirmation pause may last, one day by default; any value is accepted (no upper bound, one-second floor); an expired turn is settled as failed and releases its session |
| `agentscope.agent-protocol.sse-replay-buffer-size` | int | `256` | Per-task replay buffer for late SSE subscribers; floored at 16 |
| `agentscope.agent-protocol.sse-timeout-ms` | long | `10800000` | Max SSE subscription duration (ms) |
| `agentscope.agent-protocol.task-store-path` | String | `${user.dir}/.agentscope/agent-protocol` | Control-plane directory for task records, independent of any execution workspace |
| `agentscope.agent-protocol.run-lease-ttl-ms` | long | `60000` | Run lease TTL, floored at 1 second; an expired lease without an owner settles the task as failed |
| `agentscope.agent-protocol.run-heartbeat-interval-ms` | long | `20000` | Lease renewal period, clamped to at most half the TTL and floored at 250 ms |
| `agentscope.agent-protocol.cancel-check-interval-ms` | long | `500` | How often a running task checks for a cancellation intent; raise it when the registry is shared (one read per interval per running task). A value `≤ 0` **disables the timed poll** but keeps the event-boundary fast path, which can reach a run on another instance |
| `agentscope.agent-protocol.run-timeout-ms` | long | `7200000` | Hard limit for one model/tool run; `0` disables the framework's run watch-dog. Distinct from the run lease, which controls takeover by another instance |
| `agentscope.agent-protocol.resume-lease-wait-ms` | long | `2000` | How long `/resume` waits for a paused run to hand its leases back; clamped to 100–30000 ms. Raise it when a shared registry makes the handback slower |
| `agentscope.agent-protocol.sweep-interval-ms` | long | `0` | Optional convergence timer; `0` disables it. When set, it enumerates non-terminal records in batches and settles them with the same repair a read performs. It never deletes |
| `agentscope.agent-protocol.use-caller-parent-identity` | boolean | `false` | Record the caller's `parent_agent_id` / `parent_session_id` instead of the control-plane namespace |

Example:

```yaml
agentscope:
  agent-protocol:
    enabled: true
    streaming-enabled: true
    hitl-enabled: true
    sse-replay-buffer-size: 256
    sse-timeout-ms: 10800000
    run-lease-ttl-ms: 60000
    run-heartbeat-interval-ms: 20000
    confirm-timeout-ms: 86400000
    cancel-check-interval-ms: 500
    run-timeout-ms: 7200000
    resume-lease-wait-ms: 2000
    use-caller-parent-identity: false
```

> `enabled` switches the whole module on, not just the endpoints. When `false`, no bean is
> registered and the application wires everything itself. When `true`, endpoints and default
> components are registered, but each one yields to a same-typed bean the application declares, so
> there are never two.

## Migrating from 2.0.x

Four changes are observable when upgrading from a 2.0.x release. Everything else is additive.

**`ProtocolTaskRepository` remains source-compatible.** A repository written against the published
`save` / `find` interface still compiles and works in a single process. The task state machine now
uses `AtomicProtocolTaskRepository` for transitions: a local legacy repository is adapted with a
JVM-local serialization lock, while a repository that reports `isDistributed() == true` must
implement the atomic interface because one process cannot lock another. `save` remains for
whole-record replacement (bootstrap, migration, tests) and is not a state transition:

| Method | Meaning | Returns |
| --- | --- | --- |
| `create(record)` | **inserts only when the id is free**; an existing record is left untouched | whether it inserted |
| `update(taskId, step)` | atomically rewrites **an existing record**; `step` receives the stored record and returns `Optional.empty()` to mean "write nothing" | the record stored afterwards, empty when there is no such task |

```java
public final class JdbcProtocolTaskRepository implements AtomicProtocolTaskRepository {
    @Override
    public boolean create(TaskRecord record) {
        return dao.insertIfAbsent(record);           // a unique-key clash answers false
    }

    @Override
    public Optional<TaskRecord> update(
            String taskId, Function<TaskRecord, Optional<TaskRecord>> step) {
        for (int attempt = 0; attempt < RETRIES; attempt++) {
            Optional<Row> row = dao.findRow(taskId); // Row = record + version
            if (row.isEmpty()) {
                return Optional.empty();             // absent: creation is create's job
            }
            Optional<TaskRecord> next = step.apply(row.get().record());
            if (next.isEmpty()) {
                return Optional.of(row.get().record()); // declined: version is not burned
            }
            if (dao.updateIfVersion(next.get(), row.get().version())) {
                return next;
            }
        }
        throw new IllegalStateException("task " + taskId + " keeps losing the version race");
    }
}
```

Only a loop that re-reads and re-applies `step` on a version conflict satisfies the contract; a single
read-modify-write can lose a concurrent transition without reporting anything.

**The `submit` response reports `accepted` instead of `pending`.** Earlier versions answered `pending` even
when the task had already started; the field now only claims the submission was taken, instead of naming a
state the server has not observed. A client that asserted the old value has to follow.

**A second submission for the same `session_id` now returns 409.** Earlier releases did not reject
it. The three `status` values and the action each needs are listed under poll / wait / cancel.

**HITL pauses expire.** A turn paused longer than `confirm-timeout-ms` (one day by default) is settled
as `FAILED`. Raise the value if a deployment parks confirmations for longer.

**A deployment running `enabled=false` with a hand-wired graph can fold back into auto-configuration.**
Switching the module off and constructing the store and controller by hand was the only way to keep a
custom repository, because auto-configuration used to register its own unconditionally. Now every
default component yields to a same-typed bean the application declares: turn `enabled` on, keep only
what actually needs customizing (usually `ProtocolTaskRepository`), and delete the hand-written
`AgentProtocolTaskStore` and `AgentProtocolController` — there will not be two of either, and the
sweeper becomes available. Without a `ProtocolStores` bean the auto-configured leases, submission
metadata and session table stay process-local, which is what the five-argument constructor did too.

## Distributed deployment

> **Nothing expires on its own.** Task records, submission metadata, session ownership and run leases
> accumulate for the lifetime of the deployment; only terminal writes clear the submission metadata.
> Deleting is a deployment decision — the "Archival and retention" section lists the entry points.
>
> Convergence is a different matter: the **read-side repair** settles a record the moment anyone reads
> it (a `running` row left by a dead instance, a pause nobody answered). Records nobody reads are
> handled by an optional timer, `agentscope.agent-protocol.sweep-interval-ms` (default `0`, disabled);
> it settles and never deletes.

Submission, `/resume`, `/cancel` and the `/wait` poll may reach different instances. The
collaborators below default to in-process implementations:

| Collaborator | State it owns | Writers inside one process |
| --- | --- | --- |
| `ProtocolTaskRepository` | Task records and their state transitions | `submit` / `resume` / `cancel` HTTP threads, one run thread per task, the read-side repair |
| `ProtocolTaskRunRegistry` | Run leases and cancel intents | `submit` / `resume` HTTP threads, the lease heartbeat, the cancel watcher |
| `ProtocolTaskContextStore` | Submission metadata re-read by `/resume` | `submit`, plus terminal cleanup |
| `ProtocolSessionRegistry` | Session ownership and the current-turn pointer | `submit` / `resume` HTTP threads |
| `AgentProtocolEventBus` | Events and their per-task sequence | the run thread, and `/cancel` |

**None of these rows depends on how many processes exist.** The concurrency is already present in a
single process, which is why every implementation must tolerate those writers whether or not its
state is shared — and why atomic transitions live in `AtomicProtocolTaskRepository`: a `find` +
`save` pair drops one of two concurrent transitions even with one process and one instance.

The three shareable state collaborators — task records, submission metadata and session ownership —
are replaced with shared ones when other instances have to read the same state. Run leases are
handled separately: they need expiry, which `BaseStore` cannot provide, so a multi-instance
deployment supplies its own registry (see the wiring section). `AgentProtocolEventBus` is separate
because it carries events rather than state; a process-local bus leaves subscribers on other
instances blind to a task, but it does not corrupt anything.

### Implementing a collaborator

The framework cannot verify an implementation, so these are the contracts to meet, by interface:

- **`AtomicProtocolTaskRepository`** — `create` must settle "is the id free" in one atomic step (a
  unique index, `INSERT … ON CONFLICT DO NOTHING`, `putIfVersion(..., 0)`), never a `find` followed
  by a write; `update` must apply the whole read-modify-write atomically. Base either on
  compare-and-set, a database transaction, or a JVM-wide lock; `step` may run more than once when a
  compare-and-set loses a race, so it must be deterministic and side-effect free. Under a
  single process, two store instances in one JVM already write the same key, so a lock held as an
  instance field is not enough.
- **`ProtocolTaskRunRegistry`** — `tryAcquire` must be atomic across every writer, and `renew` must
  answer `false` for a lease this registry no longer holds instead of extending it best-effort.
  `bindCancelHandler` is process-local by definition: an implementation that only invokes the local
  handler, without recording the intent in shared state, cancels nothing when the run lives
  elsewhere.
- **`ProtocolTaskContextStore`** — one writer per task (`submit`), so `save` / `find` / `clear` need
  thread safety but not a read-modify-write. The entry must outlive the task's pause; expiring it
  independently downgrades a later `/resume` silently.
- **`ProtocolSessionRegistry`** — `registerOrVerify` is a check-then-act and must be atomic: two
  callers registering the same session id concurrently must not both succeed, or the ownership
  record no longer proves anything.
- **`AgentProtocolEventBus`** — `publish` must assign a per-task sequence atomically (concurrent
  publishers are the run thread and `/cancel`), `complete` must be observable by every subscriber,
  and a shared bus must keep the replay buffer and the sequence in shared storage, not in each
  instance.

A shared `AgentProtocolEventBus` covers event visibility when other instances have to stream a task.
The framework ships only the process-local `AgentProtocolTaskEventBus`, so a multi-instance
deployment supplies one over its own transport — for example Redis pub/sub with a replay buffer,
which must preserve the `publish` / `subscribe(taskId, fromSeq)` / `complete` contract:

```java
public final class RedisEventBus implements AgentProtocolEventBus {
    @Override
    public boolean isDistributed() {
        return true;   // report where the state lives; it is diagnostic, not a switch
    }
    // publish: XADD stream + PUBLISH channel
    // subscribe: replay from fromSeq, then follow the channel
    // complete: close the stream so subscribers see the terminal event
}
```

Three properties make a bus correct across instances, and a port of the process-local class gets
none of them for free. Each is stated on the interface method:

| Property | Failure when missed |
| --- | --- |
| `publish` assigns a per-task sequence that is unique **across instances** | two instances each start at 1; a subscriber using `fromSeq` then skips live events or replays unrelated ones |
| `subscribe` replays from **shared** storage | a local buffer behind a shared transport loses every event published by another instance |
| `complete` is observable on **every** instance | a subscriber attached elsewhere waits forever for an end that already happened |

Mixing shared and process-local collaborators is **reported, not rejected**. At startup the store
logs both sides of the split and the consequence of running more than one process with it — shared
task records next to process-local leases let two instances start the same task, and a process-local
event bus hides events from the other instance. That is a diagnostic rather than a gate because the
framework has no way to count instances: rejecting the mix would refuse a valid single-process
deployment, and accepting it silently would hide the consequence from a real cluster.

### Wiring the three state collaborators to one shared store

With a `BaseStore` implementation that supports atomic compare-and-set (Redis, JDBC, MySQL,
PostgreSQL, MongoDB) a single bean switches the three state collaborators above:

```java
@Bean
ProtocolStores protocolStores(BaseStore protocolStore) {
    return ProtocolStores.on(protocolStore);
}
```

The factory exists so those collaborators agree by construction: they come from one store in one
call, which is the only combination the framework can guarantee without knowing the deployment.

**Run leases are not part of it.** A lease has to expire, and `BaseStore` has no TTL, so a
BaseStore-backed lease table would keep one row per task id forever — the wrong default for the one
collaborator whose natural end state is "gone". A multi-instance deployment supplies its own
`ProtocolTaskRunRegistry`: Redis `SET task:{id} <ownerId:leaseId> NX PX <ttl>` with
compare-and-extend for `renew` and compare-and-delete for `release`, a separate cancel-intent key
whose TTL is at least the lease TTL, or etcd leases. `on(store)` still refuses a store without
compare-and-set: the three collaborators it does wire are already written by several threads of one
process.

There is exactly one way to replace a lease registry or an event bus: **declare a bean of that type**,
and auto-configuration yields to it. `ProtocolStores` deliberately offers no `withRunRegistry` /
`withEventBus` second entry point — with two configuration sites for one component, which one wins
depends on bean processing order and nothing reports the loser. A multi-instance deployment therefore
declares three beans: `ProtocolStores` (the three state collaborators), `ProtocolTaskRunRegistry`, and
`AgentProtocolEventBus`.

Leases record their holder as an `ownerId` formatted `<host>:<pid>:<random>` and derived by the
implementation — instance identity is not a deployment decision, and it must differ per instance. It
is diagnostic only (ownership is decided by the per-acquisition `leaseId`), but a lease read from a
shared store then names the machine holding it.

Cancellation is a written intent plus polling, not a broadcast: any instance that receives `/cancel`
writes the intent into the current lease record, and the owning instance reads it every
`cancel-check-interval-ms`. With a shared store that is one read per interval per running task —
500ms by default means 2 QPS per running task; raise it (for example to 2–5 seconds) when running
many concurrent tasks across instances.

The poll exists because an agent parked in a single long tool call emits no event: an event-driven
check would not read the intent until that call returned, which can be minutes. The bound a caller
can rely on is therefore `cancel-check-interval-ms` plus one registry read; it does not depend on how
busy the agent is. Within one instance there is a faster path — `/cancel` interrupts the run thread
directly — but that path cannot reach a run on another instance.

Capacity of the two background pools, both of which are fixed at two threads:

| Pool | Per tick | Concurrency the default supports |
| --- | --- | --- |
| Lease heartbeat (`run-heartbeat-interval-ms`, 20s) | `renew` per lease, one round trip | `tasks × p99(renew) ≪ TTL/2` — hundreds of tasks are comfortable on Redis, a slow JDBC store is not |
| Cancel poll (`cancel-check-interval-ms`, 500ms) | one `isCancelled` per run | `tasks × p99(read) ≤ 2 × interval`; at 10ms per read and 500ms that is roughly 100 concurrent tasks |

A renewal that queues past the TTL costs a live run its ownership, so treat the heartbeat line as the
harder constraint and size `run-lease-ttl-ms` against measured `renew` latency rather than the default.

Each collaborator keeps its own namespace under `agent-protocol`:

| Data | Namespace | Provided by |
| --- | --- | --- |
| Task records | `agent-protocol/task-records` | framework (`BaseStoreProtocolTaskRepository`) |
| Run leases and cancel intents | `agent-protocol/task-run-registry-leases` | your own shared registry — the framework ships only the process-local `InMemoryProtocolTaskRunRegistry` |
| Submission metadata | `agent-protocol/task-context-store` | framework (`BaseStoreProtocolTaskContextStore`) |
| Session ownership | `agent-protocol/session-registry` | framework (`BaseStoreProtocolSessionRegistry`) |
| Session's current turn | `agent-protocol/session-current` | framework (`BaseStoreProtocolSessionRegistry`) |

The namespace above is the convention used by the framework's shared implementations and by the
shared registry in the module's test sources; your own registry may use another layout.

For a shared registry, encode a lease with `state=active|released`: release writes a released
tombstone with compare-and-set instead of checking and then deleting, so a version change makes a
stale release fail if another instance took over. The framework's built-in
`InMemoryProtocolTaskRunRegistry` does not use this encoding — it keeps the lease and a
`cancelRequested` flag in memory and removes the entry on release.

Task records use the same compare-and-set primitive for submit, pause, resume, cancel and completion.
The first terminal transition wins; a late completion or failure cannot overwrite an existing
cancelled or completed record.

Three prerequisites:

- **Keep instance clocks in sync.** `ProtocolTaskLease.expiresAt` is an `Instant` produced by the
  acquiring instance's `Clock.systemUTC()`; a shared registry typically persists it as absolute
  epoch millis, and every instance compares it against its own clock. The shared store only holds
  the number — it does not decide expiry and has no TTL or server-time primitive of its own in
  `BaseStore`. A fast instance can therefore consider a slow
  instance's lease expired and take it over. Keep clock skew well below half the lease TTL (30s by
  default: `run-lease-ttl-ms=60000`, which leaves three renewal attempts at the 20s heartbeat);
  NTP is sufficient for typical drift.
- **Pass the protocol control plane's own store instance.** An implementation that partitions by
  agent includes the agent identifier in its unique key, so reusing an execution agent's instance
  files control-plane state under that agent; construct one with a dedicated identity (for example
  `_agentscope_protocol`).
- **The store must support atomic compare-and-set.** `ProtocolStores.on(store)` checks
  `BaseStore.supportsAtomicJournalStorage()` and fails fast with an `IllegalStateException` when it
  is `false`. Object-storage implementations (OSS, COS) cannot fence the concurrent writers of one
  process — their `putIfVersion` is a read-then-write sequence — so wiring them would let two threads
  overwrite a terminal transition or both register the same session. Use Redis, JDBC, MySQL,
  PostgreSQL or MongoDB. A single-process deployment does not need this bean at all: without it the
  auto-configuration supplies process-local in-memory collaborators.

If the collaborators disagree about whether their state is shared, the task store logs the split at
startup together with the consequence for a multi-instance deployment. It does not reject the mix:
nothing at runtime can count instances, so refusing would break a valid single-process deployment,
and staying silent would hide the problem until a second instance is added.

### Archival and retention

Nothing is expired on its own. The framework has no retention policy to impose — instance count,
retention window and compliance requirements are deployment knowledge — so it exposes the entry
points and leaves the schedule to the application:

| Collaborator | Entry point | What it removes |
| --- | --- | --- |
| `ProtocolTaskRepository` | `delete(taskId)` | the task record |
| `ProtocolTaskContextStore` | `clear(taskId)` | submission metadata (already called on every terminal write) |
| `ProtocolSessionRegistry` | `clearCurrentTurn(sessionId)` | only the current-turn pointer |
| `ProtocolSessionRegistry` | `delete(sessionId)` | ownership record and pointer |
| `ProtocolTaskRunRegistry` | `delete(taskId)` | the lease entry and its cancel intent |
| `AgentProtocolEventBus` | `complete(taskId)` | the event stream (already called on terminal tasks) |

Two semantics to accept before calling them from a sweeper:

- **`SessionRegistry.delete` releases the id.** Afterwards the next submission naming it registers as
  new, so a different `user_id` can take it. `clearCurrentTurn` does not have that effect: ownership
  stays, only the pointer goes, and an empty pointer already means "free".
- **`RunRegistry.delete` must not run against a live task.** Dropping the lease lets another instance
  acquire the task immediately, so two runs would execute. Filter on terminal status first.

The deletion entry points `ProtocolTaskRepository.delete`, `ProtocolTaskRunRegistry.delete` and
`ProtocolSessionRegistry.delete` are `default` methods that throw `UnsupportedOperationException`,
so an implementation that cannot delete opts in explicitly rather than accepting a call that keeps
the data anyway; `ProtocolSessionRegistry.clearCurrentTurn` has a no-op default. `clear` and
`complete` are not `default` — every `ProtocolTaskContextStore` and `AgentProtocolEventBus` must
implement them (the framework calls both on terminal tasks).

## Workspace integration

Each task receives an isolated workspace from `WorkspaceManager`. Once the task finishes, files and logs in the workspace are exposed via standard Agent Protocol endpoints so external clients can fetch artifacts.
