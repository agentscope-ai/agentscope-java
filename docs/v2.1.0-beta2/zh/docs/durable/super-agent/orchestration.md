---
title: "Router 与持久子 Agent"
description: "选择等待子任务或后台委派，配置父子 Thread、执行身份和结果交接。"
en_link: /v2.1.0-beta2/en/docs/durable/super-agent/orchestration
---

Super Agent 是一种应用组织方式。用户始终和一个 Router 交互，Router 把需要独立上下文、权限或运行时间的工作委派给具名 Worker。Worker 是执行任务的子 Agent，有自己的 Thread 和 Turn。Hands 则是运行工具的角色；一个 Worker Agent 也可以把工具交给 Hands。

| 父 Agent 需要什么 | 选择 | 对用户的效果 |
| --- | --- | --- |
| 必须拿到子结果才能回答 | 持久子委派，父 Turn 等待映射的子 Turn | 父子两侧都可接管，子结果回到原父工具调用。 |
| 现在即可回复，稍后跟进 | 声明 `SubagentDeclaration.async(...)`，让 Router 调用 `start_job` | 父 Turn 可以结束，用户仍可在父 Thread 追加指令。完成通知可以唤醒空闲的父 Thread。 |
| 执行方已有自己的 Agent 服务 | 配置远端子 Agent 适配器和持久记录存储 | 本地 Job 关联远端身份，可重连查询并处理待答交互。 |

从[声明后台 Worker](/v2.1.0-beta2/zh/docs/durable/super-agent/jobs)开始配置，或参阅[远端 Worker](/v2.1.0-beta2/zh/docs/durable/super-agent/remote-workers)。完整的工单应用单独收录在[示例应用](/v2.1.0-beta2/zh/docs/durable/examples/support-ticket)。

## Durable 子委派

子任务需要跨重启恢复、独立观察或接受持续上下文中的后续请求时，使用持久委派。
普通 Core/Harness 子 Agent 调用不会自动创建 Durable 子 Thread；
将声明的工具路由到 `DelegationExecutor`，才能获得持久子任务调度和结果交接。

`DelegationExecutor` 默认按父 executionId 创建同 Session 的独立子 Thread。需要连续复用子 Agent
上下文时，用目标解析器显式指定已有 Thread；其 ThreadBinding 必须一致：

```java
var children = new DelegationExecutor(backend, request ->
        new DelegationTarget(
                new ThreadSpec(
                        new ThreadKey(request.session(), "research"),
                        new ThreadBinding("research", "v1", AgentScopeCheckpointCodec.STATE_VERSION)),
                DurableJson.value("research request")));
```

将该 Executor 注册到 Runtime，并把父 Agent 的委派工具路由到它；子 Agent 按普通 Harness 注册。
创建 Thread、受理子 Turn 和保存映射共享一次 Backend 事务。重复执行及重启后读取已冻结的映射，
不会重新解析目标，也不会新增子任务。`TurnView.parent` 记录父 Thread/Turn/executionId 与原始 Run/Step；
父工具投影 `data.child`、内部 `ToolExecution.delegation` 指向对应子 Thread/Turn。

父任务暂停不会暂停子任务；父任务取消只取消映射中的子 Turn，不影响复用 Thread 中的其他任务。
取消先于受理时只保存取消记录，后续迟到的 start 不会创建子任务。事务内拒绝跨 Session、父 Thread
自身及未完成委派形成的 Thread 依赖环。`turn.delegated`、`tool.delegated` 和
`tool.delegation.cancel_requested` 是统一公开事件。子 Thread 在提交终态时一并保存待投递的结果。
父 Thread 以子 Turn ID 幂等写入收件箱，提交成功后才确认子 Thread 的待投递记录。
RocketMQ 向父 Thread 的 LiteTopic 发通知，漏投后从持久待投递索引补偿。
嵌入式后端使用本地通知，重启后通过同一索引补投。
