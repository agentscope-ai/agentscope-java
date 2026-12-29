---
title: "用 Durable SDK 自建会话服务"
description: "在 Java 应用中绑定版本、接收授权回调，独立部署会话入口和执行实例。"
en_link: /dev/en/docs/durable/applications/managed-agents/custom-service
---

如果业务系统需要自行定义 API、托管执行进程或接收授权回调，可以直接在 Java 应用内嵌入 Durable SDK。这里用一张跨班次的工单说明平台开发者要保存哪些关联信息，以及如何把请求受理与执行拆到不同进程。

如果已经部署了 Managed Agents，请直接使用[平台会话 API](/dev/zh/docs/durable/applications/managed-agents/sessions)。下文的 `/api`、`/events` 和 `durable.v1` 是独立示例的接口。

客服在工单系统里请 Agent 核查一笔退款。Agent 需要客户重新授权，客服下班时工单还没有办完。次日客户完成授权，此时平台已经发布了新版 Agent。接班的客服打开原工单，应当能看到上次的核查结果、授权进度和后续处理记录。

![平台关联版本、工具和权限。托管应用内的会话 API 调用内嵌的 DurableRuntime，后者调度 Agent 执行并保存进度。](/imgs/durable-applications/managed-agents-zh.svg)

图中采用[同进程部署](/dev/zh/docs/durable/deployment/in-process)。平台校验成员权限、选择版本并将请求路由到相应的会话。托管应用内的 `DurableRuntime` 调度 Turn，记录进度和等待条件。Harness 组织上下文、调用模型并选择工具。需要独立扩容时，可以分开部署会话入口和执行实例，执行实例仍在进程内运行 Runtime。

## 发布一个可恢复的 Agent 版本

**已受理的工作沿用创建 Thread 时绑定的定义，每次访问业务资源时都要检查当前权限。** 例如，客服平台将 `refund-assistant` 的默认版本从 `v1` 切到 `v2`。新会话使用 `v2`，原工单仍由能运行 `v1` 的实例接手。客户撤销的账号授权即使在旧会话中也必须生效。

| 平台管理的资源 | 发布或创建会话时 | 任务接续时 |
| --- | --- | --- |
| Agent 定义 | 把发布别名解析为具体版本，保存指令、模型配置、Harness 和适配器版本 | 按 Thread 的绑定加载兼容定义，读取对应格式的检查点 |
| Tool、Skill 与 MCP | 记录工具参数、允许使用的 MCP 工具、Skill 包版本和执行方式 | 按原清单和当前权限装配工具。远程作业需能按原标识查询、接收回调或取消 |
| 身份与连接 | 区分用户授权和服务账号，关联主体、连接引用和审批策略 | 按当前授权从连接服务获取凭据，避免在消息或检查点中保存密钥 |
| 执行环境 | 选择沙箱模板、网络策略、工作区或用户设备 | 重连原工作区，核对已派发的操作，再决定能否继续 |

Durable 的 `ThreadBinding` 记录 `harness`、`definitionVersion` 和 `stateVersion`。**完整的发布清单和历史制品由平台保存。** 发布或回滚时可先只调整新会话的默认版本，保留能处理旧绑定的执行实例。缺少兼容实例时，平台应展示等待原因。升级已有会话还需要单独验证状态兼容性和迁移方案。

## 把业务操作映射到 Session API

平台为工单分配稳定的 `SessionKey(namespace, sessionId)`，记录归属、成员和渠道。客服换班、客户端重连或 API 副本更换时，都能按工单号找回同一会话。

| 用户操作 | 平台负责 | Durable Java API |
| --- | --- | --- |
| 新建或重开工单 | 校验租户和成员，选定版本，建立或查找目录映射 | `runtime.createSession(key, definition)` 创建 Session 和主 Thread。`runtime.getSession(key)` 打开已有会话 |
| 发消息或按计划跟进 | 保存发起人和回复渠道。用消息 ID，或计划 ID 加本次触发时间生成请求号 | `session.submit(requestId, input)` 持久受理，返回的 Turn 可读取 `turnId()` |
| 查看进度 | 按可见范围展示消息、产物和待办 | `session.snapshot()`、`session.subscribeEvents(...)` 读取进展，`turn.progress()` 查询阻塞原因 |
| 补充要求或另提问题 | 判断消息针对哪项工作 | 适配器支持时用 `turn.steer(...)` 指导当前任务，新问题用 `submit` 排队 |
| 审批或交回外部结果 | 校验操作者、原调用、参数或回调来源 | 确认用 `turn.respond(...)`，手动工具用 `respondTool(...)`，自定义工具登记的等待键用 `signal(...)` |
| 离开、停止或关闭 | 区分退出页面、取消任务和归档会话 | 离开时关闭订阅，`turn.cancel(requestId)` 请求停止，全部任务结束后可用 `session.close()` 关闭会话 |

**回执丢失时不要另建任务。** 在原 Thread 上用相同请求号和相同输入重试 `submit`，可以取回同一个 Turn。若 Session 已创建但业务目录写入失败，先按原标识核对归属与绑定，再补写映射。搜索和列表可以根据已提交事件更新，任务状态以 Runtime 的记录为准。

### 授权回调跨过一次发布

1. **登记等待。** 核查工具发现个人连接已过期。应用把授权链接发给账号持有人，自定义可恢复工具保存关联标识并等待回调。执行实例可释放资源。
2. **接收回调。** 客户完成授权后，连接服务保存新凭据。平台验证回调、账号和当前权限，按原 Session、Thread、Turn 及工具登记的等待键调用 `turn.signal(requestId, key, payload)`。如果等待的是工具执行审批，则由审批人通过原 `interactionId` 提交决定。
3. **继续原工单。** 兼容 `v1` 的执行实例接续原 Turn。若外部操作可能已经生效，工具先查询原作业。接班客服从会话事件看到结果，无需重新提交退款。

登录授权由业务平台完成。如何在工具里保存等待位置、核对外部结果，见[自定义可恢复工具](/dev/zh/docs/durable/features/tool-execution#自定义可恢复工具)。

## 让多个入口共用托管服务

CLI 可以把项目目录关联到服务地址、Agent 和最近的会话。Web Chat 和业务应用则从会话目录找到相同的 `SessionKey`。应用可以围绕 [`durable.v1` 公共协议](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-durable/protocol/public-interaction-contract.md)封装这些入口。

| 接入方式 | 客户端连接到哪里 | 退出客户端后 |
| --- | --- | --- |
| 本地嵌入 | 直接调用进程内的 `DurableRuntime` | 唯一的执行进程退出后，进度保留在本地目录，下次启动再继续 |
| 企业自建 | 连接企业部署的会话 API | 服务端执行实例继续推进任务，客户端重连后续读事件 |
| 平台托管 | 连接平台的产品 API，由平台解析租户、Agent 版本和执行环境 | 平台可将结果送回获授权的业务渠道，用户也可以从其他入口查看 |

切换服务地址时需要重新确认身份和数据范围。已有会话保存在原后端，改地址不会自动迁移数据。

下面把会话 API 和执行实例分开部署。两个进程分别连接同一持久后端，使用同一个定义名、定义版本和状态格式。`backend` 是各自的后端连接，`adapter` 使用[快速开始](/dev/zh/docs/durable/quickstart)中的 `AgentScopeAdapter.forHarness` 创建。

**会话 API 进程**注册定义元数据即可受理任务，无需加载模型或调用 `start()`。已有会话的查询无需重新注册定义。

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpointCodec;

var api = DurableRuntime.builder()
        .backend(backend)
        .definition("refund-assistant", "v1", AgentScopeCheckpointCodec.STATE_VERSION)
        .build();

var key = new SessionKey("support", "ticket-42");
var session = api.createSession(key, "refund-assistant");
var turn = session.submit("support:msg-17", "核查这笔退款的进度");
var turnId = turn.turnId();
```

**执行进程**注册实际的 Agent 并启动调度。即使提交时执行实例暂时离线，兼容实例启动后也能发现并认领已受理的任务。

```java
var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("refund-assistant", "v1", adapter)
        .build();
runtime.start();
```

定义版本需要动态选择时，可用 `definitionResolver` 替代固定注册。平台还可按租户实施[配额与使用跟踪](/dev/zh/docs/durable/features/quotas-and-usage)。对外只开放授权后的会话操作。`HttpSessionBackend` 面向受信任的内部服务，认领、提交执行进度和访问原生状态等操作留在内部。

### 在本地验证受理与执行分离

从仓库根目录运行 [HTTP Server 示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/integrated/http-server)。该示例只启动 API 进程，注册的定义名为 `http-server-demo`。

```sh
bash agentscope-examples/durable/integrated/http-server/run.sh
```

在另一终端创建会话并提交请求。重复执行第二条命令，两次响应中的 `result.turnId` 相同。最后一条命令可以补读已提交的会话事件。示例没有启动执行进程，因此 Turn 会留在 `QUEUED`。

```sh
curl -sS http://127.0.0.1:8080/api -H 'Content-Type: application/json' \
  -d '{"version":"durable.v1","operation":"createSession","payload":{"session":{"namespace":"demo","sessionId":"ticket-42"},"definition":"http-server-demo","metadata":null}}'

curl -sS http://127.0.0.1:8080/api -H 'Content-Type: application/json' \
  -d '{"version":"durable.v1","operation":"submit","payload":{"session":{"namespace":"demo","sessionId":"ticket-42"},"threadId":"main","requestId":"msg-17","input":{"schemaVersion":"1","content":[{"type":"text","text":"Check ticket 42"}]}}}'

curl -N 'http://127.0.0.1:8080/events?namespace=demo&sessionId=ticket-42'
```

## 接入已有应用

<Accordion title="用 Spring MVC 或 WebFlux 挂载会话 API">

Servlet 应用引入 `io.agentscope:agentscope-durable-webmvc-spring-boot-starter`，响应式应用引入 `io.agentscope:agentscope-durable-webflux-spring-boot-starter`。分别使用 `DurableWebMvc` 和 `DurableWebFlux` 注册路由。下面展示 WebFlux 版本。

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

`Authorizer` 校验身份、操作和会话范围。对具体 Turn、审批动作和可见字段的授权由产品 API 补充，分叉时分别校验源与目标。MVC 默认提供最多 64 条并发流的独立线程池，可用名为 `durableMvcStreamExecutor` 的 `AsyncTaskExecutor` 调整。两种入口共用[会话事件与重连协议](/dev/zh/docs/durable/features/session-events)。

</Accordion>

<Accordion title="用 Java 客户端连接公共 HTTP API">

客户端使用 `transport` 连接已授权的服务，服务端使用 `backend`。下面连接刚才的 HTTP Server 示例。

```java
import io.agentscope.durable.http.DurableHttp;
import java.net.URI;

var web = DurableRuntime.builder()
        .transport(new DurableHttp(URI.create("http://127.0.0.1:8080/api")))
        .build();
var sameSession = web.getSession(new SessionKey("demo", "ticket-42"));
```

如果平台还开放[检查点恢复与分叉](/dev/zh/docs/durable/internals/checkpoints)，可在 API 进程的 builder 上增加 `.checkpoints("refund-assistant", AgentScopeCheckpoints::restore)`。`AgentScopeCheckpoints` 与上面的 codec 位于同一包。恢复原生状态无需构造 Agent，目标 Thread 必须空闲且位置匹配。

</Accordion>

<Accordion title="接入 Claude 事件协议或 AG-UI 客户端">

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

**Claude 事件端点**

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

</Accordion>

需要把本地电脑作为执行环境时，平台还需负责设备配对、授权、路由和撤销。参见 [Personal Agent](/dev/zh/docs/durable/applications/personal-agent)。一个托管 Agent 也可以将工作分给多个子 Agent，参见 [Super Agent](/dev/zh/docs/durable/applications/super-agent)。
