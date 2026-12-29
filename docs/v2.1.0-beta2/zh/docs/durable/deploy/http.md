---
title: "无 RocketMQ 的分离部署"
description: "使用 PostgreSQL 调度 Brain，Hands 通过出站 SSE 连接接收命令并回传结果。"
en_link: /v2.1.0-beta2/en/docs/durable/deploy/http
---

## 生产部署 · SSE/HTTP

![SSE/HTTP 生产架构。Brain 从 PostgreSQL 领取 Turn。Hands 通过私有入口主动连接 Brain，以 SSE 接收命令、以 POST 返回回执和结果。用户仍经独立 API 接收完整事件与 delta。](/v2.1.0-beta2/assets/imgs/durable-deployment/production-no-mq-zh.svg)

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

生产入口应对 Worker 池做身份校验，按 Session 授权，关闭代理的 SSE 响应缓冲，并为结果 POST 保留并发容量。Brain 与 Hands 各自的同角色副本共享对应账本，可复用一个 PostgreSQL 实例。仓库双进程示例使用回环地址和本地存储，适合先验证协议。 [SSE / POST 接线说明](/v2.1.0-beta2/zh/docs/durable/deploy/http#worker-主动连接的-sse)

## Worker 主动连接的 SSE

`agentscope-durable-runtime` 提供 `SseHandsExecutor`，`agentscope-durable-worker` 自带 `SseHandsWorker`。
Worker 建立一条出站命令流，
可以并发执行多个 Session 的工具。Brain 与 Hands 池各自持久化账本，同一侧的多个副本
共享该侧 PostgreSQL 记录。Brain 直接使用数据库发现 Turn，装配时省略
`RocketMqTurnScheduler`。

将 `new SseHandsExecutor()` 注册为 Brain 的 `hands` Executor。在 Brain 或共享其
SessionBackend 的内部服务上挂载
`web.hands("/internal/hands/", remote, authorizer)`。启动 Brain Runtime 后，
它会派发已持久化的工作。配置 TLS，关闭代理响应缓冲，并给每个请求校验 Worker 池身份。
授权回调收到空 Session 时先检查池身份。受理回执和结果还会带目标 Session 调用该回调。

WebFlux 宿主通过 Reactor Netty 异步写出命令流，邮箱读取及回执、结果事务交给有界 I/O 调度器。公共 API 路由
与 Hands 私有路由可独立注册。Hands 进程直接使用 Worker 模块的出站客户端。

在 Hands 侧用 `SseHandsWorker.builder(baseUri, "hands", handsRecords, resolver)` 构建并
调用 `start()`。在 `baseUri` 末尾保留斜杠。通过 `transport(client, headers)` 传递凭据，
通过 `authorize` 验证每条命令，再受理到本地账本。`parallelism(start, recovery)`
分别限制工具启动和恢复并发。Worker 对每项执行调用 resolver，沙箱工具按 Session 解析
绑定，使每个 Session 有独立的沙箱和工作区。

Worker 在该路径下打开 `GET commands/stream`，持久受理后用 `POST receipts` 确认，
执行事件通过 `POST events` 回传。断线后，未获回执的命令可在投递租约到期后重投，
Hands 根据原执行 ID 去重。Hands 从持久账本补发事件，直到 Brain 确认。该私有流与
用户 Session 事件流独立。单条内联命令或执行事件的上限为 16 MiB。批次编码后超限时，
Brain 会将其拆成多条投递，单个工具命令必须能放进一条投递。事件回传失败后，Hands
会在账本中保留事件并安排重试，其他 Session 可以继续回传。
