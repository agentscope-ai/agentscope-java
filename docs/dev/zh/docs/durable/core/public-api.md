---
title: "公共 API 与协议适配"
description: "通过 SDK 调用 Runtime，通过 HTTP 提供公共 API，或通过 Claude 和 AG-UI 适配器接入客户端。"
en_link: /dev/en/docs/durable/core/public-api
---

## 独立业务 API 与 HTTP

API-only Runtime 只需访问后端，创建新会话时注册定义元数据或 definitionResolver，
无需本地模型、Agent 工厂或 Executor。已有会话的查询不要求重新注册定义。

```java
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpointCodec;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpoints;

var api = DurableRuntime.builder().backend(backend)
        .definition("assistant", "definition-v1", AgentScopeCheckpointCodec.STATE_VERSION)
        .checkpoints("assistant", AgentScopeCheckpoints::restore)
        .build();
// API-only：不调用 start；这个 Runtime 不认领任务。
```

checkpoint 恢复使用 `agentscope-durable-adapter-harness-agentscope` 内的 codec，不构造 Agent，
但制品仍依赖 Harness。原生状态在内部校验和复制，恢复目标必须空闲且位置匹配；
fork 指向同 namespace 下的其他 Thread，并继承源定义版本；目标 Session 必须已存在。
目标 Thread 的恢复事件进入目标 Session 的时间线；继承的原生对话历史属于私有恢复状态，不伪造历史公开事件。

在提供 HTTP 服务的 Spring Boot 应用中选择一个 Durable starter。Servlet 应用引入
`io.agentscope:agentscope-durable-webmvc-spring-boot-starter`，响应式应用引入
`io.agentscope:agentscope-durable-webflux-spring-boot-starter`。两者分别提供 `DurableWebMvc` 和
`DurableWebFlux` Bean，由应用按需注册路由。嵌入式 Runtime、纯 MQ Brain 和主动连接 Brain 的 Hands 都无需引入这两个 starter。宿主通过
authorizer 校验可信身份、namespace 和 Session，fork 分别授权源与目标。公开路由只接受
用户操作，拒绝 claim、commit 和原生状态访问等内部操作。

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.http.DurableHttpApi.Authorizer;
import io.agentscope.extensions.durable.webflux.DurableWebFlux;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

@Bean
RouterFunction<ServerResponse> durableRoutes(
        DurableWebFlux web, DurableRuntime api, Authorizer<ServerRequest> authorizer) {
    return web.publicApi("/api", "/events", api, authorizer);
}
```

监听地址、端口和 HTTP 服务的生命周期由 Spring Boot 管理。
WebFlux 异步等待 SSE 事件，阻塞式 Backend 调用交给有界 I/O 调度器。MVC 在 Servlet 异步任务上写出 SSE。两者共用 Durable 事件帧和断线重连游标。MVC starter 默认用独立线程池处理最多 64 条并发流，宿主可提供名为 `durableMvcStreamExecutor` 的 `AsyncTaskExecutor` 调整上限。嵌入 Runtime 的应用可以直接调用它。

```java
import io.agentscope.durable.http.DurableHttp;
import java.net.URI;

var web = DurableRuntime.builder()
        .transport(new DurableHttp(URI.create("http://127.0.0.1:8080/api")))
        .build();
var sameSession = web.getSession(new SessionKey("application", "conversation-1"));
```

本地 Backend 与公共 transport 二选一。`HttpSessionBackend` 是受信任执行宿主使用的
完整内部 Backend 适配，不应作为公网用户操作面。无执行配置的 Runtime 调用 start 会报错。
Brain 另行装配 Harness/Executor 并 start，持续扫描、认领和恢复；MQ 提示可以降低延迟，
提示缺失仍靠持久状态扫描推进。关闭 API 或 SSE 不影响其他 Brain。

## 从 HTTP 客户端操作任务

在宿主将公开操作挂载为 `POST /api` 后，客户端发送 `version`、`operation` 和 `payload`。例如，使用 HTTP 示例注册的 `http-server-demo` 定义创建会话，再订阅它的已提交事件：

```sh
curl -sS http://localhost:8080/api -H 'Content-Type: application/json' \
  -d '{"version":"durable.v1","operation":"createSession","payload":{"session":{"namespace":"demo","sessionId":"ticket-42"},"definition":"http-server-demo","metadata":null}}'
curl -N 'http://localhost:8080/events?namespace=demo&sessionId=ticket-42'
```

`submit` 的载荷给出 `session`、`threadId`、`requestId` 和结构化 `input`，回执返回 `turnId`。以相同会话、Thread 和 Turn 身份调用 `getTurn` 读取状态，`getTurnProgress` 查询阻塞原因。真实部署还需携带宿主要求的认证信息。[事件帧与续读](/dev/zh/docs/durable/core/events)

HTTP `submit` 可以用 `Idempotency-Key` 请求头代替 `payload.requestId`，也可以在两处传相同的值。请求头只能有一个值，且不能是空白或包含逗号；请求头无效或与 `payload.requestId` 不一致时返回 HTTP 400。用相同的键、Session、Thread 和输入重试会返回原受理回执，同一个 Thread 内用原键提交不同输入时返回 HTTP 409。持久化后端可跨进程重启保留回执。

## Claude 与 AG-UI 客户端

`agentscope-durable-adapter-claude` 将完成消息和显式订阅的实时消息增量映射为 Claude
Managed Agents 事件格式。为当前连接启用 `EventDeltaType.MESSAGE` 后，可将
`ClaudeEventStreamSink` 传给 `SessionEventStream.forEach`。使用已授权的 Session 句柄调用
`new ClaudeSessionEvents(session).sendMessage(requestId, event)`，可提交包含文本或 URL/base64
图片的 Claude `user.message`。用相同请求 ID 重试会沿用原受理结果。回执包含持久消息 ID，
受理时的 `processed_at` 为空。输入进入 AgentScope 原生检查点后，事件流交付含处理时间的同一消息。
审批时将投影的 `agent.tool_use` ID 作为 `tool_use_id`，
通过 `sendToolConfirmation(requestId, event)` 将 `allow` 或 `deny` 写回原 Thread 和 Turn。
应答应用后，事件流沿用回执 ID 并交付处理时间。使用 `sendToolResult` 发送
`user.custom_tool_result`，为手动工具提交文本、图片和可选的 `is_error`。
使用 `sendInterrupt` 提交 `user.interrupt`，有 `session_thread_id` 时只针对指定 Thread，
省略时选中所有打开 Thread 中已开始的 Turn。相同请求 ID 重试时沿用原目标。
通过 SDK 可调用 `session.cancelActiveTurns(requestId, threadId)`，全部目标结清后事件流交付处理时间。
使用 `listEvents(page, limit, types)` 按提交顺序读取 Claude 格式的历史。
返回的 `next_page` 延续首屏的历史水位和事件类型筛选条件。
`agentscope-durable-adapter-agui` 通过
`DurableAguiEventStreamSink` 将同一规范化事件流映射到现有 AG-UI 1.0 `AguiEvent` 类型。

## Claude 事件端点

在 JDK `HttpServer` 的 `/v1/sessions/` 挂载
`new ClaudeSessionEventHandler(runtime, recordStore, authorizer)`。授权回调将请求中的 Session
解析为调用者有权访问的命名空间。Handler 在 `managed-agents-2026-04-01` beta 下提供
`POST /v1/sessions/{id}/events`、`GET /v1/sessions/{id}/events` 和
`GET /v1/sessions/{id}/events/stream`。API 副本共享持久 `RecordStore`。
携带 `Idempotency-Key` 可重试发送批次。批次按传入顺序处理，若后续项失败，已受理项的回执
仍可用原键重试取得。

历史支持 `order=asc` 或 `order=desc`、`types[]` 及基于处理时间的 `created_at` 区间筛选。
当各打开的 Thread 停在手动工具应答上时，Session 以 `requires_action` 返回尚待应答的事件 ID。
新流从当前水位开始。断线后可将最后一条已提交 SSE 帧的 `id` 放在 `Last-Event-ID` 中续接。
使用 `event_deltas[]=agent.message` 启用消息预览。预览帧不分配续接 ID。
[Claude 事件流](https://platform.claude.com/docs/en/managed-agents/events-and-streaming)
