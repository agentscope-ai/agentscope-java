---
title: "Personal Agent"
sidebarTitle: "Overview"
description: "Choose local or managed execution, share work across the SDK, CLI, editor and Web Chat, and decide which tools may use a personal device."
zh_link: /dev/zh/docs/durable/applications/personal-agent
---

**Personal Agent lets one assistant keep working across the tools you use.** Submit a request from the terminal, close it, check progress in your editor and return when a tool needs approval. To follow work from other devices or invite a teammate, run the assistant on [Managed Agents](/dev/en/docs/durable/applications/managed-agents).

The [Personal Agent example](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/personal-agent/README.md) includes a TypeScript SDK, CLI and ACP editor integration. **Choose the client, the location of the agent loop and the device that runs a tool independently.**

![CLI, ACP and applications use the Personal Agent SDK to select a local Java process or the managed platform. Web Chat uses the platform, which can delegate approved tools to a paired device.](/imgs/durable-applications/personal-modes-en.svg)

## Choose where to run

| Goal | Where the agent runs | Where sessions live | Where to continue |
| --- | --- | --- | --- |
| Work on files on your computer | Local Java process | Local SQLite | CLI, SDK or ACP editor on the same computer |
| Work across devices or invite a teammate to approve a task | Hosted Agent Service | Platform storage | Authorized Web Chat, CLI, SDK or ACP clients |
| Work away from your computer but occasionally use its tools | Hosted Agent Service, with approved tool requests sent to the computer | Original managed session | Follow from any authorized client. The assigned device must be online for its calls |

In local mode, the agent loop, tool scheduling and recovery run on your computer. If you choose a hosted model, the Harness sends the relevant context to the model provider. In managed mode, you can use platform tools alone. Pair a device only for work that needs it.

## Reopen a task or start new work?

- **Changing clients**. Select the same backend and identity and open the session ID. The new client reads a snapshot of committed messages, outstanding tool calls and approvals, then subscribes to changes. Disconnecting leaves tasks running.
- **Changing topics**. A new session has independent conversation history. It can reuse preferences, memory and skills within its permissions. Long-term memory stores preferences and facts. Durable records progress and results for each task.
- **Changing execution environments**. Local and managed sessions use separate storage. Switching `--backend` changes the connection target. [Review and transfer completed exchanges](/dev/en/docs/durable/applications/personal-agent/sdk) to start new work in the destination session. Active tools and approvals stay in the source.

## Run several tasks together

Separate sessions can run concurrently. New questions on the main conversation normally queue. Send a correction to the active Turn when you need to adjust ongoing work. A local assistant delegates work to child Threads. Managed roles can run in child Sessions. The main conversation can track them. The [delegation strategy](/dev/en/docs/durable/applications/super-agent) determines when the parent waits and collects results.

<CardGroup cols={2}>
  <Card title="Run locally" icon="laptop" href="/dev/en/docs/durable/applications/personal-agent/local">
    Create an assistant and resume a pending approval across a process restart.
  </Card>
  <Card title="Collaborate across devices" icon="users" href="/dev/en/docs/durable/applications/personal-agent/collaboration">
    Continue in Web Chat, a terminal or an IDE and authorize local tools.
  </Card>
  <Card title="SDK and session handoff" icon="code" href="/dev/en/docs/durable/applications/personal-agent/sdk">
    Choose a backend, publish settings and transfer completed exchanges.
  </Card>
  <Card title="Build a multi-client app" icon="window-restore" href="/dev/en/docs/durable/applications/personal-agent/build-client">
    Use the Durable Java API for snapshots, approvals and client callbacks.
  </Card>
</CardGroup>
