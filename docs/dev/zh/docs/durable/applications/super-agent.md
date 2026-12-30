---
title: "Super Agent"
description: "让主 Agent 在一段对话中分派工作、接收补充要求，并在跨实例执行后汇总子 Agent 的结果。"
en_link: /dev/en/docs/durable/applications/super-agent
---

**Super Agent 让一个主 Agent 对用户负责，多个子 Agent 围绕同一目标分工。** 主 Agent（Router）在主 Thread 维护目标、约束和验收条件。子 Agent（Worker）在各自的 Thread 中工作，向主 Agent 交回结论、证据和产物引用。Harness 决定怎样分工和汇总，Durable 保存委派关系、每项工作的进度和结果的去向。

![主 Agent 将任务委派给同一 Session 的两个子 Thread。Durable 记录父子 Turn 的关系，向主 Thread 交付结果或完成通知。](/imgs/durable-applications/super-agent-zh.svg)

图中展示同一 Session 内的委派关系。主 Agent 可以在当前 Turn 等待子任务结果，也可以先答复用户，在后台任务完成后接收通知。每个 Thread 有独立的上下文和 Turn 队列。一个 Turn 内的多轮推理和普通工具调用仍在原 Thread 中完成。这里的 Worker 是能独立推理的子 Agent，它也可以把工具交给 [Hands](/dev/zh/docs/durable/deployment/brain-and-hands) 执行。

## 在哪里使用多 Agent 协作

| 运行方式 | 如何分派 | 如何跟进 |
| --- | --- | --- |
| [Personal Agent 本机模式](/dev/zh/docs/durable/applications/personal-agent/local) | 在助手配置的 `workers` 中定义角色。离线模型可用 `/delegate` 委派 | `tasks` 查看子 Thread 进度，`inbox --pending` 汇总各会话待办 |
| [Managed Agents](/dev/zh/docs/durable/applications/managed-agents) | 发布团队角色。主 Agent 可以并行调用角色工具，或用 `start_job` 启动后台任务 | 在 Web Chat 或 CLI 查看任务树。平台用子 Session 承载角色工作，后台任务完成后在原会话排入汇报 Turn |
| 直接使用 Durable SDK | 声明可用的子 Agent，由 Router 决定何时派工，Durable 创建子 Thread | 根据父子关系查询、取消和汇总，下面的示例展示这种方式 |

取消时需要区分两类工作。托管平台上，取消父 Turn 会向正在等待的角色调用传播。已经独立启动的后台任务需要单独取消。

## 运行工单示例

商户报了一张工单 **CS-0317**。系统有 1,001 笔订单，导出的 CSV 却只有 1,000 行。客服希望马上开始调查，财务稍后又补充了要求，修复后必须保留原表头和列顺序。用户只想跟进一张工单，调查、修复和评审却需要不同的工具、上下文和权限。

在仓库根目录执行以下命令。示例使用 JDK 17+、Maven、离线模型和本地 SQLite。

```sh
bash agentscope-examples/super-agent/run.sh
```

脚本依次启动两个 JVM，共用同一数据目录。可以从输出观察到两次交接。

1. **先回应用户。** `dispatch` 阶段，Router 调用两次 `start_job`，分别委派问题复现和兼容性检查。两个 Job 受理后，Router 结束本轮，又在下一轮答复财务。为了演示接管，示例只驱动父 Thread，进程退出时两个 Job 都还在排队。
2. **重启后收齐证据。** `resume` 阶段打开原 Session 并调用 `runtime.start()`。子任务完成通知唤醒 Router。它通过 `get_job` 读取两份证据，委派修复，再把候选文件的 SHA-256 交给评审 Agent。整个阶段没有新的用户消息。

| 子 Agent | 分工 | 主 Agent 用什么作判断 |
| --- | --- | --- |
| `reproduce` | 用原查询导出 1,001 笔订单 | 确认只导出了 1,000 行 |
| `compatibility` | 并行读取财务历史文件 | 确认表头为 `order_id,total_cents` |
| `fix` | 结合两份证据和财务要求修正查询 | 交回候选文件的摘要，指定待评审版本 |
| `review` | 校验文件摘要、重跑导出并逐行检查 | 确认 `1001/1001`、金额和表头均正确 |

最后的 `Awaiting maintainer approval` 是 Router 给出的业务结论。示例到此结束。接入真实工单系统时，由应用把结论发回原渠道，并对接审批、发布和关单。见[完整示例和源码](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/super-agent)。

### 财务要求何时到达

默认运行中，两条消息用不同的请求号调用 `submit`。第二次调用返回新的 Turn。示例特意等第一轮答复后才提交财务消息。如果第二条消息到得更早，新 Turn 会在主 Thread 上排队，等第一轮结束。两个异步 Job 可以独立运行。

下面两条命令各使用一个临时目录。观察终端输出中的 Turn ID 和 Job ID。

```sh
bash agentscope-examples/super-agent/run.sh --steer
bash agentscope-examples/super-agent/run.sh --late
```

- **第一轮还在执行。** `--steer` 用 `opened.steer(requestId, text)` 补充当前要求。两条消息对应同一个主 Turn。Router 在下一次可接收输入的推理步骤读取要求，已派出的子任务仍按原说明执行。
- **第一版修复已完成。** `--late` 先生成 `draft.sql`。财务消息到达后，Router 取得修复任务的 `jobId`，调用 `update_job` 并选择 `ENQUEUE`。修复子 Agent 在原 Thread 上生成 `candidate.sql`。两版共用 Job ID，各有一个子 Turn ID。Router 根据通知里的两个编号分别调用 `get_job`，只把第二版交给评审。

[离线模型](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/super-agent/src/main/java/io/agentscope/durable/examples/superagent/TicketModel.java) 根据对话、完成通知和工具结果选择下一步。应用声明角色和权限。实际的 Job、子 Thread 和子 Turn 在委派被受理后才产生。

## 选择父任务何时继续

| 业务要求 | 如何委派 | 结果交给谁 | 取消时的行为 |
| --- | --- | --- | --- |
| 本轮必须拿到核查结论才能回答 | 用 `DelegationExecutor` 进行持久子委派 | 唤醒原父 Turn，把结果交回原工具调用 | 取消父 Turn 会请求取消对应子 Turn |
| 调查可以持续数小时，用户还要继续对话 | 用 `SubagentDeclaration.async` 声明 Worker，由 Router 调用 `start_job` | 父 Turn 可以先结束。通知回到原父 Thread，空闲时可按策略新建汇报 Turn | 已受理的 Job 独立运行，停止它需单独取消 |

**先决定本轮是否依赖结果，再选择子 Agent 部署在哪里。** 工单示例使用后台 Job。评审团队如果已有内嵌 `DurableRuntime` 的应用，可以把评审角色换成[远端子 Agent](#远端子-agent-job)，主会话仍按 Job 跟进。

## 独立运行的 Job

下面只展示 `fix` 角色的注册。`routerModel`、`codingModel` 和 `backend` 由应用提供，`fixTools` 是只含修复所需工具的 `Toolkit`。每个工厂返回新的 Harness builder，应用为不同角色准备独立的工作区。完整示例还为角色配置工具权限。

```java
var fix = SubagentDeclaration.async("fix", "Repair the export query",
        () -> HarnessAgent.builder().name("fix").model(codingModel)
                .workspace(fixWorkspace).toolkit(fixTools));
Supplier<HarnessAgent.Builder> routerFactory = () -> HarnessAgent.builder()
        .name("orders-router").workspace(routerWorkspace).model(routerModel);

var router = HarnessAgent.definition("orders-router", "v1", routerFactory)
        .subagents(List.of(fix));
var runtime = DurableRuntime.builder().backend(backend)
        .harness(AgentScopeAdapter.forHarness(router)).build();
runtime.start();

var ticket = runtime.createSession(
        new SessionKey("customer-service", "CS-0317"), "orders-router");
ticket.submit("support:msg-17", "Fix the missing order in the CSV export.");
```

向 Runtime 注册一次根定义，适配器就会安装 Job 工具及执行器。本地 Worker 沿用根定义版本。受理 Job 时会记录选中的 Worker 和状态格式，滚动发布时应保留可处理旧版本的执行实例。

### 接管后如何找到原任务

`start_job` 返回持久受理回执，包含 `jobId` 和子 Thread、子 Turn 的引用。若派工实例在提交后、拿到回执前退出，接手实例按原工具执行标识找回已保存的委派。创建子任务和记录委派关系一起提交，不需要再让模型派一次工。

子任务结束时，Durable 一起保存终态结果和待投递通知。通知按子 Turn 去重，送入父 Thread 的收件箱。Router 看到的是状态和限长预览，可用 `get_job` 取完整证据。**通知到达和父任务继续执行是两件事。**

- 父 Thread 已有排队的用户请求时，优先处理用户请求。允许自动唤醒且队列空闲时，可以启动新的后台 Turn 汇报结果，其 `turn.queued` 事件标记 `data.source = "background"`。
- 父 Turn 正在 `await_job` 等待这个子 Turn 时，结果交给原等待。等待超时不会停止 Job，之后仍可收到通知。
- 父 Turn 正在等另一项审批时，通知先保留。只有对应的审批决定才能解除这项等待。

### 跟进、修订和审批

Router 可以用 `update_job` 指导正在执行的子 Turn，或者在同一个 Job 里追加一轮。给主 Turn 发送 `steer` 后，由 Router 决定是否需要把要求转给子 Agent。

### 外围应用怎样查看和干预 Job

工单服务可以在用户打开任务列表时，检查用户的访问权限，再用工单对应的 `SessionKey key` 读取 Router 实际派出的任务。

```java
var owner = runtime.getSession(key).mainThread();
var page = owner.listJobs(null, null, 20);
```

每一行的 `job.jobId()` 和 `job.child().turnId()` 标识该任务最近受理的一轮。用 `page.cursor()` 获取下一页。用户选中某一版时，把当时的两个编号传给后端。

```java
var selected = owner.getJob(jobId, turnId);
var child = selected.child();
var childTurn = owner.session().getThread(child.thread().threadId()).getTurn(child.turnId());
var progress = childTurn.progress();
```

`getJob(jobId, null)` 读取最近受理的一轮。处理历史审批时应按待办记录的 `turnId` 核对 `selected.interactionIds()`、参数和权限，再对相应的 `childTurn` 调用 `respond(...)`。

用户明确要求追加修订时，后端校验所选版本和操作权限后，可以直接发出命令。`actionId` 标识本次用户操作，重试时沿用原编号和内容。`ENQUEUE` 的目标是 Job，目标 Turn 参数为 `null`，回执给出新一轮的编号。

```java
var receipt = owner.commandJob(new JobCommand(
        actionId, jobId, JobAction.ENQUEUE, null, Input.text(instruction)));
var revisionTurnId = receipt.child().turnId();
```

[运行手动修订示例](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/super-agent/README.md) 时，`--manual` 会在生成第一版后列出任务。选择 `fix (draft)` 行再调用 `revise`。这次操作由应用发起，避免再把同一条要求提交给 Router 追加一次。修订完成仍由 Router 跟进评审。

<Accordion title="Router 可以调用的六个 Job 工具">

| 工具 | 输入和结果 |
| --- | --- |
| `start_job` | `agent`、`task` 和可选的 `wake_on_completion`。返回已提交的回执，包含 `jobId`、`child` 和 `status: ACCEPTED`。 |
| `get_job` | `jobId` 和可选的 `turnId`。默认读取最近受理的子 Turn，包含已有结果、错误、等待条件及交互 ID。通过对应子 Turn 提交确认。 |
| `list_jobs` | 可选的 `status`、`cursor` 和 `limit`。列出归属当前父 Thread 的任务摘要。过滤后即使当前页为空，也可继续使用返回的游标。 |
| `cancel_job` | `jobId` 和可选的 `turnId`。默认选取子队列中属于该 Job 的队首 Turn，否则选取最近受理的 Turn。回执确认已受理取消命令。 |
| `update_job` | `jobId`、`message` 和 `mode`。`STEER` 指导活动子 Turn，`INTERRUPT` 原子提交对活动子 Turn 的取消和替代 Turn，两者都要求 `turnId`。`ENQUEUE` 按 FIFO 添加续办。 |
| `await_job` | `jobId` 和正整数 `timeoutMillis`。等待登记时选定的子 Turn 结清，或返回等待超时。 |

中断替换时，旧 Turn 结清并关闭未完成的审批后，子 Thread 再继续处理队列。接管实例沿用已选定的子 Turn 和等待期限。取消等待或取消调用方 Turn 都不会停止已受理的 Job。

[HTTP Server 示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/integrated/http-server)的 `/jobs.html` 可以查看同一后端中已有的 Job、选择子 Turn 并提交审批。AG-UI 适配器用 `agentscope.*` 自定义事件传递委派、审批、Turn 状态和远端回执。这些事件携带 Durable Turn 标识和游标，在 AG-UI Run 结束前发送。Run 结束后，可通过 Durable 事件流或 Job 查询接口跟踪后续变化。

</Accordion>

<Accordion title="控制自动唤醒、上下文和权限">

声明式 Worker 默认请求在父 Thread 空闲时唤醒它。`.wakeOnCompletion(false)` 修改角色默认值，工具参数 `wake_on_completion` 可覆盖该值。宿主可通过 `DurableRuntime.builder().allowCompletionWakeups(false)` 关闭新 Job 的自动唤醒。Job 在受理时保存最终策略，关闭唤醒仍会收到完成通知。

Worker 默认收到委派任务。`.includeParentContext(true)` 额外附带最近 12 条用户与助手文本，每条最多 1,000 个 Unicode 字符。委派时继承父 Agent 的 DENY 规则与 Plan Mode 限制，子 Agent 还要通过自己的权限检查。宿主负责工作区、沙箱和共享资源授权。带委派策略的 Thread 不支持公共检查点恢复和分叉。

需要自定义工具 Schema 和子任务输入时，可以直接注册 `DelegatedJobExecutor`，启动目标使用 `DelegationExecutor.childThread(request)` 作为固定 Thread。

</Accordion>

## Durable 子委派

如果必须等核查结束才能回答，在父 Agent 中声明委派工具并将其路由到 `DelegationExecutor`。普通 Harness 子 Agent 调用不会自动创建 Durable 子 Thread。下面假设 `parentFactory` 返回的 Harness builder 已注册 `check_export` 工具，并要求 `task` 为非空字符串。`childAdapter` 运行核查 Agent。

```java
var parent = AgentScopeAdapter.forHarness(parentFactory, Map.of("check_export", "checks"));
var binding = new ThreadBinding("verify", "v1", AgentScopeCheckpointCodec.STATE_VERSION);
var checks = AgentScopeAdapter.isolatedChild(backend, binding, 1);

var runtime = DurableRuntime.builder().backend(backend)
        .harness("support", "v1", parent)
        .harness("verify", "v1", childAdapter)
        .executor("checks", checks)
        .build();
runtime.start();
```

`isolatedChild` 把 `{"task":"核查导出结果"}` 转成子 Agent 的文本消息，也接受非空白文本或完整的 `DurableMessages.Input`。第三个参数是最大委派深度，`1` 允许父 Agent 委派一层。输入不符合约定时，工具在创建子 Thread 前失败。重试已受理的调用时，框架复用已创建的子 Turn。

如果工具参数还包含其他业务字段，用 `DelegationExecutor.isolated(backend, binding, maxDepth, mapper)` 将冻结的 `ExecutionRequest` 转成子 Agent 需要的 JSON。映射函数应当无副作用，同一输入始终产生同一结果。三参数的 `DelegationExecutor.isolated` 保留原始参数，适合直接读取业务对象的子适配器。

`childThread(request)` 按父工具的 `executionId` 确定独立子 Thread。需要延续已有上下文时，可在目标解析器中显式选择绑定一致的子 Thread。运行时会拒绝跨 Session、委派给自身或形成循环依赖的目标。

父 Turn 等待期间可以释放执行资源。`TurnView.parent` 指向父调用，父工具事件的 `data.child` 指向子任务。子 Turn 完成后，持久投递记录保证实例重启后仍能补送结果。暂停父任务不会暂停子任务，取消父任务只针对该委派对应的子 Turn。

## 远端子 Agent Job

评审服务单独部署时，父端要同时跟踪本地 Job 和远端任务。`start_job` 确认本地受理，远端适配器为 Job 创建独立的远端 Session，续办沿用其主 Thread。远端状态可通过 `getJob` 的 `remote` 字段查看。父端更换实例后仍能沿原关联核对执行结果。

![订单应用与评审应用各自内嵌 DurableRuntime。订单应用通过 HTTP 委派评审、查询进展，保存本地 Job 与远端 Turn 的关联。](/imgs/durable-applications/remote-subagent-zh.svg)

<Accordion title="将评审任务委派给独立部署的应用">

在评审应用中挂载 `DurableWebFlux.operations(...)`，注册 `code-review` 并启动应用内的 `DurableRuntime`。
为每个调用方部署分配独立的委派 Session namespace，并通过 authorizer 授权。
需要 SSE 时也可挂载 `DurableWebFlux.events(...)`。父端用
`agentscope-durable-runtime` 中的 `RemoteSubagentAdapter` 配好远端连接后，Router 即可按名称
引用远端 Worker。下例复用[本地定义](#独立运行的-job)中的 `fix` 和 `routerFactory`，替换原来构建 `router` 和 `runtime` 的部分。

```java
var remote = DurableRuntime.builder()
        .transport(new DurableHttp(remoteApiUri, httpClient, Duration.ofSeconds(5),
                request -> request.header("Authorization", serviceAuthorization)))
        .build();
var engineering = new AgentScopeAdapter.Deployment(name ->
        new RemoteSubagentAdapter(remote, "engineering", "orders-delegation", name, Duration.ofSeconds(1)));
var review = SubagentDeclaration.async("review", "Review a specific commit",
        engineering.agent("code-review"));
var router = HarnessAgent.definition("orders-router", "v1", routerFactory)
        .subagents(List.of(fix, review));
var runtime = DurableRuntime.builder().backend(backend)
        .harness(AgentScopeAdapter.forHarness(router)).build();
runtime.start();
```

远端创建 Job Session 时解析已发布的定义，父端代理将实际受理的 Thread 绑定写入检查点。接管节点使用相同的端点 ID 和 namespace，父端停止后再关闭远端客户端。HTTP 响应丢失时以原请求身份重试。子任务按持久游标分页读取
已提交事件，游标过期时加载快照。Durable 调度后续读取，因此父端节点更换后仍可完成对账，并向
空闲父 Thread 交付结果。

用户通过本地子 Turn 的映射交互提交审批。本地控制回执确认父端已受理。通过
`x.remote-subagent.control` 查询远端是否受理转发的指导或审批，通过 `x.remote-subagent.admitted`
查询远端身份。取消会等待确认远端终态。远端若先于取消完成，`x.remote-subagent.outcome`
会保留远端实际终态，本地取消状态依旧可查。

已有显式注册的宿主也可从配置加载 `RemoteSubagentAdapter.Config`，再调用 `config.register(builder, httpClient,
authenticate, recordStore)`。返回的 `ThreadBinding` 用于 `DurableSubagentTools.Child`。
服务端凭据由宿主通过 `authenticate` 提供。远端 Job 的 `remote.confirmed` 标记最近状态是否
完成对账。

要启用 Webhook，将共享的 `RecordStore` 作为上例 `RemoteSubagentAdapter` 构造器的最后一个参数，再在父端用 `DurableWebFlux.webhook(...)` 挂载 `RemoteSubagentWebhookHandler`。用相同的端点 ID
和记录存储配置 Adapter 与接收端。远端用 `CommittedEventOutbox` 和 `DurableWebhookPublisher`
投递签名事件，父端验签并按事件 ID 幂等触发对账。结果、审批与状态仍从远端公共 API
确认，漏投时由持久轮询补偿。

</Accordion>
