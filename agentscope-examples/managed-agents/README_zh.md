# Managed Agents

AgentScope Durable 驱动的 Java Agent 平台。配置、授权、平台资源留在 Managed Agents；状态、恢复和执行协议由 Durable 统一提供。

[English](README.md) · [多端客户端](../personal-agent/README_zh.md)

## 本地部署

在仓库根目录开始。准备 JDK 21、Maven、Go 1.26、Node.js 22.13+、pnpm 11、Python 3、Docker Compose v2 和解压后的 RocketMQ 5.5.1 二进制包。将下面的路径替换为实际目录。Maven 通过 `-Pmanaged-agents` 构建当前仓库的 Durable 和平台，默认构建不包含这组服务。

```bash
cd agentscope-examples/managed-agents
make install
ROCKETMQ_DIST=/absolute/path/rocketmq-all-5.5.1-bin-release tools/managed-native.sh init
tools/managed-native.sh build
tools/managed-native.sh up -d --wait --wait-timeout 300
tools/managed-native.sh sdk-info
```

打开 [Chat](http://127.0.0.1:18080/work/chat)，新建的本地环境使用 `admin` / `admin` 登录，默认使用离线测试模型。端口被占用时，在 `init` 前设置 `GATEWAY_PORT`。运行 `tools/managed-native.sh down` 停止服务并保留数据卷。

## 组件与分工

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

Agent Service 在进程内使用 [AgentScope Durable](../../agentscope-durable/) 执行和恢复 Turn。Web Chat、CLI 和 ACP 通过 [TypeScript SDK](sdk/typescript/) 访问平台。Java 应用可以使用 [Java SDK](sdk/java/README_zh.md) 接入，也可以直接调用 HTTP API。

[Gateway](gateway/) 为所有客户端提供统一入口。控制台、管理 API 和 Webhook 由 Control Plane 处理，`/v1/sessions` 及其子路径（含 SSE）由 Gateway 直接路由到 Agent Service。前端源码在 [control-plane/console/](control-plane/console/)，构建产物由同一个 Go 服务托管。

Agent Service 负责创建和管理会话、推送事件。版本和授权已下发时，登录仍有效的所有者可以在控制面停机期间创建首个会话。管理索引通过 RocketMQ 异步更新。详见[会话管理与故障边界](docs/durable-reconstruction.md)。

在控制台的 [Work → Chat](http://127.0.0.1:18080/work/chat) 中创建 Agent、继续共享会话或查看任务。通过 **Namespace** 切换工作空间。旧的 `/personal` 和 `/personal.html` 链接会在 Chat 中打开原会话。

在 **Chat** 中选中托管会话，切换到 **CLI**、**Agent SDK**、**ACP** 或 **App**，查看如何从终端、应用、编辑器或手机接续。切换时 **Web Chat** 保留输入草稿。需要单独跟踪交付目标时，可在活跃的非共享会话中点击 **创建 Issue**。Issue 保留来源链接，不复制消息，也不改变会话权限。详见[多端协作指南](../personal-agent/README_zh.md)。

管理员在 **Resources → Models** 管理模型供应商和别名。通过 **Agents → Definition → Behavior** 选择模型、编辑指令。点击 **Edit workspace & memory** 可以发布工作区草稿、应用版本或维护记忆文档。Chat 顶部的 Agent 名称直接链接到它的定义页。新建会话时选择的模型只对本次会话生效。

- [架构与支持边界](docs/durable-reconstruction.md)
- [API 入门](docs/api-quickstart.md)
- [API 参考](docs/api-reference.md)
- [部署](deploy/README.md)

Agent Service 在同一个 Spring Boot 进程里运行会话 API 和 AgentScope Harness。`platform` 包处理业务，`execution` 包定义交互接口，`execution.agentscope` 包装配内嵌 SDK。Tool Worker 独立运行，通过 RocketMQ 收取工具任务、交回结果。Hosted/External 运行方式及 Go Team/Workflow 仍由平台提供。

## 包名与升级

升级时先运行控制面数据库迁移 `0015_device_capabilities`。已配对的设备保留默认只读范围。个人设备可按工具授权。创建会话时，平台固定设备和可调用工具的范围。Agent Service 负责工具审批，Tool Worker 将获准的任务交给指定设备并回收结果。设备执行写入、命令或 MCP 时若租约到期，先核实实际结果，再决定是否重试。

Java 模块的 Maven 组名和包名前缀为 `io.ma.managed`，控制台和 DSH 插件使用 `@ma` 作为 npm 作用域。已有 Java 客户端需要更新依赖坐标和 import 后重新构建。使用 JFR 采集耗时的应用请同步更新事件过滤器，事件名为 `io.ma.ManagedStage` 和 `io.ma.GatewaySessionRoute`。

可选的 Kubernetes Operator 使用 `managed.ma.internal/v1alpha1`。切换 API 组前，请先导出现有自定义资源，并安排资源引用、标签和终结器的迁移。安装新 CRD 不会自动迁移已有资源，验证迁移结果前请保留原 CRD。
