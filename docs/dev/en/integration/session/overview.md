---
title: Overview
zh_link: /dev/zh/integration/session/overview
---

<Note>

**Recommended: use [DistributedStore](/dev/en/integration/distributed/index) for one-line setup** — it covers AgentStateStore, BaseStore, SandboxSnapshotSpec, and SandboxExecutionGuard together. Read on if you only need to configure AgentStateStore individually.

</Note>


`io.agentscope.core.state.AgentStateStore` is the interface AgentScope uses to persist agent state — Memory, Workspace, Plan, and other components are serialized as `State` objects and stored via `AgentStateStore`, enabling restart recovery and cross-node sharing.

State is addressed by `(userId, sessionId)`:

- `sessionId` — required, non-blank, identifies a session.
- `userId` — optional. `null` means anonymous / single-tenant (CLI, tests, etc.).

## AgentStateStore and the Thread journal

This page covers `AgentStateStore`. With journaling enabled, `HarnessAgent` recovers from its
`ThreadJournalStore`; changing only `stateStore` does not move or share journal history. The main
Thread also reads state written by AgentScope 2.0 and mirrors each committed checkpoint back to the
2.0 `agent_state` slot for rollback compatibility. Named Threads use independent state entries.
A file-capable BaseStore does not necessarily provide the journal CAS and fencing contract. See
[Thread journals and recovery](/dev/en/docs/harness/session-log).

## Available Implementations

| Implementation | Module | When to use |
| --- | --- | --- |
| `InMemoryAgentStateStore` | `agentscope-core` | Unit tests |
| `JsonFileAgentStateStore` | `agentscope-core` | Single-node dev (**HarnessAgent default**) |
| `RedisAgentStateStore` | `agentscope-extensions-redis` | [Multi-replica production default](/dev/en/integration/distributed/redis) |
| `JdbcAgentStateStore` | `agentscope-extensions-jdbc` | [Existing database infrastructure](/dev/en/integration/distributed/jdbc) |
| `OssAgentStateStore` | `agentscope-extensions-oss` | [Alibaba Cloud ecosystem](/dev/en/integration/distributed/oss) |

Stores that support incremental appends check the JSON content of existing entries for changes. The first save after an upgrade may rewrite an existing list once. No manual migration is required.

## Standalone Configuration

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model(model)
    .stateStore(stateStore)   // any AgentStateStore implementation
    .build();
```

For detailed usage and code examples, see each store's documentation:

- [Redis](/dev/en/integration/distributed/redis#1-redisagentstatestore)
- [JDBC](/dev/en/integration/distributed/jdbc#1-jdbcagentstatestore)
- [OSS](/dev/en/integration/distributed/oss#1-ossagentstatestore)

## Save progress for one SOP run

Define a standard operating procedure (SOP) once with `Sop`. It fixes the order of the steps and can be reused across runs. In this example, `draft` and `review` are instances of your `SopStepBase` subclasses. Both use the default `SopStepRunState` type.

Create fresh step states in the same order for each run. Save the `SopRunState` under a separate key so that each run's progress stays independent of other runs and the agents' conversations. The run derives its phase from its step states.

```java
import io.agentscope.core.sop.Sop;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopRunState;
import io.agentscope.core.sop.state.SopStepRunState;
import java.util.List;

var report = new Sop("report", List.of(draft, review));
var states = report.steps().stream().map(s -> new SopStepRunState()).toList();
var run = new SopRunState(List.of(), states);
var step = run.steps().get(0);
step.setPhase(SopPhase.AWAITING);
stateStore.save("alice", "session-1", "sop-report-" + run.id(), run);
```

When a step is waiting, `step.getSubmission() == null` means the executor has yet to submit its work. An empty list counts as a submission, so verification can continue without repeating the work.

Inside `SopStepBase.streamEvents`, call `record(state, passed, message, verifier)` once a verdict is available. Approval completes the step and keeps its submission. Rejection clears the submission and returns the step to `PENDING` while preserving the original input and verification history. The default limit is three attempts per step.
