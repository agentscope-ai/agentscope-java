---
title: "Managed Agents"
sidebarTitle: "Overview"
description: "Host agents with AgentScope Durable and share recoverable sessions across Web Chat, terminals and business applications."
zh_link: /dev/zh/docs/durable/applications/managed-agents
---

**Managed Agents is a self-hosted platform for running agents.** Teams publish agents in the console and configure models, tools, memory and member access. Users can start work in Web Chat, follow it from a terminal or open the same session in a business application. Accepted work continues after the client closes.

For a shared service, [deploy the platform and start a conversation](/dev/en/docs/durable/applications/managed-agents/quickstart). To run an assistant in a project on your computer, start with [local Personal Agent](/dev/en/docs/durable/applications/personal-agent/local).

## Which component handles a request?

![Gateway routes clients to the control plane and Agent Service. Agent Service embeds the Harness and Durable SDK and dispatches tools to a separate Tool Worker through RocketMQ.](/imgs/durable-applications/managed-platform-en.svg)

Every client uses the same Gateway address. The operation determines which service handles it.

| Operation | Component | What the user sees |
| --- | --- | --- |
| Sign in, manage members and publish agents and workspaces | Control Plane serves the console and management API | New sessions can use published settings |
| Create or open a session, send messages, approve work and subscribe to events | Gateway routes `/v1/sessions` and its child paths directly to Agent Service | Multiple clients can inspect and control the same task |
| Prepare context, call a model and choose tools | AgentScope Harness inside Agent Service | Answers, tool requests and pending decisions appear in the conversation |
| Admit, suspend and recover tasks | Durable SDK in the same process | Clients can check progress after disconnecting and compatible instances can take over |
| Run tools separately | Tool Worker receives requests and returns results through RocketMQ | Tools can use a separate sandbox, a remote service or an authorized [personal device](/dev/en/docs/durable/applications/personal-agent/collaboration) |

PostgreSQL stores platform resources and durable execution records. RocketMQ carries execution notifications, tool requests and results, and changes to configuration and permissions. Agent Service sends session summaries to the control plane asynchronously. The management list can lag behind execution. Query the original session or subscribe to its events to confirm completion.

## What a release, a Session and a Turn retain

**[Publishing an agent](/dev/en/docs/durable/applications/managed-agents/resources)** makes instructions, models and tools available to new sessions. Administrators can edit skills, MCP settings and files in a workspace, review tool permissions, publish the workspace and bind it to an agent. Draft edits leave running work intact.

**Creating a Session** binds an agent version, execution environment and resources. The model has yet to run. When a new version ships, existing sessions keep their bindings. To try a different model or use a different device, create a new session and check its bindings.

**Submitting a message** creates a task called a Turn. The Harness runs the reasoning loop. Durable stores progress, pending interactions and tool results. The client can disconnect while a tool runs or a person reviews a request. When a result arrives, a compatible instance can continue the original Turn from stored state.

Current permissions still govern tool access. Pinning an agent version does not preserve revoked access. Grant access to an agent and membership in a specific session separately.

## Choose how to integrate

- A business application uses the [platform Session API](/dev/en/docs/durable/applications/managed-agents/sessions) to associate business records with sessions, show authorized progress and collect approvals. The platform runs agents and recovers tasks.
- [Personal Agent](/dev/en/docs/durable/applications/personal-agent) uses this service in managed mode. Clients can share an account and a session without running an agent process on every device.
- Use the [Super Agent](/dev/en/docs/durable/applications/super-agent) pattern to divide work among concurrent subagents. Reasoning and delegation remain on the execution side.
- An existing application can also [embed the Durable SDK](/dev/en/docs/durable/applications/managed-agents/custom-service) and provide its own service endpoints, authentication and release process.
