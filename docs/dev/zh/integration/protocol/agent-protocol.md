---
title: Agent Protocol
en_link: /dev/en/integration/protocol/agent-protocol
---

`agentscope-extensions-agent-protocol` 把 AgentScope 的 [Harness Agent](/dev/zh/docs/harness/architecture) 暴露为 [Agent Protocol](https://agentprotocol.ai/) 标准 HTTP 接口，让外部系统（CI、其他 Agent 平台、自动化任务）可以用统一的方式提交"任务"，无需关心你的 Agent 实现细节。

## 何时使用

- 想让 Agent 像云函数一样被远程调度。
- 已有团队在用 Agent Protocol 客户端，想直接接进去。
- 把 AgentScope Harness Agent 嵌进 Spring Boot 服务，自动暴露 `/tasks` REST 端点。
- 作为 [远程子 agent](/dev/zh/docs/harness/subagent#远程子-agent) 的托管端，供另一个 Harness 父代理通过 HTTP 调用。

## 协议分层

AgentScope 用不同协议覆盖不同信任边界 / 交互面：

| 层级 | 角色 |
| --- | --- |
| **AG-UI** | 面向用户的聊天 UI 事件流（浏览器 ↔ 应用） |
| **Agent Protocol** | 内部远程子 agent / 任务 HTTP API（父 harness ↔ 远程 agent 服务） |
| **A2A** | 外部 agent 间互操作（独立扩展；不属于本次远程子 agent 流式 / HITL 改动） |

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-agent-protocol</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## 启用方式

模块以 Spring Boot 自动配置形式提供，所以仅需在 Spring Boot 应用里：

1. 注入一个 `HarnessAgent` Bean（或自定义 `AgentFactory`）。
2. 在 `application.yml` 里启用：

```yaml
agentscope:
  agent-protocol:
    enabled: true
    # 可选 —— 协议控制面 TaskRecord 目录（不是执行 Agent 的 workspace）
    # task-store-path: ${user.dir}/.agentscope/agent-protocol
```

随后会自动注册 `/tasks` 系列 REST 接口。

### 控制面 vs 执行 workspace

`AgentProtocolTaskStore` 通过独立的 `ProtocolTaskRepository` 持久化协议任务元数据（submit / resume /
snapshot 用的 `TaskRecord`）。默认根目录为 `agentscope.agent-protocol.task-store-path`
（`${user.dir}/.agentscope/agent-protocol`），落在合成桶
`agents/_agentscope_protocol/tasks/` 下。

该路径与每个 `HarnessAgent` 自己的 `WorkspaceManager`（MEMORY、sessions、skills）**相互独立**。
多 agent 的 `AgentFactory` 可以为每个 agent 配置不同的 `.workspace(...)`；协议侧按 `task_id`
查找始终走控制面仓库。

也可以自行提供 `ProtocolTaskRepository` Bean 覆盖默认实现。`AgentProtocolTaskStore` 只接受
`ProtocolTaskRepository`，不要传入执行 Agent 的 `WorkspaceManager`。

### 自定义 Bean 与 `enabled` 的关系

`enabled=true` 时，框架注册的每个组件都带 `@ConditionalOnMissingBean`：应用自己声明了就用自己的，
框架不重复注册。接管其中一部分组件不需要把整套 Bean 抄一遍：

```java
@Configuration
class ProtocolConfig {

    // 只替换仓储，store / 端点 / 收敛线程仍由自动配置提供
    @Bean
    ProtocolTaskRepository protocolTaskRepository(BaseStore protocolStore) {
        return new BaseStoreProtocolTaskRepository(protocolStore);
    }
}
```

`BaseStoreProtocolTaskRepository` 是框架自带的共享存储仓储实现。更推荐改为声明 `ProtocolStores`
Bean（`ProtocolStores.on(protocolStore)`），它一次把任务记录、提交元数据与会话登记表一起切到共享存储；
只声明仓储会让后两者仍停留在进程内。见「[用一份共享存储同时接入三个状态协作者](#用一份共享存储同时接入三个状态协作者)」。
应用也可以提供自己的 `ProtocolTaskRepository`（例如基于 JDBC 的实现）；框架不提供基于 `DataSource` 的实现。

`AgentProtocolTaskStore` 和 `AgentProtocolController` 同理：声明自己的实例会顶掉框架的，
不会出现两个同类型 Bean（两个 controller 会映射同一批路径，启动时直接失败）。
`AgentProtocolSweeper` 也遵循这一规则，并且始终绑定上下文里唯一的那个 `AgentProtocolTaskStore`——
包括手写的那一个，所以不需要为手写的 store 再声明一次收敛线程。

反过来要特别注意：`enabled=false` 时**整组自动配置都不生效**，不只是端点。此时没有任何默认组件，
必须自己装配全部 Bean；需要收敛线程就显式声明 `new AgentProtocolSweeper(store, properties)`。

## 并发执行

此适配器默认由 Spring 持有 `HarnessAgent` Bean，生命周期覆盖协议任务执行和恢复，在应用退出时关闭。每个任务通过 `RuntimeContext` 传入用户和会话身份。普通 Web 请求采用共享 Builder、每请求创建实例的方式，见[实例生命周期](/dev/zh/docs/building-blocks/agent#实例生命周期)；不要在协议任务刚提交时关闭适配器持有的 Agent：

```java
@Bean
public HarnessAgent harnessAgent() {
    return HarnessAgent.builder()
            .name("protocol-agent")
            .model("dashscope:qwen-plus")
            .build();
}
```

不同 session 完全并行；同一 session 只允许一个运行中的轮次。若提交的目标会话已有运行中的轮次，
服务端返回 HTTP 409，响应体带上被占用的 `session_id`，调用方应等待那一轮结束而不是另起一个写入者。

## Agent 选择（`AgentFactory`）

由哪个 agent 执行任务，交给 `AgentFactory` bean 决定。不定义时，默认工厂对所有任务返回唯一的 `HarnessAgent` bean。

自定义 bean 即可按 `agent_id`、租户或任意自定义提交上下文字段路由：

```java
@Bean
AgentFactory agentFactory(Map<String, HarnessAgent> agentsByName) {
    return request -> {
        String tenant = request.contextString("tenant");
        log.info("task {} agent_id={} tenant={} resume={}",
                request.taskId(), request.agentId(), tenant, request.resume());
        return agentsByName.getOrDefault(request.agentId(), agentsByName.get("default"));
    };
}
```

`AgentRequest` 字段：

| 字段 | 说明 |
| --- | --- |
| `taskId()` | 本轮的任务标识；对话本身是 `sessionId()` |
| `agentId()` | 提交时请求的 `agent_id` |
| `input()` | 用户输入；resume 运行时为空 |
| `userId()` / `parentSessionId()` | 解析自 `context.user_id` / `context.parent_session_id` |
| `sessionId()` | 本次运行所在的会话：传了 `context.session_id` 就用它，否则回落到 `taskId()` |
| `resume()` | 为 `true` 表示这是等待工具确认后的续跑 |
| `context()` | 原样保留的提交 `context` map（含自定义键）；可用 `contextValue(key)` / `contextString(key)` 取值 |
| `attributes()` | 仅 `context.attributes` 这层 map；可用 `attributeString(key)` 取值 |

工厂每次运行调用一次——提交时一次，之后每次 `/resume` 再调用一次，且拿到的仍是最初的提交上下文，因此 HITL 暂停前后的路由结果保持一致。

任务并发执行时请每次返回独立实例（例如 prototype 作用域 bean）。返回 `null` 会让任务以错误状态结束。

## 上下文属性（`context.attributes`）

调用方的自定义数据放在 `context.attributes` 里，单独嵌一层，不与协议自身的上下文字段混在一起。除了 `AgentFactory` 能读到之外，这些属性还会随 `RuntimeContext` 进入实际执行的 agent。

它们**整体挂在一个带命名空间的键下**——`AgentProtocolConstants.RUNTIME_CONTEXT_ATTRIBUTES_KEY`（`agentprotocol.context.attributes`）：

```java
Map<String, Object> attributes = ctx.get(AgentProtocolConstants.RUNTIME_CONTEXT_ATTRIBUTES_KEY);
String tenant = attributes != null ? (String) attributes.get("tenant") : null;
```

之所以命名空间化而不是平铺成顶层键，是因为框架自身会读少量约定键：`agentId` 决定异步工具的唤醒路由，`outboundAddress` 携带网关回推地址。调用方一旦把属性命名成这些词，就会改变 agent 的行为。属性不会写进系统提示词，因此不影响模型看到的内容。

### 把属性提升为独立键

当某个工具期望直接读 `ctx.get("tenant")`，或需要把属性转成类型化对象时，注册 `RuntimeContextCustomizer` bean。`RuntimeContextCustomizer.flatten` 按显式白名单拷贝，并自动跳过框架保留键：

```java
@Bean
RuntimeContextCustomizer promoteTenantKeys() {
    return RuntimeContextCustomizer.flatten("tenant", "ticket_id");
}

@Bean
RuntimeContextCustomizer tenantContext(TenantService tenants) {
    return (request, builder) -> {
        String tenant = request.attributeString("tenant");
        if (tenant != null) {
            builder.put(TenantInfo.class, tenants.load(tenant));
        }
    };
}
```

所有 customizer bean 都会按 `@Order` 应用到每次运行，且在命名空间注入之后执行——后者覆盖前者。手写 customizer 属于可信扩展，可以写任意键，包括保留键。

### 从父 agent 发送属性

父 agent 调用远程子 agent 时有两个来源，二者合并且按调用传入的优先：

```java
// 静态：按子 agent 声明
SubagentDeclaration.builder()
        .name("researcher")
        .description("远程研究员")
        .url("http://remote:8080")
        .remoteContextAttributes(Map.of("region", "cn"))
        .build();

// 动态：按本次调用，挂在父 agent 的 RuntimeContext 上
RuntimeContext.builder()
        .sessionId("sess-1")
        .put(AgentSpawnTool.CTX_REMOTE_CONTEXT_ATTRIBUTES, Map.of("tenant", "acme"))
        .build();
```

值必须可 JSON 序列化。

## 端点

### 提交任务

`POST /tasks`

```json
{
  "task_id": "task_123",
  "agent_id": "researcher",
  "input": "Summarize the latest release notes",
  "context": {
    "user_id": "u-1",
    "parent_session_id": "sess-parent",
    "stream": true,
    "detail": "full",
    "deny_rules": [
      {
        "tool_name": "bash",
        "behavior": "DENY",
        "source": "parent"
      }
    ],
    "attributes": {
      "tenant": "acme",
      "ticket_id": "INC-1001"
    }
  }
}
```

可选 `context` 字段：

| 字段 | 说明 |
| --- | --- |
| `user_id` | 写入远程 agent 的 `RuntimeContext` |
| `parent_session_id` | 父 session 标识（用于关联 / 追踪） |
| `parent_agent_id` | 发起方 agent 的 id——取调用方的 journal 命名空间（有 name 时用 name，否则用 `agentId`；显式配置的 `journalAgentId` 优先于两者），因此按 name 配置的 agent 上报的就是该 name；开启 `agentscope.agent-protocol.use-caller-parent-identity` 时写入任务记录 |
| `session_id` | 本次运行所在的会话；后续每一轮复用同一个值——见[继续既有会话](#继续既有会话) |
| `stream` | 调用方是否打算消费 SSE 事件 |
| `detail` | `status`（默认）、`full` 或 `verbose`——见[事件流详细度](#事件流详细度) |
| `deny_rules` | 父侧 DENY 权限规则。协议 run 会在首个 model/tool 步骤前，把这些规则追加到目标 session 的权限上下文；格式非法时返回 HTTP 400 |
| `attributes` | 调用方自定义键值，用于路由以及本次运行的 `RuntimeContext`；见[上下文属性](#上下文属性contextattributes) |

成功响应：`{ "task_id", "status": "accepted" }`。`accepted` 只表示"提交已被受理"——任务可能已在运行（同一 id 的重复提交不会重启），真实状态以 `GET /tasks/{taskId}` 或事件流为准。

### 继续既有会话

当调用方传入 `context.session_id` 时，本次提交就在该会话中运行，因此调用方可以在"独立任务"与
"同一会话的下一轮"之间选择：

| 目标 | 提交方式 | agent session |
| --- | --- | --- |
| 派发一个无关任务 | 新的 `task_id`，不带 `session_id` | 新 session，以新 `task_id` 命名 |
| 继续一段会话 | 新的 `task_id` + 同一个 `"session_id": "sub-7f3a"` | `sub-7f3a` |

```json
{
  "task_id": "task_456",
  "agent_id": "researcher",
  "input": "现在把安全章节展开",
  "context": {
    "session_id": "sub-7f3a"
  }
}
```

新任务仍拥有独立的记录、结果与事件流——`/tasks/task_456` 只报告本轮回复——而远程 agent 会加载已
存储的对话，并把 `input` 当作下一轮用户消息。会话由调用方命名、不再由任务推导，所以续接时无需记住
上一轮的 task id。

四条规则：

- **首次使用即登记归属。** 会话第一次被使用时记录 `(user_id, agent_id)`，此后每次校验；用不同的
  `user_id` 或 `agent_id` 指名已存在的会话返回 HTTP 400，而不是在别处静默新开空对话。因此
  `user_id` 一经登记即不可变。这一对值就是唯一的归属校验；`created_by`（提交方 agent id）仅用于排查，
  不是安全边界。多租户部署下，`user_id` 必须由接入层的可信认证上下文提供——登记表信任收到的值。
- **一个会话同时只有一个运行中的轮次。** 会话已有运行时返回 HTTP 409，响应体带上 `session_id`。
  守卫按会话生效，因为多个 task id 可以共享同一会话。
- **task id 仍是每轮一个。** 复用 `task_id` 就复用了它的记录，因此每次提交的 id 必须唯一。若该 `task_id`
  仍处于暂停待确认，重复提交返回 `409 awaiting_confirm`（`pending_task_id` 指向该暂停轮次本身），不会覆盖
  记录、也不会丢掉它正在等待的确认项；若记录已是终态，返回 `409 task_finished`。这两种情况重试都不会成功。
- **可达性。** 会话经配置的 state store 落盘，因此只有该存储与会话登记表都共享时，续接请求才能由
  另一个实例处理。

**会话标识只有一个来源：提交参数。** 运行上下文里也有一个同名字段，但那是执行阶段的状态，不是
指定会话的入口。框架会在所有上下文定制器跑完之后再写一次会话标识，定制器里的修改不会生效——因为
归属登记和轮次锁在提交时已经按 `context.session_id` 落定，执行期改它只会造成"锁在 A、跑在 B"。

不要这样做：

```java
// 错误：提交时不带 session_id，却在运行时改
store.submit(taskId, agentId, input, Map.of());                 // 会话 = taskId
RuntimeContextCustomizer c =
        (request, builder) -> builder.sessionId("sub-7f3a");    // 被忽略
```

结果不是"跑在 sub-7f3a"，而是"跑在 taskId 命名的会话里"：定制器的写入被覆盖，日志里没有任何提示。
要续接会话，唯一的位置是提交参数：`Map.of("session_id", "sub-7f3a")`。

不带 `session_id` 时会话就是本次提交的 `task_id`，每个提交彼此隔离。

harness 侧，`agent_spawn` 只生成一次子会话并写入子 agent 条目，因此用该子 agent 的 `agent_key` 或
`label` 调用 `agent_send` 时会复用同一个 `session_id`，本地与远程一致。`agent_send` 不提供按
`task_id` 寻址的入口：子 agent 的创建只发生在 `agent_spawn`。

### 轮询 / 等待 / 取消

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/tasks/{taskId}` | 快照（`task_id`、`session_id`、`status`、结果、错误、待确认项 `pending_confirms`） |
| `GET` | `/tasks/{taskId}/wait?timeout_seconds=7200` | 阻塞直到终态（或 `awaiting_confirm`） |
| `POST` | `/tasks/{taskId}/cancel` | 请求取消 |

远程 agent 等待工具确认时，快照会报告 `status: awaiting_confirm`，并带上 `confirm_expires_at`（确认截止时间）；存储的
`TaskStatus` 仍为 `RUNNING`，因此父侧 barrier 会继续等待。

**暂停期间该会话被这一轮占用。** 确认决策是针对暂停时的状态产生的，若允许新轮次先推进会话，决策就会作用在已经变化
的状态上。因此指名同一 `session_id` 的新提交返回 `409`，响应体为：

```json
{
  "error": "session conv-1 has a turn awaiting confirmation (task t-1); resume or cancel it before submitting again",
  "status": "awaiting_confirm",
  "session_id": "conv-1",
  "pending_task_id": "t-1",
  "confirm_expires_at": "2026-11-20T18:00:00Z"
}
```

处理方式是 `/resume` 或 `/cancel` 那个待确认任务；两条路径都会释放会话。其他会话不受影响。

`409` 响应体里的 `status` 区分三类冲突，它们需要的动作不同：

| `status` | 含义 | 字段 | 调用方应做 |
| --- | --- | --- | --- |
| `awaiting_confirm` | 上一轮暂停等待工具确认，不会自行结束 | `session_id`、`pending_task_id`、`confirm_expires_at` | 用确认决策 `/resume` 该任务，或 `/cancel` 它；用 `task_output` 等待无效 |
| `session_busy` | 上一轮仍在运行 | `session_id` | 用 `task_output` / `wait_async_results` 等它结束，再重新提交 |
| `task_finished` | 提交的 `task_id` 已到达终态 | `task_id` | 已终结的 id 无法复用，只能换新的 `task_id` 重新提交 |

不带 `status` 的 `409`（例如旧版服务端，或通用任务冲突）按会话忙处理。harness 侧 `agent_send` 分别报告为 `status: awaiting_confirm`、`status: still_running` 与 `status: task_finished`；都不会在结果文本里回显子会话。

暂停是「先写记录、再释放租约」，因此新提交在任意时刻都只有一个答案：租约还在时返回 `session_busy`，租约释放后返回
`awaiting_confirm`。相应地，`/resume` 若在记录已可见、上一轮还在收尾的瞬间到达，会做有界等待（上限由
`resume-lease-wait-ms` 配置，默认 2 秒）而不是直接报错。

**确认有上限。** 超过 `confirm-timeout-ms`（默认 1 天，可配任意时长——框架不设上限，只把小于 1 秒的值抬到 1 秒）仍未恢复的任务会被结算为 `FAILED`，错误为
`confirm_timeout: no /resume within <n> ms`，同时关闭事件流并释放会话。结算发生在读取快照/等待或下一次提交时，
不需要后台任务。同一套读侧修复也会结算「实例宕机后仍为 `running` / `pending` 且无活租约」的任务。因此
无人查询的任务会一直保持非终态，直到被读取；若部署要求每个任务自行收敛到终态，开启收敛线程
`sweep-interval-ms`，它会按批枚举未终态记录并用同一套读侧修复结算（只结算、不删除）。

### 事件流（SSE）

`GET /tasks/{taskId}/events`

以 Server-Sent Events 推送 agent 进度。需要 `agentscope.agent-protocol.streaming-enabled=true`（默认开启）。

断线重连 / 续订：

- 查询参数 `from_seq` —— 从该序号之后开始
- 请求头 `Last-Event-ID` —— 未传 `from_seq` 时使用（含义相同）

每条 SSE 消息以事件序号为 `id`、远程事件类型为 `event`、JSON 正文为 `data`。

#### 事件流详细度

提交时的 `context.detail` 决定订阅方能收到多少事件，每一档都是前一档的超集：

| `detail` | 事件流中的类型 |
|----------|----------------|
| `status`（默认） | `RUN_STARTED`、`RUN_FINISHED`、`RUN_ERROR`、`TOOL_CALL_START`、`TOOL_CALL_END`、`TOOL_RESULT`、`REQUIRE_CONFIRM`、`STATUS` |
| `full` | 再加 `TEXT_DELTA`、`THINKING_DELTA` |
| `verbose` | 再加 `AGENT_EVENT`——其余所有 agent 事件，包括块边界、工具入参与工具输出增量、带 token usage 的模型调用、agent 结果、自定义事件 |

只有 `verbose` 能完整复现 agent 自身的事件流。无法识别的取值按 `status` 处理。

除各类型专属字段外，每个事件正文还带两个字段：

| 字段 | 含义 |
|------|------|
| `eventType` | 源 `AgentEventType` 的名字，如 `MODEL_CALL_END`。客户端可据此过滤或打日志，无需解析 `payload` |
| `payload` | 源 `AgentEvent` 的完整序列化。可还原出原始事件，id、时间戳与 metadata 都保留；也是 `AGENT_EVENT` 的唯一表示形式 |

两者都是增量字段：忽略它们的客户端照旧读扁平字段（`text`、`toolCallId`、`status` 等），早于 `AGENT_EVENT` 的客户端则直接跳过这类消息。

### HITL 恢复

`POST /tasks/{taskId}/resume`

```json
{
  "decisions": [
    { "toolCallId": "call-1", "approved": true },
    { "toolCallId": "call-2", "approved": false, "reason": "not allowed in production" }
  ]
}
```

`tool_call_id` 也可作为 `toolCallId` 的别名。需要 `agentscope.agent-protocol.hitl-enabled=true`（默认开启）。成功响应：`{ "task_id", "status": "running" }`。

与调用方父 harness 的 HITL 交互见 [远程授权](/dev/zh/docs/harness/subagent#远程授权)。

## 配置项

| `application.yml` 键 | 类型 | 默认 | 说明 |
| --- | --- | --- | --- |
| `agentscope.agent-protocol.enabled` | boolean | `false` | 是否启用协议模块：注册 `/tasks` REST 端点并装配默认组件（仓储、租约、会话表、任务 store、收敛线程） |
| `agentscope.agent-protocol.streaming-enabled` | boolean | `true` | 是否暴露 SSE `GET /tasks/{id}/events` |
| `agentscope.agent-protocol.hitl-enabled` | boolean | `true` | 是否因工具确认暂停任务并接受 `/resume` |
| `agentscope.agent-protocol.confirm-timeout-ms` | long | `86400000` | 暂停等待确认的时长，默认 1 天；可配任意值（无上限，仅下限 1 秒）；超时后该轮结算为失败并释放会话 |
| `agentscope.agent-protocol.sse-replay-buffer-size` | int | `256` | 每个任务的 SSE 回放缓冲区大小，下限 16 |
| `agentscope.agent-protocol.sse-timeout-ms` | long | `10800000` | SSE 订阅最长持续时间（毫秒） |
| `agentscope.agent-protocol.task-store-path` | String | `${user.dir}/.agentscope/agent-protocol` | 任务记录的控制面目录，与任何执行 workspace 无关 |
| `agentscope.agent-protocol.run-lease-ttl-ms` | long | `60000` | 运行租约的 TTL，下限 1 秒；租约过期且无人接管的记录会被收敛为失败 |
| `agentscope.agent-protocol.run-heartbeat-interval-ms` | long | `20000` | 租约续期周期，最多钳制到 TTL 的一半，下限 250 毫秒 |
| `agentscope.agent-protocol.cancel-check-interval-ms` | long | `500` | 运行中任务检查取消意图的间隔；共享存储部署下应调大（每个运行中任务每个间隔一次读）。设为 `≤ 0` 会**关闭定时轮询**，但保留事件边界快路径，可到达别的实例上的运行 |
| `agentscope.agent-protocol.run-timeout-ms` | long | `7200000` | 单次 model/tool run 的硬上限；`0` 关闭框架级 run watchdog。它与 run lease 不同：lease 决定是否可被另一个实例接管 |
| `agentscope.agent-protocol.resume-lease-wait-ms` | long | `2000` | `/resume` 等待暂停轮次交还租约的时长，钳制到 100–30000 ms；共享注册表导致交还较慢时应调大 |
| `agentscope.agent-protocol.sweep-interval-ms` | long | `0` | 可选收敛线程的间隔；`0` 表示关闭。开启后按批枚举未终态记录并结算（与读侧修复同一套逻辑），**只结算不删除** |
| `agentscope.agent-protocol.use-caller-parent-identity` | boolean | `false` | 记录调用方的 `parent_agent_id` / `parent_session_id`，而非控制面命名空间 |

示例：

```yaml
agentscope:
  agent-protocol:
    enabled: true
    streaming-enabled: true
    hitl-enabled: true
    sse-replay-buffer-size: 256
    sse-timeout-ms: 10800000
    run-lease-ttl-ms: 60000
    run-heartbeat-interval-ms: 20000
    cancel-check-interval-ms: 500
    run-timeout-ms: 7200000
    resume-lease-wait-ms: 2000
    sweep-interval-ms: 0
    confirm-timeout-ms: 86400000
    use-caller-parent-identity: false
```

> `enabled` 是整组装配的开关，不只是端点开关。为 `false` 时框架不注册任何 Bean，需要自行装配；
> 为 `true` 时框架注册端点与默认组件，但每个组件都让位于应用自己声明的同类型 Bean，不会出现两套。

## 从 2.0.x 迁移

从 2.0.x 升级时有四处可观察的变化，其余均为新增能力。

**`ProtocolTaskRepository` 保持源码兼容。** 按已发布的 `save` / `find` 接口编写的仓库不需要改动；
单进程部署会自动加 JVM 内串行锁。任务状态迁移使用独立的 `AtomicProtocolTaskRepository`：当
`isDistributed()` 返回 `true` 时，仓储必须实现该原子接口，因为进程内锁无法保护其他实例。
`save` 仍保留用于整条覆盖（引导、迁移、测试），不是状态迁移：

| 方法 | 语义 | 返回 |
| --- | --- | --- |
| `create(record)` | **只在 id 还没有记录时插入**；已有记录原样保留 | 是否插入成功 |
| `update(taskId, step)` | **只在记录存在时**原子改写；`step` 收到的是库里那条记录，返回 `Optional.empty()` 表示"这次不写" | 调用结束后的落盘记录，记录不存在时为空 |

```java
public final class JdbcProtocolTaskRepository implements AtomicProtocolTaskRepository {
    @Override
    public boolean create(TaskRecord record) {
        return dao.insertIfAbsent(record);           // 唯一键冲突即为 false
    }

    @Override
    public Optional<TaskRecord> update(
            String taskId, Function<TaskRecord, Optional<TaskRecord>> step) {
        for (int attempt = 0; attempt < RETRIES; attempt++) {
            Optional<Row> row = dao.findRow(taskId); // Row = 记录 + 版本号
            if (row.isEmpty()) {
                return Optional.empty();             // 不存在就返回空，创建只走 create
            }
            Optional<TaskRecord> next = step.apply(row.get().record());
            if (next.isEmpty()) {
                return Optional.of(row.get().record()); // 拒绝这次迁移，版本号不动
            }
            if (dao.updateIfVersion(next.get(), row.get().version())) {
                return next;
            }
        }
        throw new IllegalStateException("task " + taskId + " keeps losing the version race");
    }
}
```

只有"版本冲突就重读重放 `step`"的循环才满足契约；单次读改写会静默丢掉一次并发迁移。

**提交响应里的 `status` 从 `pending` 变成 `accepted`。** 早期版本无论任务是否真的还没起跑都回 `pending`；
现在这个字段只承诺"受理"，不再声明一个服务端没有观察过的状态。断言过旧值的客户端需要同步。

**同一 `session_id` 的第二次提交会返回 409。** 早期版本不会拒绝。三类 `status` 及各自的处理动作，见
「轮询 / 等待 / 取消」一节。

**HITL 暂停会过期。** 暂停时长超过 `confirm-timeout-ms`（默认 1 天）的轮次会被结算为 `FAILED`；
需要更长的暂停窗口时调大该值。

**用 `enabled=false` 加手写 Bean 的部署可以收敛回自动装配。** 常见做法是关掉开关、自己 new 出
store / controller，原因是"自动装配会用默认实现"。现在每个默认组件都让位于应用声明的同类型 Bean，
所以把 `enabled` 打开、只保留真正需要定制的那个（通常是 `ProtocolTaskRepository`），删掉手写的
`AgentProtocolTaskStore` 和 `AgentProtocolController` 即可——不会出现两套，也能直接拿到收敛线程。
没有 `ProtocolStores` Bean 时，自动装配的租约、提交元数据与会话表仍是进程内实现，与五参构造器的
默认行为一致。

## 分布式部署

> **没有任何数据会自动过期。** 任务记录、提交元数据、会话归属与运行租约都会随部署持续累积，
> 只有终态写入会清理提交元数据。删除是部署方的决定，入口见后文「归档与保留」。
>
> 收敛则是另一回事：**读侧修复**会在有人读某条记录时顺手结算它（崩溃留下的 `running`、没人回答的暂停）。
> 没人读的记录由可选的收敛线程处理——`agentscope.agent-protocol.sweep-interval-ms`（默认 `0`，即关闭），
> 它只结算、从不删除。

提交、`/resume`、`/cancel` 以及 `/wait` 轮询可能落到不同实例。以下协作者默认是进程内实现：

| 协作者 | 它拥有的状态 | 单进程内的写者 |
| --- | --- | --- |
| `ProtocolTaskRepository` | 任务记录及其状态迁移 | `submit` / `resume` / `cancel` 的 HTTP 线程、每个任务一个运行线程、读侧修复 |
| `ProtocolTaskRunRegistry` | 运行租约与取消意图 | `submit` / `resume` 的 HTTP 线程、租约心跳、取消轮询 |
| `ProtocolTaskContextStore` | `/resume` 会重新读取的提交元数据 | `submit`，以及终态清理 |
| `ProtocolSessionRegistry` | 会话归属与当前轮次指针 | `submit` / `resume` 的 HTTP 线程 |
| `AgentProtocolEventBus` | 事件及其每任务序号 | 运行线程，以及 `/cancel` |

**这些并发关系与进程数无关。** 单进程内就已经存在上述写者，因此每个实现都必须容忍它们，无论状态是否共享。
原子迁移放在独立的 `AtomicProtocolTaskRepository` 接口中，因为 `find` + `save` 的组合在单个进程内
就会丢掉两次并发迁移中的一次；只实现旧接口的单进程仓储由框架串行化。

其他实例需要读同一份状态时，再把三个可共享的状态协作者——任务记录、提交元数据、会话归属——换成共享实现。
运行租约要单独处理：它必须能过期，而 `BaseStore` 没有 TTL，所以多实例部署需自行提供
`ProtocolTaskRunRegistry`（见后面的装配小节）。`AgentProtocolEventBus` 单独列出，因为它承载的是
事件而非状态；进程内总线只会让其他实例上的订阅者看不到某个任务，不会破坏数据。

### 自定义协作者时必须满足的并发契约

框架无法校验实现，因此以下是按接口划分的契约：

- **`AtomicProtocolTaskRepository`**——`create` 必须把"id 是否空闲"做成一次原子判断（唯一索引、`INSERT …
  ON CONFLICT DO NOTHING`、`putIfVersion(..., 0)`），不能先 `find` 再写；`update` 必须把整个读-改-写做成原子操作。
  两者都可以基于 compare-and-set、数据库事务或 JVM 级锁；CAS 竞争失败时 `step` 可能被重放，所以它必须确定且无外部
  副作用。同一 JVM 内的两个 Store 实例就会写同一个 key，因此把锁放在实例字段里不够。
- **`ProtocolTaskRunRegistry`**——`tryAcquire` 必须对所有写者原子；`renew` 对已不属于自己的租约必须返回
  `false`，而不是尽力续期。`bindCancelHandler` 天然是进程内语义：只调用本地 handler、却不把意图写入共享状态的
  实现，在运行位于别的实例时什么都取消不了。
- **`ProtocolTaskContextStore`**——每个任务只有一个写者（`submit`），所以 `save` / `find` / `clear` 只需线程
  安全，不需要读-改-写。条目必须活过任务的暂停期；自行过期会让后续 `/resume` 静默降级。
- **`ProtocolSessionRegistry`**——`registerOrVerify` 是"先查后写"，必须原子：两个调用方并发注册同一
  session id 时不能都成功，否则归属记录就失去了证明力。
- **`AgentProtocolEventBus`**——`publish` 必须原子地分配每任务序号（并发发布者是运行线程与 `/cancel`），
  `complete` 必须对每个订阅者可见；共享总线的回放缓冲与序号必须放在共享存储里，而不是各实例内存中。

共享的 `AgentProtocolEventBus` 负责其他实例需要流式读取某任务时的事件可见性。框架只提供进程内的
`AgentProtocolTaskEventBus`，因此多实例部署必须基于自己的传输自行实现一个——例如 Redis pub/sub 加回放缓冲，并保持
`publish` / `subscribe(taskId, fromSeq)` / `complete` 的契约：

```java
public final class RedisEventBus implements AgentProtocolEventBus {
    @Override
    public boolean isDistributed() {
        return true;   // 如实报告状态放在哪；它只用于诊断，不是开关
    }
    // publish：XADD 写入流 + PUBLISH 通知频道
    // subscribe：先按 fromSeq 回放，再跟随频道
    // complete：关闭该任务的流，让订阅者看到终态事件
}
```

三条性质决定共享总线是否正确，而照抄进程内实现一条都得不到。每条都写在接口方法上：

| 性质 | 缺失时的后果 |
| --- | --- |
| `publish` 分配的每任务序号在**跨实例**范围内唯一 | 两个实例都从 1 开始，订阅方按 `fromSeq` 续读时会漏掉实时事件或重放无关事件 |
| `subscribe` 从**共享**存储回放 | 本地缓冲挂在共享传输后面，别的实例发布的事件全部丢失 |
| `complete` 在**每个实例**上都可观察 | 连在另一实例上的订阅者会一直等待一个已经发生的结束 |

共享与进程内协作者混用是**被记录的，不是被拒绝的**。启动时 Store 会打印两侧清单，以及在这种组合下运行多个进程的
后果——共享的任务记录配上进程内租约会让两个实例同时启动同一任务，进程内事件总线会让另一实例上的订阅者看不到事件。
之所以只做诊断而不做闸门，是因为框架无法统计实例数：拒绝这种组合会误杀合法的单进程部署，而默默放过又会把后果
藏起来，等真实集群上线才暴露。

### 用一份共享存储同时接入三个状态协作者

已有支持原子 compare-and-set 的 `BaseStore` 实现（Redis、JDBC、MySQL、PostgreSQL、MongoDB）时，
声明一个 bean 即可把上表三个状态协作者一起切过去：

```java
@Bean
ProtocolStores protocolStores(BaseStore protocolStore) {
    return ProtocolStores.on(protocolStore);
}
```

这个工厂存在的意义是让这三个协作者**在构造上必然一致**：它们由一次调用、一个 store 产生，而这正是框架在不了解部署
形态时唯一能保证的组合。

**运行租约不在其中。** 租约必须能过期，而 `BaseStore` 没有 TTL，基于它实现的租约表会为每个 task id 永久保留一行
——对一个"天然终点是消失"的协作者，这是错误的默认值。多实例部署需自行提供 `ProtocolTaskRunRegistry`：
Redis `SET task:{id} <ownerId:leaseId> NX PX <ttl>` 配 compare-and-extend 续期、compare-and-delete 释放，
另设一个 TTL 不短于租约的取消意图 key；或者用 etcd lease。`on(store)` 仍要求 compare-and-set：它装配的三个协作者
在单进程内就已经有多个线程在写。

替换租约或事件总线的方式只有一种：**直接声明该类型的 Bean**，自动装配会让位。`ProtocolStores` 刻意不提供
`withRunRegistry` / `withEventBus` 这类第二个入口——否则同一个组件有两处配置位置，谁生效取决于 Bean 处理顺序，
出问题时没有任何提示。因此一个多实例部署声明三个 Bean：`ProtocolStores`（三个状态协作者）、
`ProtocolTaskRunRegistry`、`AgentProtocolEventBus`。

自研 registry 建议把持有者记为 `ownerId`，格式为 `<host>:<pid>:<随机>`，由实现自身派生：实例身份不是部署
决策，且每个实例必须不同。它只用于排查——归属判定依赖每次获取唯一的 `leaseId`——但从共享存储里读到一条租约
时，能直接看出是哪台机器持有。

取消是"写意图 + 轮询"而不是广播：任意实例收到 `/cancel` 后把意图写入当前租约记录，持有者每
`cancel-check-interval-ms` 读取一次。接共享存储后每个运行中任务每个间隔会产生一次读，默认 500ms 相当于每个运行中
任务 2 QPS；实例多、并发高时应调大该值（例如 2–5 秒）。

之所以需要独立的轮询，是因为 agent 停在一次长时间工具调用上时不产生任何事件：只靠事件驱动检查，要等这次调用返回
才会读到意图，可能是几分钟。因此调用方可以依赖的延迟上界是 `cancel-check-interval-ms` 加一次注册表读取延迟，
与 agent 是否繁忙无关。同一实例内还有一条更快的路径——`/cancel` 直接中断运行线程——但它够不到另一实例上的运行。

两个后台线程池都是固定 2 线程，容量约束如下：

| 线程池 | 每次触发 | 默认值下可支撑的并发 |
| --- | --- | --- |
| 租约心跳（`run-heartbeat-interval-ms`，20s） | 每个租约一次 `renew` 往返 | `并发任务数 × p99(renew) ≪ TTL/2`——Redis 下数百任务尚可，慢速 JDBC 存储不行 |
| 取消轮询（`cancel-check-interval-ms`，500ms） | 每个运行一次 `isCancelled` | `并发任务数 × p99(read) ≤ 2 × interval`；按单次读 10ms、间隔 500ms 计算约为 100 个并发任务 |

续期一旦排队超过 TTL，运行中的任务就会丢失所有权，因此心跳那行是更硬的约束：请按实测 `renew` 延迟来设定
`run-lease-ttl-ms`，不要直接沿用默认值。

各协作者在 `agent-protocol` 下使用独立 namespace，互不干扰：

| 数据 | namespace | 提供者 |
| --- | --- | --- |
| 任务记录 | `agent-protocol/task-records` | 框架（`BaseStoreProtocolTaskRepository`） |
| 运行租约与取消意图 | `agent-protocol/task-run-registry-leases` | 自研共享 registry——框架只提供进程内的 `InMemoryProtocolTaskRunRegistry` |
| 提交上下文 | `agent-protocol/task-context-store` | 框架（`BaseStoreProtocolTaskContextStore`） |
| 会话归属 | `agent-protocol/session-registry` | 框架（`BaseStoreProtocolSessionRegistry`） |
| 会话当前轮次指针 | `agent-protocol/session-current` | 框架（`BaseStoreProtocolSessionRegistry`） |

上表的 namespace 是框架共享实现以及模块测试源码中的共享 registry 采用的约定，自研 registry 可以使用别的布局。

对共享 registry，建议把租约编码为 `state=active|released`：释放时用 compare-and-set 写入 released
tombstone，而不是先检查再删除，这样释放方读到旧值后若另一实例已接管，版本变化会让这次条件写失败。
框架内置的 `InMemoryProtocolTaskRunRegistry` **不使用**该编码——它在内存中保存租约与 `cancelRequested`
标记，释放时直接移除条目。

任务记录同样通过 compare-and-set 完成 submit、暂停、恢复、取消和结束迁移。第一个终态获胜，
迟到的完成或失败写入不能覆盖已经写入的取消或完成状态。

三个前提：

- **实例时钟保持同步。** `ProtocolTaskLease.expiresAt` 的类型是 `Instant`，由获取租约的实例用自己的
  `Clock.systemUTC()` 生成；共享 registry 通常把它编码为绝对 epoch 毫秒，之后每个实例都用<b>自己的</b>
  时钟去比较。共享存储只是保存了这个数值，并不参与过期判定，`BaseStore` 也没有 TTL 或服务端时间原语。因此时钟偏快的实例会把时钟偏慢实例
  仍在续约的租约判为过期并接管。请让时钟偏差远小于租约 TTL 的一半（默认 30 秒：
  `run-lease-ttl-ms=60000`，配 20 秒心跳即留出三次续期机会）；常规漂移用 NTP 即可覆盖。
- **传协议控制面自己的 store 实例。** 按 agent 分片的实现在唯一键里带上 agent 标识，用执行 agent 的
  实例会把控制面数据记到它名下；请用专用标识（如 `_agentscope_protocol`）构造一个。
- **store 必须支持原子 compare-and-set。** `ProtocolStores.on(store)` 会检查
  `BaseStore.supportsAtomicJournalStorage()`，返回 `false` 时直接抛 `IllegalStateException` 快速失败。
  对象存储实现（OSS、COS）的 `putIfVersion` 是「先读后写」序列，无法为任务记录的状态迁移与会话注册的
  「先查后写」加栅栏；请使用 Redis、JDBC、MySQL、PostgreSQL 或 MongoDB。
  单进程部署无需声明该 bean：不声明时自动装配提供进程内的内存协作者，运行租约也默认是进程内实现。

若各协作者的共享度不一致，任务存储会在启动时打印两侧清单以及多实例下的后果，但不会拒绝启动：
运行时无法统计实例数，拒绝会误杀合法的单进程部署，静默放过又会把后果藏到第二个实例上线。

### 归档与保留

框架不做任何自动过期。保留策略取决于实例数、合规要求与成本，这些是部署方的知识而非框架能替它决定的，
所以框架只提供入口，清理节奏由应用决定：

| 协作者 | 入口 | 删除什么 |
| --- | --- | --- |
| `ProtocolTaskRepository` | `delete(taskId)` | 任务记录 |
| `ProtocolTaskContextStore` | `clear(taskId)` | 提交元数据（每次终态写入时框架已调用） |
| `ProtocolSessionRegistry` | `clearCurrentTurn(sessionId)` | 只删当前轮次指针 |
| `ProtocolSessionRegistry` | `delete(sessionId)` | 归属记录与指针 |
| `ProtocolTaskRunRegistry` | `delete(taskId)` | 租约条目及其取消意图 |
| `AgentProtocolEventBus` | `complete(taskId)` | 事件流（终态时框架已调用） |

由清理任务调用前需要接受两条语义：

- **`SessionRegistry.delete` 会释放 id。** 之后下一次指名该 id 的提交按"首次使用"注册，另一个
  `user_id` 可以接管它。`clearCurrentTurn` 没有这个效果：归属保留，只删指针，而指针为空本来就等价于"空闲"。
- **`RunRegistry.delete` 不能对运行中的任务调用。** 删掉租约会让另一个实例立即抢到，两个 run 会同时执行。
  请先按终态过滤。

删除类入口 `ProtocolTaskRepository.delete`、`ProtocolTaskRunRegistry.delete`、`ProtocolSessionRegistry.delete`
是 `default` 方法，默认抛 `UnsupportedOperationException`，因此无法删除的实现需要显式选择支持，
而不是收下调用却保留数据；`ProtocolSessionRegistry.clearCurrentTurn` 的默认实现是空操作。
`clear` 与 `complete` **不是** `default` 方法：每个 `ProtocolTaskContextStore` 与 `AgentProtocolEventBus`
都必须实现它们（框架会在终态时调用）。

## 与 Workspace 配合

每个 task 都会拿到 `WorkspaceManager` 分配的隔离工作目录；任务结束后，工作区里的产物（文件、日志）会通过 Agent Protocol 的标准接口暴露出来，外部客户端可以直接拉取。
