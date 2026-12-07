---
title: "Durable 部署架构"
description: "从本地单 JVM 到生产多副本，比较使用 RocketMQ 和使用 SSE/HTTP 的 Turn 调度、工具执行与用户事件传输。"
en_link: /dev/en/docs/harness/durable-deployment
---

本地快速启动把应用、Brain 和离线模型放在一个 JVM。生产部署将 Agent API、Brain 和 Hands Worker 作为三个可独立扩缩的角色。两种生产方案都支持用户 SSE 和跨实例实时预览，主要区别是 **Turn 怎样派发，以及 Brain 和 Hands 怎样交付工具命令与结果**。

| 部署形态 | 谁领取 Turn | 工具执行通道 | 用户如何看到输出 |
| --- | --- | --- | --- |
| 本地快速启动 | 进程内 DurableRuntime 从 LocalBackend 调度 | Quickstart 使用离线模型，单 JVM 即可运行 | 应用通过 Java Session API 订阅事件 |
| 生产 · RocketMQ | API 提交后发布就绪消息，Brain 消费消息并在 PostgreSQL 认领 | RocketMQ 命令、控制和更新 Topic | 独立 Agent API 提供 SSE。已提交事件来自 PostgreSQL，实时 delta 来自 Redis |
| 生产 · SSE/HTTP | Brain 从 PostgreSQL 发现到期任务并认领 | Hands 主动建立命令 SSE，通过 HTTP POST 回传回执和结果 | 与 RocketMQ 方案共用同一套公开事件通道 |

生产架构图采用分离部署并启用跨实例预览。图中的 Service 表示可寻址的服务入口，可由 Kubernetes Service、网关或内部负载均衡器承载。

## 本地快速启动

![本地部署架构。示例应用通过 Java 调用进程内 DurableRuntime，Runtime 驱动 ReActAgent 与离线模型，并通过 LocalBackend 保存状态。](/imgs/durable-deployment/local-zh.svg)

在包含该示例的仓库根目录执行，需要 **JDK 17 或以上、Maven 和 Bash**。示例使用确定性的离线模型，数据存放在临时目录里的 SQLite 和文件对象存储中。

```sh
bash agentscope-examples/durable/integrated/quickstart/run.sh
```

脚本依次启动两次 Spring Boot，复用同一目录和请求 ID。成功时，两次输出同一个 Turn ID 和 `status=SUCCEEDED`，首次 `modelInvocations=1`，第二次为 `0`。这验证了进程重启后可以找回已完成的 Turn。图中的事件回调发生在 JVM 内。另有独立的 HTTP 示例提供 `POST /api` 和 `GET /events`，其宿主只承担 API 角色。 [运行示例](/dev/zh/docs/harness/durable#运行示例)

## 生产部署 · RocketMQ

![RocketMQ 生产架构。API 通过 RocketMQ 发布 Turn 就绪消息。Brain 与 Hands 经 RocketMQ 交换工具命令、控制和结果。Redis 和 PostgreSQL 分别向 API 提供预览与已提交事件。](/imgs/durable-deployment/production-mq-zh.svg)

**Turn 调度。** 提交方将 Turn 写入 PostgreSQL，事务成功后由 `RocketMqTurnScheduler` 发布就绪消息。API-only 宿主也要装配发布端。Brain 消费消息时校验 Turn 修订与调度代次，在数据库事务中取得租约。持久派发记录支持漏发补偿和租约到期接管。

**工具执行。** Brain 的 `RocketMqRemoteExecutor` 向命令 Topic 派发工具调用。Hands 的 `RocketMqWorker` 将命令持久受理后确认消费，通过更新 Topic 回传执行状态和结果。Brain 持久去重并提交结果后确认更新消息。取消、查询等操作使用控制 Topic。Broker 对命令的确认只表示完成交接，工具终态以执行账本及结果更新为准。

**部署接线。** 部署支持 LiteTopic 的 RocketMQ Broker 与 Cluster Proxy，两侧客户端配置 gRPC Proxy 地址。在同一部署 namespace 下创建 Turn 就绪 NORMAL Topic、Turn 信号与 owner LITE 父 Topic，以及 Hands 的命令、控制和更新 LITE 父 Topic 和对应消费组。一个 Worker 池共用命令消费组与 Hands 账本。图中公共用户 SSE 由 API 提供，客户端通过该入口消费事件。 [Topic、消费组和调度器配置](/dev/zh/docs/harness/durable#rocketmq-执行)

## 生产部署 · SSE/HTTP

![SSE/HTTP 生产架构。Brain 从 PostgreSQL 领取 Turn。Hands 通过私有入口主动连接 Brain，以 SSE 接收命令、以 POST 返回回执和结果。用户仍经独立 API 接收完整事件与 delta。](/imgs/durable-deployment/production-no-mq-zh.svg)

**Turn 调度。** API 将请求和 Turn 提交到 PostgreSQL。Brain 通过数据库就绪索引发现任务并竞争租约。Brain 副本共享同一 SessionBackend，实例故障后由其他副本从持久状态继续执行。

**工具执行。** 用 `agentscope-durable-runtime` 的 `SseHandsExecutor` 注册工具执行器，在 Brain 或共享其
SessionBackend 的内部服务上挂载 Durable WebFlux 或 Web MVC starter 提供的 `hands(...)`，并向 Worker 池提供稳定地址。
`agentscope-durable-worker` 提供的 `SseHandsWorker` 主动建立一条出站长连接，可以并发服务多个
Session。以下路径均相对于该私有入口。

| 请求 | 数据流向 | 用途 |
| --- | --- | --- |
| `GET commands/stream` | Hands 发起连接，Brain 向 Hands 推送 | 接收持久命令。Worker 晚连或断线时，尚未获回执的命令可在租约到期后重新投递 |
| `POST receipts` | Hands → Brain | 确认命令已被 Hands 持久受理，重复命令按 executionId 去重 |
| `POST events` | Hands → Brain | 回传执行更新及结果。Hands 可从账本补发，直到 Brain 确认 |

生产入口应对 Worker 池做身份校验，按 Session 授权，关闭代理的 SSE 响应缓冲，并为结果 POST 保留并发容量。Brain 与 Hands 各自的同角色副本共享对应账本，可复用一个 PostgreSQL 实例。仓库双进程示例使用回环地址和本地存储，适合先验证协议。 [SSE / POST 接线说明](/dev/zh/docs/harness/durable#worker-主动连接的-sse)

## 生产部署共有的用户 SSE 与基础设施

**用户只需连接 Agent API。** 例如，用户的 SSE 连到 API A，推理由 Brain B 执行。A 在同一条客户端连接上输出以下两类内容，用户可以通过任意授权 API 副本重连。

| 内容 | B 到 A 的通信路径 | 断线后的行为 |
| --- | --- | --- |
| 模型 delta / chunk | B 通过 `RedisLiveEvents` 发布到 Redis Pub/Sub。A 订阅同一部署频道，按 Session 过滤并转发给已开启预览的连接 | 尽力交付。预览帧没有续接游标，完整消息到达后替换暂存预览 |
| 完整消息、工具结果、状态事件 | B 提交事件及 Session 有序索引。PostgreSQL 在事务提交后通过 `NOTIFY` 发送事件与提交水位，A 通过 `LISTEN` 接收并在内存按 Session 扇出 | 按持久游标补齐。提交水位可发现末条事件缺失，监听连接恢复后检查活跃 Session 的尾部 |

每个 API 实例配置专用的 PostgreSQL 监听连接，使用直连或 Session 池化。读写副本启用相同的 `sessionEventPush` 配置和同一部署的 32 字节密钥。正常连流在内存分发，建立初始游标、重连、发现序号缺口或通知载荷超限时读取持久记录。启用前创建的 Session 沿用旧的轮询路径。图中两种生产部署均通过 Redis 传递跨实例预览。 [实时预览配置](/dev/zh/docs/harness/durable#分离部署的实时预览传输) · [PostgreSQL 事件推送配置](/dev/zh/docs/harness/durable#通过-postgresql-推送已提交事件)

**推理、沙箱与存储。** Brain 调用已有的模型网关或推理服务。Hands 仅在执行沙箱工具时按 Session 选择工作区。MCP 工具使用已配置的服务连接，自定义 Java 工具使用部署在 Worker 的实现。Brain 为 Agent 注册对应的工具契约。沙箱 Provider 提供执行环境和工作区持久化。需要会话创建时预热的部署，由平台把 Session 准入接到准备任务，可将 Dispatcher 嵌入宿主或独立运行。工作区卷或快照的恢复、空闲回收由平台与所选供应商实现。大检查点和产物可选用独立对象存储，SSE 工具通道当前使用有大小上限的内联载荷。 [持久 Sandbox 绑定](/dev/zh/docs/harness/durable#持久-sandbox-绑定)
