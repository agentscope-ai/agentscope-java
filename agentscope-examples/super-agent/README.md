# Super Agent 跟进客服工单 CS-0317

[English](README.en.md) · [Durable 示例](../durable/README.md)

商户在月结时发现，后台有 1,001 条订单，导出的 CSV 却只有 1,000 行。客服在客户服务系统登记了“订单导出异常”工单 **CS-0317**。订单客服 Agent 担任 Router，派出 Worker 调查。财务随后补充，月结脚本按列号读取数据，修复时必须保留原表头的列名和顺序。四个 Worker 分别取证、修复和评审，Router 将结论写回同一张工单的会话。

## 运行

从仓库根目录执行。需要 JDK 17+ 和 Maven，默认使用离线模型和本地 SQLite。

```sh
bash agentscope-examples/super-agent/run.sh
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
bash agentscope-examples/super-agent/run.sh ./CS-0317-data

java -jar agentscope-examples/super-agent/target/agentscope-durable-example-super-agent.jar \
  --durable.super-agent.phase=resume --durable.super-agent.data-directory=./CS-0317-data
```

## 财务的消息何时到达？

`subagents(...)` 声明可用角色。Router 在推理过程中调用 `start_job`，此时才会创建 Job、子 Thread 和首个子 Turn。主对话收到的下一条消息不会自动转发到这些子 Thread。

默认运行会打印两次 `submit` 对应的不同 Turn ID。示例先让 Router 结束第一轮，再提交财务要求。如果第二条消息提前到达，应用仍会立刻拿到新 Turn 的句柄，第二轮在主 Thread 上等待第一轮结束。两项后台调查可以独立运行。

换一个时机补充同一条要求，观察任务编号如何变化。每条命令单独运行，使用新的数据目录。

```sh
bash agentscope-examples/super-agent/run.sh --steer
bash agentscope-examples/super-agent/run.sh --late
```

- **`--steer`** 在第一个 Turn 已开始、尚未结束时调用 `opened.steer(...)`。输出中两个 Turn ID 相同。Router 在下一次可接收输入的推理步骤读到新要求，已发出的工具调用继续执行。此时不再提交第二个 Turn。
- **`--late`** 第一个进程先生成 `draft.sql`，确认已恢复 1,001 行，等待财务要求。第二个进程提交财务消息。Router 从第一版的结果中取得 `jobId`，调用 `update_job(ENQUEUE)`。原修复子 Agent 沿用调查证据，在同一条子 Thread 里生成 `candidate.sql`。两次 `fix` 的 Job ID 相同、子 Turn ID 不同。Router 用两个编号读取指定版本，只把第二版摘要交给评审。

## 从工单页面查看和干预任务

[TicketJobs.java](src/main/java/io/agentscope/durable/examples/superagent/TicketJobs.java) 模拟工单服务后端。下列命令演示客服直接选择任务的另一条路径。它和 `--late` 各用一个新目录，避免同一要求交办两次。

```sh
data=$(mktemp -d)
bash agentscope-examples/super-agent/run.sh --manual "$data"
```

脚本在第一版完成后停下。打开任务列表对应 `listJobs`，查看指定版本对应 `getJob(jobId, turnId)`。从输出的 `fix (draft)` 行复制 `jobId=...` 和 `turnId=...` 两个赋值到当前终端并执行，再运行下面的命令模拟点击“追加要求”。

```sh
java -jar agentscope-examples/super-agent/target/agentscope-durable-example-super-agent.jar \
  --durable.super-agent.data-directory="$data" \
  --durable.super-agent.phase=revise \
  --durable.super-agent.job-id="$jobId" \
  --durable.super-agent.turn-id="$turnId"
```

`revise` 校验选中的修复草稿，用 `commandJob(ENQUEUE)` 追加财务要求。对同一份草稿重试会返回原回执。Router 收到第二版完成通知后自动安排评审。真实系统需要先校验调用者的工单和操作权限。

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
// 稍后，财务消息作为独立请求到达
ticket.submit("finance:msg-1755", FINANCE);
```

- [SuperAgentExample.java](src/main/java/io/agentscope/durable/examples/superagent/SuperAgentExample.java) 在 `definition` 中用 `SubagentDeclaration.async` 声明四个角色，只向 Durable 注册 Router 根定义。每个 Worker 工厂只授权自己的业务工具。默认运行的两个业务输入都用 `ticket.submit(requestId, text)`，工单号关联 Session，稳定的请求 ID 让重复投递回到原 Turn。
- [TicketModel.java](src/main/java/io/agentscope/durable/examples/superagent/TicketModel.java) 是可重复运行的离线模型。它读取 Thread 的消息、完成通知和工具结果，生成真实的 Job 工具调用。每个子 Turn 有自己的完成通知，按子 Turn 编号去重能保留同一个 Job 的各版结果。换用真实模型时，把模型与提示词配置在 Harness 工厂，并保留应用用到的输出约定。Worker 返回含 `worker`、`value` 的 JSON，Router 在同一张工单的最终答复中给出评审结果和待审批状态。Job 调度、检查点、恢复和唤醒在示例中均由 Durable 执行。
- [OrderExport.java](src/main/java/io/agentscope/durable/examples/superagent/OrderExport.java) 和[示例资源](src/main/resources/CS-0317)提供本地复现与评审。这里用本地候选文件与摘要代表一次提交。接入应用负责把 Router 的答复写回客户服务系统，并对接研发侧的 PR、CI 和人工审批。
