---
title: "检查点、恢复与分支"
description: "复用原生状态、从已结清的位置创建分支，并识别可恢复的边界。"
en_link: /v2.1.0-beta2/en/docs/durable/core/checkpoints
---

故障接管通常由 Runtime 自动进行，保留原 Turn。应用要主动回到较早的原生状态或从那里探索另一条路径时，才使用 Thread 的检查点接口。

| 场景 | Thread API | 对现有工作的影响 |
| --- | --- | --- |
| 查找可选位置 | `thread.checkpoints(after, limit)` | 在保留的记录中选择已结清、可恢复的位置。 |
| 恢复到原 Thread | `thread.restore(position, expectedPosition, requestId)` | 目标须空闲且当前位置符合预期。并发变化产生冲突，重新查询后再决定。 |
| 创建独立上下文 | `thread.fork(position, targetThreadKey, requestId)` 或 `forkSession(...)` | 新目标继承兼容的原生基线。已经发送的邮件、付款等业务效果仍然存在。 |

## 在独立 Session 中继续

从保留的已结束 checkpoint 分支到独立 Session 时，在源 Thread 上指定同一
namespace 内的新 Session key。

```java
var branch = conversation.mainThread().forkSession(
        checkpointPosition, new SessionKey("demo", "alternate"), "fork-alternate");
branch.submit("alternate-1", "探索另一种方案。");
```

新 Session、主 Thread 和恢复基线一起可见。主 Thread 继承源绑定和 checkpoint 中的
私有资源。响应丢失后，可用同一源 checkpoint、目标 key 和请求 ID 重试。
已由其他请求创建的目标会返回冲突。对已有 Session 中的 Thread 使用 `fork`。
外部文件和 Sandbox 生命周期遵循其配置的存储契约。

## 恢复边界

Thread 固定 Harness 和原生状态版本，重启需要匹配的工厂、工具绑定与执行环境。
共享后端的接管实例也需要能读取原先保存的原生状态。

恢复需要活动 Runtime 和可访问的存储。关闭 Runtime 不会取消持久任务，
也不会关闭调用方拥有的后端和 Provider。全部宿主停止后，需要外部进程管理器重新启动宿主。

每个 Thread 在独立事务范围内保存租约、Turn 队列、原生日志、checkpoint 和公共事件。
运行中的普通日志追加校验本 Thread 的租约和日志位置。使用 PostgreSQL 时，不同
Thread 可以并行落盘。Session 生命周期及委派受理需要协调多个 Thread 时，使用目录事务。
新布局需要使用新的 Durable 存储，参考后端会拒绝旧版本的存储格式。
