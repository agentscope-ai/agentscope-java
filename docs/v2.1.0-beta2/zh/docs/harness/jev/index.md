---
title: "JEV 文档导引"
sidebarTitle: JEV
description: "按任务查找 JEV 指南，了解如何评估 Agent、管理上下文、选择工具、分派任务和观测运行结果。"
en_link: /v2.1.0-beta2/en/docs/harness/jev/index
---

<Note>
本页为 2.1.0-beta2 文档快照。稳定版本请参阅 [2.0.5 文档](/v2.0.5/zh/intro)。
</Note>


JEV 为 Harness 中需要语义判断的环节提供类型化结果：哪些工具适用、回答是否有依据、历史材料是否需要保留、任务是否需要验证。你可以直接调用组件，也可以注册中间件或只读工具，让判断参与 Agent 的运行流程。

## 从哪里开始

先了解 [JEV 的判断类型与结果](/v2.1.0-beta2/zh/docs/harness/jev/concepts)，再[运行离线示例](/v2.1.0-beta2/zh/docs/harness/jev/guides/agent-integration-example)，观察智能体如何根据审核结果修订草稿。要在自己的应用中发起判断，可接着阅读[客户端接入指南](/v2.1.0-beta2/zh/docs/harness/jev/guides/client)。

## 按要解决的问题选择能力

### 评估一次运行，跟进一项任务

- 定义回答和工具调用的评审标准，并在多次评估中复用。[评审定义](/v2.1.0-beta2/zh/docs/harness/jev/guides/judge-api) · [自定义指标](/v2.1.0-beta2/zh/docs/harness/jev/guides/metric-definitions)
- 检查单次运行的轨迹，或对比接入 JEV 前后的效果。[轨迹评估](/v2.1.0-beta2/zh/docs/harness/jev/guides/trace-evaluation-api) · [批量评估](/v2.1.0-beta2/zh/docs/harness/jev/guides/evaluator-api) · [Harness 与判断后端评测](/v2.1.0-beta2/zh/docs/harness/jev/evaluation)
- 识别停滞的任务，在交付前核对产物和证据。[持续监督](/v2.1.0-beta2/zh/docs/harness/jev/guides/supervision-api) · [接入验证证据](/v2.1.0-beta2/zh/docs/harness/jev/guides/supervision-evidence) · [单次任务复核](/v2.1.0-beta2/zh/docs/harness/jev/guides/task-review)

### 管理上下文与检索证据

- 保留与当前任务有关的工具历史，并在需要时取回原文。[上下文压缩](/v2.1.0-beta2/zh/docs/harness/jev/guides/context-compaction-api) · [规划保留哪些工具交互](/v2.1.0-beta2/zh/docs/harness/jev/guides/context-planner-api) · [归档与恢复](/v2.1.0-beta2/zh/docs/harness/jev/guides/context-archive)
- 判断一条事实是否值得存入长期记忆，以及它与已有记录是否冲突。[记忆准入](/v2.1.0-beta2/zh/docs/harness/jev/guides/memory-api)
- 筛选和排序检索片段，再核对回答是否有依据。[证据处理](/v2.1.0-beta2/zh/docs/harness/jev/guides/evidence-pipeline-api) · [相关性与依据检查](/v2.1.0-beta2/zh/docs/harness/jev/guides/rag-api) · [接入 Knowledge 检索器](/v2.1.0-beta2/zh/docs/harness/jev/guides/knowledge-adapter-api)

### 选择工具与分派任务

- 从工具集中筛选候选工具，在退款等操作执行前检查条件。[工具选择](/v2.1.0-beta2/zh/docs/harness/jev/guides/tool-selection-api) · [执行防护](/v2.1.0-beta2/zh/docs/harness/jev/guides/tool-guard-api)
- 为单次调用选择模型，或把某个阶段的工作分派给模型或团队。[调用级模型路由](/v2.1.0-beta2/zh/docs/harness/jev/guides/model-routing-api) · [阶段路由](/v2.1.0-beta2/zh/docs/harness/jev/guides/phase-routing-api) · [团队选择](/v2.1.0-beta2/zh/docs/harness/jev/guides/team-routing)

### 审核内容与操作

- 审核输入和输出，并修订未通过审核的草稿。[内容护栏](/v2.1.0-beta2/zh/docs/harness/jev/guides/content-guardrail-api) · [智能体回答修订](/v2.1.0-beta2/zh/docs/harness/jev/guides/answer-refinement-api) · [独立草稿审核](/v2.1.0-beta2/zh/docs/harness/jev/guides/draft-pipeline-api)
- 在代码差异或源码快照中定位评审发现的依据。[代码评审](/v2.1.0-beta2/zh/docs/harness/jev/guides/code-review-api)
- 生成浏览器动作建议，或沿可见链接访问页面并验证任务是否完成。[动作建议](/v2.1.0-beta2/zh/docs/harness/jev/guides/browser-proposals) · [浏览器只读执行](/v2.1.0-beta2/zh/docs/harness/jev/guides/browser-execution-api)
- 对用户诉求分类，检查回复中的条件和承诺。[候选分类](/v2.1.0-beta2/zh/docs/harness/jev/guides/application-api) · [客服评审](/v2.1.0-beta2/zh/docs/harness/jev/guides/support-api)

## SDK 与运行观测

要查找 Java 类及其所在包，请查看 [SDK 参考](/v2.1.0-beta2/zh/docs/harness/jev/sdk-reference)。把判断接入智能体时，可先[配置执行模式](/v2.1.0-beta2/zh/docs/harness/jev/guides/harness-runtime)，再[设置预算并查看决策记录](/v2.1.0-beta2/zh/docs/harness/jev/operations)。

## 用一个客服流程理解组合方式

用户说“未发货就退款”时，先用工具选择保留查询和退款工具，再用执行前防护检查退款建议是否得到当前证据支持。Agent 形成回答后，用草稿审核检查是否虚构到账或遗漏退款条件；调用结束后，再用轨迹评估统计工具使用和回答质量。

这些能力可独立启用。第一次接入可从[退款工具防护](/v2.1.0-beta2/zh/docs/harness/jev/guides/tool-guard-api)学习场景、配置和失败处理，也可以直接运行下面的离线案例，观察审核失败后仅修订草稿的过程。

## 选择接入方式

- **直接调用**：应用已经有输入、证据或草稿时，调用 Judge、评估器、证据处理器等组件，自行消费结果。
- **Harness 集成**：通过 `.middleware(...)`、`.compaction(...)` 或 Toolkit 注册工具，把判断放在对应执行环节。

JEV 判断不授予工具权限，也不证明业务操作已经成功。工具授权、ACL、参数校验、幂等及独立完成验证仍由你的应用负责。各页面分别说明建议、实际输入和执行结果的关系。

## 从离线案例开始

[运行案例](/v2.1.0-beta2/zh/docs/harness/jev/guides/agent-integration-example)无需密钥，展示检索、审核和有限修订。所有可运行源码位于 `agentscope-examples/jev`，入口包为 `io.agentscope.examples.jev`。

接入真实模型前，先了解 [Noul、Choice、Score 与状态契约](/v2.1.0-beta2/zh/docs/harness/jev/concepts)，再配置[客户端](/v2.1.0-beta2/zh/docs/harness/jev/guides/client)和[运行模式](/v2.1.0-beta2/zh/docs/harness/jev/guides/harness-runtime)。文档中的概率阈值是示例值，应使用自己的业务样本校准。
