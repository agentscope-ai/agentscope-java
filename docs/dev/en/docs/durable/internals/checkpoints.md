---
title: "Harness context and checkpoints"
description: "See how an adapter rebuilds AgentState from the private Thread journal and when to choose takeover, restore, or fork."
zh_link: /dev/zh/docs/durable/internals/checkpoints
---

A client sees a tool result, then the Agent process exits before the next model call. How does the next instance know what the model said, which call needs that result, and whether it needs to run the tool again?

**Durable tracks how far the task progressed. Harness knows how to continue inference from that point.** The adapter connects the two. This page follows `AgentScopeAdapter.forHarness(...)`. Other frameworks have [different recovery boundaries](/dev/en/docs/durable/index#framework-adapters).

## Journal and checkpoint storage

With `RecordObjectStore`, serialized journal entries and checkpoints larger than 8 KiB share content-defined chunks within each Session. An append or restore publishes chunks and their references in the same transaction. Rollback discards new chunks. Cold replay batches missing chunks across entries on the page, loading one index or data layer per snapshot. Pages exceeding 64 MiB of serialized chunked content are processed in smaller groups. File, S3 and OSS object stores retain their whole-object paths.

New readers can load older records. Older readers cannot load chunked entries. Pause writers and upgrade all readers and writers before resuming writes. To roll back, restore a pre-upgrade backup. When pruning history, retain chunks referenced by any other journal entry or checkpoint.

## What a single invocation leaves behind

`HarnessAgent` maintains an in-memory `AgentState`. Its `context` contains retained messages. Other state includes summaries, the iteration position, permissions, and tool context. Before each request, Harness assembles model input using the current budget, instructions, tools, and available material. The model may see a shorter history or additional material specific to this request.

```mermaid
flowchart TB
    H["HarnessAgent · AgentState"] -->|"Record calls, tools and state"| A["AgentScopeAdapter"]
    A -->|"BackendThreadJournal"| C["One commit"]
    C --> J["Native journal<br/>Snapshots and events"]
    C --> R["Thread and Turn<br/>Position, tools and waits"]
    C --> E["Public events<br/>Messages and interactions"]
    J -->|"Rebuild context"| N["Next instance"]
    R -->|"Select next action"| N
    E -->|"Snapshot and cursor"| UI["Client"]
```

| Record | Contents | Question it answers |
| --- | --- | --- |
| Native journal | Ordered events per Thread, including applied inputs, model replies, tool dispatches, results, and native state snapshots | Which execution facts have been committed? |
| Native checkpoint | A `state/checkpoint` journal event with serialized `stateJson` and, where applicable, an `executionPosition` | What was the last saved Agent state and reasoning position? |
| Durable Thread checkpoint | The adapter records format, journal position, commit identity, and any workspace version. The backend also maintains the binding, digest, and native journal anchor | Which adapter version can read the state, and where is it? |
| Turn execution records | Original input, Runs, Steps, unconsumed signals, tool results, and their application status | Why did the task stop, and what is missing? |
| Session snapshot and events | Client-visible projections of messages, tasks, tools, and interactions | What should a reconnecting client display? |

The Thread checkpoint metadata alone does not contain the conversation. The native journal holds the actual `AgentState`. Use `session.snapshot()` to rebuild the UI. It lacks the private state required to resume inference. A tool's own phase checkpoint and application-defined `ThreadState` serve [separate purposes](/dev/en/docs/durable/internals/tool-recovery).

## How Harness writes to Durable

The application registers a factory for Harness builders. On each invocation the adapter enables native journaling and installs a `ThreadJournalStore` bound to the current Thread. Harness records execution through its own `InvocationRecorder`. The adapter's `BackendThreadJournal` connects these writes to Durable transactions.

For example, when Harness saves a snapshot containing a tool result, the adapter finds the valid result for that `callId` in the context. It submits the journal append, checkpoint position, result application marker, and public events together. **A batch containing only execution events can leave the checkpoint unchanged.** The journal can therefore extend past the latest saved state. See [Atomic commits and leases](/dev/en/docs/durable/internals/commits-and-leases).

A replacement instance needs the same persistent backend and a compatible Agent factory. With this adapter, there is no need to load the same conversation manually from an `AgentStateStore`. Resubmitting messages from `session.history(...)` would treat them as new user input.

## Where the next instance starts reading

1. **Obtain the execution view.** The runtime claims the Turn at the head of the queue. It reads the Thread binding, input, checkpoint, journal branch and upper bound, unconsumed signals, tool records, and phase progress. This view is called a `Frame`. The runtime first checks unresolved external executions.
2. **Read the native journal.** The adapter validates the format, pages through the claimed range, and checks sequence continuity. After a successful Turn with a native anchor, the backend can advance the starting position to just before that state event. The next reader still gets the baseline without replaying the entire conversation.
3. **Rebuild working state.** `JournalProjection` restores `AgentState` and the execution position from the latest baseline and checks recorded tool activity. If an `action/end` exists for a call still pending in context, the projection can supply the missing valid result. Uncertain outcomes require verification.
4. **Supply outstanding input.** The adapter checks `input/applied`, pending interactions, and committed answers so that it does not inject the same request twice. When another Agent invocation is needed, the factory creates a fresh instance for a new Run on the same Thread and Turn.

Suppose a checkpoint contains tool call `C1`. The journal later records its success, and the process exits before the next snapshot. The model can still receive that result. If the journal stops at `tool/dispatch`, only dispatch is known. Follow the [tool recovery rules](/dev/en/docs/durable/internals/tool-recovery) to establish the outcome.

## Why there are several positions

A commit can write several native events, and a journal append can leave the checkpoint unchanged. These three numbers can coexist in a Turn with a tool approval.

| Position | Example | Use |
| --- | --- | --- |
| `CheckpointMetadata.position()` | `7` | The seventh historical checkpoint in this Thread. Pass this value to explicit `restore` and `fork` operations |
| `journalAnchor` | `52` | The native `state/checkpoint` is journal event 52. Include that event when reading the baseline |
| `journalPosition` | `55` | The journal range associated with this checkpoint ends at event 55, three events past the baseline |

A new instance uses the anchor to locate saved state, then processes subsequent facts. A reconnecting client uses a [Session event cursor](/dev/en/docs/durable/features/session-events). These positions advance independently. A Run number, Turn revision, or SSE cursor cannot substitute for a checkpoint position.

## How context compaction affects recovery

[Context compaction](/dev/en/docs/durable/features/context-compaction) changes the material available to future inference. Summaries and retained messages saved in native state are restored together. Material trimmed only while assembling one request is selected again under the next request's budget. Compaction leaves committed tool calls and public Session history intact.

When the context stores a reference to a large result, the next instance must be able to open that object or workspace. Restoring a path cannot recover a deleted file.

## Choosing a historical position

Automatic takeover continues the original Turn. Select a historical checkpoint explicitly when you want to return to an earlier conversation state or explore an alternative.

| Operation | API | Conditions and effects |
| --- | --- | --- |
| Find positions | `thread.checkpointHistory(after, limit)` | Lists metadata, settlement and eligibility on the serving host in position order |
| Restore in place | `thread.restore(position, expectedPosition, requestId)` | The Thread must be idle at the expected position. Read the position again after a conflict |
| Fork into an existing Session | `thread.fork(position, targetThreadKey, requestId)` | Uses the source binding and a fresh native baseline in the same namespace |
| Fork into a new Session | `thread.forkSession(position, targetKey, requestId)` | Creates the Session, main Thread, and recovery baseline together |

Explicit recovery checks the checkpoint digest, version, settlement marker, and native tool results. Delegated child Threads with restricted authority reject public restore and fork operations.

**Automatic takeover and explicit restore require different registrations.** An adapter registered with `.harness(...)` can continue interrupted Turns. For `restore`, `fork`, or `forkSession`, the runtime handling the request must also register `.checkpoints(...)` under the same Harness name. An API-only process can [register checkpoint handlers](/dev/en/docs/durable/applications/managed-agents/custom-service) without constructing an Agent.

Reuse `backend` and `adapter` from the [quickstart](/dev/en/docs/durable/quickstart), import `io.agentscope.durable.codec.agentscope.AgentScopeCheckpoints`, and replace runtime initialization with this version.

```java
var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("quickstart-demo", "v1", adapter)
        .checkpoints("quickstart-demo", AgentScopeCheckpoints::restore)
        .build();
runtime.start();
```

**Selecting a restore point.** `thread.checkpointHistory(after, limit)` returns entries in ascending position order. Start with `0`. For the next page, pass the last entry’s `metadata().position()` as a `long`. The existing `thread.checkpoints(...)` still returns metadata alone. Both APIs keep native state private.

`settled()` indicates whether execution has settled at that position. A terminal commit can seal an existing position, so refresh the last page after a terminal event. Use `eligibility()` to decide which entries to offer for explicit restore or fork.

| Value | Meaning |
| --- | --- |
| `CANDIDATE` | You can try this position. Restore still checks native state, permissions, target binding, and position |
| `UNSETTLED` | Execution has yet to settle. Automatic takeover can resume the task. An explicit fork returns `CONFLICT` |
| `RESTRICTED` | A delegation policy prevents restore and fork even when the child has settled |
| `INCOMPATIBLE_BINDING` | The checkpoint version or binding differs from the source Thread |
| `RESTORER_UNAVAILABLE` | The serving Runtime has no registered restorer for this Harness |

Reuse `session` from the quickstart. Assuming all positions fit on one page, choose the latest candidate to create a branch. Disable the fork action when there are no candidates.

```java
import io.agentscope.durable.DurableTypes.CheckpointEligibility;

var thread = session.mainThread();
var checkpoints = thread.checkpointHistory(0, 100);
long checkpointPosition = checkpoints.stream()
        .filter(cp -> cp.eligibility() == CheckpointEligibility.CANDIDATE)
        .mapToLong(cp -> Long.parseLong(cp.metadata().position()))
        .max().orElseThrow();
var branch = thread.forkSession(
        checkpointPosition, new SessionKey("demo", "alternate"), "fork-alternate");
branch.submit("alternate-1", "Explore another approach.");
```

Here `session` belongs to the `demo` namespace. If the creation receipt is lost, retry with the same source position, target key, and request ID. A target created by a different request causes a conflict. The branch inherits the native context and private resources associated with the checkpoint. Public events, the Turn queue, and business `ThreadState` stay with the source. Restoring in place also leaves existing business keys unchanged. Payments, sent emails, and external file changes remain in effect.
