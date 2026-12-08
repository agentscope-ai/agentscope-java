---
title: "示例应用：跟进客服工单"
description: "运行 CS-0317 示例，观察四个 Worker 如何在应用重启后继续交接任务。"
en_link: /v2.1.0-beta2/en/docs/durable/examples/support-ticket
---

商家报出一起 CSV 导出问题：订单系统里有 1,001 笔，导出的文件只有 1,000 行。财务随后要求保留列顺序。示例把工单 CS-0317 映射为一个 Session，Router 在主 Thread 接待两条消息，将可并行的工作分给子 Agent。

## 运行应用

从仓库根目录运行，需要 JDK 17+ 和 Maven。模型离线运行，输入与证据来自本地 SQLite 数据和 CSV 样本。

```sh
bash agentscope-examples/super-agent/run.sh
```

| 阶段 | 应用行为 | 可以观察什么 |
| --- | --- | --- |
| 首次启动，`dispatch` | Router 受理复现和兼容性两个 Job，结束当前 Turn，然后答复财务的后续消息。 | 两个子任务已持久受理，进程退出时仍在排队。 |
| 重启后，`resume` | 打开同一目录并运行 `runtime.start()`。完成通知唤醒 Router，Router 读取证据、委派修复，再按候选文件摘要委派评审。 | 没有新的用户消息。最终输出包含 `1001/1001`、原表头 `order_id,total_cents` 和被评审的 SHA-256。 |

## 接到自己的工单系统

把工单号映射为 `SessionKey`，每条业务消息用自己的稳定 ID 调用 `ticket.submit(requestId, text)`。Router 的根定义声明 `reproduce`、`compatibility`、`fix` 和 `review` 四个 Worker，各自只注册角色所需的业务工具。修复和评审共享候选文件时，以摘要标识具体版本。评审完成后示例停在“等待维护者批准”，上线和工单关闭由业务系统决定。[Router 与持久子 Agent](/v2.1.0-beta2/zh/docs/durable/super-agent/orchestration) · [Job 工具](/v2.1.0-beta2/zh/docs/durable/super-agent/jobs)
