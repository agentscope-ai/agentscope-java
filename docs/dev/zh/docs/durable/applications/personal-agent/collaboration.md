---
title: "多端协作与设备工具"
description: "从终端、编辑器和 Web Chat 接续原会话，邀请同事审批，控制托管助手如何使用个人设备。"
en_link: /dev/en/docs/durable/applications/personal-agent/collaboration
---

只要能访问托管平台，就可以在不同终端跟进同一个任务。**切换入口**只需要找回会话。**邀请同事**需要创建共享会话并分配角色。**让助手访问自己的电脑**需要在新建个人会话时绑定设备。

先按 [Managed Agents 快速开始](/dev/zh/docs/durable/applications/managed-agents/quickstart) 启动平台并登录控制台和 CLI。以下命令在 `agentscope-examples/managed-agents` 目录下执行，用实际标识替换占位符。若此前选择过本机模式，请在每个终端执行 `export AGENTSCOPE_BACKEND=managed`。

## 换个入口继续工作

在 **Work → Chat** 打开会话，复制 **CLI** 标签中的会话 ID。在同一空间用终端打开它，保持订阅，再从网页发送一条消息。

```bash
tools/managed-native.sh cli open SESSION_ID
tools/managed-native.sh cli watch
```

终端会收到这段会话的新事件。按 Ctrl+C 结束订阅后，打开网页或用 `tools/managed-native.sh cli status` 仍能看到进度。新加入的客户端可以先读快照，再订阅增量。实时预览用于展示正在生成的内容，重新连接以已提交的消息、工具结果和审批状态为准。

| 你要做的事 | CLI 命令，前面加 `tools/managed-native.sh cli` |
| --- | --- |
| 找回会话或查看待办 | `recent --unread`、`inbox --pending` |
| 给正在进行的工作补充约束 | `steer TURN_ID "List the findings first"` |
| 排队提交下一条问题 | `send "Summarize the findings"` |
| 核对调用和参数后批准 | `approve TURN_ID INTERACTION_ID` |
| 停止任务并确认结果 | `cancel TURN_ID`，再用 `status` 查询 |

在 ACP 编辑器中把启动命令设为 `tools/managed-native.sh` 的绝对路径，参数为 `acp`。使用相同的账号、空间和会话 ID。查看子任务时用 `tasks` 展开当前会话的任务树。跨会话收件箱展示摘要，打开原会话可以核对最新状态。

## 邀请同事参与

在个人空间选择**创建共享会话**，通过**成员与渠道**按平台用户名邀请同事。也可从终端创建，以下命令假设两个账号已存在。

```bash
tools/managed-native.sh cli new "Review" --shared
tools/managed-native.sh cli invite alice contributor --days 7
tools/managed-native.sh cli invite bob approver
tools/managed-native.sh cli members
```

| 角色 | 可以做什么 |
| --- | --- |
| `viewer` | 查看全部会话历史和后续进度 |
| `contributor` | 查看、提交任务、补充指令 |
| `approver` | 查看、同意或拒绝待办 |
| `owner` | 以上操作、取消任务、管理成员和渠道 |

会话链接只用于定位。受邀者用自己的账号在**与我共享**中打开会话。普通共享会话从空白上下文开始，沿用所选模型，个人历史、记忆、工作区、Skill、MCP、凭据和设备均不带入。需要团队资源时，在新建会话时启用已发布的团队任务。

普通共享会话中的 `request_review` 让审批者确认一项提议。确认后原任务继续，确认动作本身不会写入业务系统。多人同时处理时只有一个决定生效。运行 `tools/managed-native.sh cli revoke USER_ID --yes` 可撤权。此前已复制的内容无法收回。

配置钉钉或飞书渠道后，每位成员可在个人空间取得绑定码，通过本人账号私聊机器人发送 `/bind 绑定码`。渠道身份和会话成员权限都需有效。详见[多渠道与团队任务指南](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/personal-agent/docs/managed-clients.md)。

## 让托管助手使用本机工具

在自己的电脑上准备一个只包含可分享文件的专用目录。把不含敏感信息的 `note.txt` 放进去。配对后将 `DEVICE_ID` 替换为返回的 ID，保持最后一条命令运行。

```bash
mkdir -p ./notes
tools/managed-native.sh cli device pair laptop --root ./notes
tools/managed-native.sh cli device list
tools/managed-native.sh cli device run DEVICE_ID
```

在 Web Chat 新建**个人会话**，选择**工具执行位置 → 托管环境 + laptop**。也可以打开另一个终端执行以下命令。请选择支持工具调用的模型。

```bash
tools/managed-native.sh cli new "Notes" --device DEVICE_ID
tools/managed-native.sh cli send "Summarize note.txt"
```

Agent Service 继续运行推理循环。需要读取文件时，先在会话里核对设备和相对路径。审批通过后，Tool Worker 通过平台派发工具请求，本机进程主动领取并返回结果。Durable 将结果交给原 Turn。**文件内容会进入平台的任务记录和模型上下文。**

默认只允许 `device_read_file` 读取目录内不超过 64 KiB 的 UTF-8 `.txt` 和 `.md` 文件。隐藏路径、软链接和硬链接均不可用。需要更多能力时，在配对时用 `--tools` 明确选择。

| 额外工具 | 权限边界 |
| --- | --- |
| `device_search` | 经会话审批后在单个允许的文件中查找内容 |
| `device_list_files`、`device_write_file` | 还需在设备终端确认。只列根目录可见文本文件，写入只能新建文件 |
| `device_mcp`、`device_execute` | 两端都要确认。MCP 仅调用本机配置中选定的工具。Shell 需显式开启，命令拥有当前用户的系统权限，可访问配对目录以外的资源 |

使用 `device run DEVICE_ID --agent atlas` 可选择本机助手的工具配置。ACP 新建会话时可设置 `AGENTSCOPE_DEVICE`。更换或移除绑定需新建会话。

设备离线时，已批准的读取可以等待。重新运行 `device run` 即可接续。外部写入若失去回执，先查证实际结果。退出终端只会停止领取任务。用 `tools/managed-native.sh cli device revoke DEVICE_ID --yes` 撤销配对后，等待中的读取失败，已提交的内容仍保留在会话中。
