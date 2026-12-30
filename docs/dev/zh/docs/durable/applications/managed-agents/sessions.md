---
title: "接入和恢复托管会话"
description: "用 Java SDK 或 HTTP 创建会话、提交任务和续读事件，处理审批与控制面暂时不可用的情况。"
en_link: /dev/en/docs/durable/applications/managed-agents/sessions
---

业务应用接入 [Managed Agents](/dev/zh/docs/durable/applications/managed-agents) 时，保存业务记录和平台会话 ID 的对应关系。同一笔业务换人处理、刷新页面或切换客户端时，先重新校验当前用户的权限，再打开已有会话。只有需要独立的消息历史或不同配置时，才新建会话。

## 选择 API

把平台 Gateway 地址配置为 `BASE_URL`。管理 Agent、模型和发布版本使用 `/api/**`。实时会话请求走下面的接口，由 Agent Service 处理。

| 目的 | HTTP | Java 客户端 |
| --- | --- | --- |
| 创建会话，绑定 Agent 和默认资源 | `POST /v1/sessions` | `create` |
| 读取当前状态和待处理交互 | `GET /v1/sessions/{id}` | `session` |
| 发消息、查询进度、干预或审批 | `POST /v1/sessions/{id}/requests` | `submit`、`run`、`steer`、`cancel`、`respond` |
| 补读已提交事件 | `GET /v1/sessions/{id}/events` | 也可用会话快照重建视图 |
| 持续观察会话 | `GET /v1/sessions/{id}/events/stream` | `stream` |

直接使用 HTTP 时，在请求中带上 `Authorization: Bearer TOKEN`，创建会话时用 `X-Managed-Agents-Tenant` 和 `X-Managed-Agents-Namespace` 选择空间。为每次写操作提供稳定的 `Idempotency-Key`。完整请求见 [HTTP 快速开始](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/managed-agents/docs/api-quickstart.md)。

## 提交一次工作

下面使用 [Managed Agents Java 客户端](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/managed-agents/sdk/java/README_zh.md)。在仓库根目录运行 `mvn -T1C -Pmanaged-agents -pl :managed-agents-client -am install`，应用中引入相同版本的 `io.ma.managed:managed-agents-client`。这些调用会阻塞，请使用应用工作线程。

用登录用户的令牌、租户、命名空间和已发布的 Agent ID 填写相应环境变量。应用凭据使用 `apiKey(...)`。以下片段在同一个可抛出异常的方法中运行。

```java
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ma.managed.client.ServiceClient;
import java.util.Set;

var client = ServiceClient.builder(System.getenv("BASE_URL"))
        .apiToken(System.getenv("TOKEN"))
        .tenant(System.getenv("TENANT"))
        .namespace(System.getenv("NAMESPACE"))
        .build().managedSessions();

var mapper = new ObjectMapper();
var definition = mapper.createObjectNode().put("agent", System.getenv("AGENT_ID"));
var session = client.create(definition, "create-order-123");
var sessionId = session.required("id").asText();
var cursor = session.required("snapshot").required("cursor").asText();

var input = mapper.getNodeFactory().textNode("Summarize order 123");
var receipt = client.submit(sessionId, input, 20, "order-123-msg-01");
var turnId = receipt.required("runId").asText();
```

`create` 返回会话 ID 和初始快照。`submit` 提交第一条消息，参数 `20` 是本轮允许的模型调用次数上限。回执表示平台已受理请求。**托管 API 在回执中用 `runId` 标识这次 Turn**，后续查询和控制用这个值。Personal Agent SDK 将它暴露为 `turnId`。

创建和提交是两次独立操作。示例中两个键分别对应订单会话和第一条消息。应用应在发起请求前生成并保存它们。响应不明时用相同身份、请求体和原键重试对应操作。不能把订单号当成整段对话所有消息共用的请求号。

在个人 Chat 中，如果创建回执丢失，可在原表单保持设置不变并再次点击「创建会话」。页面会复用原请求键。主动点击「新建会话」会使用新键，即使标题相同也会另建会话。刷新页面后请先查看最近会话。

在新建托管会话表单中，「Agent default environment」使用 Agent 配置的默认环境。如果 Agent 没有配置默认环境，「Automatic (first active environment)」会在提交时重新查询列表，使用第一个未归档的环境；如果没有可用环境，则新建本地环境。如果发现新的自托管环境，请先阅读提示，再次点击「Create session」即可继续。如果创建回执丢失，请在原表单保持设置不变并重试：表单会重发原请求体和幂等键，不会重新选择环境。如果打开表单时 Agent 或环境列表加载失败，请点击「Retry loading」。

## 追踪和干预

订阅时使用提交前快照的游标，这样也能收到提交到建立连接期间产生的事件。下面打印会话事件，并在目标任务结束后查询状态。

```java
try (var events = client.stream(sessionId, cursor)) {
    for (var event = events.nextEvent(); event != null; event = events.nextEvent()) {
        System.out.println(event);
        cursor = event.required("cursor").asText();
        if (turnId.equals(event.path("turnId").asText())
                && Set.of("run.succeeded", "run.failed", "run.cancelled")
                        .contains(event.path("type").asText())) {
            break;
        }
    }
}
var latest = client.run(sessionId, turnId);
```

事件流属于整个会话，可能包含其他任务。应用应在成功处理事件后保存游标，断线后使用 `stream(sessionId, cursor)` 或 HTTP 的 `Last-Event-ID` 续读。游标无效时获取新快照。实时文字预览可能丢失，恢复界面以[已提交事件](/dev/zh/docs/durable/features/session-events)为准。

任务等待人工决定时，先读取快照中 `projection.interactions` 的待办，核对调用参数、所属 Turn 和当前用户的审批权限，再用原交互 ID 应答。多个客户端竞争同一待办时，刷新快照确认最终决定。用 `steer` 补充当前任务，用 `submit` 排队处理下一条问题。`cancel` 受理后仍需查看任务是否已经停止。

## 控制面不可用时

Agent Service 分别校验用户访问权限和已受理任务的执行授权。控制面通过 RocketMQ 分发权限和版本变更。已有会话保留执行配置，访问和执行仍受当前有效授权约束。

| 当时的状态 | 应用应如何处理 |
| --- | --- |
| 已登录且访问授权仍有效 | 可以继续打开已有会话、提交请求、审批或续读事件。已受理任务在执行授权有效时可以继续 |
| 所有者创建会话所需的版本和授权均已就绪 | 可使用已准备的配置创建会话。只收到版本号并不代表资源已就绪 |
| 新请求需要在线解析环境、设备或凭据，或访问授权需要刷新 | 若收到 `503`，待控制面恢复后用原键重试。明确的权限拒绝需要先解决授权问题 |
| 任务正在等待共享记忆、设备或受保护的凭据 | 平台保留等待位置，依赖恢复后后台继续。外部写入若无法查证，请先核实结果 |

登录和首次加载控制台仍需要控制面。会话列表的摘要可能延迟，具体进度以原会话为准。更多条件见[故障边界与恢复](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/managed-agents/docs/durable-reconstruction.md)。
