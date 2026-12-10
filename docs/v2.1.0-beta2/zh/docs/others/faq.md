---
title: FAQ
description: AgentScope Java 2.0 常见问题
en_link: /v2.1.0-beta2/en/docs/others/faq
---

<Accordion title="AgentScope Java 2.0 与 1.0 兼容吗？">

AgentScope Java 2.0 版本尽量保持了对 1.x 版本的兼容，确保大部分用户的平滑升级；但同时 2.0 也带来了 API 层面的不兼容变更（重新设计的 agent 抽象，以及新增的事件系统、权限系统、middleware 体系等），详情可参考 [V1 迁移指南](/v2.1.0-beta2/zh/docs/change-log)。

    对所有新项目，我们建议直接采用 2.0，以获得新版能力；1.0 的文档仍会保留供存量用户参考。

</Accordion>



<Accordion title="为什么新建的 Agent 实例还记得之前的对话？">

会话不保存在 Agent 实例里。默认情况下，`HarnessAgent` 把它记录在 Thread 执行日志里，和工作区文件存在一起。如果用 `.journalEnabled(false)` 关闭了执行日志，最新状态就改为保存在状态存储里。两种模式下，会话都是通过 builder 上的 `agentId` 以及 `RuntimeContext` 里的 `userId`、`sessionId` 和 `threadId` 找到的。使用相同的值和相同存储的新实例或新进程，都会继续这段会话。见[状态与恢复](/v2.1.0-beta2/zh/docs/harness/state)。

</Accordion>



<Accordion title="我配置了 Redis 状态存储，但另一个副本上没有历史，为什么？">

这取决于 Agent 运行在哪种模式下。

默认模式下执行日志是开启的，状态存储不是保存会话的地方。Thread 执行日志跟着工作区的文件系统走，使用默认的本地文件系统时，每个副本都把自己的日志写在本地磁盘上。请把 `.filesystem(new RemoteFilesystemSpec())` 和共享存储一起配置，或者显式设置 `.threadJournalStore(...)`。见[上生产](/v2.1.0-beta2/zh/docs/others/going-to-production#切换副本后历史丢失)。

使用 `.journalEnabled(false)` 时，状态存储是保存会话的唯一位置，共享的 Redis 存储确实能把会话带到另一个副本。但这个模式只保留最新状态，`threadTranscript` 等历史 API 不可用，见[关闭执行日志](/v2.1.0-beta2/zh/docs/harness/state#关闭执行日志)。

</Accordion>



<Accordion title="被打断的调用在重启后会自己继续吗？">

不会。Harness 记录发生过的事情，并在你的应用再次对同一段会话调用 Agent 时继续。没有任何机制盯着被打断的调用。必须被自动拾起、持久排队或由另一个节点接管的任务，应当运行在 [Durable](/v2.1.0-beta2/zh/docs/durable/index) 之下。见[状态与恢复](/v2.1.0-beta2/zh/docs/harness/state#自动接管)。

</Accordion>



<Accordion title="AgentScope Java 2.0 有配套的前端吗？">

有。仓库中包含 `agentscope-admin-spring-boot-starter` 模块，提供与 ReActAgent 协议对齐的开箱即用 Web 应用。开发者无需自行编写 UI 即可直接体验已部署的 agent，并可通过事件系统（`AgentEvent`）与权限系统的 HITL 流程无缝集成。

</Accordion>



<Accordion title="2.0 还会提供 RAG 和 long-term memory 吗？">

会。`io.agentscope.core.rag` 与 `io.agentscope.core.memory.LongTermMemory` 模块已在仓库中存在，但 knowledge base、document reader 等组件正在持续完善，具体进度请关注 [Release Notes](/v2.1.0-beta2/zh/docs/others/release-notes) 与 GitHub 发版。

</Accordion>



<Accordion title="除了 Java 还有其他语言版本吗？">

有。AgentScope 目前提供三种语言实现，各自独立仓库：

    - **Java** —— [`agentscope-ai/agentscope-java`](https://github.com/agentscope-ai/agentscope-java)（即本文档对应仓库）
    - **Python** —— [`agentscope-ai/agentscope`](https://github.com/agentscope-ai/agentscope)
    - **TypeScript** —— [`agentscope-ai/agentscope-typescript`](https://github.com/agentscope-ai/agentscope-typescript)

</Accordion>
