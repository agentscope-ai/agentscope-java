---
title: State and recovery
description: What a HarnessAgent stores, where each kind of state lives, which identity selects it, and what continues after a restart or on another replica.
zh_link: /v2.1.0-beta2/zh/docs/harness/state
---

A `HarnessAgent` keeps several kinds of state, and they do not live in the same place or follow the same rules. This page lists them in one table, then answers the four questions that come up most often: how to continue a chat, how to read history, how to continue a call that did not finish, and what it takes for another process to take over.

The statements here describe direct calls through `agent.call` and `agent.streamEvents`. When the agent runs under [Durable](/v2.1.0-beta2/en/docs/durable/index), the Durable backend owns task state and scheduling, and the adapter stores the agent's journal in that backend.

## Identity selects the state

Every call addresses one **Thread**, a single line of conversation. A Thread is identified by four values, and Harness loads and saves state for exactly that combination.

| Part | Source | Default when not set |
| --- | --- | --- |
| `agentId` | `HarnessAgent.builder().agentId(...)` | The agent `name` |
| `userId` | `RuntimeContext.builder().userId(...)` | None. Files then fall back to the session for separation |
| `sessionId` | `RuntimeContext.builder().sessionId(...)` | The agent `name`, so all callers share one conversation |
| `threadId` | `RuntimeContext.builder().threadId(...)` | `main` |

Set `agentId` explicitly and pass `userId` and `sessionId` on every call. Relying on the defaults ties stored conversations to the agent's display name and puts every caller without a `sessionId` into the same conversation.

## Where each kind of state lives

The default locations below apply to a local workspace, which is what `.workspace(path)` gives you without further configuration. `<ns>` is the isolation directory, by default the `userId`. See [Filesystem](/v2.1.0-beta2/en/docs/harness/filesystem#two-users-two-sessions) for other scopes.

| State | Default location | Selected by | Written by, and when | Available to the next request or another replica | If it is lost |
| --- | --- | --- | --- | --- | --- |
| **Working state**: the conversation as the model sees it, compaction summary, permission rules, Plan Mode and tool state (`AgentState`) | In memory during a call | The Thread | The agent loop, continuously | Restored at the start of each call from the latest checkpoint in the Thread journal | Rebuilt from the journal. Without a journal the conversation starts empty |
| **Thread journal**: every message, model call, tool decision and result, in order | `<workspace>/<ns>/.agentscope-runtime/` | The Thread, inside the filesystem's isolation directory | The agent loop. Committed at the start of the call, before each model request, when a model reply ends, around each tool execution and at the end | Yes, when the next call sees the same journal storage and the same four identity values. Local disk serves one machine. Another replica needs shared storage | History and the conversation are gone. The next call starts a new Thread |
| **Checkpoints**: snapshots of the working state with the position reached | Inside the Thread journal | The Thread | The agent loop. Taken at the start of the call, before each model request, before each tool dispatch and at the end, and skipped when nothing changed | Same as the journal, because they are journal entries | A continued call falls back to an earlier checkpoint |
| **State store copy**: the latest working state as one document (`AgentStateStore`) | `~/.agentscope/state/<agentId>/<userId>/<sessionId>/agent_state.json` | `agentId`, `userId`, `sessionId`. Only the `main` Thread | The agent, at the end of each call | Read only when a `main` Thread has no journal yet, and then imported once as its starting point. It is not the recovery path while the journal is enabled | Nothing, as long as the journal is present |
| **Workspace files**: `AGENTS.md`, skills, knowledge, and files the agent writes | `<workspace>/<ns>/…` for written files. The workspace root and the project directory supply shared, read-only templates | The filesystem's isolation scope, by default the user. Not the session | File tools during a call, and your own code | Yes on the same disk. Another replica needs `RemoteFilesystemSpec` or a sandbox with snapshots | The agent loses the files. The conversation still mentions them |
| **Long-term memory**: `memory/YYYY-MM-DD.md` and `MEMORY.md` | In the workspace files, same isolation directory | Same as workspace files | Off by default. When enabled, a background flush after each call appends to the daily file, and a consolidation job rewrites `MEMORY.md` at most once every 30 minutes | Same as workspace files | Facts learned in earlier sessions are no longer supplied to new sessions |
| **Sandbox identity and file snapshot**: which sandbox belongs to this scope and how to restore its files | Identity in the state store under a reserved key. File snapshots in the configured `SandboxSnapshotSpec` | The sandbox isolation scope | The sandbox lifecycle, when a call acquires and releases the sandbox | Only with a shared state store and a shared snapshot store. The default keeps no file snapshot | The next call gets an empty sandbox |
| **Background task records**: status and result of background subagent tasks | `agents/<agentId>/tasks/<sessionId>.json` in the workspace files | `agentId`, `sessionId`, and the isolation directory | The task repository, when a task starts, reports a heartbeat and finishes | The record is readable wherever the workspace files are. The running task itself stays in the process that started it | Finished results that were not yet delivered are not shown to the parent |

Two points in this table are easy to get wrong.

The journal follows the workspace filesystem, not the state store. Configuring a Redis or JDBC state store alone leaves every replica writing its journal to its own local disk. [Multiple replicas](#multiple-replicas) shows the configuration that moves it.

Files are separated by user and conversations by session. Two sessions of the same user have separate histories and share the same files and long-term memory. [Filesystem](/v2.1.0-beta2/en/docs/harness/filesystem#two-users-two-sessions) walks through an example.

### When a call saves

A call does not save only at the end. The journal is committed at each point where losing the record would make the next step unsafe: before a model request is sent, when its reply is complete, before a tool is dispatched and when its result is known. Events between those points, such as step markers, are buffered for up to one second and ride along with the next commit. [Harness architecture](/v2.1.0-beta2/en/docs/harness/architecture#follow-one-request) marks these points on the request flow.

A process that dies in the middle of a call therefore leaves a journal that ends at the last commit. What that allows is described under [Continue a call that did not finish](#continue-a-call-that-did-not-finish).

## Continue a chat

Build an agent with the same `agentId`, the same journal storage, and call it with the same `userId`, `sessionId` and `threadId`. The instance can be new and so can the process. Harness restores the working state from the journal's latest checkpoint and appends to the same Thread.

```java
RuntimeContext ctx = RuntimeContext.builder()
        .userId("alice").sessionId("first-session").build();
try (HarnessAgent agent = builder.build()) {
    agent.call(new UserMessage("What did I tell you earlier?"), ctx).block();
}
```

The [Quickstart](/v2.1.0-beta2/en/docs/quickstart#3-ask-a-second-question-in-a-new-process) runs this across two JVMs.

## Read history

History is read from the Thread journal without loading the agent's working state and without calling a model. Use the same identity as the calls that wrote it.

```java
var transcript = agent.threadTranscript(ctx);   // complete messages, in order
transcript.messages().forEach(m -> System.out.println(m.getRole() + ": " + m.getTextContent()));

var projection = agent.inspectThread(ctx);      // state and execution position derived from the journal
var journal = agent.threadJournal(ctx);         // raw events: journal.readAfter(0, 100)
```

These reads return what was committed, including messages that compaction has since removed from the model's input. They are blocking calls. In a reactive server, run them on a worker suited to blocking work. [Thread journals and recovery](/v2.1.0-beta2/en/docs/harness/session-log) documents the event format, paging tools and export.

## Continue a call that did not finish

There is no separate resume method. Call the agent again on the same Thread. When the journal shows that the previous run did not end, the new call restores the last committed position, records that a recovery happened, and continues from there as a new run.

What continues depends on where the previous run stopped.

| The journal ends | What the next call does |
| --- | --- |
| Before a model reply was committed | Adds the new input and asks the model again. A reply that was being received when the process died is not kept |
| After a tool result was committed | Uses the recorded result. The tool does not run again |
| After the model asked for a tool, before the tool was dispatched | A call with an empty message list, `agent.call(List.of(), ctx)`, runs the waiting tool and continues. A call that carries a new user message instead fails with `Pending tool calls exist without results`, unless the builder set `.enablePendingToolRecovery(true)`, which closes the waiting tool calls with an error result so the conversation can move on |
| After a tool was dispatched, with no result recorded | Fails with `Explicit reconciliation required for unknown tool outcomes`. The tool may or may not have taken effect, and Harness does not guess |

In the last case, find out what actually happened to the operation, then record the real outcome before calling again. Running the tool again is not a way to find out, because the first attempt may already have taken effect.

```java
// outcomes: tool call id -> the result you verified, for every unresolved call
agent.reconcileToolOutcomes(ctx, outcomes, "verified against the order system");
agent.call(new UserMessage("Continue."), ctx).block();
```

`ThreadInteractions.pending(agent.threadJournal(ctx))` lists requests that are waiting for a user confirmation or an external result. [Thread journals and recovery](/v2.1.0-beta2/en/docs/harness/session-log#explicit-recovery-and-tool-reconciliation) covers these APIs.

## Automatic takeover

Nothing in Harness notices an interrupted call and continues it. A journal is a record, and no scheduler watches it. Continuation happens when your application calls the agent again.

Automatic takeover needs four things that Harness does not provide by itself: a durable record that the task exists independently of any request, a lease so that only one process works on it, a scan that finds tasks whose owner disappeared, and a way to route waiting work to a live process. [Durable](/v2.1.0-beta2/en/docs/durable/index) provides these, and runs the same `HarnessAgent` inside it. An application that already has a job scheduler can instead keep direct calls and let that scheduler call the agent again.

## Concurrent calls on one conversation

A Thread accepts one writer at a time. While a call is running it holds a writer lease on the Thread journal, renewed every 30 seconds and valid for two minutes. A second call on the same Thread, from the same process or another one that shares the journal, fails with `Thread already has an active writer`. It is not queued.

Order requests for the same session in your application, for example with a per-session queue or lock, and run different sessions in parallel. [Channel](/v2.1.0-beta2/en/docs/harness/channel) provides per-session ordering for messaging entry points. Durable provides a persistent queue per Thread.

After a process dies in the middle of a call, the lease it held expires within two minutes. A call made before that sees the active-writer error.

## Multiple replicas

Another replica continues a conversation only when it reads the same journal. Three settings are involved, and they are independent.

| What must be shared | Setting | Effect |
| --- | --- | --- |
| Thread journal and workspace files | `.filesystem(new RemoteFilesystemSpec())` together with a store, for example `.distributedStore(RedisDistributedStore.fromJedis(jedis))` | The journal, `MEMORY.md`, `memory/`, skills and task records are kept in the shared store |
| State store copy and sandbox identity | `.distributedStore(...)` or `.stateStore(...)` | The end-of-call copy and sandbox bookkeeping are kept in the shared store |
| Sandbox files | A sandbox filesystem with a shared `SandboxSnapshotSpec` | Files written inside the sandbox are restored on the next call |

`distributedStore(...)` supplies storage components to whatever filesystem mode you choose. It does not choose the mode. With only `.distributedStore(redis)` and the default local filesystem, each replica keeps its own journal on local disk. A request that lands on a second replica finds no journal there, imports the state store copy once, and continues with the latest working state but with no earlier transcript. From then on that replica follows its own journal, so replicas that alternate drift apart. If switching nodes loses history, check which filesystem mode is configured before checking Redis.

With a sandbox filesystem, the default journal has no storage to write to, because a sandbox does not provide the atomic writes a journal needs, and the first call fails with `Filesystem does not support durable session storage`. Give the journal its own store with `.threadJournalStore(...)`, for example a `WorkspaceThreadJournalStore` over a local or remote filesystem, and choose one that every replica can reach.

[Going to production](/v2.1.0-beta2/en/docs/others/going-to-production) turns these settings into deployment choices.

## Turning the journal off

`.journalEnabled(false)` switches to snapshot mode. The agent then loads the working state from the state store at the start of a call and saves it at the end, and nothing else is recorded.

- `threadTranscript`, `inspectThread`, `threadJournal` and `reconcileToolOutcomes` throw `Native Thread journal is disabled`, and the `thread_history` tool is not registered.
- A process that dies during a call loses everything since the last save. The next call starts from the state as it was before the interrupted call.
- The state store becomes the only carrier of the conversation, so it must be shared for multi-replica use. Combining a `RemoteFilesystemSpec` with a local state store in this mode is rejected at `build()`.

Choose this mode when you want only the latest state and no execution history.

## Changing storage or isolation later

Existing data is not moved when you change where state is kept. Switching the workspace from local disk to a shared store, changing the journal store, changing the isolation scope or changing `agentId` all make Harness look in a new, empty place. Old conversations stay where they were and are no longer found.

Decide the filesystem mode, the isolation scope and the `agentId` before real conversations accumulate. To carry a conversation across, export it from the old Thread and initialize a new one with `ThreadCheckpoints`, described in [Thread journals and recovery](/v2.1.0-beta2/en/docs/harness/session-log#initialize-export-state-or-fork).

## Related pages

- [Harness architecture](/v2.1.0-beta2/en/docs/harness/architecture) follows one request and marks where it saves.
- [Thread journals and recovery](/v2.1.0-beta2/en/docs/harness/session-log) is the reference for journal events, storage backends and recovery APIs.
- [Filesystem](/v2.1.0-beta2/en/docs/harness/filesystem) and [Sandbox](/v2.1.0-beta2/en/docs/harness/sandbox) describe file storage, isolation and execution environments.
- [Subagent](/v2.1.0-beta2/en/docs/harness/subagent) explains what happens to background tasks across requests and restarts.
- [Going to production](/v2.1.0-beta2/en/docs/others/going-to-production) covers multi-replica configuration and troubleshooting.
