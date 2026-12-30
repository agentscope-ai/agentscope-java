---
title: "发布 Agent 与管理记忆"
description: "为新会话配置模型、Workspace、Skill 和 MCP，区分发布版本、跨会话偏好和任务记录。"
en_link: /dev/en/docs/durable/applications/managed-agents/resources
---

同一个 Agent 可以有很多段对话。发布版本决定每段对话从哪套配置开始，记忆库让不同对话复用获准访问的资料，Durable 记录每项任务已经做到哪里。选择要更新的资源时，先看它应该影响哪些对话。

| 希望改变什么 | 在哪里修改 | 什么时候能看到变化 |
| --- | --- | --- |
| 默认模型和指令 | **Design → Agents → Definition → Behavior** | 使用更新后的 Agent 版本创建会话时 |
| 文件、Skill、MCP 和工具权限 | **Definition → Edit workspace & memory** | 发布 Workspace 并让 Agent 采用该版本后，新会话使用它 |
| 个人长期偏好 | 个人默认记忆库的 `profile.md` | 创建新的个人会话时加载一次 |
| 当前任务的要求 | 在原会话补充指令 | 原 Turn 下一次可以接收输入时 |

## 确认正在配置哪个助手

按[快速开始](/dev/zh/docs/durable/applications/managed-agents/quickstart)登录后，在 `agentscope-examples/managed-agents` 目录执行以下命令。将 `AGENT_ID` 替换为列表中的目标 ID。记录当前版本和可用工具，留一段原会话用于对照。

```bash
export AGENTSCOPE_BACKEND=managed
tools/managed-native.sh cli agents
export AGENTSCOPE_AGENT=AGENT_ID
tools/managed-native.sh cli agent show
tools/managed-native.sh cli agent tools
```

个人空间限定资源访问范围。Workspace 是供 Agent 使用的一组文件和工具配置。托管模式下 `--workspace` 指定平台中的工作区 ID，本机模式下该选项指定项目路径。

## 发布一套可复用的工具

在控制台编辑 Workspace 后，选择**发布并应用**即可生成快照并更新 Agent 绑定。要在应用前核对版本，可以改用下列 CLI 命令。按需选择前三项，准备对应文件，将示例 URL 换成平台可以访问的 MCP 服务地址。

```bash
tools/managed-native.sh cli workspace write AGENTS.md ./AGENTS.md
tools/managed-native.sh cli skill put review ./review/SKILL.md
tools/managed-native.sh cli mcp set docs https://example.org/mcp
tools/managed-native.sh cli workspace publish
tools/managed-native.sh cli workspace revisions
```

保存自定义 Skill 时，正文与本次提供的配套文件在同一个事务中提交。未随请求提交的配套文件保留原内容。若 PostgreSQL 拒绝其中一个文件，仍可读取此前的草稿和发布版本。删除 Skill 后，草稿会移除该条目。其他副本上的旧文件也会隐藏，包括绑定 Agent 以前能看到的本地附件。

`SKILL.md` 的 YAML 头需要 `name: review` 和 `description`。新增 MCP 服务默认每次调用前询问用户。托管环境中的命令和文件权限可在工作区的沙箱工具权限中单独设置。

移动或删除私有 Agent 的文本文件或目录后，下一次发布会使用更新后的路径。已发布版本保留原文件。二进制附件只保存在接收上传的副本上。

用发布结果中的版本号替换 `REVISION`。检查 Agent 的工具列表，在新会话中验证此次发布。回到原会话，已绑定的版本应保持不变。

```bash
tools/managed-native.sh cli workspace adopt REVISION
tools/managed-native.sh cli agent show
tools/managed-native.sh cli agent tools
tools/managed-native.sh cli new "Review"
```

通过 `GET /api/workspaces/{id}/file?path=AGENTS.md` 读取工作区草稿文件时，请保留与正文一同返回的 `revision`。编辑时在 PUT 正文中传入 `expectedRevision`。删除时将它放入 DELETE 查询参数。创建缺失文件时使用 `createOnly: true`。条件 PUT 成功后返回新版本。条件过期时返回 HTTP 409。使用条件编辑前请升级所有控制面副本，旧服务可能忽略条件。

草稿以 PostgreSQL 中的提交为准。若 API 返回 `draft committed; local mirror update failed`，请先通过 API 回读已提交的正文和版本，再决定是否重试。

如果其他人同时编辑了 Agent，发布工作区后可能出现绑定冲突。重新读取 Agent 版本，核对改动后用已发布的版本号执行 `workspace adopt`。如果只需一步发布并绑定，可用 `workspace apply`。

## 让新对话沿用个人偏好

将希望助手遵循的偏好写入本机文件 `profile.md`，最多 8,192 字节。下面的 `0` 表示创建新文档。如果已有该文档，先读取并合并内容，写入时传入读到的 `headVersion`。

```bash
tools/managed-native.sh cli stores
tools/managed-native.sh cli memory list
tools/managed-native.sh cli memory put profile.md ./profile.md 0
tools/managed-native.sh cli memory get profile.md
tools/managed-native.sh cli memory versions profile.md
```

默认库中的 `profile.md` 仅由用户维护。其他记忆文档的读写取决于会话挂载和权限。`memory bind STORE_ID` 可以为后续会话增加记忆库。修改或移除记忆不会抹去先前已进入对话、工具结果或事件历史的内容。

需要与同事一起处理一项工作时，使用[共享会话](/dev/zh/docs/durable/applications/personal-agent/collaboration)分配角色。个人默认记忆库不会随会话链接共享。
