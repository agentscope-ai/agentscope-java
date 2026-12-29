# Managed Agents：基于 AgentScope Durable 的 Java 平台

Managed Agents 将 Agent 配置、权限和环境管理与可恢复执行组合起来。Java 执行内核直接依赖开源 `agentscope-durable`；Durable 不依赖本项目。当前分支采用新协议和新存储，不提供旧运行时迁移或双路兼容。

## 运行架构

所有客户端连接同一个 Gateway。页面、`/api/**` 和 `/hooks/**` 进入 Control Plane。`/v1/sessions` 及其子路径直接进入 Agent Service，会话创建、Turn 操作和 SSE 订阅共用这条数据通路。`/api/sessions` 属于控制面的管理接口。Agent Service 按需通过内网访问控制面的授权、配置和记忆服务。

```mermaid
flowchart LR
  App[Web / CLI / SDK / ACP] --> GW[Gateway]
  GW -->|页面 / 管理 API| CP[Control Plane + Console]
  GW -->|会话 / SSE| API
  subgraph Service[Agent Service · JVM]
    API[platform] <-->|execution| SDK[AgentScope Durable + Harness]
  end
  API -->|按需解析资源| CP
  SDK --> Model[模型服务]
  SDK <--> DB[(PostgreSQL / ObjectStore)]
  SDK <--> MQ[RocketMQ]
  CP -->|权限 / 版本变更| MQ
  MQ -->|签名快照| API
  API -->|会话摘要| MQ
  MQ -->|更新索引| CP
  MQ <--> Hands[Tool Worker]
  Hands -->|9084| API
  Hands --> DB
  Hands --> Tools[MCP / Sandbox]
```

| 组件 | 保留的职责 |
| --- | --- |
| Gateway | 统一入口、路径路由、过滤内部凭据和私有路径。各服务校验用户权限。 |
| Control Plane | Agent/模型别名/环境/Vault/共享记忆等平台资源、身份与授权、Team/Workflow/Task/Trigger、公开产品 API 和 Webhook |
| Agent Service · `platform` | 冻结资源配置、调用方准入/权限/模型次数预算、公开快照和 SSE、平台文件/产物、子 Run 和共享记忆路由 |
| Agent Service · `execution.agentscope` | 装配原生 HarnessAgent、DurableRuntime、Turn Scheduler 和远程执行器；从 Agent Service 加载模型凭据 |
| Hands / Tool Worker | Durable 工具执行消费、取消、输出与结果回交；Sandbox 生命周期和 MCP 客户端 |
| common | 平台配置、授权与组装；不再实现第二套运行状态机 |

每个 Agent Service 副本只创建一个 `DurableRuntime`。会话 API、Turn 调度器、AgentScope Harness 和事件订阅共用同一份执行状态。首次推理与恢复都按会话绑定的定义加载 Harness，使用配套的 checkpoint 编解码器。

`execution` 包定义三个接口。`AgentExecution` 提供会话操作和执行状态查询，`TurnAdmissions` 将任务、权限与预算一并提交，`PlatformTools` 让执行层在进程内调用平台授权、共享记忆和子任务能力。只有独立的 Tool Worker 需要通过 9084 端口回调平台。工具指令和结果经 RocketMQ 传递。

公开 API 的 `runId` 仍标识用户提交的任务，对应 Durable Turn。Durable 内部 Run 标识一次执行尝试。工作流、SDK 和控制台继续使用平台 API。

## Session 由谁管理

**发布 Agent 时**，控制面在同一事务内保存版本和变更通知。Agent Service 收到签名的版本标识后，通过内网读取资源定义，在首个会话创建前解析模型、工作区文件、工具目录、默认挂载和授权。共享存储加密保存执行配置，权限独立更新。个人所有者的私有会话、共享会话和团队协作分别准备配置，团队协作需要有效的 `team.json`。发布或修改个人偏好后，控制面还会立即通知 Agent Service 版本已变化，缩短其他客户端读到旧版本的时间。

**创建 Session 时**，Agent Service 生成会话 ID，绑定调用方、Agent 版本和资源，保存幂等记录。即使期间发布了新版，使用同一请求和幂等键重试仍返回原会话。创建会话不会触发推理。用户提交输入后才生成 Turn，由内嵌的 Durable 调度器安排执行。已有会话固定执行配置，权限变更独立生效。

**管理 Session 时**，修改标题、分支、归档、恢复、删除、查询和订阅事件都由 Agent Service 处理。触发器、AgentTask 和 Endpoint 可以通过私有接口提供关联 ID 和冻结的资源契约，由 Agent Service 保存绑定并处理重试。升级前登记的契约仍可读取。Go Team 和 Workflow 继续使用各自的编排接口。

**管理视图**使用最终一致的只读索引。Agent Service 在会话变更的同一事务中写入带序号的摘要，再经 RocketMQ 投递。控制面忽略重复或过期的更新。摘要只包含标识、标题、生命周期和时间信息，不包含对话正文、工具输出或凭据。实时查询、授权和执行均以 Agent Service 的状态为准。

## 控制面不可用时的会话行为

**用户访问。** Agent Service 在本地校验登录凭证、会话权限及成员身份。已登录的用户可以查看已有会话、用游标续订 SSE、提交新 Turn、审批或取消。登录失效后，该登录凭证无法继续操作会话。CLI 和 ACP 只缓存租户与命名空间等路由信息，服务端仍独立授权。

**任务执行。** 受理 Turn 时，执行授权和原调用方随请求一起持久化。退出登录不会取消已受理的工作。每次准备模型请求或工具调用、开始执行工具前，服务都会检查最新授权、会话生命周期、原始凭证范围和成员授权。账号禁用、权限撤销对后续操作生效。已经发生的外部副作用需要查证，不能靠撤销权限回滚。

控制面在资源变更的同一事务中写出站记录，经 RocketMQ 下发登录状态、账号变更、权限快照和 Agent 发布版本。Agent Service 校验签名并将最新记录保存到共享存储后再确认消息。`latestAgentVersion` 提示已收到的发布版本，已有会话继续使用接纳时冻结的配置。权限变更为异步传播，消息到达前存在短暂延迟。

用户访问快照有效期为 1 小时，执行授权依据最近一次策略签发时间可持续 24 小时。登录、API Key、成员授权及任务自身期限可能更早到期。控制面正常时每 30 分钟续发权限。控制面无法核实缺失或过期的访问权限时，新操作返回 503，明确拒绝仍按拒绝处理。

**离线新建会话。** 只要登录凭证和资源授权有效，所有者就能在已准备好的版本上创建首个会话或继续开新会话。收到版本号后还需要完成配置准备。未下发的版本、应用凭证、显式指定的环境、设备或挂载等可能需要在线解析。控制面不可用时，这类请求返回 `503`，恢复后用原幂等键重试。已明确拒绝的请求仍然拒绝。

**等待控制面。** 登录、管理资源和首次打开控制台依赖控制面。已运行的任务遇到共享记忆读写、设备操作或需向 Vault 获取凭据的工具时，在对应的执行点等待。共享记忆通过原执行 ID 先查询回执，只有确认没有执行记录才重发幂等请求。Worker 在记录首次 MCP 派发前解析凭据。控制面恢复后由后台工作线程自动继续。对于已经发出、无法查证结果且不支持幂等的外部操作，不会盲目重发。

## 执行与恢复

- Session 配置不可变，Run 由请求 ID 幂等接纳。运行状态、lease/fencing、原生日志、checkpoint、signals、公开事件和工具意图都由 Durable 持久化。
- Durable 用 NORMAL Topic 调度 Turn，用五条 LiteTopic 父通道发送拥有者控制消息，以及投递工具命令、取消和结果。取消由独立消费者处理。
- SSE 读取持久事件，支持 `Last-Event-ID`/cursor 重连。快照和增量共用字符串 sequence；断线不取消 Run，消费者必须在处理成功后推进游标。
- 原生 Harness 上下文、工作区文件、模型调用和记忆维护使用 Durable 的恢复边界。恢复/fork 要求空闲、已完成收尾的 checkpoint；外部 Sandbox/MCP/共享记忆副作用不会回滚。
- 工作区 `subagents/<name>.md` 在接纳时冻结为子定义，使用独立 Durable 子 Session/Run，继承原调用方，支持 isolated/shared 工作区。子执行 ID 同时绑定父 Session，避免跨父任务串用。
- 共享记忆通过 `memory` 工具执行 get/search/put/delete，限定已接纳的 store；版本 CAS 和执行回执与资源修改同事务提交，查询和取消复用原执行 ID。环境 read_only 和实时资源所有权仍由控制面验证。
- MCP 端点与工具 schema 在准入时冻结，Hands 只为已挂载服务解析当前 Vault 凭据；凭据按明确 target/占位符注入，并行批次使用同一冻结挂载边界。
- Session 文本文件资源冻结到 `resources/<filename>`；所选 workspace skills 使用冻结文件。文件上传/下载（8 MiB）、产物引用和模型次数预算是平台能力，不进入 Durable 协议内核。
- 删除 Session 先拒绝新工作并取消未完成 Run，再清理其子 Session 与 Sandbox；进程重启继续清理。逻辑删除保留执行证据和文件/对象记录，不等同于彻底擦除或对象 GC。

## 支持边界

Agent Service 使用 AgentScope Java，支持 OpenAI Completions、OpenAI Responses 和 Anthropic Messages 模型绑定；实际服务端模型能力由提供方决定。Hands 支持显式启用的开发本地环境和 E2B cloud 环境、HTTP MCP、允许权限的并行工具批次。

无法查询结果的 MCP/外部副作用在失去执行结果后保持 UNKNOWN，不会伪造完成或盲目重试。E2B 创建结果不明时也不会自动创建替代 Sandbox。当前没有未知 Sandbox 的自动对账 UI；归档保留 Sandbox，删除触发清理。E2B Sandbox 受提供方会话 TTL 约束。

未接入 Durable 的 JEV middleware、运行时外部 skill repository、catalog multiagent 引用和 self_hosted 环境在接纳时明确拒绝。可将 skills/子定义冻结到工作区、将外部工具接入 MCP。平台 Hosted/External 运行方式和 Go Team/Workflow 继续保留，各自能力不等同于 Managed Java。预算目前限制模型调用次数，不是金额或 token 账单。

## 恢复与请求校验

Agent Service 恢复 Turn 时加载会话绑定的定义。Agent Service 和 Tool Worker 通过 Durable 接续原来的工具操作。提供方支持取消时，Worker 可以用原执行句柄发起取消。无法确认结果的非幂等操作保持 `UNKNOWN`，需要核实执行结果。平台未将 `ExecutionStore.reconcile` 暴露为公开 API 或模型工具。

HTTP 与 MQ 请求使用相同的 JSON Schema。服务会拒绝含重复字段、多个根值或规范化后会丢失精度的数值的请求。需要精确表示的大数请使用字符串。

## Hands 通用扩展接入

Agent Service 与 Hands 使用同一份 Durable `ToolBinding`，包含工具 schema、目标、定义版本和摘要。
Agent Service 在工具意图提交事务内校验摘要，Hands 在解析执行目标时再次校验；批次的每个叶子
使用冻结绑定和稳定调用身份。批次采用有界并行，输出、取消和恢复均交给 `BatchExecutor`。

MCP 发现同时冻结执行工具与显式声明的查询/取消工具描述，控制工具不暴露给模型。
`McpConnections` 管理有界连接和调用 Lease，平台仅按 Session 隔离身份并解析当前 Vault 凭据。
服务声明 Durable MCP 恢复契约时才启用原操作查询/取消；普通 MCP 丢失结果仍保持 UNKNOWN。

`SandboxBindings` 接管创建记录、原资源重连、保活、缓存和幂等清理。平台只解析环境、加密状态、
确定共享工作区所有者并授权删除。共享子 Session 使用根所有者的冻结环境及定义文件。
查询、取消和输出读取不创建 Sandbox；宿主关闭不销毁资源。开发本地环境使用 `LocalSandboxClient`，
它以宿主权限执行，副本需要访问原文件系统，不提供容器安全隔离。
根 Sandbox 清理要求其所有后代已关闭准入并完成 Run，不能仅凭父 Session 终态删除共享环境。

生产部署可分别配置：

| 环境变量 | 默认值 | 用途 |
| --- | --- | --- |
| `MANAGED_DURABLE_HANDS_PARALLELISM` | 0 | 每个执行池的启动并发（0 表示不限制） |
| `MANAGED_DURABLE_HANDS_RECOVERY_PARALLELISM` | 0 | 每个执行池独立的恢复/取消并发（0 表示不限制） |
| `MANAGED_DURABLE_HANDS_BATCH_PARALLELISM` | 0 | 单批次最多同时接纳的叶子数，范围 0..128（0 表示不限制） |
| `MANAGED_DURABLE_HANDS_COMMAND_CACHE_MESSAGES` | 256 | EXECUTE 消费端缓存消息数上限 |
| `MANAGED_DURABLE_HANDS_COMMAND_CACHE_BYTES` | 16777216 | EXECUTE 消费端缓存字节数上限 |
| `MANAGED_DURABLE_HANDS_COMMAND_CONSUMPTION_THREADS` | 32 | EXECUTE 消费回调并发数 |
| `MANAGED_DURABLE_HANDS_CONTROL_CACHE_MESSAGES` | 32 | 控制消息缓存数上限 |
| `MANAGED_DURABLE_HANDS_CONTROL_CONSUMPTION_THREADS` | 8 | 控制消息回调并发数 |
| `MANAGED_DURABLE_HANDS_PUBLICATION_SLOTS` | 32 | 结果发布及确认写回的并发槽位数 |
| `MANAGED_DURABLE_HANDS_DRAIN_TIMEOUT` | 20s | 停机排空总时限 |

顶层与批次叶子分别使用 Worker 执行池。停机先停止 MQ 接单，等待当前提供方调用并交付已持久化事件，
再停止叶子 Worker；超时保留持久事实供后续宿主恢复，不将进程退出解释为工具取消。
Spring 生命周期在连接和存储销毁前完成上述步骤，健康检查包含 Worker 接纳状态。

## 服务重启

单个 Agent Service 实例重启时，连接到它的会话 API 和本地推理会一起中断。客户端携带最后一个已提交事件的游标重连，健康实例从已保存的状态接续同一个 Turn。独立的 Tool Worker 继续跟踪远程操作。结果不明确时，先按原执行标识核对状态，避免重复触发有副作用的操作。会话 API 和推理一起扩缩容，Tool Worker 可以单独调整副本数。
