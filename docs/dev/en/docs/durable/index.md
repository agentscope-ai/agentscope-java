---
title: "Overview"
description: "Understand AgentScope Durable’s architecture, task controls and recovery model, and how Sessions, Threads, Turns, Runs and Steps relate."
zh_link: /dev/zh/docs/durable/index
---

AgentScope Durable adds durable execution to Harness. Once accepted, a request becomes a **Turn** that the application can query and control independently. Durable records its progress, wait conditions and received results. Clients can disconnect and return to the same task. A compatible instance can take over after the original agent process exits.

## Find a guide

- Follow the [quickstart](/dev/en/docs/durable/quickstart) to submit a task and inspect its result.
- After a client disconnects, use the cursor rules in [Session events](/dev/en/docs/durable/features/session-events) to resume delivery. If the execution process exits, check the task using [Interruption and recovery](/dev/en/docs/durable/features/interruption-recovery).
- To run tools in a separate environment, see [Deploy Brain and Hands separately](/dev/en/docs/durable/deployment/brain-and-hands).

## Architecture

The application embeds `DurableRuntime` as a Java component alongside the Harness. `HarnessAgent` handles model reasoning, tool selection and permission checks. The runtime accepts and schedules Turns and persists execution records through `SessionBackend`. `AgentScopeAdapter` connects the two. It builds the agent from the definition bound to its Thread and connects the native execution journal so the agent can continue from a committed position.

![The Session API, DurableRuntime, AgentScopeAdapter, HarnessAgent, local tools and SessionBackend run in the application process. The model service and persistent storage are external in this example.](/imgs/durable-deployment/architecture-en.svg)

1. **Admission and scheduling.** The application submits a request through a Session or Thread. It receives a Turn ID after the backend records the request. When capacity is available, the runtime claims ready work and invokes the agent through the adapter.
2. **Reasoning and waiting.** The agent can perform multiple rounds of reasoning and tool calls. When execution requires approval, an external tool result or a signal, Durable saves the wait condition and recovery position. The host can release the invocation’s capacity for other ready tasks.
3. **Resumption and completion.** Once the wait condition is satisfied and the Turn is ready, a compatible instance can claim it, deliver confirmed results to the agent and continue execution. Recovery requires access to the original backend, a compatible agent definition and the required tool environment.

Harness can execute tools locally, and an executor can call an existing remote service. An optional **Brain / Hands deployment** isolates the tool environment or lets tool workers scale independently. In this configuration, Brain advances the Turn and Hands executes designated tools. Commands and results carry the same execution ID. [Separating Brain and Hands](/dev/en/docs/durable/deployment/brain-and-hands)

![Optional Brain / Hands deployment. Brain dispatches a tool command to Hands, which returns the result under the same execution ID. A compatible Brain can take over the same Turn.](/imgs/durable-deployment/brain-and-hands-en.svg)

<span id="when-to-use-durable" />

## Core value

Harness maintains the conversation context and drives the agent. Durable also records whether a request was accepted, whether an external operation has a result and whether the agent has applied it. Those records tell the application what to show after reconnection, where execution can resume and which external outcomes still need verification.

The following sections describe reasoning, tools and collaboration with the native AgentScope adapter. See [Framework adapters](#framework-adapters) for other integrations.

### What users can do

- **Submit and reconnect.** Users can leave after submission and return to check progress, the reason for a wait or the final result. If the admission receipt is lost, retrying on the same Thread with the original request ID and input retrieves the accepted Turn.
- **Guide current work and queue follow-ups.** Additional instructions can take effect at an execution boundary in the current Turn. A separate follow-up enters the queue and can be edited or withdrawn before it starts. [Multi-client collaboration](/dev/en/docs/durable/features/multi-client)
- **Control execution.** Users can request a pause, resume or cancellation. A pause takes effect when the agent reaches a point where it can save progress and yield execution. Tools already dispatched may continue running. Once the Turn is paused, it waits for the user to resume it even if a result arrives.
- **Approve work from another client.** Authorized users can review and answer a pending approval on another client. Durable links the decision to the original tool call, and participants can observe the subsequent progress of that Turn.

### What developers can do

- **Recover interrupted execution.** A compatible instance can reuse saved model decisions and tool results. If the outcome of an external operation is uncertain, the application can query the provider or ask an authorized operator to verify it before returning the confirmed result to the original call. [Interruption and recovery](/dev/en/docs/durable/features/interruption-recovery)
- **Define recoverable tools.** Developers declare stages, wait conditions and deadlines. Durable saves stage progress and schedules work after a matching callback or timeout. The application can also persist business state for subsequent Turns. [Tool execution](/dev/en/docs/durable/features/tool-execution)
- **Expose a consistent view of progress.** Clients can read a snapshot, subscribe to subsequent events and catch up on committed changes after a disconnect. The task graph exposes model calls, tool executions, delegations and blocking conditions. [Session events and reconnection](/dev/en/docs/durable/features/session-events)
- **Track delegated work.** A parent task can wait for a subagent’s result or finish its current response and arrange a follow-up when a background job completes. Durable records the delegation and where to deliver the result so a replacement instance can locate the original task. [Subagents and background jobs](/dev/en/docs/durable/applications/super-agent)

## Core concepts

Session, Thread and Turn identify the conversation, the context and the accepted request. The native AgentScope adapter also records the work performed as Runs and Steps.

![A Session contains one or more Threads. Each Thread advances its Turns in order. A Turn may span multiple Runs, and every recorded Step belongs to one Run.](/imgs/durable-execution-model-en.svg)

- A **Session** is a business conversation identified by its namespace and `sessionId`. It contains a main Thread and any additional Threads the application creates. It exposes a public timeline for the conversation.
- A **Thread** binds an agent definition to an independent conversation context and Turn queue. It advances Turns in order. While the head Turn waits or is paused, later Turns stay queued. Different Threads can progress concurrently.
- A **Turn** is one complete, durably accepted task, identified by `turnId` for queries and control. It may span several rounds of model reasoning. A round can produce a direct reply or request one or more tools.
- A **Run** is one actual invocation of the agent for a Turn. A queued Turn may have no Runs yet. Invoking the agent again after an interruption or wait creates another Run within the same Turn.
- A **Step** identifies a unit of execution within a Run. It can be associated with a model request, tool calls or the application of a result. During recovery, one Step can deliver a saved tool result to the agent and a subsequent Step can call the model. The Step count can therefore differ from the model call count.

### Execution identity during recovery

| Object | Behavior during takeover |
| --- | --- |
| Session, Thread and Turn | Their identities and the Turn’s place in the queue are preserved. Reconnecting a client resumes observation of the original Turn. |
| Run and Step | Invoking the agent on the replacement instance creates a new `runId`. Subsequent steps receive new `stepId` values. Previous Runs and Steps remain in the same Turn’s execution history. |
| Tool call and external execution | The `callId` identifies the original tool call. An operation dispatched to an executor has an `executionId`. Recovery keeps the original operation identity. The tool record’s `origin` identifies the Run and Step that issued the call. Its `appliedAt` records where the result entered the agent’s context, which can be in a later Run. |

### State and recovery records

| Concept | Responsibility |
| --- | --- |
| Agent definition and binding | A Thread pins the Harness name, definition version and state version. The runtime uses this binding to select a compatible adapter. |
| Checkpoint and commit | A checkpoint identifies a saved recovery position. The adapter restores execution context from the Thread’s native journal and checkpoint. A recoverable tool can commit its next stage, wait condition and business state atomically. [Checkpoints](/dev/en/docs/durable/internals/checkpoints) |
| Interaction and signal | An interaction requires a response associated with that specific interaction. A signal delivers an external event to a designated Turn and can wake a tool waiting for a matching signal. |
| Tool stages and ThreadState | A stage records progress private to a tool call. Developers use `defineTool` to define recoverable tools and `defineTask` to share stage logic. ThreadState holds business state that multiple Turns in the same Thread can share. |
| History, events and task graph | Thread history contains public messages. Session events record externally visible changes. The result of `turn.taskGraph()` shows execution relationships and wait conditions for one Turn. |

## Framework adapters

`DurableRuntime` accepts requests, manages queues, persists Turns and schedules takeover. **The adapter's integration point determines where work can resume and which progress is visible.** Requests on one Thread run in order. Each adapter decides whether to carry earlier messages into the next Turn.

AgentScope integrates with the native reasoning loop. Spring AI can wrap a whole client call or manage tool calls. Spring AI Alibaba uses graph checkpoints and interruptions through the optional `durable-saa` profile. The LangChain4j column describes the application-provided synchronous text sample. Select a framework in the header for configuration and limits.

| Core feature | [AgentScope](/dev/en/docs/durable/adapters/agentscope) | [Spring AI](/dev/en/docs/durable/adapters/spring-ai) | [Spring AI Alibaba](/dev/en/docs/durable/adapters/spring-ai-alibaba) | [LangChain4j](/dev/en/docs/durable/adapters/langchain4j) |
| --- | --- | --- | --- | --- |
| [Durable execution](/dev/en/docs/durable/features/durable-execution) | Same Turn | Same Turn | Same Turn | Same Turn |
| [Interruptions and recovery](/dev/en/docs/durable/features/interruption-recovery) | Model replies, tools and waits | Whole call or managed tool boundary | Graph checkpoints and optional tool boundaries | Whole call |
| [Session management and event streams](/dev/en/docs/durable/features/session-events) | Turn, inference steps, tools, live deltas | Turn, optional approvals and tools | Turn, graph waits, managed tools | Turn status |
| [Tool execution environments](/dev/en/docs/durable/features/tool-execution) | Local, client and external tools | Only tools routed via `forTools` | Only tools routed via `DurableGraphTool` | No managed tools |
| [Multi-client collaboration](/dev/en/docs/durable/features/multi-client) | Task controls, approvals, steering | Task controls, optional approvals | Task controls, approvals, graph signals | Task controls |
| [Context compaction](/dev/en/docs/durable/features/context-compaction) | Available with `HarnessAgent` | Application-managed | Graph-managed | Application-managed |
| [Quotas and usage tracking](/dev/en/docs/durable/features/quotas-and-usage) | Model budgets, model and tool usage | Managed tool counts only | Managed tool counts only | No model metering |

**Task controls** include observing, queueing, pausing, resuming and cancelling work across clients. A pause takes effect when the host can yield execution. External operations may still be running.

All adapters can use `recoveryPolicy` for retryable execution failures. Model call and token limits require an adapter with model accounting. Enabling either limit on an unmetered adapter fails the Turn before execution.

## Where to go next

| Chapter | What you will find |
| --- | --- |
| [Quick start](/dev/en/docs/durable/quickstart) | Connect an agent and submit and observe your first Turn. |
| [Core features](/dev/en/docs/durable/features/durable-execution) | Start with the lifetime of a Turn, then explore approvals, events and tools. |
| [Production deployment](/dev/en/docs/durable/deployment/in-process) | Start in the application process, decide when to separate Brain and Hands, and choose SSE/HTTP or RocketMQ. |
| Application scenarios | Deploy [Managed Agents](/dev/en/docs/durable/applications/managed-agents), continue work locally or on the platform with [Personal Agent](/dev/en/docs/durable/applications/personal-agent), and coordinate specialists with [Super Agent](/dev/en/docs/durable/applications/super-agent). |
| [How it works](/dev/en/docs/durable/internals/checkpoints) | Follow Harness state recovery, [scheduling](/dev/en/docs/durable/internals/turn-scheduling), [model replay](/dev/en/docs/durable/internals/model-recovery), [tool results](/dev/en/docs/durable/internals/tool-recovery), and [handoffs across instances](/dev/en/docs/durable/internals/brain-and-hands). |
