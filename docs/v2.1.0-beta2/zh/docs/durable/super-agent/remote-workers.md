---
title: "对接远端子 Agent"
description: "通过 Durable 公共 HTTP API 接入可重连的远端 Worker，并核对审批与终态。"
en_link: /v2.1.0-beta2/en/docs/durable/super-agent/remote-workers
---

已有独立部署、提供 Durable 公共 HTTP API 的 Agent 服务时，可把它作为 Router 的远端 Worker。Router 保留本地子 Turn，并用持久映射追踪远端任务，方便在重启后恢复控制和结果交付。

## 远端子 Agent Job

子 Agent 运行在独立的 Durable 部署时，在远端挂载 `DurableWebFlux.operations(...)`，启动远端
执行 Runtime，为每个调用方部署分配独立的委派 Session namespace，并通过 authorizer 授权。
需要 SSE 时也可挂载 `DurableWebFlux.events(...)`。由远端注册并运行 `code-review`。父端用
`agentscope-durable-runtime` 中的 `RemoteSubagentAdapter` 配好远端连接后，Router 即可按名称
引用远端 Worker。下例复用[后台 Job 指南](/v2.1.0-beta2/zh/docs/durable/super-agent/jobs)中声明的本地 `fix` 和 `routerFactory`。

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

远端创建 Job Session 时解析已发布的定义，父端代理将实际受理的 Thread 绑定写入检查点。接管节点使用相同的端点 ID 和 namespace，父端停止后再关闭远端客户端。`start_job` 确认本地受理。子任务为该 Job 建立独立的远端
Session，续办沿用其主 Thread。HTTP 响应丢失时以原请求身份重试。子任务按持久游标分页读取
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
