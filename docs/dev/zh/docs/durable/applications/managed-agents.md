---
title: "Managed Agents"
sidebarTitle: "概览"
description: "部署一套基于 AgentScope Durable 的托管平台，让 Web Chat、终端和业务应用共同使用可恢复的 Agent。"
en_link: /dev/en/docs/durable/applications/managed-agents
---

**Managed Agents 是一套可自部署的 Agent 托管平台。** 团队在控制台发布 Agent，配置模型、工具、记忆和成员权限。用户可以在 Web Chat 发起工作，在终端跟踪进展，也可以把同一段会话接入业务应用。客户端关闭后，平台继续执行已受理的任务。

如果要让团队共用一个服务，可以从[部署平台并开始对话](/dev/zh/docs/durable/applications/managed-agents/quickstart)入手。只想在自己的项目里运行助手，可以直接选择 [Personal Agent 本地模式](/dev/zh/docs/durable/applications/personal-agent/local)。

## 一次请求由谁处理

![客户端通过 Gateway 访问控制面和 Agent Service。Agent Service 内嵌 Harness 和 Durable SDK，通过 RocketMQ 把工具任务发给独立的 Tool Worker。](/imgs/durable-applications/managed-platform-zh.svg)

所有入口使用同一个 Gateway 地址。要判断请求由哪个服务处理，先看它在操作什么。

| 操作 | 处理组件 | 用户能看到的结果 |
| --- | --- | --- |
| 登录、管理成员、发布 Agent 和工作区 | Control Plane 提供控制台和管理 API | 新会话可以使用已发布的配置 |
| 新建或打开会话、发消息、审批、订阅事件 | Gateway 把 `/v1/sessions` 及其子路径直接交给 Agent Service | 多个入口可以查看和操作同一个任务 |
| 组织上下文、调用模型、选择工具 | Agent Service 里的 AgentScope Harness | 模型回答、工具请求和待确认操作出现在会话里 |
| 受理、等待和恢复任务 | 同一进程里的 Durable SDK | 连接断开后仍能查进度，兼容实例可以接手未完成的任务 |
| 执行独立工具 | Tool Worker 通过 RocketMQ 收取任务、交回结果 | 工具可以使用单独的沙箱、远程服务或获授权的[个人设备](/dev/zh/docs/durable/applications/personal-agent/collaboration) |

PostgreSQL 保存平台资源和持久执行记录。RocketMQ 传递执行通知、工具任务与结果，也传递配置和权限更新。Agent Service 将会话摘要异步同步给控制面，因此管理列表可能稍晚更新。需要判断任务是否完成时，查询原会话或订阅它的事件。

## 发布、会话和任务分别保存什么

**[发布 Agent](/dev/zh/docs/durable/applications/managed-agents/resources)** 决定新会话可以选用的指令、模型和工具。管理者可以先编辑工作区里的 Skill、MCP 和文件，检查工具权限后再发布并绑定到 Agent。工作区草稿不会立即改变正在执行的任务。

**创建 Session** 时，Agent Service 绑定具体的 Agent 版本、执行环境和资源。此时尚未调用模型。发布下一版后，原会话仍使用已绑定的配置。若要试用新模型或更换设备，请新建会话并检查绑定。

**提交消息** 才会创建一次任务（Turn）。Harness 运行推理循环。Durable 保存任务进度、待答复的交互和工具结果。等待外部工具或人工确认时，原请求无需保持连接。收到结果后，兼容实例可以从已经保存的状态继续原 Turn。

工具可用范围还受当前权限约束。固定 Agent 版本不会永久保留已撤销的授权。需要多名成员参与时，分别授予使用 Agent 和访问具体会话的权限。

## 平台与应用如何分工

- 业务应用使用[平台会话 API](/dev/zh/docs/durable/applications/managed-agents/sessions)保存业务记录与会话的对应关系，按用户权限展示状态、处理审批。平台负责运行 Agent 和恢复任务。
- [Personal Agent](/dev/zh/docs/durable/applications/personal-agent) 的托管模式使用这套服务。客户端可以复用同一账号和会话，无需在每台设备上启动推理进程。
- 需要多名子 Agent 并行完成工作时，可以使用 [Super Agent](/dev/zh/docs/durable/applications/super-agent) 的分工方式。模型推理和子任务委派仍在执行端进行。
- 已有业务系统也可以[直接嵌入 Durable SDK](/dev/zh/docs/durable/applications/managed-agents/custom-service)，自行定义服务入口、身份校验和发布流程。
