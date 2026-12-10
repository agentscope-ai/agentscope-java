---
title: 追加消息、复用与暴露给用户
description: 给子 Agent 追加消息，在多次调用之间保留它的对话，并让用户直接和它对话。
en_link: /v2.1.0-beta2/en/docs/harness/subagent/reuse
---

默认情况下，子 Agent 回答完一个任务就结束了。本页说明它留下来的几种情况：主 Agent 给它追加一条消息，它的对话在多次调用之间保留，或者用户直接和它对话。

## 给已存在的子 agent 补一条消息
`agent_spawn` 返回值里有一个 `agent_key`（运行时实例句柄），用它或 `label` 就能后续追加消息：

```
agent_send agent_key="agent:reviewer:abc-123" message="顺便也看下 schema 变更"
```

如果 spawn 时设了 `label`，也可以用 label 来寻址：

```
agent_spawn agent_id="reviewer" task="review 这次 PR" label="pr-reviewer" reusable=true
agent_send label="pr-reviewer" message="顺便也看下 schema 变更"
```

要列当前活跃的子 agent：`agent_list`。

`agent_key`、按 label 追加消息和 `agent_list` 都受调用方用户与父会话的范围限制。其他用户或父会话的句柄不能用于查看或联系该实例；未知 key 与越权 key 返回不可区分的错误。追加消息时若无法定位目标，应在原来已授权的父会话中使用 `agent_list` 查找句柄，而不是切换身份或猜测 key。

## 复用与一次性子 Agent
`agent_spawn` 必须传入 `reusable`。如果父 agent 后续可能用 `agent_send` 继续追问，传
`reusable=true`；实例会保持可寻址，直到调用 `agent_release` 或父 agent 关闭。如果只是一
次性任务，传 `reusable=false`：任务完成、失败、取消，或超时提升为后台任务并进入终态后，
Harness 会关闭子 agent，并删除它的 `agent_key`、label 和持久化 spawn entry。

`reusable=false` 必须携带 `task`，且不能与 `label`、`persistSession` 或 `expose_to_user`
组合；这些选项都意味着后续寻址或复用。对于没有正在执行工作的可复用实例，不再需要时
调用 `agent_release`。有任务在执行时，释放会被拒绝。

## 持久会话
默认每次 `agent_spawn` 都创建新的子 agent 实例和会话——不保留之前调用的上下文。在声明里设 `persistSession(true)` 可以让同一子 agent 在多次 spawn 之间复用：

```java
.subagent(SubagentDeclaration.builder()
    .name("note-taker")
    .description("跨对话轮次积累笔记")
    .persistSession(true)
    .build())
```

开启后，框架会根据 `(parentSessionId, agentId, label)` 生成确定性的 key。如果再次 spawn 同样的组合，就会复用已存在的 agent 实例——对话历史和状态都保留。

服务宿主可以在 `RuntimeContext` 中注入 `SubagentExecution` 来接管子执行。其 `childSessionId` 钩子同时适用于新建和持久 spawn；返回 `null` 时保留框架默认 ID。对于同一持久身份，宿主应返回稳定的 ID。宿主子执行抛出的 `JournalException` 会继续传递给父调用，避免持久存储失败或内部挂起被转换成普通工具结果文本。

可选的 `ownsChildState()` 默认返回 `false`。返回 `true` 的宿主负责持久化子 Agent 的权限与计划状态；Harness 在委派前不会读取或修改本机原型的状态。已有宿主继续使用默认的本机状态传播行为。

## 向用户暴露子 Agent
通常子 agent 对用户是不可见的——它们在幕后作为父 agent 的内部工具运行。通过 `expose_to_user=true`，父 agent 可以把子 agent 暴露为**用户可直接交互的入口**：

```
agent_spawn agent_id="researcher" task="调研 AI 趋势" expose_to_user=true reusable=true
```

这做了两件事：

1. **在 Gateway 里注册子 agent**，使其成为用户可寻址的入口
2. **发出一个 `SubagentExposedEvent`** 到流式事件流中，携带 `subagentId` 句柄

用户客户端收到 `SubagentExposedEvent` 后，就可以直接向子 agent 发消息——完全绕过父 agent：

```java
// 客户端：在事件流中监听暴露的子 agent
chat.sendStream(SendOptions.userId("user-1"), "派一个研究员调查 AI 趋势")
    .doOnNext(event -> {
        if (event instanceof SubagentExposedEvent se) {
            // se.getSubagentId() → 用来直接和子 agent 对话
            // se.getAgentId()    → 子 agent 类型（如 "researcher"）
            // se.getLabel()      → 可选的人类可读名称
        }
    })
    .blockLast();

// 直接向暴露的子 agent 发消息
chat.sendToSubagent(subagentId, "重点关注 LLM agent").block();
```

适合"分支对话"场景：父 agent spawn 一个专家，用户独立地和那个专家继续交流。完整的 Channel 侧 API 见 [Channel — 与暴露的子 Agent 对话](/v2.1.0-beta2/zh/docs/harness/channel#与暴露的子-agent-对话)。

### 怎么开启

用 `agent.channel(...)` —— bridge 自动接好，零配置：

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("orchestrator")
    .model("dashscope:qwen-plus")
    .build();

// channel() 创建内部 gateway 并自动接好 bridge——expose_to_user 直接可用。
ChatUiChannel chat = agent.channel(ChatUiChannel.create());
```

没有绑定 Channel 时，`agent_spawn` 里的 `expose_to_user=true` 会被静默忽略——子 agent 照常工作，只是不会暴露给用户。多 agent 场景用 `GatewayBootstrap` 的接法见 [Channel — GatewayBootstrap 下暴露子 Agent](/v2.1.0-beta2/zh/docs/harness/channel#gatewaybootstrap-下暴露子-agent)。

### 用代码控制是否暴露

完全依赖 LLM 传 `expose_to_user=true` 有时不够灵活。你可以从应用代码侧覆盖这个决策，有两种方式，最终生效值按以下优先级解析（从高到低）：

1. **`RuntimeContext` 按调用覆盖** —— 作用于当前这次调用里的所有 `agent_spawn`
2. **`SubagentDeclaration` 按类型策略** —— 该子 agent 类型的静态默认值
3. **LLM 传入的 `expose_to_user` 工具参数**
4. 以上都没有表态时，默认为 **`false`**

**通过 `RuntimeContext` 按调用覆盖。** 在 `AgentSpawnTool.CTX_EXPOSE_TO_USER` 这个 key 下放一个 `Boolean`（或其字符串形式）：

```java
RuntimeContext ctx = RuntimeContext.builder()
    .userId("user-1")
    .put(AgentSpawnTool.CTX_EXPOSE_TO_USER, true)   // 强制开启；传 false 则禁止暴露
    .build();
```

**通过声明设置按类型策略。** 使用三态的 `exposeToUser` —— `TRUE` 总是暴露，`FALSE` 永不暴露（即使 LLM 传了 `expose_to_user=true` 也会被覆盖），`null`（默认）则交给 context 覆盖、再交给 LLM 参数决定：

```java
SubagentDeclaration decl = SubagentDeclaration.builder()
    .name("researcher")
    .description("调研主题并返回汇总报告。")
    .exposeToUser(true)   // 这个子 agent 类型始终对用户可直接寻址
    .build();
```

或在 Markdown 子 agent spec 的 front matter 里（同样是三态——不写这个 key 表示"不表态"）：

```markdown
---
name: researcher
description: 调研主题并返回汇总报告。
expose_to_user: true
---
```

这样你就能不管模型怎么决定，都能强制或禁止暴露；同时在代码两侧都不表态时，仍然让 LLM 自行选择。

### 跨重启与多副本

默认情况下，暴露只存在于创建它的进程里：`subagentId` 只在那个节点有效，重启即失效。要让暴露的子 agent 在**任意副本**、**重启之后**都能解析，给 agent 配上 `distributedStore(...)` 即可——和配 state、filesystem 是同一行：

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("orchestrator")
    .model("dashscope:qwen-plus")
    .distributedStore(RedisDistributedStore.fromJedis(jedis))
    .build();

ChatUiChannel chat = agent.channel(ChatUiChannel.create());  // 恢复能力自动接好
```

`subagentId` 会持久化到后端，子 agent 自己的对话会按 session 从分布式 `AgentStateStore` 重新加载——即使后续消息落到不同节点，用户面对的仍是*同一个*子 agent。多 agent 的 `GatewayBootstrap` 传 `.distributedStore(...)`（不传则继承 main agent 的）。部署建议——包括把某个 `subagentId` 路由回它的活实例所在节点（粘性路由）——见 [上生产](/v2.1.0-beta2/zh/docs/others/going-to-production)。

## 相关文档

- [子 Agent 概览](/v2.1.0-beta2/zh/docs/harness/subagent) — 一次委派的完整过程
- [Channel](/v2.1.0-beta2/zh/docs/harness/channel) — `sendToSubagent` 以及 Channel 一侧的暴露配置
- [上生产](/v2.1.0-beta2/zh/docs/others/going-to-production) — 多副本下的路由
