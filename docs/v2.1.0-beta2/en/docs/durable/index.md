---
title: Durable Overview
sidebarTitle: Overview
description: Learn when to use Durable and how AgentScope carries work across requests, approvals, tool execution and service restarts.
zh_link: /v2.1.0-beta2/zh/docs/durable/index
---

An agent can look up an order in seconds. Investigating a duplicate charge might involve two payment systems, a finance review and a reply to the customer the next day. The customer may close the page and the service may be redeployed in the meantime. AgentScope Durable gives each accepted task a persistent identity, a **Turn**. The application can return its ID immediately and use it later to check progress, add instructions, answer an approval or retrieve the result.

## When to use Durable

Ask **who will finish the task after the request ends or the process exits**. A brief refund operation might need approval tomorrow. A lengthy analysis might already have a workflow engine responsible for finishing it.

| What the application needs | Layer to use | Entry point |
| --- | --- | --- |
| Reason, call tools, observe results and answer within one invocation | **Agent Loop**. The caller owns the invocation. | Configure a model and tools on `ReActAgent.builder()` and call `call(...)` or `streamEvents(...)`. |
| Carry context across calls using a workspace, skills, plans, memory or subagents | **Harness**. The application decides when to invoke the agent again. | Configure `HarnessAgent.builder()` and its workspace. Pass caller and session identity through `RuntimeContext`. |
| Accept work now, queue it, wait for people or tools, hand it to another instance and give clients a task they can control | **Durable**. The runtime schedules, waits and recovers on behalf of accepted Turns. | Register the existing agent and submit work with `session.submit(...)`. Save the returned Turn ID. |

An existing workflow engine can continue to drive Agent Loop or Harness if it owns the queue, wakeups, recovery and result delivery. Chat history helps an agent recall what a customer said. A refund in flight also needs an execution ID, a Turn to receive its result and a condition for resuming. Choose Durable when your application needs to track that work. [Agent Loop](/v2.1.0-beta2/en/docs/building-blocks/agent) · [Harness architecture](/v2.1.0-beta2/en/docs/harness/architecture) · [Quick Start](/v2.1.0-beta2/en/docs/durable/quickstart)

## Where to start

| You want to | Read |
| --- | --- |
| See it work without a model key | [Quick Start](/v2.1.0-beta2/en/docs/durable/quickstart): two offline runs, then your own agent |
| Understand the objects and the processes | [How Durable fits together](/v2.1.0-beta2/en/docs/durable/concepts) |
| Queue, steer, pause, answer and cancel tasks | [Turn queues and controls](/v2.1.0-beta2/en/docs/durable/core/turn-controls) |
| Build a frontend that follows a task and reconnects | [Event streams and SSE](/v2.1.0-beta2/en/docs/durable/core/events#build-a-frontend-that-follows-a-task) |
| Let one agent delegate to others | [Super Agent](/v2.1.0-beta2/en/docs/durable/super-agent/index) |
| Know what continues after a failure, and what you must verify | [Interruptions and recovery](/v2.1.0-beta2/en/docs/durable/recovery#what-survives-by-phase) |
| Choose a deployment | [Deployment topologies](/v2.1.0-beta2/en/docs/durable/deployment) |

## Core architecture

Register an existing agent with `AgentScopeAdapter.forReAct(...)` or `forHarness(...)` to keep its model, instructions, tools and permissions. The API records accepted work in the **SessionBackend**. A **Brain** claims a ready Turn and drives the agent. **Hands** executes tools routed to it where their resources live. Start with these roles embedded in one process and SQLite for storage. Brains can share PostgreSQL when you need failover, and Hands can run in a private network or on dedicated compute. [How Durable fits together](/v2.1.0-beta2/en/docs/durable/concepts) · [Deployment architectures](/v2.1.0-beta2/en/docs/durable/deployment)

```mermaid
flowchart LR
    App["Application"] <-->|Submit, observe, control| Api["Session API / HTTP host"]
    Api <-->|Tasks and public events| Store[("SessionBackend")]
    Brain["Brain · DurableRuntime"] <-->|Lease and checkpoints| Store
    Brain <-->|Reasoning and permissions| Agent["AgentScope agent"]
    Brain <-->|Tool calls and results| Hands["Hands · tool executor"]
    Hands <-->|Start or query by execution ID| Tool["Sandbox / business tool"]
```

## Give an application task its own lifecycle

Map a support ticket to a **Session**. Each **Thread** has its own context and queue. One submission creates a **Turn**. A **Run** records one invocation of the agent while carrying out that task. A replacement host may start a new Run, while the application continues to query the original Turn.

```java
// The runtime has a registered "orders" agent definition.
var key = new SessionKey("support", "ticket-4821");
var session = runtime.createSession(key, "orders");
var turn = session.submit("message-17", "Check why order 4821 was charged twice.");
var turnId = turn.turnId();

// A later request can read the original task from the same backend.
var progress = runtime.getSession(key).getTurn(turnId).progress();
```

If the submit response is lost, retry with the original request ID and input on the same Thread to find the accepted task. A service can submit text and a receipt image in a `DurableMessages.Input`, pass order IDs and amounts through a tool's argument schema, and read structured messages and tool results. For independent investigations, create separate Threads and select an agent definition for each. One can keep working while another waits for approval. [Execution model](/v2.1.0-beta2/en/docs/durable/core/execution-model) · [Public API and protocol adapters](/v2.1.0-beta2/en/docs/durable/core/public-api)

## Recovery boundaries

Suppose the service restarts while the model is generating a tool call. After the Brain's lease expires, a compatible instance can take over the same Turn. With a directly connected model, an uncommitted response may be generated again. A fully recorded response can be reused. For tools routed to Hands, Brain commits the tool intent and the native checkpoint together. A replacement can find the original execution ID, wait for its result or apply a result already on record. [Interruptions and recovery](/v2.1.0-beta2/en/docs/durable/recovery)

Transient failures can retry with the configured backoff. If a refund was sent but its receipt was lost, first query the payment provider for the original transaction. Resubmission is safe only if the provider treats the same identity idempotently. An unverifiable outcome stays `UNKNOWN`. Cancellation can stop further work. The application must reconcile a transfer that has already taken effect and perform any necessary compensation. [Retries and reconciliation](/v2.1.0-beta2/en/docs/durable/core/retry)

## Put approval between a tool request and its execution

An orders agent can look up a charge directly while refunds require a supervisor. Set the refund tool's native permission rule to `ASK`. The application authorizes who can see the ticket and who may approve the amount. Register `AgentScopeToolHooks` when business rules need to adjust arguments, block a call or normalize its result. The adapter records the decision and effective arguments before approval or execution so recovery can reuse them. [Tool policies and result handling](/v2.1.0-beta2/en/docs/durable/core/async-tools)

A supervisor returning the next day finds the original request with `turn.pendingInteractions()`. After checking authorization, the application submits the decision with `turn.respond(...)`. The agent invocation can be released while waiting. A tool that needs input from a customer's device can accept the client's result through `respondTool(...)`. For a business callback or deadline, a custom adapter can persist a `WaitCondition` and resume when a matching `turn.signal(...)` arrives or the deadline expires. [Approvals, external input and waits](/v2.1.0-beta2/en/docs/durable/core/interactions)

## Run long tools where their resources live

An agent might write a test script that needs half an hour in a sandbox inside a private network. Brain records the tool call and Hands starts the script in the authorized environment. If the sandbox and command records survive, a replacement worker can reconnect to the original command and return its result to the waiting Turn. Tool permissions govern the sandbox call. The sandbox configuration controls which files, networks and credentials the script can access. [Long-running tools](/v2.1.0-beta2/en/docs/durable/core/async-tools)

When individual operations need authorization, observation or recovery, expose them as child tool calls. The host authorizes the manifest, and `BatchExecutor` can execute it in order or with bounded parallelism while retaining each child's execution identity and result. If you submit an entire script as one sandbox command, the script owns progress and compensation for its internal steps. [Tool and sandbox bindings](/v2.1.0-beta2/en/docs/durable/core/tool-bindings)

## Keep long conversations and business state usable

A multi-day investigation can accumulate more messages and tool output than the model can read. Harness can offload large results and summarize older messages to make room for the next request. Durable retains execution progress, and applications can still query retained messages and events. To explore an alternative from an earlier conclusion, `fork` a new Thread or use `forkSession` at a retained, settled checkpoint. The branch inherits the native context at that point. Payments made before the fork remain in effect. [Context management](/v2.1.0-beta2/en/docs/harness/context) · [Checkpoints and forks](/v2.1.0-beta2/en/docs/durable/core/checkpoints)

Some state belongs outside the conversation. With a versioned workspace connected through `binding.workspace()`, the checkpoint records which version the invocation used, so a replacement reads the same materials. If ticket status lives in an external database, use `CommittedEventOutbox` to deliver committed events and deduplicate by event ID when updating the ticket. External files and databases retain their own persistence responsibilities. [Workspace integration](/v2.1.0-beta2/en/docs/durable/deploy/embedding) · [Event delivery](/v2.1.0-beta2/en/docs/durable/core/async-tools)

When models, instructions, skills or tools change, register a new agent definition alongside the old one for new Threads. Existing Threads keep their pinned definition and state versions. Keep the matching factories, tool bindings and workspace available so outstanding tasks, including tools submitted for approval yesterday, can resume under their original configuration. [Host and version configuration](/v2.1.0-beta2/en/docs/durable/deploy/embedding)

## Detached jobs

A router can assign reproduction and review to different agents. A reviewer can use its own model, read-only tools and workspace. If the parent Turn needs the child's result to answer, use joined delegation. Durable records the parent call and child Turn together, so a recovering parent finds the child it started. [Super Agent pattern](/v2.1.0-beta2/en/docs/durable/super-agent/orchestration)

If the router should keep serving users, call `start_job` and let the parent Turn finish. A later Turn can read the result with `get_job`, or a completion notice can wake the router when its queue is idle. A background job can outlive a cancelled wait. To stop the job itself, target it with `cancel_job`. [Background jobs](/v2.1.0-beta2/en/docs/durable/super-agent/jobs)

## Build application behavior on execution events

A chat window, supervisor console and backend service can follow the same ticket. An authorized client joining late starts from a snapshot and subscribes to public events. Queue a follow-up with `submit`, or `steer` the running Turn when the customer corrects an order number. When editing queued input or resuming a paused Turn, send the revision the client observed so one operator cannot silently overwrite another's change. [Turn queues and controls](/v2.1.0-beta2/en/docs/durable/core/turn-controls)

The UI can render live text as it arrives, then display the committed message. Reconnect from the last processed cursor, or rebuild from a snapshot if the cursor expired. To investigate a refund, follow the retained tool, approval and terminal events and inspect model attempts and known usage by Run. Audit and evaluation services can consume that history independently. Replaying public events reconstructs what the application could see. Brain resumes actual execution from the native checkpoint. [Event streams and SSE](/v2.1.0-beta2/en/docs/durable/core/events) · [Model execution and usage](/v2.1.0-beta2/en/docs/durable/core/model-execution)
