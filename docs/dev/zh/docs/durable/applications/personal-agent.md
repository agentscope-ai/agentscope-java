---
title: "Personal Agent"
sidebarTitle: "概览"
description: "选择本机或托管模式，用 SDK、CLI、编辑器和 Web Chat 处理同一项工作，并决定哪些工具可以访问个人设备。"
en_link: /dev/en/docs/durable/applications/personal-agent
---

**Personal Agent 让同一个助手在用户熟悉的工作环境里持续处理任务。** 在终端提交请求后，可以关闭终端，在编辑器中查看进度，等工具需要确认时再回来。需要从其他设备访问，或把一段对话交给同事时，可以将助手运行在 [Managed Agents](/dev/zh/docs/durable/applications/managed-agents) 平台。

[Personal Agent 示例](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/personal-agent/README_zh.md)提供 TypeScript SDK、CLI 和 ACP 编辑器接入。**用哪个客户端、在哪里运行 Agent、由哪台设备执行工具，是三个独立选择。**

![CLI、ACP 和应用通过 Personal Agent SDK 选择本机 Java 进程或托管平台。Web Chat 连接托管平台。平台可以把获批的工具交给配对设备。](/imgs/durable-applications/personal-modes-zh.svg)

## 选择运行方式

| 需要完成的工作 | Agent 在哪里运行 | 会话保存在何处 | 从哪里继续 |
| --- | --- | --- | --- |
| 在自己的电脑上处理项目文件 | 本机 Java 进程 | 本机 SQLite | 同一台电脑上的 CLI、SDK 或 ACP 编辑器 |
| 在多台设备间跟进工作，邀请同事审批 | 托管平台的 Agent Service | 平台的持久存储 | 有权限的 Web Chat、CLI、SDK 或 ACP 客户端 |
| 离开电脑后仍要推进任务，偶尔需要本机工具 | 托管平台，本机只接收获准的工具请求 | 原托管会话 | 用任意获授权的入口跟进，工具仍需指定设备在线 |

本机模式把推理循环、工具调度和恢复放在本机。选择在线模型时，Harness 仍会把相应的上下文发送给模型服务。托管模式可以只使用平台工具，只有需要访问个人设备时才需要配对。

## 重回原任务，还是开始新工作

- **换客户端**时，选择相同的后端和身份，再打开原会话 ID。新客户端读取快照，看到已提交的消息、等待中的工具和审批，再订阅后续事件。断开连接不会取消任务。
- **换话题**时，新建会话可以获得独立的对话历史。只要新会话有相应权限，就可以复用助手的偏好、记忆和 Skill。长期记忆保存偏好和事实，Durable 保存每项任务的进度和结果。
- **换执行环境**时，本机和平台各自保存会话。切换 `--backend` 只改变连接目标。可以[预览并接续已完成的对话](/dev/zh/docs/durable/applications/personal-agent/sdk)，在目标会话提交下一项任务。正在执行的工具和审批留在原处。

## 多项工作如何同时推进

不同会话可以并行运行。同一主对话里的新问题通常排队，补充要求可以直接交给正在执行的 Turn。本机助手把子任务交给独立的 Thread。托管平台上的角色任务可以在子 Session 中运行。主对话仍可跟进任务，具体等待和汇总方式由[委派策略](/dev/zh/docs/durable/applications/super-agent)决定。

<CardGroup cols={2}>
  <Card title="在本机运行" icon="laptop" href="/dev/zh/docs/durable/applications/personal-agent/local">
    创建助手，用一次待审批的请求验证进程重启后仍能继续。
  </Card>
  <Card title="多端协作与设备工具" icon="users" href="/dev/zh/docs/durable/applications/personal-agent/collaboration">
    从 Web Chat、终端和 IDE 接续会话，授权本机工具。
  </Card>
  <Card title="SDK 与跨环境接续" icon="code" href="/dev/zh/docs/durable/applications/personal-agent/sdk">
    在应用中选择后端，发布配置，传递已完成的问答。
  </Card>
  <Card title="开发自己的多端应用" icon="window-restore" href="/dev/zh/docs/durable/applications/personal-agent/build-client">
    用 Durable Java API 实现快照、审批和客户端回调。
  </Card>
</CardGroup>
