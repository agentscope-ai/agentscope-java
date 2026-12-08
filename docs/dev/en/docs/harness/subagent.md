---
title: Subagent
description: Delegate self-contained work to child agents. Follow one delegation from the call to the result, then pick the page for the part you need.
zh_link: /dev/zh/docs/harness/subagent
---

A parent agent that reads forty files to review a pull request ends up with forty files in its own conversation. A subagent takes that work away. The parent hands over a task, the child works in a session of its own, and only the answer comes back, as a tool result. Use one when a piece of work is self-contained, needs a lot of context, or can run alongside something else.

A child is a local `HarnessAgent` created for the task, or an agent served by another process. This page starts with the smallest example and follows one delegation through every outcome. The other pages in this group each cover one part in detail.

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

<span id="role" />
<span id="three-ways-to-declare" />
<span id="workspace-spec-files" />
<span id="programmatic-declarations" />
<span id="built-in-general-purpose" />
<span id="isolated-vs-shared" />
<span id="sync-or-background" />
<span id="background-tasks-push-back-automatically" />
<span id="background-task-tools" />
<span id="send-a-follow-up-to-an-existing-subagent" />
<span id="reusable-and-one-shot-subagents" />
<span id="persistent-sessions" />
<span id="exposing-subagents-to-the-user" />
<span id="how-to-enable" />
<span id="controlling-exposure-from-code" />
<span id="across-restarts-and-multiple-replicas" />
<span id="let-the-agent-author-new-subagent-specs" />
<span id="behavior-notes" />
<span id="remote-subagent" />
<span id="remote-streaming-detail" />
<span id="remote-authorization" />
<span id="background-task-storage" />
<span id="delegating-during-plan-mode" />
<span id="subagent-streaming" />
<span id="using-streamevents-recommended" />
<span id="sse-forwarding" />
<span id="behavior-boundaries" />
<span id="error-handling" />

## Where to go next

| You want to | Read |
| --- | --- |
| Declare a child, choose its model and tools, and control what it can see and do | [Define subagents](/dev/en/docs/harness/subagent/define) |
| Run long work in the background, collect results and choose between waiting and moving on | [Background tasks](/dev/en/docs/harness/subagent/background-tasks) |
| Send a second message to a child, keep its conversation, or let the user talk to it | [Follow-ups, reuse and user exposure](/dev/en/docs/harness/subagent/reuse) |
| Delegate to an agent that runs in another service | [Remote subagents](/dev/en/docs/harness/subagent/remote) |
| Show a child's progress in the parent's event stream | [Subagent streaming](/dev/en/docs/harness/subagent/streaming) |
| Keep delegated work running through restarts and across nodes | [Durable Jobs](/dev/en/docs/durable/super-agent/jobs) |

## Related pages

- [Channel](/dev/en/docs/harness/channel) — `expose_to_user`, `SendOptions`, direct user-to-subagent messaging
- [Workspace](/dev/en/docs/harness/workspace) — `subagents/` and `agents/<id>/tasks/` layout
- [Plan Mode](/dev/en/docs/harness/plan-mode) — restrictions on subagents during the plan phase
- [Architecture](/dev/en/docs/harness/architecture) — where delegation sits in one request
- [Agent Protocol](/dev/en/integration/protocol/agent-protocol) — the protocol remote subagents speak
