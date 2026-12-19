---
title: "审批、外部输入与等待"
description: "在原 Turn 上回答审批或提交人工工具结果，跨重启继续处理。"
en_link: /v2.1.0-beta2/en/docs/durable/core/interactions
---

当工具需要人工确认或只能由外部客户端执行时，Agent 可以交出本次调用。Durable 保存 Turn、交互 ID 和等待条件。应用可以关闭原页面，由另一台已授权的 API 实例接收答复。

| 等待什么 | 应用怎么处理 | 何时继续 |
| --- | --- | --- |
| 权限规则触发确认 | 应用展示 `turn.pendingInteractions()` 中的确认请求，校验当前用户对该动作的审批权限，通过 `respond` 提交布尔值。 | 答案持久受理后，Brain 应用批准或拒绝的决定。 |
| 需要客户端提供工具结果 | 按原交互 ID 使用 `turn.respondTool(requestId, interactionId, result)`，传入带内容和错误标志的 `ToolResponse`。 | 手动结果满足等待条件后，Brain 在原 Turn 中继续。自动 Hands 结果由执行器回传。 |
| 应用自定义事件或期限 | 自定义适配器提交带 key 和绝对毫秒截止时间的 `WaitCondition`。应用通过 `turn.signal(requestId, "x.order.ready", value)` 发送约定的 JSON。 | 交付匹配信号，或到达已配置期限。适配器处理唤醒原因。 |

## 在已授权的处理器中回答审批

`interactionId` 来自用户选择的交互，`responseRequestId` 标识这一次答复，`approved` 是实际选择。在提交前按 Session、Turn 和动作校验操作者。需要退款确认时，在原生 Agent 配置 Permission 的 `ASK` 规则。[Permission System](/v2.1.0-beta2/zh/docs/building-blocks/permission-system)

```java
var pending = turn.pendingInteractions();
var approval = pending.stream()
        .filter(item -> item.id().equals(interactionId) && !item.automatic()
                && "confirmation".equals(item.kind()))
        .findFirst().orElseThrow();
turn.respond(responseRequestId, approval.id(), approved);
```

响应丢失时，以相同请求 ID 重试相同答复。控制回执表示答复已受理；`interaction.resolved` 和后续 Turn 状态可以用于刷新界面。用户显式暂停的 Turn 会保留答复，还需要按已观察到的修订号恢复。[任务控制](/v2.1.0-beta2/zh/docs/durable/core/turn-controls)
