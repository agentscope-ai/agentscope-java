---
title: 概览
en_link: /v2.1.0-beta2/en/integration/infrastructure/overview
---

这一组扩展把 AgentScope 接到企业里常见的基础设施上，让 Agent 能像普通服务一样被治理、被调度、被发现。

| 扩展 | 中间件 | 主要能力 |
| --- | --- | --- |
| [Higress](/v2.1.0-beta2/zh/integration/infrastructure/higress) | [Higress](https://higress.io/) AI 网关 | 通过 MCP 把网关上的工具引入 Toolkit |
| [Nacos](/v2.1.0-beta2/zh/integration/infrastructure/nacos) | [Nacos](https://nacos.io/) | A2A AgentCard 注册发现、Prompt 配置中心、Skill 仓库 |
| [Scheduler](/v2.1.0-beta2/zh/integration/infrastructure/scheduler) | XXL-Job / Quartz | 让 Agent 按 CRON 或固定速率定时跑 |

## 整体定位

- **Higress / Nacos** 把"接入网关、注册中心"作为 AgentScope 的横向能力。
- **Scheduler** 解决"Agent 不一定是被人类触发，可能由调度器周期性触发"的需求。

各扩展之间相互独立，可以按需组合。
