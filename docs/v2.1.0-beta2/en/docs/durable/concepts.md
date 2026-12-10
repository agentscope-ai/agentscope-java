---
title: "How Durable fits together"
sidebarTitle: "Architecture"
description: "Two views of Durable: the objects an application works with, and the roles that store, schedule and execute them. Then the smallest integration that uses both."
zh_link: /v2.1.0-beta2/zh/docs/durable/concepts
---

Durable can be read from two sides. An application developer sees tasks: something was submitted, it has a state, it can be observed and controlled. An operator sees processes: something stores the tasks, something schedules them, something runs the tools. This page describes each view, shows where they meet, and ends with the smallest integration.

## View 1: the objects you work with

Five objects are nested. The outer three identify the work and stay the same through restarts. The inner two record what actually ran.

```mermaid
flowchart TB
    subgraph S["Session: one business conversation, for example a support ticket"]
        subgraph T1["Thread main: one agent definition, one context, one queue"]
            U1["Turn 1<br/>SUCCEEDED"] --> U2["Turn 2<br/>RUNNING"] --> U3["Turn 3<br/>QUEUED"]
            U2 -.- R1["Run 1<br/>LOST"]
            U2 -.- R2["Run 2<br/>RUNNING"]
            R2 -.- P["Steps: model request, tool calls, result application"]
        end
        subgraph T2["Thread research: another context and queue"]
            V1["Turn 1<br/>WAITING"]
        end
    end
```

| Object | What it is | Identified by | The application uses it to |
| --- | --- | --- | --- |
| **Session** | One business conversation inside a namespace. Creating it also creates the Thread `main` | `SessionKey(namespace, sessionId)`, chosen by you | Reopen the conversation, read its snapshot and follow all its events |
| **Thread** | One line of work with its own agent definition, conversation context and first-in, first-out queue. Threads of one Session run independently | A thread ID within the Session | Keep separate contexts for separate work, such as a child agent |
| **Turn** | One accepted task. It keeps its ID however many times execution is interrupted | A turn ID returned by `submit` | Observe, steer, pause, answer, cancel and read the result |
| **Run** | One actual invocation of the agent while carrying out a Turn. A takeover after a failure starts a new Run | A run ID | Diagnose one attempt and its model usage |
| **Step** | One reasoning, acting or finalization step inside a Run | A step ID within the Run | Locate the exact point of an interruption |

Two rules follow from the nesting.

A Thread executes one Turn at a time, in the order they were accepted. A Turn that is waiting for an approval or is paused stays at the head of its queue, and the Turns behind it wait. Work that must not wait belongs on another Thread.

The Turn is the unit of everything the user sees, and the Run is the unit of execution. After a Brain fails, the same Turn continues in a new Run. Store the turn ID in your application. Use run and step IDs for diagnosis only.

[Sessions, Threads, Turns and Runs](/v2.1.0-beta2/en/docs/durable/core/execution-model) is the reference for these objects, and [Turn queues and controls](/v2.1.0-beta2/en/docs/durable/core/turn-controls) describes the states of a Turn.

## View 2: the roles that do the work

Four roles carry out the work. They are roles, not services: all four can live in one process, and each can be moved into its own deployment when it needs separate capacity, network access or credentials.

```mermaid
flowchart LR
    Client["Frontend or<br/>business service"] -->|"submit, control, read"| API["API"]
    API -->|"committed events"| Client
    API <--> Backend[("Backend")]
    Brain["Brain"] <-->|"claim with a lease,<br/>commit checkpoints and events"| Backend
    Brain -->|"tool commands"| Hands["Hands"]
    Hands -->|"status and results"| Brain
    Brain <--> Model["Model"]
    Hands <--> Tool["Sandbox or<br/>business system"]
```

| Role | Responsibility | In code | What it must not lose |
| --- | --- | --- | --- |
| **API** | Accepts submissions and controls, and serves snapshots and events. It never runs an agent | A `DurableRuntime` built with a backend and definition metadata, without calling `start()`, or the same runtime that also acts as Brain | Nothing of its own. It is stateless and reads the Backend |
| **Backend** | The record of truth: Sessions, Threads, Turns, receipts, public events, checkpoints and leases | `LocalBackend` on SQLite for one host, `PostgresBackend` for several hosts | Everything. Recovery is possible only for what was committed here |
| **Brain** | Claims a ready Turn under a lease, builds the agent, calls the model, decides on tools and commits progress | A `DurableRuntime` with `.harness(name, version, adapter)` on which `start()` was called | Nothing of its own. Another Brain continues from the Backend after the lease expires |
| **Hands** | Executes tool commands where their resources are, and reports status and results under the command's execution ID | A direct `Executor`, or a `WorkerRuntime` embedded or deployed separately | Its ledger of accepted commands, so that a restarted worker does not start the same command twice |

A Brain holds a Turn through a lease, 30 seconds by default, and renews it while it works. If the Brain stops, the lease runs out and another Brain with the same agent definition claims the Turn. A write from the earlier owner that arrives late is rejected. This is what "takeover" means throughout these pages, and it requires that more than one Brain can reach the Backend, which SQLite does not offer. [Deployment topologies](/v2.1.0-beta2/en/docs/durable/deployment) compares the arrangements.

## Where the two views meet

One Turn that calls one tool passes through every role. The diagram marks what is written to the Backend, because that decides what survives an interruption at each point.

```mermaid
sequenceDiagram
    participant C as Client
    participant A as API
    participant B as Backend
    participant R as Brain
    participant H as Hands
    C->>A: submit(requestId, input)
    A->>B: record Turn, input and receipt
    A-->>C: turn ID
    R->>B: claim the Turn with a lease
    Note over R: Run 1 starts
    R->>R: model request
    R->>B: commit the model reply and checkpoint
    R->>B: commit the tool intent with its execution ID
    R->>H: tool command
    H->>H: execute
    H-->>R: result
    R->>B: commit the result and checkpoint
    R->>R: model request with the result
    R->>B: commit the final message, Turn SUCCEEDED
    B-->>A: committed events
    A-->>C: events, final state
```

The client holds a turn ID from the third arrow onward and needs nothing else to find the task again. Every later arrow into the Backend is a point from which a replacement can continue. Between two such points, work may be repeated: a model reply that was not committed yet is requested again. A tool whose intent was committed is looked up by its execution ID instead of being started a second time, provided the tool can answer that lookup. [Interruptions and recovery](/v2.1.0-beta2/en/docs/durable/recovery) goes through each point.

## The smallest integration

An application needs three things to run its agent under Durable. None of them requires a message queue, a separate worker or a `HarnessAgent`.

| You provide | With | Notes |
| --- | --- | --- |
| An agent definition | `AgentScopeAdapter.forReAct(factory, tools)` for a `ReActAgent`, or `forHarness(...)` for a `HarnessAgent` | The factory returns a new builder for every invocation. Model, instructions, tools and permissions stay as you configured them |
| A Backend | `LocalBackend.open(directory)` | SQLite and an object directory. One host at a time. Switch to `PostgresBackend` when a second host must be able to take over |
| A runtime | `DurableRuntime.builder().backend(backend).harness(name, version, adapter).build()`, then `start()` | This one object is API and Brain. Tools run in the same process unless you route them to Hands |

```java
var adapter = AgentScopeAdapter.forReAct(
        binding -> ReActAgent.builder().name("assistant").model(model), Map.of());
var backend = LocalBackend.open(Path.of("./durable"));
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "v1", adapter).build();
runtime.start();

var session = runtime.createSession(new SessionKey("app", "conversation-1"), "assistant");
var turn = session.submit("request-1", "Describe this workspace.");
```

The [Quick Start](/v2.1.0-beta2/en/docs/durable/quickstart#step-3-connect-your-own-agent) has the complete method with imports, an event subscription and a wait.

What changes for the agent itself is small. It is built by the factory for each invocation instead of being held by your code. Its conversation is stored per Thread in the Backend. A tool that asks for approval no longer blocks a caller. It parks the Turn until someone answers. Code that used `agent.call(...)` and waited for the reply now submits a Turn and either waits on it or returns its ID.

### What you add later, and why

| When you need | Add | Page |
| --- | --- | --- |
| A second host that takes over after a failure | `PostgresBackend` shared by the hosts | [Production storage](/v2.1.0-beta2/en/docs/durable/deploy/storage) |
| Clients over HTTP and SSE | A Spring Boot starter and `publicApi` routes | [Public API](/v2.1.0-beta2/en/docs/durable/core/public-api) |
| Tools that run in a private network, a sandbox or on other machines | A Hands worker and tool bindings | [Long-running tools](/v2.1.0-beta2/en/docs/durable/core/async-tools) |
| Scheduling by message queue instead of polling the database | RocketMQ | [Deploy with RocketMQ](/v2.1.0-beta2/en/docs/durable/deploy/rocketmq) |
| A router that delegates to worker agents | Job tools and subagent declarations | [Super Agent](/v2.1.0-beta2/en/docs/durable/super-agent/index) |

## What Durable does not do

Durable records progress and continues from it. It does not make an external action happen exactly once. If a tool started a payment and the process stopped before the outcome was recorded, Durable asks the tool by execution ID. When the tool cannot answer, the outcome stays `UNKNOWN` until someone verifies it. It does not undo actions that already took effect when a Turn is cancelled or a Thread is forked. And it does not authorize users: your application decides who may see a Session and who may answer an approval.
