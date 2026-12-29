# Managed Agents

A Java Agent platform powered by AgentScope Durable. Managed Agents owns configuration, authorization and platform resources; Durable owns execution state, recovery and execution protocols.

[中文](README_zh.md) · [Multi-client examples](../personal-agent/README.md)

## Run locally

Start at the repository root. Install JDK 21, Maven, Go 1.26, Node.js 22.13+, pnpm 11, Python 3 and Docker Compose v2. Point `ROCKETMQ_DIST` at an extracted RocketMQ 5.5.1 binary release. The launcher uses `-Pmanaged-agents` to build the platform and Durable from the same checkout. The default Maven build omits the platform.

```bash
cd agentscope-examples/managed-agents
make install
ROCKETMQ_DIST=/absolute/path/rocketmq-all-5.5.1-bin-release tools/managed-native.sh init
tools/managed-native.sh build
tools/managed-native.sh up -d --wait --wait-timeout 300
tools/managed-native.sh sdk-info
```

Open [Chat](http://127.0.0.1:18080/work/chat). A fresh local stack uses `admin` / `admin` and an offline test model. Set `GATEWAY_PORT` before `init` to choose another port. Run `tools/managed-native.sh down` to stop the services and retain data volumes.

## Architecture

```mermaid
graph LR
    Clients[Web Chat · CLI · ACP · SDK] --> Gateway
    Gateway -->|Console · Resources| CP[Control Plane]
    Gateway -->|Sessions · SSE| AS[Agent Service + Durable]
    CP <-->|RocketMQ| AS
    AS <-->|RocketMQ| W[Tool Worker]
    CP --> DB[(PostgreSQL)]
    AS --> DB
```

Agent Service embeds [AgentScope Durable](../../agentscope-durable/) to run and resume Turns. Web Chat, the CLI and ACP access the platform through the [TypeScript SDK](sdk/typescript/). Java applications can use the [Java SDK](sdk/java/README.md) or call the HTTP API directly.

[Gateway](gateway/) provides one endpoint for all clients. It routes the console, management APIs and webhooks to Control Plane and sends `/v1/sessions` and its subpaths, including SSE, directly to Agent Service. The [frontend](control-plane/console/) is built into the same Go service image.

Agent Service manages Sessions and delivers events. For an already authenticated owner, the first Session can start while Control Plane is down if the Agent version and its grants are already available locally. The management index catches up through RocketMQ. See [Session ownership](docs/durable-reconstruction.en.md#session-ownership).

Open [Work → Chat](http://127.0.0.1:18080/work/chat) in the console to create an Agent, resume a shared conversation or review tasks. Use **Namespace** to switch workspaces. Existing `/personal` and `/personal.html` links open the same conversation in Chat.

Select a managed conversation in **Chat**. The **CLI**, **Agent SDK**, **ACP** and **App** tabs show how to continue it from a terminal, an application, an editor or a phone. **Web Chat** retains your draft while you switch tabs. To track an outcome separately, choose **Create issue** in an active, non-shared conversation. The issue links back to the conversation without copying messages or changing access. See the [multi-client guide](../personal-agent/README.md).

In **Resources → Models**, administrators add providers and model aliases. Open **Agents → Definition → Behavior** to select a model and edit instructions. Select **Edit workspace & memory** to publish a draft, apply a revision or edit memory documents. In Chat, click the Agent name to open its definition. A model selected when starting a conversation applies only to that session.

- [Architecture and supported scope](docs/durable-reconstruction.en.md)
- [API quickstart](docs/api-quickstart.en.md)
- [API reference](docs/api-reference.en.md)
- [Deployment](deploy/README.en.md)

Agent Service runs the session API and AgentScope Harness in one Spring Boot process. The `platform` package handles business operations, `execution` defines their interfaces, and `execution.agentscope` assembles the embedded SDK. Tool Worker runs independently and exchanges tool requests and results over RocketMQ. Hosted/External runtimes and Go Team/Workflow remain independent platform capabilities.

## Package names and upgrades

Apply the control plane migration `0015_device_capabilities` during upgrade. Existing devices retain read-only access. Pair a personal device with explicit tool capabilities. The platform binds the device and allowed tools when creating a session. Agent Service handles approvals. Tool Worker dispatches approved work to that device and collects the result. If the device lease expires during a write, command or MCP operation, verify the outcome before retrying.

Java modules use `io.ma.managed` as their Maven group and package prefix. The console and DSH plugin use the `@ma` npm scope. Rebuild Java clients with the new coordinates and imports. If you collect timing data with JFR, update your event filters to `io.ma.ManagedStage` and `io.ma.GatewaySessionRoute`.

The optional Kubernetes operator uses `managed.ma.internal/v1alpha1`. Before switching API groups, export existing custom resources and plan a controlled migration of resource references, labels, and finalizers. Installing the new CRDs does not migrate existing resources. Keep the original CRDs until the migration has been verified.
