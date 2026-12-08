---
title: AgentScope Harness Overview
sidebarTitle: Overview
description: Build agents that keep working with Harness, then connect them to business applications, execution environments, and service APIs.
zh_link: /v2.1.0-beta2/zh/docs/index
---

<Note>
This is the 2.1.0-beta2 documentation snapshot. For the stable series, see the [2.0.5 documentation](/v2.0.5/en/intro).
</Note>


**AgentScope 2.0 is an open-source framework for building agents that use models, tools, and business data to carry out tasks.** You can build a conversational assistant or an agent that researches information, works with files, runs code, delegates subtasks, and waits for human confirmation before continuing.

Configure a shared Builder at application startup, then create a new Agent with `builder.build()` for each request and close it after execution. Stable identities and persistent storage keep the conversation across instances. Start with the [Quickstart](/v2.1.0-beta2/en/docs/quickstart).

This documentation covers the Java version. Embed an Agent in an existing Java or Spring Boot application, start with a single call, and add context management, workspaces, persistent sessions, and collaboration as needed.

## What you can build

For customer support, knowledge lookup, and business assistance, combine conversation history, retrieved material, and current business data to answer questions. Tools can query orders, update tickets, or call existing systems. Your frontend can show responses, tool activity, and requests that need user input.

For research, data analysis, and code changes, an Agent can read materials in a workspace, make a plan, execute tools, and produce files. Delegate work to subagents when different expertise is useful. The framework also manages growing context, requirements added during execution, and the state needed to continue after an interruption.

For example, an Agent that analyzes customer feedback could read team guidelines, check facts through business tools, delegate product-line analysis to subagents, and produce a report. Users can add priorities along the way, confirm before the report is sent, or leave the page and return to its progress. **Harness combines the runtime capabilities behind these steps so developers can focus on business goals, tools, and execution boundaries.**

## How Harness keeps an Agent working

The ReAct loop—reason, execute tools, observe results—is the foundation of AgentScope Harness. `ReActAgent` provides reasoning, tools, permissions, and middleware. `HarnessAgent` combines workspace, context, and session management around the same loop, supporting continued execution in the three areas below. Start with `HarnessAgent` and configure the capabilities your application needs; see [Harness architecture](/v2.1.0-beta2/en/docs/harness/architecture).

### Keep track of long-running tasks

For code repairs, research, and other multi-step work, enable Todo to track progress. Add Plan Mode to investigate and write a plan before obtaining user confirmation to execute it. Independent work can run in subagents, synchronously or in the background. Plans, todos, and subtasks retain their state so later execution can follow up on unfinished work. When acceptance criteria matter, the application can also record task requirements and actual verification results to inform the next step.

Native Thread journals retain messages, tool facts and checkpoints. [Durable](/v2.1.0-beta2/en/docs/durable/index) admits, queues and recovers persistent tasks; frontends observe its public snapshots and events.

### Manage context and control what the model sees

Before each model request, Harness assembles stable instructions, conversation history, current task state, and reference material. The workspace provides project rules, memory, knowledge, and Skills; dynamic sources supply current business facts at each reasoning step. Configure sources, priorities, and budgets to keep the input relevant to the current work. Memory and external material are treated as references; the application still checks permission to read business data.

As tasks grow, Harness saves oversized tool results to files, selects material within the context budget, and uses structured compaction to retain goals, key findings, and next steps. The model works with this smaller context while Thread journal retains the complete execution history. Long-term memory carries useful information across sessions. See [context management](/v2.1.0-beta2/en/docs/harness/context), [workspaces](/v2.1.0-beta2/en/docs/harness/workspace), and [memory](/v2.1.0-beta2/en/docs/harness/memory).

### Execute tools with explicit controls

Java tools and MCP connect model requests to files, code, and business systems. The application configures available tools; the permission system uses rules, the current mode, and actual arguments to allow, deny, or request user confirmation. Operations requiring approval or execution by an external system can remain pending until a response arrives, then reasoning continues.

For code and commands, configure Docker or a remote sandbox and choose isolation by user or session. Tool implementations and execution backends enforce the actual file, network, and resource boundaries. Typed events and session logs expose tool calls, results, and approvals for display and tracing. See [tools](/v2.1.0-beta2/en/docs/building-blocks/tool), [permissions and human input](/v2.1.0-beta2/en/docs/building-blocks/permission-system), and [sandboxes](/v2.1.0-beta2/en/docs/harness/sandbox).

## Extend and deploy in your application

Model extensions connect different providers, with model selection, retries, and fallback strategies to suit each task. A shared message structure carries text, images, files, and tool results. Java tools and MCP connect business capabilities, while Middleware lets you add dynamic context, model-call policies, auditing, or tool checks. See [models](/v2.1.0-beta2/en/docs/building-blocks/model), [tools](/v2.1.0-beta2/en/docs/building-blocks/tool), and [Middleware](/v2.1.0-beta2/en/docs/building-blocks/middleware).

For multiple users and replicas, assign stable user and session identities, choose workspace isolation, and use persistent backends accessible to each replica. Workspace's Filesystem can connect to shared storage, and Thread journal supports alternative backends. Native session writes use leases and writer fencing to control concurrency. Sandbox lifecycle and recovery depend on the selected execution backend. See [Going to production](/v2.1.0-beta2/en/docs/others/going-to-production) for deployment and storage choices.

## Where to start

Choose the entry point closest to your current needs, then add capabilities as the application grows:

| Your goal | Start here |
| --- | --- |
| Get a first reply from an empty Maven project, then add a second turn, live output and a tool | [Quickstart](/v2.1.0-beta2/en/docs/quickstart) |
| Build one small application and see what each user and session can reach | [Tutorial: a notes assistant](/v2.1.0-beta2/en/docs/harness/tutorial) |
| Understand what happens inside one request | [Harness architecture](/v2.1.0-beta2/en/docs/harness/architecture) |
| Know what is stored where, and what continues after a restart or on another replica | [State and recovery](/v2.1.0-beta2/en/docs/harness/state) |
| Find out why the model no longer sees an earlier result | [Model input and context management](/v2.1.0-beta2/en/docs/harness/context#where-one-large-tool-result-ends-up) |
| Delegate work to subagents and collect background results | [Subagent](/v2.1.0-beta2/en/docs/harness/subagent#one-delegation-from-start-to-finish) |
| Run several replicas, order requests for one session, and troubleshoot | [Going to production](/v2.1.0-beta2/en/docs/others/going-to-production) |
| Run work as a persistent task with queues, guidance, interactions and takeover | [Durable](/v2.1.0-beta2/en/docs/durable/index), which runs a `ReActAgent` or a `HarnessAgent` |

For upgrades from 1.x, read the [V1 Migration Guide](/v2.1.0-beta2/en/docs/change-log). See [Release Notes](/v2.1.0-beta2/en/docs/others/release-notes) for individual versions.
