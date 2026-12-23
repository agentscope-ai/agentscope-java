---
title: "开发自己的多端应用"
description: "结合报销助手和独立的 Session Chat 示例，设计跨端审批、工具回调与恢复。"
en_link: /dev/en/docs/durable/applications/personal-agent/build-client
---

如果你正在开发自己的聊天界面，可以用下面的报销助手设计多端审批、文件访问和授权。代码运行在嵌入 Durable SDK 的 Java 应用里，最后的 Session Chat 示例可以单独启动。要用现成的 CLI 和 Web Chat，请看[多端协作与设备工具](/dev/zh/docs/durable/applications/personal-agent/collaboration)。

“帮我整理本周报销，提交前让我确认。”用户在电脑上交办，关掉页面去开会。助手在后台核对报销规则，等用户在手机上审阅清单并批准后再提交。第二天，用户从桌面打开原对话，就能看到报销单号和处理结果。

![电脑、手机和群聊按授权访问同一会话。云端个人助手内嵌 DurableRuntime，获授权电脑上的 Hands 读取指定发票。](/imgs/durable-applications/personal-agent-zh.svg)

图中的云端个人助手将 `DurableRuntime` 嵌入应用进程。团队可以自行部署该应用，也可以使用 [Managed Agents](/dev/zh/docs/durable/applications/managed-agents) 平台。子 Agent 分工和设备上的 Hands 都按需启用。只处理云端日程的助手，用一个主 Agent 和远程服务就可以开始。

## 同一个助手可以有多段对话

用户在手机上打开“本周报销”，需要看到桌面上整理到一半的清单。新建“下周出差”时，可以沿用本人的差旅偏好，但应当有独立的消息历史。

| 用户要找什么 | 如何定位 | 谁保存什么 |
| --- | --- | --- |
| 我的助手 | 产品层的 `agentId` | 应用保存所有者、可用版本、记忆范围和授权连接。`definitionVersion` 标识实际采用的定义版本 |
| 本周报销这段对话 | `SessionKey` | 应用把各渠道的入口关联到同一个 Session，Durable 保存会话事件和各 Thread 的状态 |
| 整理、核对和提交的进度 | `threadId` 和 `turnId` | 主 Thread 维护对话。原 Turn 记录等待条件、工具调用和结果，接续执行时可以产生新的 Run |
| 待我确认的报销单 | 所属 Turn 和 `interactionId` | Durable 记录这次交互，应用核验审批人、单据版本和金额，报销系统保存正式单据 |

**长期偏好由助手的记忆服务管理，任务进度由 Durable 保存。** Harness 只加载当前对话获准使用的记忆和材料。即使对话很长、早期消息已经[压缩](/dev/zh/docs/durable/features/context-compaction)，也应通过原任务和单据标识查询提交结果。

## 从另一台设备继续

桌面端关闭时只需结束订阅。手机收到通知后，应用重新校验当前用户的访问权限，按保存的会话标识打开原 Session。新设备先读取快照，再从快照对应的游标接收后续变化。

```java
var session = runtime.getSession(savedSessionKey);
var options = EventStreamOptions.builder().fromSnapshot().build();
var subscription = session.subscribeEvents(options, listener);
```

这里的 `listener` 使用[会话事件流](/dev/zh/docs/durable/features/session-events)中的监听器处理快照和已提交事件。保留了本地视图的客户端可以用 `.after(savedCursor)` 续读。实时文字和工具输出预览只用于当前展示。用户离开时调用 `subscription.close()`，重新打开页面无需调用 `resume`。

手机从[尚待答复的交互](/dev/zh/docs/durable/features/multi-client#筛选仍可答复的待办)中选出工具确认请求。用户核对单据后，服务端校验审批权限和原调用参数，再把决定交给待办所属的 Turn。

```java
var report = session.getThread(threadId).getTurn(turnId);
var receipt = report.respond(responseRequestId, interactionId, approved);
```

- **两端同时确认。** 同一交互只接受一个有效决定。响应丢失时用原 `responseRequestId` 和相同决定重试，另一端发现待办已处理就刷新状态。审批获准后还要等报销系统返回单号。
- **临时补充要求。** “把出租车发票也算上”可以用 `report.steer(...)` 指向正在执行的任务。新问题用 `session.submit(...)` 排队。已提交审批的金额发生变化时，应用应重新核验并请求确认。
- **任务已暂停。** 暂停期间可以记录答复，仍需显式调用 `report.resume(requestId, pausedRevision)` 才能继续。仅等待审批的任务在收到对应决定后由框架调度。

## 云端工作与本地设备如何配合

报销规则可以在云端核查，发票可能只在某台电脑的指定目录中。如果希望两项工作同时推进，主 Agent 可以按 [Super Agent](/dev/zh/docs/durable/applications/super-agent) 的方式委派两个后台 Job。一个子 Thread 等设备回执时，另一个可以继续核对政策。主 Agent 收齐结果后生成清单，再请用户确认。

| 工作发生在哪里 | 接入方式 | 用户离开后 |
| --- | --- | --- |
| 云端模型和业务服务 | 常驻执行实例运行 Harness，调用远程工具 | 关闭网页不影响执行。实例退出后，兼容实例从已提交进度接手 |
| 手机临时拍摄一张发票 | 注册客户端工具，应用用 `turn.respondTool(...)` 交回对应交互的结果 | 需要用户打开客户端并完成拍摄，云端保留待办 |
| 指定电脑上读取本地目录 | 可用 `SseHandsWorker` 常驻并主动连接服务，在本机校验目录和操作权限 | 关闭 CLI 后进程仍可运行。电脑离线时，依赖该结果的工作按工具的等待与超时策略处理 |

**换一个聊天入口，不会改变已经派发的工具调用。** 应用负责设备配对、能力登记、撤销授权和定向路由。派发前应将 `executionId` 与设备和工作区关联。修改默认电脑只影响后续尚未绑定的调用。共用一条 Hands 路由的多个实例需要能访问同一执行记录和目标环境，不能把任意在线设备当作原设备。

设备重新上线后，Hands 按原执行标识补送已记录的结果。若操作可能已生效但回执丢失，先查原设备或业务系统的记录。还无法确定时，请用户核实，避免再次提交报销。参见[工具执行环境](/dev/zh/docs/durable/features/tool-execution)和 [Hands 部署](/dev/zh/docs/durable/deployment/brain-and-hands)。

## 让协作者参与指定工作

**共享助手和共享会话需要分别授权。** 团队成员可以使用同一套助手能力开新对话。若要共同核对这张报销单，所有者再授予指定会话的查看、发言、调整任务或审批权限。成员变更时，应用要重新检查现有订阅和后续工具调用的权限。

例如，同事可以在群聊里确认项目编号。应用只向群聊发送获准共享的摘要，发票原件、个人连接和最终确认保留在本人的私有入口。主 Agent 也只向子 Agent 传递完成分工所需的资料和权限。接入方式见[多端协作](/dev/zh/docs/durable/features/multi-client)。

如果用户希望每周五自动整理一次报销，由应用的定时服务保存执行身份、资料范围、截止时间和通知渠道。每次触发用计划 ID 和本次触发时间生成稳定请求号，调用 `session.submit(...)`。同一次触发重试沿用原请求号，下周的任务使用新请求号。

## 在本机验证跨进程接续

[Session Chat 示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/agents/agentscope-chat)使用离线模型和本地存储，演示单用户的会话、待办和恢复。设备配对、群聊和报销服务由业务应用接入。

```sh
mvn -B -T1C -pl agentscope-examples/agents/agentscope-chat -am package -DskipTests
java -jar agentscope-examples/agents/agentscope-chat/target/agentscope-chat.jar
```

1. 从仓库根目录启动后，打开 [Session Chat](http://127.0.0.1:8087)，新建会话，发送 `/ask`。看到待答表单后记下 Turn ID。
2. 关闭页面并停止服务。保留默认目录 `~/.agentscope/session-chat`，再次执行上面的 `java -jar` 命令，在另一个浏览器窗口打开原会话。
3. 在原表单中填写答案。待办消失，原 Turn 继续执行，页面上的任务数仍为 1。`/ask` 演示回答问题，实际报销审批还需要为提交工具配置确认策略。

“执行记录”显示本次连接收到的公共事件。要核对重启前后的两次 Run，点开事件获取完整的 `turnId`，用示例的 `GET /api/sessions/{sessionId}/turns/{turnId}/runs` 查询。两条记录的 `runId` 不同。
