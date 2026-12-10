---
title: 定义子 Agent
description: 子 Agent 的声明从哪里来，以及它运行时能看到什么、能做什么：对话、工作区、工具和权限。
en_link: /v2.1.0-beta2/en/docs/harness/subagent/define
---

一个子 Agent 就是一份声明：一个名字，一段主 Agent 的模型用来判断要不要委派的描述，以及可选的指令、模型、工具和工作区。本页说明声明从哪里来，以及子 Agent 运行起来之后能看到什么、能做什么。

## 几种声明方式
子 Agent 声明支持下面三类来源：

| 方式 | 适用 | 怎么配 |
|------|------|--------|
| 内置 `general-purpose` | 通用兜底（镜像主 agent 能力） | 总是有，不需要配 |
| 工作区 spec 文件 | 项目特有的、能版本控制的 | `workspace/subagents/<id>.md` |
| 编程式声明 | 跑时才能确定（远程、动态参数） | `builder.subagent(SubagentDeclaration.builder()...)` |

`DynamicSubagentsMiddleware` 将工作区中的子 Agent 目录及对应 manager 作为调用级快照放入 `RuntimeContext`。不同用户的调用交错执行时，各自保留自己的子 Agent 目录；加载一个用户的声明不会替换另一会话的目录。每次调用应传入已授权的 `userId` 和父 `sessionId`。声明在推理前重新加载，该次模型请求与随后的工具执行共用同一快照。

### 工作区 spec 文件

非递归扫 `workspace/subagents/*.md`，文件名（去掉 `.md`）就是 `agent_id`，**不要**在 front matter 里再写 `name`。

```markdown
---
description: 代码评审专家     # 必填，agent 选择是否委派的关键依据
workspace:
  mode: isolated              # 默认 isolated；shared 表示和父共享工作区
  path: ./defs/reviewer       # 可选；不写就用默认子目录
model: openai:gpt-4o-mini     # 可选；不写就继承父 agent
steps: 8                      # 可选；这个子 agent 单次最多迭代次数
temperature: 0.2              # 可选；覆盖父的 GenerateOptions
top_p: 0.95                   # 可选
hidden: false                 # true 时不出现在 agent 可见列表（仍可程序化 spawn）
mode: subagent                # primary / subagent / all，默认 all；primary 不允许被 spawn
expose_to_user: true          # 可选三态；强制/禁止向用户暴露（不写表示不表态）
enable_pending_tool_recovery: true # 可选；不写则继承父 agent 的恢复配置
tools: [read_file, grep_files]   # 可选；继承工具的白名单
---

你是一个专注代码评审的子 agent。
```

### 编程式声明

```java
HarnessAgent.builder()
    .name("orchestrator")
    .model(model)
    .workspace(workspace)
    .subagent(SubagentDeclaration.builder()
        .name("reviewer")
        .description("代码审查专家")
        .workspace(Path.of("./defs/reviewer"))
        .workspaceMode(WorkspaceMode.ISOLATED)
        .model("qwen3-max")
        .steps(8)
        .tools(List.of("read_file", "grep_files"))
        .build())
    .subagent(SubagentDeclaration.builder()
        .name("remote-researcher")
        .description("远端调研子 agent")
        .url("http://agent-task-server:8080")     // 远程子 agent
        .headers(Map.of("Authorization", "Bearer xxx"))
        .build())
    .build();
```

三种来源互斥：`workspace(...)`、`inlineAgentsBody(...)`、`url(...)` **三选一**。

框架自动构建的本地子 agent（包括 `general-purpose`）会继承父级
`HarnessAgent.Builder.enablePendingToolRecovery(...)` 配置，默认关闭。声明中可用
`.enablePendingToolRecovery(true)` 或 `.enablePendingToolRecovery(false)` 显式覆盖，
`null` 表示继承。工作区 spec 支持 `enable_pending_tool_recovery`，也兼容
`enablePendingToolRecovery` 写法。开启后，新的普通消息会为悬空工具调用补充错误结果，
也适用于从失败会话中重新加载的工具调用。等待人工审批的工具仍须提供审批结果；空输入恢复执行、
调用方补交工具结果的行为保持原有语义。远端 agent 和自定义工厂需自行配置恢复策略。

框架自动构建的本地子 Agent 也继承父级 `disableWebTools()` 配置。默认工厂和按声明构建的工厂都会应用该设置，`general-purpose` 也不例外，因此委派任务不会重新启用父级关闭的 Web 工具。若任务需要联网，应在已授权的父级配置中解决限制，而不是通过子 Agent 绕过。

### 内置 `general-purpose`

不需要写声明文件，总是可用。它的角色是"通用兜底"——能力和主 agent 一致（同样的模型、工具、技能），共享主工作区。适合"主 agent 想隔离上下文跑一个子任务但又懒得专门写 spec"。

## 子 Agent 能看到什么、能做什么

子 Agent 看不到主 Agent 的对话。它拿到的只有自己的指令，以及主 Agent 的模型写下的 `task` 文本，所以任务必须写完整：要看哪些文件、目标是什么、答案用什么形式给出。回到主 Agent 的是子 Agent 的最终答案，不包括中间步骤。委派能让主 Agent 的对话保持精简，原因就在这里。

| 方面 | 子 Agent 拿到的 |
| --- | --- |
| 对话 | 自己的会话，不包含主 Agent 的任何历史。`task` 参数是它的第一条消息 |
| 身份 | 主 Agent 的 `userId`，所以按用户的隔离仍然成立；会话 ID 是它自己的 |
| 工作区 | 自己的目录或主 Agent 的目录，由 `workspaceMode` 决定 |
| 模型 | 和主 Agent 相同，除非声明里设置了 `model` |
| 工具 | 主 Agent 的工具。声明里写了 `tools` 列表时，只保留列出的那些 |
| 权限 | 自己的规则，加上主 Agent 的全部 DENY 规则 |
| 计划模式 | 主 Agent 处于计划模式时，子 Agent 一开始也在计划模式，不能写入 |
| 继续委派 | 不能。子 Agent 不能再创建子 Agent，层级另有 3 层的硬上限 |

### 工作区：ISOLATED 还是 SHARED

`workspaceMode` 决定子 agent 的工作区怎么算：

- **ISOLATED**（默认）：子 agent 有自己独立的工作区（如果声明里 `workspace.path` 没写，框架会自动开一个子目录）。子 agent 的运行时状态按"父 sessionId × 用户"分桶——同一用户在不同对话里 spawn 同名子 agent 也互不污染。
- **SHARED**：子 agent 直接用主工作区。适合子 agent 的输出会被父立即读到的情况（例如 `general-purpose`）。

### 权限

主 Agent 的每一条 DENY 规则都会传给子 Agent。主 Agent 不能用的工具，子 Agent 也不能用，所以不能靠委派绕过限制。声明里的 `inheritParentPermissions(false)` 可以关闭这个行为；除非子 Agent 运行的环境里主 Agent 的规则确实不适用，否则应当保持开启。

[计划模式](/v2.1.0-beta2/zh/docs/harness/plan-mode)的只读限制以同样的方式继承：主 Agent 在计划阶段创建的子 Agent，创建时就进入计划模式。

### 把 description 写给主 Agent 的模型看

主 Agent 的模型主要靠 `description` 判断要不要委派。"代码评审"几乎没有信息量，"当用户要 review PR、检查代码风格时使用"才说明了什么时候该调用。

## 让 agent 自己写新的子 agent spec
`agent_generate` 工具（**默认关闭**）可以让 LLM 起草一份新的子 agent spec 并直接写到 `workspace/subagents/<name>.md`：

```java
// 开启方法（构建期）：
// 拿到 builder 内部的 SubagentsMiddleware 引用，调一下 enableAgentGenerateTool
```

适合"agent 跑到一半发现自己需要一类新的助手"。生产环境慎用——通常先让 agent 把方案写出来人工 review 再写文件。

## 相关文档

- [子 Agent 概览](/v2.1.0-beta2/zh/docs/harness/subagent) — 一次委派的完整过程
- [后台任务](/v2.1.0-beta2/zh/docs/harness/subagent/background-tasks) — 同步调用与后台调用
- [工作区](/v2.1.0-beta2/zh/docs/harness/workspace) — `subagents/` 目录
- [文件系统](/v2.1.0-beta2/zh/docs/harness/filesystem) — 工作区怎样按用户和会话隔离
