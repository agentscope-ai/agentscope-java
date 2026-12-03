# Super Agent 协作修复订单导出

[English](README.en.md) · [Durable 示例](../../README.md)

Issue #317 报告了一个导出缺陷：1,001 条订单只出现在 CSV 的前 1,000 行。客服把问题交给 Router 后，财务又在同一张工单补充要求，月结脚本依赖旧表头的列名和顺序。示例让四个 Worker 在各自的 Thread 上取证、修复和评审，最后由 Router 向维护者报告。

## 运行

从仓库根目录执行。需要 JDK 17+ 和 Maven，默认使用离线模型和本地 SQLite。

```sh
bash agentscope-examples/durable/integrated/super-agent/run.sh
```

脚本构建示例并先后启动两个 JVM，两者共用同一个数据目录。

1. **dispatch** 创建 `orders/issue-317`，Router 通过两次 `start_job` 派出复现和兼容性检查，拿到回执后结束本轮。此时财务提交第二条消息，Router 已能答复。为了每次都在同一个恢复点退出，此阶段只驱动父 Thread。程序退出时两个子 Job 均已受理，尚未开始执行。
2. **resume** 打开原 Session，调用 `runtime.start()` 启动正常调度。Worker 完成后，Durable 把通知送回父 Thread，Router 被唤醒后用 `get_job` 取回完整证据。取齐两份证据后它派出修复 Worker，再把候选文件的 SHA-256 交给评审 Worker。本阶段不提交新的用户消息。命令行订阅 Session 事件，显示每个 Worker 的 Thread 和结果。

| Worker | 实际执行的工作 | 交给 Router 的证据 |
| --- | --- | --- |
| `reproduce` | 对含 1,001 条订单的 SQLite 数据执行旧导出查询 | 实际只有 1,000 行 |
| `compatibility` | 读取历史财务 CSV 样本 | 原表头 `order_id,total_cents` |
| `fix` | 检查复现结果、表头和财务要求，再移除查询中的单页限制 | 本地 `issue-317/candidate.sql` 的 SHA-256 |
| `review` | 核对候选文件的 SHA-256，重跑导出并逐行检查订单与金额 | 已评审的版本、1,001 行结果和表头 |

前两个 Worker 的完成顺序可以不同。最终会在原工单看到 `Issue #317 ready for maintainer review: 1001/1001 orders`，以及具体表头和 SHA-256。维护者保留合并决定权。

默认脚本在结束时清理临时目录。传入目录可保留数据库和候选 SQL，多次恢复也可以查看同一结果。

```sh
bash agentscope-examples/durable/integrated/super-agent/run.sh ./issue-317-data

java -jar agentscope-examples/durable/integrated/super-agent/target/agentscope-durable-example-super-agent.jar \
  --durable.super-agent.phase=resume --durable.super-agent.data-directory=./issue-317-data
```

## 接入点

在持续运行的宿主里，注册一次 Router 并启动调度即可。这里的 `definition(directory)` 就是示例中组装四个 Worker 的方法。

```java
var router = definition(directory);
var runtime = DurableRuntime.builder().backend(backend)
        .harness(AgentScopeAdapter.forHarness(router)).build();
runtime.start();
var issue = runtime.createSession(new SessionKey("orders", "issue-317"), "orders-router");
issue.submit("issue-317-opened", "1001 orders were reported but only 1000 exported. Investigate.");
issue.submit("issue-317-finance", FINANCE);
```

- [SuperAgentExample.java](src/main/java/io/agentscope/durable/examples/superagent/SuperAgentExample.java) 在 `definition` 中用 `SubagentDeclaration.async` 声明四个角色，只向 Durable 注册 Router 根定义。每个 Worker 工厂只授权自己的业务工具。两个业务输入都用 `issue.submit(requestId, text)`，工单号关联 Session，稳定的请求 ID 让重复投递回到原 Turn。
- [IssueModel.java](src/main/java/io/agentscope/durable/examples/superagent/IssueModel.java) 是可重复运行的离线模型。它读取 Thread 的消息、完成通知和工具结果，生成真实的 Job 工具调用。换用真实模型时，把模型与提示词配置在 Harness 工厂，并保留应用用到的输出约定。Worker 返回含 `worker`、`value` 的 JSON，Router 用 `Issue #317 ready for maintainer review` 标记最终答复。Job 调度、检查点、恢复和唤醒在示例中均由 Durable 执行。
- [OrderExport.java](src/main/java/io/agentscope/durable/examples/superagent/OrderExport.java) 和[示例资源](src/main/resources/issue-317)提供本地复现与评审。这里用本地候选文件与摘要代表一次提交。外部 Issue、真实 PR、CI 回调和人工批准由接入应用对接。
