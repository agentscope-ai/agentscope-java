---
title: "原子提交与执行租约"
description: "了解一个 Thread 怎样保存进度、排除过期写入，以及数据库事务能保护哪些操作。"
en_link: /dev/en/docs/durable/internals/commits-and-leases
---

同一个 Turn 可能先后在两个进程上执行。如果实例 A 暂时失去数据库连接，实例 B 接手后，A 又带着一份旧的模型回复回来，哪一份结果可以生效？

Durable 把这个问题拆成两部分。**租约决定谁有权推进 Turn，提交决定下一位执行者能看到哪些事实。** 下文以 `TransactionalSessionBackend` 为例，说明这种约束怎样落到持久存储。

## 状态按什么范围保存

`SessionKey` 由命名空间和会话 ID 组成。加上 `threadId` 得到 `ThreadKey`。Session 管理会话目录、主 Thread 和成员 Thread 的生命周期。每个 Thread 有自己的定义绑定、有序 Turn 队列、租约、原生日志、检查点和事件序列。

同一 Thread 的后续问题可以随时入队，只有队首 Turn 能获得执行权。不同 Thread 可以独立推进，同一个 Turn 内也可以并行执行多个工具。需要跨 Thread 协调的操作，如创建子 Thread、受理子 Turn 并保存父子关联，由后端在同一次目录事务中处理。

| 存储 | 保存在哪里 | 接手实例必须能访问什么 |
| --- | --- | --- |
| `LocalBackend.open(directory)` | `durable.db` 保存 SQLite 记录，通常在 `objects/` 保存大对象。Windows 上新对象写入 SQLite | 重启时保留整个目录，适合单机使用 |
| `PostgresBackend` | PostgreSQL 保存记录，默认也由数据库保存内容，可另配 `ObjectStore` | 同一数据库和 schema，以及配置的对象存储 |
| 自定义后端 | `RecordStore` 提供事务和到期工作索引，`ObjectStore` 保存按引用读取的内容 | 所有副本须能按原引用读取内容，并遵守同样的并发与提交约束 |

对象存储独立部署时，后端可以先写入对象，再把引用放入事务。读者通过已提交的引用访问内容。数据库事务只控制引用何时可见，不能回滚一次外部对象上传。备份和迁移时要同时保留可达对象。参考后端会拒绝不兼容的旧存储格式，升级前请在副本上验证读取和恢复。

SQLite 和 PostgreSQL 支持按页逆向扫描。用 `RecordStore.keysBefore` 查询作用域键，用 `Transaction.keysBefore` 和 `Transaction.partsBefore` 查询作用域内的键和记录。首页游标传 `null`，后续传上一页最后一个键，下一页不再包含该键。结果按指定前缀匹配，按键的 UTF-8 字节序降序排列，而非按修改时间排序。自定义存储可以只支持正向扫描，此时逆向扫描会抛出 `UnsupportedOperationException`。

## 一次 Commit 保存什么

假设退款工具已拿到银行受理号，现在需要等回执。只保存受理号会遗漏唤醒条件，只更新页面上的“处理中”会遗漏下一步该执行的逻辑。阶段处理器因此将相关变化放进同一次提交。

| 提交中的信息 | 此次等待时的内容 |
| --- | --- |
| 工具阶段 | 原调用下次进入 `verify`，私有检查点保存退款号 `R42` |
| 业务状态 | 将 `latestRefund` 更新为 `WAITING_BANK`，附上读取时的业务键修订号 |
| 结果应用 | 本阶段已读取提交银行的子操作结果，记录它已被父工具消费 |
| 调度条件 | Turn 进入 `WAITING`，匹配 `x.refund.R42` 或到达截止时间后再检查 |
| 公开变化 | 记录阶段进度事件，供客户端按游标读取 |

后端校验条件后，一起写入这一批变化和对应的调度记录。若业务键的修订号发生冲突，本次阶段更新整体失败。接手者仍从之前的已提交阶段继续。另一次提交可以仅追加原生 Journal，也可以同步保存模型调用、工具意图和新的上下文基线。**一次 Turn 通常有多次 Commit。** 等待四小时并不会让数据库事务持续四小时。

`Commit` 是适配器与后端之间的写入协议。应用通过 `submit`、`respond`、`signal` 或可恢复工具的返回值表达意图，通常无需自行构造 `Commit`。退款 API 调用发生在外部系统，仍需要业务幂等键和查询能力。

## 旧实例为什么写不回去

```mermaid
sequenceDiagram
    participant A as 实例 A
    participant DB as 共享后端
    participant B as 实例 B
    A->>DB: 认领队首 Turn
    DB-->>A: 租约 epoch 7
    A->>DB: 提交进度并续租
    Note over A,DB: A 失联，租约到期
    B->>DB: 认领同一 Turn
    DB-->>B: 租约 epoch 8 和恢复位置
    A->>DB: 用 epoch 7 提交新进度
    DB-->>A: FENCED
    B->>DB: 用 epoch 8 提交新进度
```

租约记录持有者 `owner`、代次 `epoch` 和到期时间。Runtime 在执行期间独立续租。存储端按自己的时间校验当前队首、持有者、代次和有效期。每次重新授予执行权都会推进代次。即使新实例尚未写入任何业务进度，旧实例也不能再用已失效的租约提交新进度。

其他校验保护不同的并发边界。

- **Turn 修订号**防止状态切换覆盖并发控制。单纯追加运行日志时，后端可按租约和预期日志位置校验，让无关的输入更新与日志追加共存。
- **Journal 位置**防止两批原生事件接到同一个旧日志末尾。**业务键修订号**保护各自的 `ThreadState` 值。
- **提交回执**处理数据库已经提交但响应丢失的情况。按原 `commitId` 和相同内容重试会取得已有回执。相同标识携带不同内容会产生冲突。

租约只能阻止过期实例写入新的 Durable 进度。它无法撤销已经发给外部服务的请求。工具返回得很晚时，需要按[原工具执行标识核对结果](/dev/zh/docs/durable/internals/tool-recovery)。

## 区分三种重试

| 遇到的问题 | 重试时保持什么不变 | 能保证什么 |
| --- | --- | --- |
| 客户端没收到提交响应 | 同一 Thread、`requestId` 和相同输入 | 找回已受理的 Turn |
| 执行实例没收到提交回执 | 同一次 `commitId` 和相同提交内容 | 后端能识别已经提交的写入 |
| 外部服务没返回结果 | 同一次 `executionId` 和业务操作号 | 可以关联原操作，能否安全重发取决于外部系统的契约 |

下一步可以查看[调度与故障接管](/dev/zh/docs/durable/internals/turn-scheduling)，了解提交完成后哪个组件会再次检查这条 Turn。
