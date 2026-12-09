---
title: "存储与跨实例事件"
description: "选择 Backend，配置跨实例已提交事件和实时预览。"
en_link: /dev/en/docs/durable/deploy/storage
---

## SessionBackend 部署适配

应用选择一套完整 Backend，自定义集成才需要了解底层存储 SPI。

`LocalBackend.open(directory)` 创建 `directory/durable.db`，完成 SQLite 初始化和进程内
通知装配。重启时打开同一目录即可恢复原 Session，无需数据库服务或消息队列。

选择 `LocalBackend.file(directory)` 可使用纯文件后端。每个事务将涉及的所有 scope 原子保存
到同一个文件快照。大型原生日志条目和检查点引用共享的不可变分块。

生产 PostgreSQL 接入已有 DataSource：

```java
import io.agentscope.extensions.durable.jdbc.PostgresBackend;

// 部署阶段使用有 DDL 权限的身份初始化，先于应用启动执行：
PostgresBackend.initializeSchema(dataSource);

// 常规启动检查已有表结构，默认不执行 DDL。
var backend = PostgresBackend.builder()
        .dataSource(dataSource)
        .notifications(rocketMqWakeups) // 可选，默认使用进程内提示。
        .build();
```

开发环境也可以在 builder 上显式设置 `initializeSchema(true)`。
数据库/schema 选择和连接池由 DataSource 管理。两种适配均返回 `SessionBackend`，
使用相同 Runtime、AgentScope 工厂和事件回调。切换部署适配不会自动迁移已有数据。

关闭时先关闭订阅和 Runtime，再关闭 Backend。使用 try-with-resources 时，
按 backend、Runtime、subscription 的顺序声明，资源会按相反顺序关闭。
Backend 关闭自己拥有的记录存储访问；PostgreSQL 不关闭传入的 DataSource 或通知传输。
所有使用者停止后，由宿主关闭 `RocketMqWakeups` 和对应 SDK 客户端。

## 生产部署共有的用户 SSE 与基础设施

**用户只需连接 Agent API。** 例如，用户的 SSE 连到 API A，推理由 Brain B 执行。A 在同一条客户端连接上输出以下两类内容，用户可以通过任意授权 API 副本重连。

| 内容 | B 到 A 的通信路径 | 断线后的行为 |
| --- | --- | --- |
| 模型 delta / chunk | B 通过 `RedisLiveEvents` 发布到 Redis Pub/Sub。A 订阅同一部署频道，按 Session 过滤并转发给已开启预览的连接 | 尽力交付。预览帧没有续接游标，完整消息到达后替换暂存预览 |
| 完整消息、工具结果、状态事件 | B 提交事件及 Session 有序索引。PostgreSQL 在事务提交后通过 `NOTIFY` 发送事件与提交水位，A 通过 `LISTEN` 接收并在内存按 Session 扇出 | 按持久游标补齐。提交水位可发现末条事件缺失，监听连接恢复后检查活跃 Session 的尾部 |

每个 API 实例配置专用的 PostgreSQL 监听连接，使用直连或 Session 池化。读写副本启用相同的 `sessionEventPush` 配置和同一部署的 32 字节密钥。正常连流在内存分发，建立初始游标、重连、发现序号缺口或通知载荷超限时读取持久记录。启用前创建的 Session 沿用旧的轮询路径。图中两种生产部署均通过 Redis 传递跨实例预览。 [实时预览配置](/dev/zh/docs/durable/deploy/storage#分离部署的实时预览传输) · [PostgreSQL 事件推送配置](/dev/zh/docs/durable/deploy/storage#通过-postgresql-推送已提交事件)

**推理、沙箱与存储。** Brain 调用已有的模型网关或推理服务。Hands 仅在执行沙箱工具时按 Session 选择工作区。MCP 工具使用已配置的服务连接，自定义工具使用部署在 Worker 的实现。Brain 为 Agent 注册对应的工具契约。沙箱 Provider 提供执行环境和工作区持久化。需要会话创建时预热的部署，由平台把 Session 准入接到准备任务，可将 Dispatcher 嵌入宿主或独立运行。工作区卷或快照的恢复、空闲回收由平台与所选供应商实现。大检查点和产物可选用独立对象存储，SSE 工具通道当前使用有大小上限的内联载荷。 [持久 Sandbox 绑定](/dev/zh/docs/durable/core/tool-bindings#持久-sandbox-绑定)

## 分离部署的实时预览传输

默认 `LiveEvents.local()` 只连接同一个 Runtime 装配内的生产者与观察者。Brain/API 分离部署
而且需要实时预览时，两侧必须配置同一个共享 `LiveEvents` 传输。即使该传输缺失或丢事件，
Durable 执行、历史和最终结果仍保持正确。

可通过 `agentscope-extensions-redis` 的 `RedisLiveEvents` 使用 Redis Pub/Sub。Brain 和各 API
宿主通过 `DurableRuntime.builder().liveEvents(...)` 配置同一个应用专用频道。Brain 使用
`new RedisLiveEvents(channel, redisConnection.sync(), null)`，API 宿主使用
`new RedisLiveEvents(channel, null, redisPubSubConnection)`。为订阅分配专用连接，将频道访问
限制在受信任的应用角色。缓冲区满或单条消息超过 64 KiB 时丢弃预览。关闭时先停止 Runtime
和传输，再关闭应用持有的连接。

## 通过 PostgreSQL 推送已提交事件

无事件 Broker 的部署可以为 API 和 Brain 的 PostgreSQL backend 启用推送。同一部署
的所有写入和读取副本使用同一个 32 字节密钥，对通知载荷进行认证和加密。同数据库
里的不同部署也使用各自的密钥。

```java
var backend = PostgresBackend.builder()
        .dataSource(records)
        .sessionEventPush(listenerDataSource, deploymentKey)
        .build();
```

每个 API 实例使用一条直连或 Session 池化的 PostgreSQL 监听连接。Durable WebFlux 和
Claude 事件入口先订阅，再读初始游标，之后
在内存中按 Session 扇出已提交事件。Session 提交索引固定不同 Thread 写入的顺序，
按 Thread 过滤的连接继续使用原 Thread 游标。事件和提交水位在同一事务保存，
PostgreSQL 在提交后发送通知。

推送正常时，SSE 连接直接收到完整事件，无需查询事件历史。初始化历史、重连或出现
缺口才按持久游标补齐。每次提交都会单独发出水位，最后一条事件帧丢失时可立即触发
补齐。PostgreSQL 监听连接重连后会修复活跃 Session 的尾部。256 KiB 以内的消息拆成
有界的加密通知，更大的消息通过水位触发补读。专用监听连接还会检查数据库连接存活。

此模式适用于启用推送后创建的 Session。既有 Session 继续使用原轮询流。创建推送
Session 前应将所有写入副本接入相同配置。实时 delta 继续使用已配置的 `LiveEvents`
传输，仅用于预览。

## 扩展基础设施

| 扩展点 | 契约 |
| --- | --- |
| `SessionBackend` | 状态、命令、检查点/意图/结果原子提交、公共快照和事件重放 |
| `RecordStore` | 存储实现 SPI，提供原子 Session 记录及权威存储时间 |
| `Wakeups` | 可选 Session 变更提示，不替代已提交状态和事件重放 |

完整适配负责组合这些组件。高级集成仍可使用 `TransactionalSessionBackend(recordStore)`
和 `backend.withWakeups(transport)`，或为不同物理布局实现完整 `SessionBackend`。
更换存储时，必须保持检查点与意图、结果与恢复条件之间的原子关系。

所有写入口、Runtime 和 HTTP handler 都使用装配后的 Backend。
远程写入也需配置权威服务端；只给某个 HTTP 客户端配置通知，无法观察其他客户端的写入。
`wakeups()` 是本地装配能力，不是 HTTP 操作。

通知在提交成功后发布，通知或错误回调失败不改变已确认的写入。
轮询补偿提交后、发布前丢失的提示，以及被消费组交给其他宿主的提示。
唤醒回调只调度或唤醒工作。RocketMQ 在本机监听者均成功返回后 ACK；
失败允许重投，之前已经成功的监听者也可能再次收到提示。
