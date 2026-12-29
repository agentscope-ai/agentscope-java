---
title: "Deploy and start a conversation"
description: "Start the example with Docker Compose, create a session in Web Chat and follow the same task from the CLI."
zh_link: /dev/zh/docs/durable/applications/managed-agents/quickstart
---

Use the [self-hosted example](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/managed-agents) from this repository. Its demo model returns preset answers and needs no model key. You will use two clients to verify that retrying a request admits a single task.

## Start the local deployment

Prepare JDK 21, Maven, Go 1.26, Node.js 22.13 or later, pnpm 11, Python 3, Make, Docker Compose v2 and an extracted RocketMQ 5.5.1 binary distribution. Start in the repository root and replace `ROCKETMQ_DIST` with the absolute path to the distribution. Run subsequent commands from `agentscope-examples/managed-agents`.

```bash
cd agentscope-examples/managed-agents
make install
ROCKETMQ_DIST=/absolute/path/rocketmq-all-5.5.1-bin-release tools/managed-native.sh init
tools/managed-native.sh build
tools/managed-native.sh up -d --wait --wait-timeout 300
tools/managed-native.sh sdk-info
```

`build` builds the console, clients and service images. The Java services use the `managed-agents` Maven profile and the Durable modules in this checkout. Use `sdk-info` to verify the dependencies running in Agent Service and Tool Worker. If the default port is busy, set `GATEWAY_PORT` before `init` and adjust the console URL.

<Warning>
A new local installation uses `admin` / `admin`. Existing installations keep their password. Use demo credentials only on loopback. Before exposing a shared service, follow the [deployment guide](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/managed-agents/deploy/README.md) to set up identities, credentials and access controls.
</Warning>

## Create and configure an assistant

1. Open [Work → Chat](http://127.0.0.1:18080/work/chat), sign in and choose your personal **Namespace**. Select **Create Agent** on first use. The platform provisions an execution environment, memory store and published workspace for `Assistant`.
2. Create a session with the default model and note its ID. Creating a session records its bindings. Send a message to start a task and receive a reply.
3. Select the agent name in the chat header or go to **Design → Agents** to manage the definition. Return to Chat to reopen the original session.

| What to change | Console location | How to verify |
| --- | --- | --- |
| Model providers and available models | **Resources → Models** | Add a provider or select **Sync models** and check the model list |
| Default model and instructions | **Definition → Behavior** | Start a session with the published version and check the version and model in the header |
| Skills, tools, MCP and workspace files | **Definition → Edit workspace & memory** | Publish and apply the changes, then check which tools a new session offers |
| Default environment and memory store | **Runtime** | Check the execution environment and the user's access to memory |

For natural language tasks, configure a model that supports the tools you need. Selecting a model when creating a session lets you try it without changing the agent default.

See [Publish agents and manage memory](/dev/en/docs/durable/applications/managed-agents/resources) for details.

## Continue the same session in a terminal

The **CLI** tab in Chat provides the current endpoint, namespace and session ID. In another terminal, open the same example directory and sign in as the same user. Replace `SESSION_ID` with the ID from Web Chat. The commands below select the local deployment. Adjust `AGENTSCOPE_URL` first if you changed the port.

```bash
export AGENTSCOPE_BACKEND=managed
export AGENTSCOPE_URL=http://127.0.0.1:18080
sed -n 's/^CONTROL_PLANE_BOOTSTRAP_PASSWORD=//p' deploy/local/.env |
  tools/managed-native.sh cli login --user admin

tools/managed-native.sh cli open SESSION_ID
tools/managed-native.sh cli send "Hello" --request welcome-01
tools/managed-native.sh cli status
```

Repeat the exact same `send` command. Both receipts should refer to the same Turn and Web Chat should show a single submission. Use a fresh request ID for a new message. Run `tools/managed-native.sh cli watch`, then send a message in Web Chat. The terminal should show the update. Ctrl+C ends only the subscription.

## Stop or upgrade

`tools/managed-native.sh down` stops the services and preserves their volumes. After `up -d --wait`, open the original session by ID. When upgrading, rebuild the services together and check the database migration jobs. Device tools require control plane migration `0015_device_capabilities`. Existing pairings retain read-only access.

Next, [integrate the Session API](/dev/en/docs/durable/applications/managed-agents/sessions) or [register your computer to run tools](/dev/en/docs/durable/applications/personal-agent/collaboration).
