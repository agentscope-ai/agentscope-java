---
title: "Separate Brain and Hands"
description: "Run tools in a separate environment, free Brain capacity during long operations, and return results over SSE/HTTP or RocketMQ."
zh_link: /dev/zh/docs/durable/deployment/brain-and-hands
---

Some tools need access to private services, dedicated credentials, or sandboxes. Others run much longer than model requests. Assign those tools to a separate **Hands Worker** so that inference and tool execution can scale independently. Other tools can still run [in the application process](/dev/en/docs/durable/deployment/in-process).

**Brain** is an application instance that embeds `DurableRuntime`. It runs the agent loop, calls the model, and applies the Harness permission policy before dispatching tools. **Hands** runs tools in an environment with access to the required network, credentials, and workspace. Both sides share a tool contract. Only Hands needs the implementation and credentials for the target system.

If you already have a job service, an [Executor](/dev/en/docs/durable/features/tool-execution#connect-an-existing-job-service) can submit jobs, save their IDs, and track results directly. The two deployments below use independent Hands Workers.

Before splitting a deployment, see [how a Turn spans instances](/dev/en/docs/durable/internals/brain-and-hands) to identify what the replicas need to share.

## How both sides continue the same call

1. **Brain records and dispatches the call.** Before dispatch, the Runtime saves the tool call, its `executionId`, and the agent's recovery position. Hands records the call under this ID in its durable execution ledger before running it in the assigned environment.
2. **The Turn waits while Brain handles other requests.** After asynchronous handoff, Brain can end the current Run and free the execution slot for ready work on other Threads. The waiting Turn stays at the head of its own Thread. Later requests on that Thread remain queued.
3. **Hands returns the result.** The Runtime saves it under the original execution ID. Once all required results are available, any compatible Brain can claim the same Turn, apply results to the original calls in a new Run, and continue reasoning.

If Brain goes offline while the Turn waits, Hands can continue the work it accepted. If Hands also restarts, a replacement Worker needs the original ledger and access to the job or workspace. When the outcome of an external operation is uncertain, [verify the original operation](/dev/en/docs/durable/features/interruption-recovery#tool-execution-and-result-delivery) before repeating it.

In both deployments, users can submit requests through the public Agent API and follow progress through [Session SSE](/dev/en/docs/durable/features/session-events). **The diagrams below focus on tool traffic.** Both sides use PostgreSQL for separate records of Turn progress and tool execution. Separate databases also work as long as replicas of each role share their respective records.

## SSE/HTTP deployment

Use outbound connections from Hands when tool hosts run on a private network or you want to reuse existing HTTP infrastructure. Tool hosts do not need an inbound listening port.

![Hands opens an SSE connection to a private endpoint on Brain. Brain streams commands to Hands, which posts receipts and results over HTTP.](/imgs/durable-deployment/hands-sse-en.svg)

**How a request reaches Hands.** The Agent API writes a Turn to PostgreSQL. Brain scans for ready work and acquires a lease. A Hands Worker opens a private SSE connection and receives tool commands over it. Hands posts a receipt after recording acceptance, then posts the result when the tool finishes.

**How delivery resumes.** Hands reconnects after a disconnect. A command without a receipt can be delivered again once its delivery lease expires. Hands recognizes the original `executionId`. If Brain has yet to acknowledge a saved result, Hands resends it from the ledger. Closing the user's page only closes that user's Session stream.

[Configure the private SSE endpoint and Worker](/dev/en/docs/durable/deployment/sse-and-mq#worker-initiated-sse) · [Run the two-process sandbox example](/dev/en/docs/durable/features/tool-execution#deploy-a-sandbox-tool-on-independent-hands)

## RocketMQ deployment

Use RocketMQ when you already operate a cluster, need to buffer bursts of tool calls, or want to scale Worker pools separately by tool type.

![Brain sends tool commands and cancellations on separate RocketMQ topics. Hands returns status and results on the updates topic.](/imgs/durable-deployment/hands-rocketmq-en.svg)

**How a request reaches Hands.** When message-driven Turn scheduling is also enabled, the Agent API writes the Turn to PostgreSQL and publishes a readiness message after commit. Brain receives it and acquires a database lease. For tool calls, Brain sends requests to the command topic. Hands records acceptance before acknowledging consumption and sends final results or outcomes that require reconciliation through the updates topic. The control topic carries cancellations. Brain reads saved state for queries.

**How backlogs and redelivery work.** The broker buffers commands while the database retains each Turn and its recovery position. Hands recognizes duplicate commands by execution ID. Brain handles duplicate updates by execution ID and sequence number. A broker acknowledgement means the queue received the command. Hands still has to return the tool result for Brain to save and apply.

**Turn scheduling and tool transport are independent choices.** Brain can keep scanning the database for ready Turns when only tool traffic uses RocketMQ. Configure `RocketMqTurnScheduler` separately to drive Turn scheduling with readiness messages.

[Configure topics, groups, and executors](/dev/en/docs/durable/deployment/sse-and-mq#rocketmq-execution) · [Schedule Turns](/dev/en/docs/durable/deployment/sse-and-mq#schedule-turns) · [RocketMQ and MCP example](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/brain-hands/mcp-tool)

## Verify handoff and recovery

In a test environment, submit a request that starts a long tool call. Once Hands accepts it and the Turn enters `WAITING`, stop the original Brain. Keep Hands and storage running. Start a compatible Brain against the same backend and call `turn.getToolExecution(executionId)` on the original Turn to inspect these fields.

| Check on the original Turn | Expected result |
| --- | --- |
| `callId()` and `executionId()` | Both identifiers match their values before the handoff. |
| `status()` and `applied()` | A successful tool can show `SUCCEEDED` and `false` before the agent uses the result. Once the result enters context, `applied()` becomes `true`. |
| `origin()` and `appliedAt()` | The first identifies the Run and Step that produced the call. The second records where the agent applied its result. They can belong to different Runs after recovery. |

If the Turn is still waiting, check for other outstanding tools or approvals in the same round. See [rolling updates and troubleshooting](/dev/en/docs/durable/deployment/sse-and-mq#rolling-updates-and-troubleshooting).
