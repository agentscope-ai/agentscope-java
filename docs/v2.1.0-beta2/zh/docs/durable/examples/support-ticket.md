---
title: "示例应用：跟进客服工单"
description: "运行 CS-0317 示例，观察四个 Worker 如何在应用重启后继续交接任务。"
en_link: /v2.1.0-beta2/en/docs/durable/examples/support-ticket
---

商家报出一起 CSV 导出问题：订单系统里有 1,001 笔，导出的文件只有 1,000 行。财务随后要求保留列顺序。示例把工单 CS-0317 映射为一个 Session，Router 在主 Thread 接待两条消息，将可并行的工作分给子 Agent。

## 谁做什么

| Agent | Thread | 任务 | 返回的证据 |
| --- | --- | --- | --- |
| Router `orders-router` | `main` | 与客服和财务对话，启动 Job，读取结果，决定下一个 Job | 工单上的消息 |
| Worker `reproduce` | 自己的子 Thread | 对 SQLite 里的 1,001 笔订单执行原来的导出查询 | 实际行数 1,000 |
| Worker `compatibility` | 自己的子 Thread | 读取一份早先的财务 CSV | 财务依赖的表头 `order_id,total_cents` |
| Worker `fix` | 自己的子 Thread | 核对两份报告和财务的要求，然后去掉查询里的单页限制 | 候选文件的 SHA-256 |
| Worker `review` | 自己的子 Thread | 核对候选文件的 SHA-256，重新执行导出，逐笔校验订单和金额 | 被评审的版本、1,001 行、原表头 |

## 运行应用

在 `v2.1.0-beta2` 标签的仓库根目录运行，需要 JDK 17 或以上版本和 Maven。模型是脚本化的，离线运行，Worker 从本地 SQLite 数据和 CSV 样本取得证据。不需要模型 Key。

```sh
bash agentscope-examples/super-agent/run.sh
```

脚本构建应用，然后在同一个数据目录上先后启动两个 JVM。一次验证过的运行输出如下：

```text
Customer service ticket CS-0317: 2 jobs recorded. Router answered finance: Finance's column constraint is recorded. Waiting for worker evidence.
[CS-0317] Worker compatibility [child-c83c43c6…] returned order_id,total_cents
[CS-0317] Worker reproduce [child-33882133…] returned 1000
[CS-0317] Worker fix [child-eeb02a91…] returned 39ec639a2d679073d821b5e48206afee174cce601bc7af0c90156bd9abef99b1
[CS-0317] Worker review [child-aa307c45…] returned 1001/1001 orders, header order_id,total_cents, SHA-256 39ec639a2d679073d821b5e48206afee174cce601bc7af0c90156bd9abef99b1
Customer service ticket CS-0317: candidate verified. 1001/1001 orders, header order_id,total_cents, SHA-256 39ec639a2d679073d821b5e48206afee174cce601bc7af0c90156bd9abef99b1. Awaiting maintainer approval.
```

第一行来自第一个 JVM，之后的内容都来自第二个。前两行 Worker 输出的先后顺序不固定。

## 每个进程里发生了什么

```mermaid
sequenceDiagram
    participant S as 客服和财务
    participant R as Router（main）
    participant W as Worker（子 Thread）
    rect rgb(240, 240, 240)
    Note over S,W: 进程 1，阶段 dispatch
    S->>R: 工单：1,001 笔订单，1,000 行
    R->>W: start_job reproduce，start_job compatibility
    R-->>S: 已记录 2 个 Job
    S->>R: 财务：保留列顺序
    R-->>S: 约束已记录，等待证据
    Note over W: 两个 Job 已受理，仍在排队
    end
    Note over S,W: 进程退出
    rect rgb(240, 240, 240)
    Note over S,W: 进程 2，阶段 resume。没有提交任何用户输入
    W-->>R: reproduce：1000 · compatibility：order_id,total_cents
    Note over R: 被完成通知唤醒
    R->>W: start_job fix
    W-->>R: fix：候选文件的 SHA-256
    R->>W: start_job review
    W-->>R: review：1001/1001，表头保留，SHA-256 相同
    R-->>S: 候选已验证，等待维护者批准
    end
```

| 阶段 | 应用行为 | 可以观察什么 |
| --- | --- | --- |
| 首次启动，`dispatch` | Router 启动复现和兼容性两个 Job，结束当前 Turn，然后答复财务的后续消息。 | 两个子 Job 已被受理，进程退出时仍在排队。Router 能腾出手来答复财务，是因为它没有等待这些 Job |
| 重启后，`resume` | 打开同一个数据目录并调用 `runtime.start()`。Worker 开始运行。它们的完成通知唤醒 Router，Router 读取证据、要求修复，再按摘要让候选文件接受评审。 | 没有新的用户消息。重启之后的每一步都由已记录的 Job 和通知驱动。最终输出包含 `1001/1001`、原表头 `order_id,total_cents` 和被评审版本的 SHA-256 |

这个示例说明了这个模式的几点：

- Job 比启动它们的进程活得更久。它们是 Backend 里的记录，不是 JVM 里的线程。
- 重启之后，Router 运行的只有由完成通知启动的后台 Turn。它的两个用户 Turn 在第一个进程里就结束了。
- `fix` Job 在两份报告都到齐之后才启动，`review` 在修复返回摘要之后才启动。这些决定是 Router 用 `get_job` 读到证据时做出的。本示例里它的模型是脚本化的，所以顺序可以复现。
- 评审核对的是摘要，所以 Router 能分清共享的候选文件里被评审的是哪个版本。

脚本结束时会删除它的临时目录。传入一个目录可以保留数据库和候选 SQL，之后再运行一次 `resume` 阶段，不做任何新工作就能读到同样的结果：

```sh
bash agentscope-examples/super-agent/run.sh ./CS-0317-data

java -jar agentscope-examples/super-agent/target/agentscope-durable-example-super-agent.jar \
  --durable.super-agent.phase=resume --durable.super-agent.data-directory=./CS-0317-data
```

## 接到自己的工单系统

把工单号映射为 `SessionKey`，每条业务消息用自己的稳定 ID 调用 `ticket.submit(requestId, text)`。Router 的根定义声明 `reproduce`、`compatibility`、`fix` 和 `review` 四个 Worker，各自只注册角色所需的业务工具。修复和评审共享候选文件时，以摘要标识具体版本。评审完成后示例停在“等待维护者批准”，上线和工单关闭由业务系统决定。[Super Agent 概览](/v2.1.0-beta2/zh/docs/durable/super-agent/index) · [Router 与持久子 Agent](/v2.1.0-beta2/zh/docs/durable/super-agent/orchestration) · [Job 工具](/v2.1.0-beta2/zh/docs/durable/super-agent/jobs)
