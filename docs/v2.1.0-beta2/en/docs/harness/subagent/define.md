---
title: Define subagents
description: Where subagent declarations come from, and what a child can see and do, from its conversation and workspace to its tools and permissions.
zh_link: /v2.1.0-beta2/zh/docs/harness/subagent/define
---

A subagent is a declaration: a name, a description that the parent's model reads when it decides whether to delegate, and optionally its own instructions, model, tools and workspace. This page covers where declarations come from and what a child can see and do once it runs.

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

## What the child sees, and what it may do

The child does not see the parent's conversation. It starts from its own instructions and the `task` text that the parent's model wrote, so the task has to be self-contained: the files to look at, the goal, and the form the answer should take. What returns to the parent is the child's final answer, not the steps that led to it. This is the reason delegation keeps the parent's conversation small.

| Aspect | What the child gets |
| --- | --- |
| Conversation | A session of its own. Nothing from the parent's history. The `task` argument is its first message |
| Identity | The parent's `userId`, so per-user isolation still holds, and a session ID of its own |
| Workspace | Its own directory or the parent's, depending on `workspaceMode` |
| Model | The parent's, unless the declaration sets `model` |
| Tools | The parent's tools. A `tools` list in the declaration keeps only the named ones |
| Permissions | Its own rules, plus every DENY rule of the parent |
| Plan Mode | If the parent is in Plan Mode, the child starts in Plan Mode too and cannot write |
| Further delegation | None. A child cannot spawn children, and the depth is capped at 3 levels in any case |

### Workspace: ISOLATED or SHARED

`workspaceMode` decides what counts as the subagent's workspace:

- **ISOLATED** (default): the subagent has its own workspace (if `workspace.path` is omitted, the framework auto-creates a subdirectory). Subagent runtime state is bucketed per "parent sessionId × user" — so spawning the same subagent across different conversations of the same user doesn't cross-contaminate.
- **SHARED**: the subagent uses the parent's workspace directly. Good for cases where the subagent's output is read by the parent immediately (e.g. `general-purpose`).

### Permissions

Every DENY rule of the parent is passed to the child. If the parent may not use a tool, the child may not either, so delegation cannot be used to get around a restriction. `inheritParentPermissions(false)` in the declaration turns this off, and it should stay on unless the child runs in an environment where the parent's rules do not apply.

The read-only restriction of [Plan Mode](/v2.1.0-beta2/en/docs/harness/plan-mode) is inherited in the same way. A child spawned while the parent is planning enters Plan Mode at spawn time.

### Write the description for the parent's model

`description` is the main thing the parent's model reads when it decides whether to delegate. "Code review" tells it little. "Use when the user wants to review a PR or check code style" tells it when to call.

## Let the agent author new subagent specs
The `agent_generate` tool (**off by default**) lets the LLM draft a new subagent spec and write it to `workspace/subagents/<name>.md`:

```java
// Opt-in (at build time):
// Grab the builder's internal SubagentsMiddleware reference and call enableAgentGenerateTool
```

Useful when "halfway through, the agent realizes it needs a new kind of helper". Use with care in production — usually you'd have the agent draft the spec and have a human review before writing the file.

## Related pages

- [Subagent overview](/v2.1.0-beta2/en/docs/harness/subagent) — one delegation from start to finish
- [Background tasks](/v2.1.0-beta2/en/docs/harness/subagent/background-tasks) — sync and background calls
- [Workspace](/v2.1.0-beta2/en/docs/harness/workspace) — the `subagents/` directory
- [Filesystem](/v2.1.0-beta2/en/docs/harness/filesystem) — how workspaces are isolated per user and session
