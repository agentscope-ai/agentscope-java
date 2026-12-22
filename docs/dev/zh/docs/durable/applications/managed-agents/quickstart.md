---
title: "部署平台并开始对话"
description: "用 Docker Compose 启动示例平台，在 Web Chat 创建会话，用 CLI 接着查看同一项任务。"
en_link: /dev/en/docs/durable/applications/managed-agents/quickstart
---

本指南使用仓库中的[自部署示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/managed-agents)。默认的演示模型返回预设回答，第一次体验无需配置模型密钥。你可以用两个客户端验证，重复提交同一条请求只产生一个任务。

## 启动本机环境

准备 JDK 21、Maven、Go 1.26、Node.js 22.13 或更高版本、pnpm 11、Python 3、Make、Docker Compose v2 和解压好的 RocketMQ 5.5.1 二进制发行包。在仓库根目录运行以下命令，替换 `ROCKETMQ_DIST` 的值。后续终端命令均在 `agentscope-examples/managed-agents` 目录中执行。

```bash
cd agentscope-examples/managed-agents
make install
ROCKETMQ_DIST=/absolute/path/rocketmq-all-5.5.1-bin-release tools/managed-native.sh init
tools/managed-native.sh build
tools/managed-native.sh up -d --wait --wait-timeout 300
tools/managed-native.sh sdk-info
```

`build` 构建控制台、客户端和服务镜像，Java 服务通过 Maven 的 `managed-agents` profile 使用当前仓库中的 Durable。`sdk-info` 可以核对运行中的 Agent Service 和 Tool Worker 所用的依赖。若默认端口被占用，在 `init` 前设置 `GATEWAY_PORT`，并使用对应的控制台地址。

<Warning>
全新的本机环境使用 `admin` / `admin`。已有环境保留原密码。仅在本机回环地址使用演示凭据。部署共享服务前请阅读[部署指南](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/managed-agents/deploy/README.md)，配置正式身份、密钥和访问边界。
</Warning>

## 创建并配置助手

1. 打开 [Work → Chat](http://127.0.0.1:18080/work/chat)，登录后在 **Namespace** 中选择个人空间。首次使用时点击 **创建 Agent**。平台为默认助手 `Assistant` 准备执行环境、记忆库和已发布的工作区。
2. 新建会话，沿用默认模型。记下会话 ID。创建会话只保存绑定关系，发送第一条消息后才会出现任务和回答。
3. 点击会话顶部的 Agent 名称，或进入 **Design → Agents** 管理定义。回到 Chat 仍能打开原会话。

| 你要调整的内容 | 控制台位置 | 如何验证 |
| --- | --- | --- |
| 模型供应商与可用模型 | **Resources → Models** | 添加供应商或选择 **Sync models**，检查模型选择列表 |
| 默认模型与指令 | **Definition → Behavior** | 选用已发布版本创建新会话，检查顶部的版本和模型 |
| Skill、工具、MCP 与工作区文件 | **Definition → Edit workspace & memory** | 发布并应用修改，再打开新会话核对工具范围 |
| 默认环境和记忆库 | **Runtime** | 核对执行环境和当前用户获准访问的记忆范围 |

要让助手真正处理自然语言任务，请先配置能调用相应工具的模型。只在新建会话时指定模型，可以单独试用某个模型，而不改变助手的默认配置。

更多操作见[发布 Agent 与管理记忆](/dev/zh/docs/durable/applications/managed-agents/resources)。

## 从终端接续原会话

打开 Chat 中的 **CLI** 标签可以取得当前地址、空间和会话 ID。在另一个终端进入同一示例目录，用同一用户登录。将 `SESSION_ID` 替换为刚才的会话 ID。以下命令指定本机托管平台。如已调整端口，请先修改 `AGENTSCOPE_URL`。

```bash
export AGENTSCOPE_BACKEND=managed
export AGENTSCOPE_URL=http://127.0.0.1:18080
sed -n 's/^CONTROL_PLANE_BOOTSTRAP_PASSWORD=//p' deploy/local/.env |
  tools/managed-native.sh cli login --user admin

tools/managed-native.sh cli open SESSION_ID
tools/managed-native.sh cli send "Hello" --request welcome-01
tools/managed-native.sh cli status
```

再执行一次完全相同的 `send` 命令。两次回执应指向同一个 Turn，Web Chat 中只有一次对应提交。要另发一条消息，请使用新的请求 ID。执行 `tools/managed-native.sh cli watch`，然后在 Web Chat 中发一条消息。终端应收到同一会话的变化。按 Ctrl+C 只会停止观察。

## 停止或升级

`tools/managed-native.sh down` 会停止服务并保留数据卷。再次执行 `up -d --wait` 后，按原会话 ID 打开即可。升级平台时同步重建各服务，检查数据库迁移任务是否成功。设备工具需要控制面迁移 `0015_device_capabilities`，原有配对保留默认只读范围。

下一步可将[会话 API 接入业务应用](/dev/zh/docs/durable/applications/managed-agents/sessions)，或把[个人电脑注册为工具执行设备](/dev/zh/docs/durable/applications/personal-agent/collaboration)。
