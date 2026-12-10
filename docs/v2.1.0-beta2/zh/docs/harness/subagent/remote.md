---
title: 远程子 Agent
description: 通过 Agent Protocol 把任务委派给另一个进程里的 Agent，并控制流式详细度和工具确认。
en_link: /v2.1.0-beta2/en/docs/harness/subagent/remote
---

子 Agent 不一定要运行在主 Agent 的进程里。给声明加上 `url`，主 Agent 就通过 [Agent Protocol](/v2.1.0-beta2/zh/integration/protocol/agent-protocol) 把任务委派给别处提供服务的 Agent。主 Agent 的模型使用的仍然是 `agent_spawn`，和调用本地子 Agent 一样。

## 声明远程子 Agent

声明里只填 `url` + 可选 `headers`，子 agent 就走远程 HTTP 服务（Agent Protocol）执行：

```java
.subagent(SubagentDeclaration.builder()
    .name("remote-researcher")
    .description("远端调研子 agent")
    .url("http://agent-task-server:8080")
    .headers(Map.of("Authorization", "Bearer xxx"))
    .remoteStreaming(true)          // 未设置时默认 true
    .remoteStreamDetail(RemoteStreamDetail.VERBOSE)  // 未设置时为 FULL
    .remoteAskPolicy(RemoteAskPolicy.DENY)  // 默认
    .remoteContextAttributes(Map.of("region", "cn"))
    .build())
```

同样支持同步（`timeout_seconds>0`）和后台（`timeout_seconds=0`）。

远程模式专用声明字段：

| 字段 | 默认 | 说明 |
|------|------|------|
| `remoteStreaming` | `true`（未设置时） | 父代理使用 `streamEvents()` 时，把远程任务的 SSE 事件转发进父流，并带 `source` 标记与 `metadata.taskId` / `metadata.parentSessionId`（与 harness `TaskRecord` / 父 session 一致） |
| `remoteStreamDetail` | `FULL` | 回传多少远程事件——见[远程流式详细度](#远程流式详细度) |
| `remoteAskPolicy` | `DENY` | 如何处理远程工具确认（HITL）请求——见 [远程授权](#远程授权) |
| `remoteContextAttributes` | 无 | 每次提交都携带的静态调用方属性，写入 `context.attributes`。按次追加时，在父代理的 `RuntimeContext` 上用 `AgentSpawnTool.CTX_REMOTE_CONTEXT_ATTRIBUTES` 放一个 map；见[上下文属性](/v2.1.0-beta2/zh/integration/protocol/agent-protocol#上下文属性contextattributes) |

## 远程流式详细度

本地子 agent 会把孩子的事件原样转发给父流。远程子 agent 的事件要过一趟网络，过多少由 `remoteStreamDetail` 决定，以 `context.detail` 发送：

| 档位 | 回传内容 |
|------|----------|
| `STATUS` | 运行生命周期、工具调用起止、工具结果、确认请求 |
| `FULL`（默认） | `STATUS` 之外再加文本与思考增量 |
| `VERBOSE` | 远程 agent 发出的每一个事件——块边界、工具入参增量、**工具输出增量**、带 token usage 的模型调用、hint、agent 结果、自定义事件 |

如果希望父流在子 agent 是本地还是远程时表现一致，选 `VERBOSE`——这是唯一能让远程子 agent 的工具输出内容和 token 用量到达父代理的档位。它不作为默认，是因为对只渲染文本的调用方来说这些事件纯粹是额外流量。

没有专属 wire 类型的事件以 `AGENT_EVENT` 传输，原始事件完整序列化在 `payload` 字段里，父代理解出来的就是本地场景下同一个类，id、时间戳和 metadata 都在。不认识该字段的旧客户端仍读扁平字段，只是看不到这些透传事件。

## 远程授权

父代理的 DENY 权限规则会随远程提交的 `context.deny_rules` 一并转发（与本地子 agent 的权限继承一致；可用 `inheritParentPermissions(false)` 关闭）。

远程 agent 因工具确认而暂停（`awaiting_confirm`）时：

- **父代理流式 + `remoteAskPolicy=PROPAGATE`**：向父的 `streamEvents()` 转发带非空 `source` 标记的 `RequireUserConfirmEvent`。通过 Agent Protocol [`POST /tasks/{id}/resume`](/v2.1.0-beta2/zh/integration/protocol/agent-protocol) 恢复，请求体为 `decisions[{toolCallId, approved, reason}]`。
- **父代理非流式（`call`）或 `remoteAskPolicy=DENY`（默认）**：自动拒绝待确认项。工具结果中会附注：`remote tool confirmation(s) were auto-denied`。

等待确认期间任务状态保持 `RUNNING`（`awaitingConfirm=true`）。因此 `wait_async_results` 等 barrier 会继续等待，直到任务被 resume 并进入终态。

## 主 Agent 重启之后

Standalone 父端将 Session 固定在同一个持续运行的实例上，可保留进程内任务句柄和 Gateway
的会话串行控制。使用持久工作区时，后续查询能按保存的 `task_id` 恢复轮询已经受理的远程
`/tasks` 任务，并找回结果。Gateway 唤醒依赖父端正在轮询，本地子任务也依赖发起时的进程。
需要父端重启后自动对账和唤醒时，可使用 [Durable 远端子 Agent Job](/v2.1.0-beta2/zh/docs/durable/super-agent/remote-workers#远端子-agent-job)。

## 相关文档

- [Agent Protocol](/v2.1.0-beta2/zh/integration/protocol/agent-protocol) — 任务端点、SSE 与确认后的恢复
- [子 Agent 流式](/v2.1.0-beta2/zh/docs/harness/subagent/streaming) — 区分主 Agent 和子 Agent 的事件
- [Durable 下的远端 Worker](/v2.1.0-beta2/zh/docs/durable/super-agent/remote-workers) — 重启后的对账与唤醒
