# Super Agent 跟进客服工单 CS-0317

[English](README.en.md) · [Durable 示例](../../README.md)

商户在月结时发现，后台有 1,001 条订单，导出的 CSV 却只有 1,000 行。客服在客户服务系统登记了“订单导出异常”工单 **CS-0317**。订单客服 Agent 担任 Router，派出 Worker 调查。财务随后补充，月结脚本按列号读取数据，修复时必须保留原表头的列名和顺序。四个 Worker 分别取证、修复和评审，Router 将结论写回同一张工单的会话。

## 运行

从仓库根目录执行。需要 JDK 17+ 和 Maven，默认使用离线模型和本地 SQLite。

```sh
bash agentscope-examples/durable/integrated/super-agent/run.sh
```

脚本构建示例并先后启动两个 JVM，两者共用同一个数据目录。

1. **dispatch** 创建工单对应的 Session `customer-service/CS-0317`，Router 通过两次 `start_job` 派出复现和兼容性检查，拿到回执后结束本轮。此时财务提交第二条消息，Router 已能答复。为了每次都在同一个恢复点退出，此阶段只驱动父 Thread。程序退出时两个子 Job 均已受理，尚未开始执行。
2. **resume** 打开原 Session，调用 `runtime.start()` 启动正常调度。Worker 完成后，Durable 把通知送回父 Thread，Router 被唤醒后用 `get_job` 取回完整证据。取齐两份证据后它派出修复 Worker，再把候选文件的 SHA-256 交给评审 Worker。本阶段不提交新的用户消息。命令行订阅 Session 事件，显示每个 Worker 的 Thread 和结果。

| Worker | 实际执行的工作 | 交给 Router 的证据 |
| --- | --- | --- |
| `reproduce` | 对含 1,001 条订单的 SQLite 数据执行旧导出查询 | 实际只有 1,000 行 |
| `compatibility` | 读取历史财务 CSV 样本 | 原表头 `order_id,total_cents` |
| `fix` | 检查复现结果、表头和财务要求，再移除查询中的单页限制 | 本地 `CS-0317/candidate.sql` 的 SHA-256 |
| `review` | 核对候选文件的 SHA-256，重跑导出并逐行检查订单与金额 | 已评审的版本、1,001 行结果和表头 |

两个阶段的 Router 输出如下。两条消息之间还有四条以 `[CS-0317] Worker` 开头的回报，前两个 Worker 的完成顺序可以不同。

```text
Customer service ticket CS-0317: 2 jobs recorded. Router answered finance: Finance's column constraint is recorded. Waiting for worker evidence.
Customer service ticket CS-0317: candidate verified. 1001/1001 orders, header order_id,total_cents, SHA-256 39ec639a2d679073d821b5e48206afee174cce601bc7af0c90156bd9abef99b1. Awaiting maintainer approval.
```

到这里，评审 Worker 已验证候选修复，接下来由维护者审批。业务上，客服会等修复发布、商户确认重新导出成功后再关闭工单。

默认脚本在结束时清理临时目录。传入目录可保留数据库和候选 SQL，多次恢复也可以查看同一结果。

```sh
bash agentscope-examples/durable/integrated/super-agent/run.sh ./CS-0317-data

java -jar agentscope-examples/durable/integrated/super-agent/target/agentscope-durable-example-super-agent.jar \
  --durable.super-agent.phase=resume --durable.super-agent.data-directory=./CS-0317-data
```

## 接入点

在持续运行的宿主里，注册一次 Router 并启动调度即可。这里的 `definition(directory)` 就是示例中组装四个 Worker 的方法。

```java
var router = definition(directory);
var runtime = DurableRuntime.builder().backend(backend)
        .harness(AgentScopeAdapter.forHarness(router)).build();
runtime.start();
var ticketNo = "CS-0317";
var ticket = runtime.createSession(new SessionKey("customer-service", ticketNo), "orders-router");
ticket.submit("support:ticket-created:" + ticketNo,
        "A merchant exported 1001 orders but the CSV contains only 1000. Investigate.");
ticket.submit("finance:msg-1755", FINANCE);
```

- [SuperAgentExample.java](src/main/java/io/agentscope/durable/examples/superagent/SuperAgentExample.java) 在 `definition` 中用 `SubagentDeclaration.async` 声明四个角色，只向 Durable 注册 Router 根定义。每个 Worker 工厂只授权自己的业务工具。两个业务输入都用 `ticket.submit(requestId, text)`，工单号关联 Session，稳定的请求 ID 让重复投递回到原 Turn。
- [TicketModel.java](src/main/java/io/agentscope/durable/examples/superagent/TicketModel.java) 是可重复运行的离线模型。它读取 Thread 的消息、完成通知和工具结果，生成真实的 Job 工具调用。换用真实模型时，把模型与提示词配置在 Harness 工厂，并保留应用用到的输出约定。Worker 返回含 `worker`、`value` 的 JSON，Router 在同一张工单的最终答复中给出评审结果和待审批状态。Job 调度、检查点、恢复和唤醒在示例中均由 Durable 执行。
- [OrderExport.java](src/main/java/io/agentscope/durable/examples/superagent/OrderExport.java) 和[示例资源](src/main/resources/CS-0317)提供本地复现与评审。这里用本地候选文件与摘要代表一次提交。接入应用负责把 Router 的答复写回客户服务系统，并对接研发侧的 PR、CI 和人工审批。
