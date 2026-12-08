---
title: Harness architecture
description: Follow one request through HarnessAgent, from identity and workspace loading to model input, tools, events and the points where state is saved.
zh_link: /v2.1.0-beta2/zh/docs/harness/architecture
---

`HarnessAgent` runs the same reason-and-act loop as `ReActAgent` and surrounds it with the things a long-running assistant needs: a workspace that supplies instructions and files, a model input that is rebuilt and kept within budget at every step, tools for files, commands and delegation, and a journal that records what happened. This page follows a single request through those parts, then lists the capabilities you can switch on.

If you have not run an agent yet, start with the [Quickstart](/v2.1.0-beta2/en/docs/quickstart).

## Follow one request

Take the request from the quickstart: Alice asks what time it is and how to prepare for her talk. The application calls `agent.streamEvents(message, ctx)` with `userId=alice` and `sessionId=first-session`.

```mermaid
flowchart TD
    A["Application calls<br/>call / streamEvents"] --> B["1 Resolve identity<br/>agentId · userId · sessionId · threadId"]
    B --> C["2 Open the Thread<br/>take the writer lease, restore working state"]
    C --> D["3 Load workspace material<br/>AGENTS.md, skills, MEMORY.md"]
    D --> E["4 Build the model input<br/>instructions, history, state, references<br/>compact or offload if over budget"]
    E --> F["5 Model request"]
    F --> G{"Tool calls<br/>requested?"}
    G -- yes --> H["6 For each tool:<br/>check permission, execute"]
    H --> E
    G -- no --> I["7 Final message<br/>release the lease"]

    J[("Thread journal")]
    C -. "commit: run start" .-> J
    F -. "commit before the request<br/>and when the reply ends" .-> J
    H -. "commit before dispatch<br/>and when the result is known" .-> J
    I -. "commit: run end" .-> J

    F == "text and tool-call events" ==> K["Application<br/>or frontend"]
    H == "tool progress and result events" ==> K
```

Solid arrows are the control flow of the request. Dotted arrows are writes to the Thread journal. Thick arrows are events delivered to the caller while the request runs, and they exist only for `streamEvents`.

1. **Resolve identity.** The `agentId` from the builder and the `userId`, `sessionId` and `threadId` from `RuntimeContext` identify one Thread, the line of conversation this request continues. The same values also select the user's directory in the workspace.
2. **Open the Thread.** Harness takes the writer lease on the Thread journal, so no second call can write to this conversation at the same time, and restores the working state from the latest checkpoint. A Thread without a journal starts empty.
3. **Load workspace material.** `AGENTS.md`, the skill catalog, `MEMORY.md` and other workspace files are read once for this request. An edit to `AGENTS.md` therefore takes effect on the next request, without rebuilding the agent.
4. **Build the model input.** Before every model request, Harness assembles the system instructions, the conversation, the current task state and reference material into one request. If the conversation no longer fits the model's budget, older parts are summarized, and oversized tool results are replaced by a pointer to a file. [Context management](/v2.1.0-beta2/en/docs/harness/context) explains what the model sees and why.
5. **Model request.** The journal is committed before the request is sent and again when the reply is complete. Text and tool-call fragments are emitted as events while the reply arrives.
6. **Tool execution.** For each tool the model asks for, the permission system allows, denies or asks the user. An allowed call is committed to the journal before it is dispatched, and its result is committed when it is known. Then the loop returns to step 4 with the result in the conversation.
7. **Finish.** When the model answers without asking for tools, the final message is returned, the journal records the end of the run with a last checkpoint, a copy of the working state is written to the state store, and the writer lease is released. If long-term memory is enabled, a background job then extracts facts from the conversation.

### What happens once, and what repeats

| Scope | Happens | Consequence |
| --- | --- | --- |
| Once per request | Identity resolution, writer lease, state restore, workspace loading, final save | Workspace file edits apply from the next request. One request holds the conversation exclusively |
| Once per reasoning step | Model input build, budget check, compaction if needed, dynamic context sources, journal commit before and after the model request | The model input is always current. A long request can be compacted in the middle |
| Once per tool call | Permission decision, journal commit before dispatch and after the result, large-result offloading | A tool whose result was recorded is not run again when the conversation continues |

The request does not save only at the end. If the process stops in the middle, the journal ends at the last commit, and the next call on the same Thread continues from there. A tool that was dispatched but has no recorded result is the one case that needs a decision from you. [State and recovery](/v2.1.0-beta2/en/docs/harness/state#continue-a-call-that-did-not-finish) describes each case.

<span id="core-working-principle" />
<span id="how-state-flows" />

## Builder, instance and context

Three objects have three different lifetimes, and keeping them apart avoids most concurrency mistakes.

| Object | Lifetime | Holds |
| --- | --- | --- |
| `HarnessAgent.Builder` | The application. Configure once at startup and share it | Model, instructions, tools, workspace, filesystem mode, middleware |
| `HarnessAgent` | One request. Create with `builder.build()`, close when the execution ends | The running loop and its resources |
| `RuntimeContext` | One request | `userId`, `sessionId`, `threadId` and per-request attributes |

The conversation belongs to none of them. It lives in the Thread journal and is found again through the identity in `RuntimeContext`, which is why a new instance, or a new process, continues the same chat. [Agent](/v2.1.0-beta2/en/docs/building-blocks/agent#instance-lifecycle) shows the lifecycle in code, including the option of one long-lived instance.

## Choose an invocation style

- **Get a reply, or use an agent as a step in a workflow**: `call(input, ctx)`.
- **Show live text and tool progress within the current request**: `streamEvents(input, ctx)`.
- **Run work as a persistent task that queues, accepts guidance, survives the request and can be taken over by another process**: [Durable](/v2.1.0-beta2/en/docs/durable/index).

Direct calls keep a conversation going and record it in the journal, but the execution belongs to the caller: when the caller cancels or the process stops, the work stops, and it continues only when the application calls again. Durable adds the task record, the queue and the takeover. It runs a `ReActAgent` or a `HarnessAgent` through an adapter and does not require Harness. An application that already has a workflow scheduler can keep direct calls and let that scheduler decide when to call.

## Capabilities

Each capability is configured on the builder or by placing files in the workspace.

| Capability | What it gives you | Configuration | Default | Details |
| --- | --- | --- | --- | --- |
| Workspace | Instructions, knowledge, skills, subagent specs and tool configuration as files | `.workspace(path)` | `.agentscope/workspace` under the working directory | [Workspace](/v2.1.0-beta2/en/docs/harness/workspace) |
| Thread journal | Conversation continuity, history, checkpoints | `.threadJournalStore(...)`, `.journalEnabled(false)` | On, stored with the workspace files | [State and recovery](/v2.1.0-beta2/en/docs/harness/state) |
| Conversation compaction | A summary replaces older messages when the input grows too large | `.compaction(...)` | On | [Context management](/v2.1.0-beta2/en/docs/harness/context) |
| Large tool-result offloading | Results over 80,000 characters go to a file, the model gets a preview and the path | `.toolResultEviction(...)` | On | [Context management](/v2.1.0-beta2/en/docs/harness/context) |
| Long-term memory | Facts carried across sessions in `MEMORY.md` | `.enableLongTermMemory()`, `.memory(...)` | Off | [Memory](/v2.1.0-beta2/en/docs/harness/memory) |
| Filesystem mode | Local disk with shell, a shared store, or a sandbox | `.filesystem(...)` | Local disk with shell | [Filesystem](/v2.1.0-beta2/en/docs/harness/filesystem) |
| Sandbox | Files and commands run in an isolated environment | `.filesystem(new DockerFilesystemSpec()...)` | Off | [Sandbox](/v2.1.0-beta2/en/docs/harness/sandbox) |
| Subagents | Delegate work to child agents, in the foreground or background | `.subagent(...)` or a spec in `subagents/` | A `general-purpose` subagent is available | [Subagent](/v2.1.0-beta2/en/docs/harness/subagent) |
| Skills | Reusable instructions loaded on demand | `skills/` in the workspace, `.skillRepository(...)` | Workspace skills are loaded | [Skill](/v2.1.0-beta2/en/docs/harness/skill) |
| Plan Mode | A read-only phase that ends with a plan for the user to approve | `.enablePlanMode()` | Off | [Plan Mode](/v2.1.0-beta2/en/docs/harness/plan-mode) |
| MCP and tool allowlist | Declared MCP servers and per-tool allow or deny | `tools.json` in the workspace | No restriction | [Workspace](/v2.1.0-beta2/en/docs/harness/workspace) |
| Repeated-failure reminder | A short reminder when the model repeats the same failing call | `.disableRepeatedFailureGuard()` | On | [Tool](/v2.1.0-beta2/en/docs/building-blocks/tool#repeated-tool-failures) |
| Channel | Session routing, per-session ordering and streaming for messaging entry points | `agent.channel(...)`, `GatewayBootstrap` | Off | [Channel](/v2.1.0-beta2/en/docs/harness/channel) |
| Persistent tasks | Queueing, guidance, pause and takeover | `DurableRuntime` | Separate module | [Durable](/v2.1.0-beta2/en/docs/durable/index) |

<span id="core-components" />

## Repeated tool failures

`HarnessAgent` watches tool results during a request. When the model repeats a call that keeps failing in the same way, or keeps getting an identical result, Harness adds one short reminder to the next model request. It never retries a tool, rewrites arguments or stops the run. Turn it off with `.disableRepeatedFailureGuard()`. The classification of failures, the thresholds and the metadata that custom tools can set are described in [Tool](/v2.1.0-beta2/en/docs/building-blocks/tool#repeated-tool-failures).

## Adding your own middleware

Middleware inserts behavior at fixed points of the loop without replacing the agent class.

- Register it with `.middleware(...)`. Your middleware runs before the built-in Harness middleware.
- Read the current identity from the `RuntimeContext` of the call, not from fields on a shared object.
- Read and write workspace files through `harnessAgent.getWorkspaceManager()`. It resolves paths correctly for local, shared-store and sandbox modes. `java.nio.Files` always writes to the host disk, which is the wrong place outside local mode.

[Middleware](/v2.1.0-beta2/en/docs/building-blocks/middleware) lists the hook points and built-in middleware.

<span id="final-model-input-construction" />

## Related pages

- [State and recovery](/v2.1.0-beta2/en/docs/harness/state) — every kind of state, where it lives, and what continues after a restart
- [Context management](/v2.1.0-beta2/en/docs/harness/context) — what the model sees at each step, compaction and offloading
- [Workspace](/v2.1.0-beta2/en/docs/harness/workspace) — directory layout, instruction and reference files, `tools.json`
- [Filesystem](/v2.1.0-beta2/en/docs/harness/filesystem) and [Sandbox](/v2.1.0-beta2/en/docs/harness/sandbox) — where files and commands run, and who shares them
- [Subagent](/v2.1.0-beta2/en/docs/harness/subagent) — delegation, background tasks and result delivery
- [Thread journals and recovery](/v2.1.0-beta2/en/docs/harness/session-log) — journal events, storage backends and recovery APIs
- [Tutorial: a notes assistant](/v2.1.0-beta2/en/docs/harness/tutorial) — one application from the first call to two users
- [Going to production](/v2.1.0-beta2/en/docs/others/going-to-production) — multi-replica configuration and troubleshooting
