---
title: "上下文压缩管理"
description: "配置 Harness 的单次输入预算、大工具结果卸载和历史摘要，了解 Durable 如何在接管后延续上下文。"
en_link: /dev/en/docs/durable/features/context-compaction
---

**Harness 决定下一次模型调用要读什么，Durable 保存 Agent 已经执行到哪里。** 同一 Thread 可以持续处理多次请求。随着消息和工具结果累积，Harness 会精简送给模型的内容。实例退出后，接管者从已提交的状态继续执行，仍能查到原来的消息、工具调用和业务状态。

## 一次模型请求如何准备上下文

通过 `AgentScopeAdapter.forHarness` 接入时，`HarnessAgent` 默认启用大结果卸载与对话压缩。`forReAct` 和其他框架使用各自的上下文策略。持久保存工具消息或图检查点本身不会触发 Harness 压缩。详见[框架适配对照表](/dev/zh/docs/durable/index#框架适配)。

| 环节 | 默认行为 | 配置入口 |
| --- | --- | --- |
| 卸载大工具结果 | 可卸载的工具返回超过 80,000 个字符的文本时，将完整内容写入工作区的 `large_tool_results/`，给模型保留首尾预览和路径。写入失败时保留原文。 | `toolResultEviction(...)` |
| 分配输入空间 | 根据模型窗口、输出预留和安全余量确定输入上限。先为系统指令、工具定义等必要内容留出空间，空间不足时减少可选材料。 | `contextPolicy(...)` |
| 精简历史 | 先裁剪较早的、允许精简的工具结果。达到 50 条消息或当前可用的对话 token 预算时，检查是否需要把早期历史整理成摘要。 | `compaction(...)` |
| 校验最终输入 | 检查工具调用与结果是否配对，重新估算整份请求。仍然超出上限时抛出 `ContextBudgetExceededException`，本次主推理不会发出。 | `ContextPolicy` 的估算器和观测回调 |

卸载会留下可回读文件。裁剪只缩短历史中的内容，不会给每条旧结果创建文件。需要长期保留的原始资料，应由工具显式写入工作区或业务存储。

## 配置 HarnessAgent

沿用[快速开始](/dev/zh/docs/durable/quickstart)中的 `model` 和 `dataDir`，用下面的定义替换第 1 步的 `adapter`，再照常注册到 `DurableRuntime`。只需要默认压缩策略时，可以省略最后三个配置方法。

```java
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.ContextTokenEstimator;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;
import java.util.List;

var policy = new ContextPolicy(
        24_000, 4_096, 1_024, ContextTokenEstimator.approximate(),
        manifest -> System.out.printf("input=%d limit=%d changes=%s%n",
                manifest.estimatedInputTokens(), manifest.inputLimit(),
                manifest.transforms()));

var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder()
                .name("quickstart-demo")
                .workspace(dataDir.resolve("workspace"))
                .abstractFilesystem(new RemoteFilesystem(
                        binding.workspace(), List.of("workspace")))
                .model(model)
                .contextPolicy(policy)
                .toolResultEviction(ToolResultEvictionConfig.builder()
                        .maxResultChars(40_000).previewChars(1_000).build())
                .compaction(CompactionConfig.builder()
                        .triggerMessages(30).keepTokens(0).keepMessages(10).build()),
        List.of());
```

- **输入预算**限制每次请求最多使用 24,000 个输入 token。若模型窗口扣除 4,096 个输出 token 和 1,024 个安全余量后只剩 20,000，则实际输入上限为 20,000。`maxContextTokens` 只控制工作区材料的加载量。
- **工具结果卸载**的阈值调至 40,000 个字符，首尾各预览 1,000 个字符。`RemoteFilesystem` 通过 `binding.workspace()` 读写 Durable 工作区。多实例部署时要连接同一共享后端，并保持工作区路径和命名空间一致。
- **历史摘要**的检查阈值设为 30 条消息，token 预算也可以提前触发检查。`keepTokens(0)` 表示按消息条数选择近期历史，目标是保留 10 条。为了保留最新用户要求及完整的工具调用与结果，实际条数可能变化。

默认使用主模型生成摘要，也可以在 `CompactionConfig.builder()` 上调用 `.model(summaryModel)`。只有完整、包含文字、没有工具调用且替换后确实更小的摘要才会生效。若摘要为空、被输出上限截断或无法节省空间，Harness 保留已完成的轻量裁剪和近期消息。更多策略见 [Harness 上下文管理](/dev/zh/docs/harness/context)。

## 换实例后从哪里继续

| 需要恢复或查看的内容 | 数据来源与恢复行为 |
| --- | --- |
| 模型接下来读到的消息 | 适配器从原 Thread 的原生 checkpoint 和后续 journal 重建上下文。已提交的摘要和保留消息随之恢复，下一次请求仍会按当前预算选取材料。 |
| 尚未完成的工作 | Durable 沿用原 Turn 和已提交的工具状态、等待条件及 `ThreadState`。再次执行 Agent 时创建新的 Run，审批、回执和业务字段无需从摘要推断。 |
| 预览指向的完整文件 | 新实例按工作区版本和路径读取。若文件只在原实例的本地磁盘上，需要应用提供共享或恢复机制。 |
| 客户端看到的历史 | `thread.history(cursor, limit)` 查询消息，`turn.taskGraph()` 查询执行关系。压缩不会触发历史删除，Session 事件仍受自己的保留策略约束。 |

如果实例在生成摘要期间退出，恢复以最后一次成功提交为准。已保存且匹配的模型结果可以重放，尚未提交的调用可能重新发生。详见 [Checkpoint](/dev/zh/docs/durable/internals/checkpoints) 和[中断与恢复](/dev/zh/docs/durable/features/interruption-recovery)。

## 判断压缩效果和开销

上面的回调打印本次请求的估算输入、可用上限和处理记录。`history_compaction` 表示历史内容发生精简，轻量裁剪也可能产生这个标记。要核对摘要模型实际调用了几次，可以在 Turn 执行后读取用量。

```java
var usage = turn.usage();
usage.models().stream()
        .filter(row -> "SUMMARY".equals(row.purpose()))
        .forEach(row -> System.out.printf("%s calls=%d tokens=%d complete=%s%n",
                row.model(), row.usage().calls(), row.usage().knownTokens(),
                row.usage().complete()));
```

`SUMMARY` 也包含记忆整理等使用相同用途的辅助调用。摘要即使最终未被采纳，已经发出的调用仍会消耗额度。压缩能减少后续输入量，**已经消耗的 token 不会返还**。如何限制整个 Turn 的累计消耗，见[配额与使用跟踪](/dev/zh/docs/durable/features/quotas-and-usage)。
