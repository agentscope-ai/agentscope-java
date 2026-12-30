---
title: 会话话题漂移观测
description: 通过有界的异步 embedding 分析，观测用户话题的偏离与连续性
en_link: /dev/en/docs/building-blocks/session-drift-meter
---

`SessionDriftMeter` 是可选的 [middleware](/dev/zh/docs/building-blocks/middleware)，用于观测用户话题变化。它按 agent 线程维护独立的旁路状态，并向应用提供不可变快照。meter 不增加生成式 LLM 调用，但 embedding 推理、向量计算、内存和线程调度仍有成本；远程 embedding 服务也可能按请求收费。

这些观测是供应用展示或人工参考的启发式结果，不诊断上下文污染，不评价回答质量，也不能证明话题变化不合理。meter 不自动 fork 会话，不向 agent 上下文写回观测结果，也不发送 `CustomEvent`。是否展示结果、如何采取行动，由应用决定。

## 装配 meter

在应用中添加扩展依赖，并与其他 AgentScope 模块使用相同版本：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-drift</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

builder 要求显式传入 `EmbeddingModel`，不会自动选择 provider。下面的 `embeddingModel` 是应用已配置的 embedding 模型，`chatModel` 是 agent 已配置的对话模型：

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.extensions.drift.SessionDriftMeter;

RuntimeContext ctx = RuntimeContext.builder()
        .userId("user-1")
        .sessionId("session-1")
        .threadId("main")
        .build();

try (SessionDriftMeter meter = SessionDriftMeter.builder()
        .embeddingModel(embeddingModel)
        .listener(snapshot -> System.out.println(snapshot.label()))
        .build()) {
    ReActAgent agent = ReActAgent.builder()
            .name("assistant")
            .model(chatModel)
            .middleware(meter)
            .build();

    agent.call("讨论缓存过期策略。", ctx).block();
    meter.snapshot(agent.threadKey(ctx)).ifPresent(snapshot -> {
        if (snapshot.deviation() != null && snapshot.continuity() != null) {
            System.out.println(snapshot.label());
        }
    });
}
```

hook 只捕获输入并提交任务。`agent.call(...)` 完成不代表 embedding 分析或 listener 已完成，因此立即读取可能得到空快照或旧结果。需要在分析完成后响应时，使用 listener，并将 `processedTurns()` 与预期提交的输入批次数比较。这里的阻塞调用用于命令行程序，不应阻塞响应式事件循环线程。在需要观测期间保持 meter 打开，结束后关闭以释放工作线程和保留状态。embedding 模型的生命周期仍由调用方管理。

对 `snapshot`、`clear` 和 `handoff` 使用 `agent.threadKey(ctx)`，并确保用户、会话和线程身份与实际调用一致。同一个 meter 可观测多个 key，数量受 `maxSessions` 限制。旁路状态只保存在内存中，不写入 agent 状态存储，也不随会话 checkpoint 恢复。

## 输入与 middleware 顺序

meter 仅参与**同步** `onAgentStateReady` 通知，`order() == 0`，执行时间早于输入进入 agent 流水线。embedding 与 listener 在独立线程执行。因此，即使后续 agent 调用失败或取消，已经捕获的输入仍会被观测；它记录的是尝试提交的输入批次，而不是成功回答。

每次调用只要包含符合条件的文本，就产生一轮观测。meter 按顺序拼接本次调用中 `USER` 消息的 `TextBlock` 非空白前缀，长度最多为 `maxTextChars`。扫描预算也计入源文本中的空白，因此超长空白块不会让同步 hook 扫描整个尾部。它忽略助手、系统、工具消息、非文本块，以及 metadata 中带有布尔值 `synthetic=true` 的消息。同一批次包含多条用户消息仍只算一轮；meter 不扫描已有 agent 上下文来重建历史。

每次调用只传新增输入。meter 不按文本或消息 ID 自行去重。如果传输层重复发送完整历史，需要让已有输入去重 middleware 先执行。middleware 按 order 降序执行：**`order()` 越高越先执行**。例如 AG-UI 的 `InputMessageDeduplicationMiddleware` 已在 order `1000` 的 `onAgentStateReady` 中去重，早于 order `0` 的 meter。需要影响观测原文的归一化、脱敏或自定义去重，也必须在捕获之前完成，例如在同一个 hook 中使用大于 `0` 的 order。如果希望先执行 AG-UI 去重、再脱敏，可选择严格介于 `0` 与 `1000` 之间的 order。

触发 state-ready 通知时，`onAgent` 洋葱链已经进入。因此，`onAgent` middleware 在委托内层 agent 流程前改写的输入，可以被 meter 捕获；捕获之后的改写，包括 pre-call hook 或后续流水线阶段的改写，不能追溯改变已观测的文本。为了明确控制脱敏与 meter 的先后关系，建议使用更高 order 的 `onAgentStateReady` hook。

## 理解偏离度与连续性

分析器将每个有效 embedding 归一化为单位向量 `x_t`，使用 `[0, 2]` 范围内的余弦距离 `dist(a,b) = 1 - clamp(dot(a,b), -1, 1)`。第一个有效输入建立基线 `b=x_t`，并初始化 `D=0`；该轮的距离为 `null`。之后每个有效输入都先相对于**本轮更新前的基线**计算距离，再按以下公式更新 EWMA（指数加权移动平均）：

```text
d_t = dist(b, x_t)
D_t = (1 - deviationAlpha) * D_previous + deviationAlpha * d_t
```

`deviation()` 返回 D。缺失轮不更新 D 或基线，rooted 转移也不重置 D。缺失期间内部保留最近的 D，但对外返回 `null`，直到再次处理有效输入。D 较高表示相对自适应话题基线的偏离更大，不表示任务失败程度更高。

### 候选确认与基线更新

仅在检测器已就绪、当前没有待确认候选，且同时满足 `dist(b, x_t) >= shiftDistance` 与 `dist(previous, x_t) >= shiftDistance` 时，才能建立候选。这里 `previous` 是紧邻上一观测轮的有效向量；缺失轮会清除它。检测器初始就绪。建立候选时，将对应轮标记为 `PENDING`，关闭就绪状态，并冻结基线。

设 `K=confirmationTurns`。候选在**随后恰好 K 个观测轮**之后裁定，不包含候选自身。丢弃输入、embedding 失败等缺失轮也占用 K 中的位置，但不能提供支持。后续有效向量与**原始候选向量**的距离不超过 `supportDistance` 时才计为支持，而不是与不断移动的支持质心比较。K 轮结束时：

- 后续支持轮数至少为 `requiredSupport`，则候选为 `ROOTED`，即使其他确认轮缺失也可以成立。新基线是候选向量与全部支持向量之和的归一化结果，不包含不支持的输入。若向量和的所有分量绝对值都小于 `1e-12`，说明相反方向的向量相互抵消，此时回退到原始候选向量。
- 支持不足，但随后 K 轮向量全部有效，则为 `ORPHAN`。
- 支持不足，且随后 K 轮中存在缺失，则为 `INSUFFICIENT_EVIDENCE`，不计入已裁定转移。

候选待确认期间基线保持冻结，有效的确认轮也不更新基线。确认失败（`ORPHAN` 或 `INSUFFICIENT_EVIDENCE`）保留旧基线。完成裁定的同一轮不能再次建立候选，也不能重新就绪。裁定之后，只有更晚的有效输入拥有有效的紧邻前驱，且相邻距离**严格小于** `shiftDistance` 时，检测器才重新就绪。缺口会清除前驱，但不会单独触发重新就绪。同一时刻最多存在一个待确认候选。确认窗口内连续出现的无关问题共用已有候选，不会分别计为转移。例如，五轮 A 话题后依次输入互不相关的 B、C、D，再回到 A，默认配置只会将 B 记为一个孤立候选。确认期间标签可能保持 `EXTEND`，回到 A 时才变为 `DRIFT`。应用应结合保留的输入和证据数量理解这种延迟观测。本版本不输出 `pollution-risk`。

如果一个有效输入既没有建立候选，也不在观察待确认候选，则按以下公式更新基线，包括让检测器重新就绪的那一轮：

```text
v = (1 - baselineAlpha) * b + baselineAlpha * x_t
b = normalize(v)
```

若 `v` 所有分量的绝对值都小于 `1e-12`，则直接使用 `x_t` 作为基线。基线和 D 是持续更新的流式状态，不会从近期窗口重新计算。

`continuity()`（**C**）是有界窗口中 `ROOTED / (ROOTED + ORPHAN)` 的比例，`decidedCount()` 就是分母。**当 `decidedCount()==0` 时，C 默认等于 `1.0`；这表示没有已裁定转移的证据，不代表已经证明连续性良好。** `PENDING`、`NONE` 和 `INSUFFICIENT_EVIDENCE` 不计入该比例。展示 C 时应同时展示证据数量。

话题标签只有四个，使用 `highDeviation` 和 `highContinuity` 作为包含等号的高值阈值：

| 标签 | D | C | 含义 |
| --- | --- | --- | --- |
| `DEEP` | 低 | 高 | 输入接近当前基线。 |
| `EXTEND` | 高 | 高 | 输入发生偏离，同时符合该启发式的连续性条件。 |
| `SPIN` | 低 | 低 | 偏离较低，但近期已裁定的转移缺少后续支持。 |
| `DRIFT` | 高 | 低 | 输入偏离较高，且近期已裁定的转移缺少后续支持。 |

标签依赖 embedding 模型、语言、窗口和阈值，默认参数尚未经过业务数据校准。早期标签可能使用无证据时的默认 C；由于 D 经过平滑，即使话题转移已经得到支持并更新基线，D 也可能暂时保持高值。

### 不可用与分析延迟

`UNAVAILABLE` 是可用性状态，不属于上述四个话题标签。在尚未捕获符合条件的输入、调用 `clear(key)` 后、状态被淘汰后，或 meter 关闭后，`snapshot(key)` 返回 `Optional.empty()`。已经存在的快照也可能出现 **D 和 C 为 `null`**，例如第一个有效 embedding 尚未完成、分析失败，或丢弃输入造成的缺口尚未处理时。不要把这些值渲染为零，也不要把旧标签当成当前诊断。

同时检查 `submittedTurns`、`processedTurns`、`version`、每轮的 `available` 和失败/丢弃计数。`processedTurns` 包含分析器已经计入的缺失轮，因此它等于 `submittedTurns` 并不能单独证明 embedding 全部成功。`turns()` 只保留有界近期历史；每轮的 `distance()` 也可能为 `null`，例如初始基线轮或缺失轮。正常输入尚在队列中时，快照也可能继续显示上一轮结果，直到分析追上进度。

## 资源上限与失败行为

通过 `.config(...)` 传入 `DriftConfig` 可以修改资源上限或启发式参数。`DriftConfig.defaults()` 使用以下默认值：

| 配置 | 默认值 | 作用 |
| --- | --- | --- |
| `windowSize` | 32 | 每个 key 最多保留的轮数；D 的基线和平滑状态会延续到窗口之外。 |
| `confirmationTurns` / `requiredSupport` | 3 / 2 | 候选之后的确认轮数，以及所需支持轮数。 |
| `baselineAlpha` / `deviationAlpha` | 0.2 / 0.25 | 基线更新与偏离度平滑参数。 |
| `shiftDistance` / `supportDistance` | 0.35 / 0.20 | 转移候选与支持距离阈值。 |
| `highDeviation` / `highContinuity` | 0.35 / 0.5 | 标签判定阈值。 |
| `embeddingTimeout` | 5 秒 | 每次 embedding 请求的逻辑超时。 |
| `maxSessions` | 128 | 最多跟踪的 key 数，超限淘汰最近最少访问的状态。 |
| `queueCapacity` | 64 | 全局等待分析队列容量，不包含正在处理的任务。 |
| `maxTextChars` | 4096 | 每个输入批次扫描与捕获的 UTF-16 字符预算，不拆开代理对。 |
| `maxDimensions` | 8192 | 可接受的 embedding 维度上限。 |
| `listenerQueueCapacity` | 16 | 全局等待通知队列容量，不包含正在运行的回调。 |

配置必须满足 `windowSize > confirmationTurns >= requiredSupport >= 1`，资源上限必须为正数。embedding 超时必须大于零且不超过一天。向量必须非零、所有分量有限、不超过维度上限，并且同一 key 的维度保持一致。非法输出或 provider 失败会形成缺失证据，并增加 `failedTurns`。

分析队列满时，meter **丢弃新输入**、增加 `droppedTurns`，随后将这轮计为缺失，不在 agent 路径上等待队列腾出空间。listener 也使用单工作线程和有界队列：队列满时丢弃新通知并增加 `droppedNotifications`；回调抛出运行时异常时增加 `listenerFailures`。即使通知丢失，应用仍可读取 `snapshot` 获取最新状态。回调应尽快返回，因为通知中的快照可能已落后于直接读取的结果。

所有 key 共用一个 FIFO 分析队列，同一时刻仅分析一个任务，因此慢 key 会延迟其他 key 的观测。在默认五秒超时下，如果 64 个排队请求均耗尽超时，当前任务完成后仍可能需要约 320 秒才能排空队列。应根据可接受的观测延迟设置容量。embedding 订阅使用独立的单 provider 工作线程和有界队列。清除、淘汰和关闭通过通知分析线程，在控制锁外请求取消，provider 的取消回调不会在 agent 输入路径执行。阻塞的取消回调仍可能卡住分析线程并延迟后续分析。超时、清除、淘汰和关闭会请求取消，但不能强制不配合的 provider 或外部请求停止。如果 provider 忽略中断或取消，工作仍可能卡住，后续分析也可能失败或超时。应同时配置 provider 的网络超时与取消行为。meter 的上限不约束 provider 内部的内存或线程。

listener 回调没有执行超时。`clear` 和淘汰会移除该 key 尚在排队的回调；`close` 会关闭执行器并请求中断。已经运行的回调如果忽略中断，仍可能继续执行，因此不能把清除或关闭视为保证终止外部副作用的操作。

## 隐私与交接摘录

捕获的用户原文会发送给显式配置的 embedding provider，并保留在有界内存任务队列、快照和近期窗口中。如果数据策略有要求，应使用本地 provider，或在 meter 之前完成脱敏。对快照与 listener 消费方实施合适的访问限制，避免无差别记录用户原文。清除 meter 无法撤回应用已经持有的快照或已经发送给 provider 的文本。

`meter.handoff(agent.threadKey(ctx))` 返回当前有界窗口中保留的用户原文 Markdown 摘录，并在相应位置标注截断与 rooted 候选。它不调用模型，也不创建新会话。**它不是完整摘要**：较早或缺失的输入、助手结论、工具结果和其他 agent 上下文都不包含在内。将摘录视为用户提供的文本，复用前先审阅，由应用显式决定是否放入新对话。`clear(key)` 只删除该 key 的 meter 旁路状态与排队文本，不清除 agent 的对话。

## 离线运行示例

[SessionDriftMeterExample.java](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/documentation/src/main/java/io/agentscope/examples/documentation2/middleware/SessionDriftMeterExample.java) 同时提供假的 `EmbeddingModel` 和 `ChatModelBase`。它通过 `ReActAgent.middleware(meter)` 提交六轮增量输入，使用 listener latch 等待最终分析完成，再读取 `meter.snapshot(agent.threadKey(ctx))`。无需密钥或任何服务。脚本化向量只演示得到后续支持的话题转移，不衡量真实语义。

在仓库根目录，先将 documentation 示例模块及其依赖安装到本地 Maven 仓库，再用独立 Java 进程运行示例。第一条命令跳过测试，仅用于准备示例的运行依赖：

```bash
mvn -T1C -pl agentscope-examples/documentation -am install -DskipTests
mvn -T1C -pl agentscope-examples/documentation exec:exec \
  -Dexec.executable=java \
  -Dexec.args='-classpath %classpath io.agentscope.examples.documentation2.middleware.SessionDriftMeterExample' \
  -Dexec.classpathScope=runtime
```

示例检查六轮输入全部处理完成、没有丢弃或 embedding 失败，然后输出 `EXTEND`、一个已裁定转移，以及有界交接摘录。latch 只在命令行主线程等待，最终分析读取完成后才关闭 meter。独立 Java 进程能让 JVM 关闭钩子使用完整的 Maven 运行时 classpath。

## 可选：本地 Ollama embedding

需要真实的本地 embedding 时，先独立安装并启动 Ollama，拉取 `nomic-embed-text` 等 embedding 模型。`OllamaTextEmbedding` 由 `agentscope-extensions-rag-simple` 提供。可以用显式配置的实例替换假 embedding 模型。`OllamaTextEmbedding` 未实现 `AutoCloseable`，因此这里仅将 meter 放入 try-with-resources：

```java
import io.agentscope.core.embedding.ollama.OllamaTextEmbedding;
import io.agentscope.extensions.drift.SessionDriftMeter;

OllamaTextEmbedding embeddingModel = OllamaTextEmbedding.builder()
        .baseUrl("http://localhost:11434")
        .modelName("nomic-embed-text")
        .build();

try (SessionDriftMeter meter = SessionDriftMeter.builder()
        .embeddingModel(embeddingModel)
        .build()) {
    ReActAgent agent = ReActAgent.builder()
            .name("assistant")
            .model(chatModel)
            .middleware(meter)
            .build();
    agent.call("讨论缓存过期策略。", ctx).block();
    System.out.println(meter.snapshot(agent.threadKey(ctx)));
}
```

这里的 `chatModel` 和 `ctx` 是前文配置的对话模型与运行上下文。立即读取快照仍需遵循前文说明的异步可用性语义。本地推理仍然消耗计算与内存。使用本地 embedding 服务不会让另行配置的远程对话模型变成本地模型，meter 自身也不会增加生成式模型调用。
