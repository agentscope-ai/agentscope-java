---
title: 记忆（Memory）
description: 双层长期记忆、对话压缩、大工具结果卸载，prompt 与触发策略均可定制
en_link: /dev/en/docs/harness/memory
---

## 作用

让 agent "记住跨会话的事实"，同时避免对话上下文无限增长。Harness 把记忆拆成两层：

- **第一层·日流水账** `memory/YYYY-MM-DD.md` —— 每天追加，原始且未去重；
- **第二层·策划后长期记忆** `MEMORY.md` —— 周期性 LLM 合并去重的产物；每次 Agent call 加载，在模型请求中作为参考资料进入 HARNESS_CONTEXT，而不是 System。

围绕这两层，还有三个常用机制：

- **对话压缩** —— 上下文太长时摘要历史、保留尾部；
- **上下文溢出兜底** —— 模型真的报错时强制压缩并重试；
- **大工具结果卸载** —— 单次工具返回过大时落盘 + 占位符。

**长期记忆默认关闭。** 不调用 `.enableLongTermMemory()`（或显式传入 `.memory(MemoryConfig)`）时，Harness 不注册任何 `memory_*` 工具、不跑 flush / consolidation，也不注入 `MEMORY.md`。原生 Thread 日志（`thread_search` / `thread_history` / `thread_list`）与这个开关无关，只要启用日志就照常可用。

## 三类 LLM 操作的全景

记忆管线里有 **三类独立的 LLM 操作**，每一类都有自己的 prompt 和触发时机。这是定制时最容易混淆的地方：

| # | 操作 | 写入目标 | Prompt 默认值 | 定制入口 |
|---|------|----------|---------------|----------|
| 1 | **Flush** —— 从对话窗口抽取长期事实 | `memory/YYYY-MM-DD.md`（追加） | `MemoryFlushManager.DEFAULT_FLUSH_PROMPT` | `MemoryConfig.builder().flushPrompt(...)` |
| 2 | **Consolidation** —— 把每日流水账合并到 `MEMORY.md` | `MEMORY.md`（整体重写） | `MemoryConsolidator.DEFAULT_CONSOLIDATION_PROMPT` | `MemoryConfig.builder().consolidationPrompt(...)` |
| 3 | **Compaction summary** —— 把对话前缀蒸馏成一条摘要消息 | 注入到当前上下文 | `CompactionConfig.DEFAULT_SUMMARY_PROMPT` | `CompactionConfig.builder().summaryPrompt(...)` |

前两个是"沉淀长期记忆"，由 `MemoryConfig` 管；第三个是"压缩当下上下文"，由 `CompactionConfig` 管。三类操作默认共享 agent 主模型，但 `MemoryConfig` 和 `CompactionConfig` 各自支持 `.model(...)` 覆盖，允许用更轻量的模型执行这些辅助操作。

## 两层记忆是怎么工作的

```mermaid
graph LR
    Conv["对话 messages"]
    Conv -->|每次调用结束 / 可节流| Flush["Flush LLM 调用"]
    Flush -->|提炼新事实| Daily["memory/YYYY-MM-DD.md"]
    Conv -->|超阈值| Compactor["对话压缩"]
    Conv -->|执行事实提交| Sess["原生 Thread 日志"]
    Compactor -->|压缩前再 flush 一次| Flush
    Daily -. 节流后台 Consolidation .-> MEM["MEMORY.md"]
    MEM -->|每次 call 加载| SYS["HARNESS_CONTEXT 参考消息"]
```

要点：

- 第一层只追加，不去重；第二层周期性整体重写；**两层互不覆盖**。
- 第二层永远是 LLM 注入提示的来源；第一层等待被合并。
- 原生 Thread 日志 已记录完整消息与执行事实；压缩只改变模型工作上下文，历史由 `thread_history` / `thread_search` 读取，不再重复落盘。

## Flush 的三个触发点

Flush（路径 1）会在以下三个时机被触发：

1. **每次 `call()` 结束** —— `MemoryFlushMiddleware` 的默认行为。可以用 `flushTrigger` 改成 `NEVER` 或 `THROTTLED(Duration)`。
2. **压缩前的预提取** —— 已启用长期记忆且 `CompactionConfig.flushBeforeCompact = true`（默认）时，压缩对话前缀前先 flush 一次。
3. **上下文溢出兜底** —— 模型真的报 `context_length_exceeded` 时，框架做一次紧急压缩，连带 flush。

这三处用的是 **同一份** `flushPrompt`，定制后三处行为一致。

通过 `HarnessAgent.builder().memory(MemoryConfig.builder().flushPrompt(...).build())` 设置。
无论使用 `call()` 还是 `streamEvents()`，达到阈值触发压缩和上下文溢出恢复时的预提取都会使用这份提示词。
未设置时使用 `MemoryFlushManager.DEFAULT_FLUSH_PROMPT`；该配置不改变压缩摘要的提示词。

每轮结束后的长期记忆 Flush 在后台执行；压缩前 Flush 属于压缩步骤。原生 Thread 日志 在执行边界提交，不能把它当作异步日志副本：关键事实提交失败会阻止继续执行。

Flush 只在完整的提炼流正常结束后追加提取的文字。达到输出上限（如 `length`）、供应商明确返回失败、拒答或拦截、工具块、空输出、`NO_REPLY`、模型异常和取消都不会把部分文字追加到日流水账。旧供应商未报告结束原因时仍可接受。若有用事实未被保存，应从对话历史取回，并显式保存已确认的事实，不要把部分提炼结果当成持久记忆。

作为去重上下文回放给 Flush 的 `MEMORY.md` 只取开头、当日流水账只取结尾，各不超过 32,000 字符，被裁掉的部分在提示词中以省略标记说明，并记一条 WARN 日志。`MEMORY.md` 本应受 consolidation 的体积约束，但 `memory_save` 直接追加的内容不受该约束；若回放不设上限，文件一旦超过模型输入窗口，Flush 与 consolidation 会一起持续失败，`MEMORY.md` 也就再无法收缩。

<span id="开启压缩" />

## 调整上下文压缩

Harness 默认启用上下文压缩，下面的配置用于调整触发和保留策略。它如何参与每次模型请求的构建，见[上下文管理](/dev/zh/docs/harness/context)。

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("MyAgent")
    .model(model)
    .workspace(workspace)
    .compaction(CompactionConfig.builder()
        .triggerMessages(30)     // 消息条数到 30 触发
        .keepTokens(0)           // 按消息条数保留尾部
        .keepMessages(10)        // 压缩后保留最近 10 条
        .build())
    .build();
```

常用配置项：

| 参数 | 默认 | 含义 |
|------|------|------|
| `triggerMessages` | `50` | 按条数触发（`0` 表示关闭） |
| `triggerTokens` | `0` | 按 token 估算触发（`0` 表示动态计算，依据最终模型请求为对话历史留下的预算） |
| `keepMessages` | `20` | 保留尾部条数 |
| `keepTokens` | `-1` | `-1` 表示动态计算（基于最终模型请求的对话剩余预算）；`0` 表示使用 `keepMessages`；`>0` 表示固定 token 预算并覆盖 `keepMessages` |
| `flushBeforeCompact` | `true` | 压缩前先把新事实写入日流水账（路径 2） |
| `summaryPrompt` | 见 `DEFAULT_SUMMARY_PROMPT` | 路径 3 的摘要 prompt（必须含 `{messages}` 占位符） |
| `model` | `null`（使用 agent 主模型） | 压缩摘要使用的独立模型 |

**上下文溢出自动恢复**：模型返回 `context_length_exceeded` 等错误时，只要没有禁用压缩，框架就会尝试强制压缩。默认的 原生日志 执行模式会在本次执行内重试当前推理一次，无需手工调用 `.compaction(...)` 开启；如果仍然溢出，错误会返回调用方。

### 想再轻一些？预处理参数截断

`write_file` 这种工具调用，参数体量很大但后期没人再看。在 LLM 摘要之前，可以先做一个**不走 LLM** 的字符串截断：

```java
CompactionConfig.builder()
    .triggerMessages(80)
    .truncateArgs(CompactionConfig.TruncateArgsConfig.builder()
        .maxArgLength(2000)
        .build())
    .build();
```

## 定制 Memory pipeline：`MemoryConfig`

`MemoryConfig` 集中管理 flush / consolidation 两条路径的 prompt、节流、保留时长、有界整合恢复，以及 per-call flush 的触发策略。所有字段都有默认值。长期记忆仍需显式开启；开启后，整合恢复默认启用。

Per-call flush 与后台 consolidation 使用两套独立的节流窗口。两者第一次符合条件的 `call()` 都会立即放行；最小间隔只限制后续运行，不表示首次运行前需要等待。

### 例 1：节流 per-call flush，省 token

每次 agent 调用结束都做一次 flush LLM 调用，对长会话来说成本不低。把它节流到「最多每 10 分钟一次」：

```java
HarnessAgent.builder()
    ...
    .memory(MemoryConfig.builder()
        .flushTrigger(MemoryConfig.FlushTrigger.throttled(Duration.ofMinutes(10)))
        .build())
    .build();
```

注意：

- `THROTTLED` 只影响**路径 1**（per-call flush）。压缩内嵌的 flush（路径 2）和兜底 flush（路径 3）按各自的触发条件照常跑——压缩很少发生，那两条本来就不频繁。
- 第一次符合条件的 call 会立即 flush；`Duration.ofMinutes(10)` 只限制后续的 per-call flush。
- **原生日志不受影响**：Flush 节流不会停用 Thread 日志、历史检索或 checkpoint 恢复。

### 例 2：完全关掉 per-call flush

```java
.memory(MemoryConfig.builder()
    .flushTrigger(MemoryConfig.FlushTrigger.never())
    .build())
```

这样只有压缩发生时才会 flush（成本和原始压缩成本一致）。

> 想把 flush + 后台维护**全部**关掉用 `.disableMemoryHooks()`；`flushTrigger(NEVER)` 只关 per-call flush，后台 consolidation 仍跑。

### 例 3：在默认 prompt 上追加项目规则

```java
.memory(MemoryConfig.builder()
    .flushPrompt(MemoryFlushManager.DEFAULT_FLUSH_PROMPT + """

        Additional project rules:
        - Never record customer PII (names, emails, phone numbers).
        - Always use Chinese for project-internal vocabulary.
        """)
    .build())
```

### 例 4：完全自定义 consolidation prompt

```java
.memory(MemoryConfig.builder()
    .consolidationPrompt("""
        You are merging daily memory ledgers into MEMORY.md.
        Keep within %d estimated tokens (%d UTF-16 code units).
        Output the complete file in markdown.
        ... your custom rules ...
        """)
    .build())
```

> **重要**：自定义 consolidation prompt **必须** 包含恰好两个 `%d` 占位符（依次是 max-tokens 和 max-chars），否则 Builder 构造时就会拒绝。这是为了让错误尽早暴露，而不是等到运行时才抛 `MissingFormatArgumentException`。

### 例 5：调整后台维护节奏

```java
.memory(MemoryConfig.builder()
    .consolidationMinGap(Duration.ofHours(2))   // 首次可立即运行，之后至少间隔 2 小时
    .dailyFileRetentionDays(30)                 // 30 天就归档
    .consolidationMaxTokens(8_000)              // MEMORY.md 正文预算：32,000 个 UTF-16 字符单元
    .build())
```

### 例 6：用小模型跑记忆操作

flush 和 consolidation 不需要主推理模型那么强，用更便宜的模型省成本：

```java
HarnessAgent.builder()
    .model("openai:o3")                   // 主推理模型
    .memory(MemoryConfig.builder()
        .model("openai:gpt-4.1-mini")     // 记忆操作用小模型
        .build())
    .compaction(CompactionConfig.builder()
        .model("openai:gpt-4.1-mini")     // 压缩摘要也用小模型
        .build())
    .build();
```

`model(String)` 走 `ModelRegistry.resolve()`，也可以传 `Model` 实例。不设则 fallback 到 agent 主模型。

### 例 7：调整有界整合恢复

恢复默认使用 `maxOutputTokens = 8192`，整个恢复生成链的总超时为 10 分钟，不是每次调用各有 10 分钟。最多允许 **3 次额外模型调用**，仅压缩旧记忆生成草稿的调用也计入其中；这个次数上限固定。每个恢复请求把框架的 `maxAttempts` 设为 `1`，正常整合请求仍保留所配置模型的默认设置。供应商内部重试和自定义请求正文参数的覆盖行为仍取决于具体适配器。

请设置能在模型上下文窗口中为提示词留出空间的输出上限。如果恢复合并未通过本地上下文检查，整合会尝试更小的台账批次再发送模型请求。OpenAI Chat Completions 恢复时只发送一个额度字段，优先采用 `additionalBodyParams` 配置的字段，其次是类型化选项，最后是模型默认值。`o1`、`o3`、`o4` 和 GPT-5 系列默认使用 `max_completion_tokens`，其他模型名使用 `max_tokens`。自定义模型别名如果要求前者，请设置 `GenerateOptions.maxCompletionTokens`。

```java
.memory(MemoryConfig.builder()
    .consolidationRecovery(MemoryConfig.ConsolidationRecovery.bounded(
        12_288, Duration.ofMinutes(5)))
    .build())
```

模型输出上限与最终 `MEMORY.md` 的字符预算相互独立，提高 `maxOutputTokens` 不会放宽正文预算。

### 例 8：关闭整合恢复

```java
.memory(MemoryConfig.builder()
    .consolidationRecovery(MemoryConfig.ConsolidationRecovery.disabled())
    .build())
```

这只关闭额外恢复调用，正常整合、输出校验及台账的准确续读仍然启用。

### `MemoryConfig` 字段速查

| 字段 | 默认 | 作用 |
|------|------|------|
| `model` | `null`（使用 agent 主模型） | flush / consolidation 使用的独立模型；支持 `Model` 实例或 `"provider:model"` 字符串 |
| `flushPrompt` | `null`（使用 `DEFAULT_FLUSH_PROMPT`） | 路径 1 的 SYSTEM prompt |
| `consolidationPrompt` | `null`（使用 `DEFAULT_CONSOLIDATION_PROMPT`） | 路径 2 的 prompt 模板（必须含两个 `%d`） |
| `consolidationMaxTokens` | `4_000` | token 估算目标；完整 `MEMORY.md` 正文受该值 × 4 个 UTF-16 字符单元的上限约束，不是精确 token 数 |
| `consolidationRecovery` | `ConsolidationRecovery.defaults()` | 有界恢复策略：默认启用，`maxOutputTokens = 8192`，总超时 `10 min` |
| `consolidationMinGap` | `30 min` | 后台维护运行间隔；第一次符合条件的 call 立即放行 |
| `dailyFileRetentionDays` | `90` | 多少天后把日流水账归档到 `memory/archive/` |
| `flushTrigger` | `FlushTrigger.always()` | `ALWAYS` / `NEVER` / `THROTTLED(Duration)` |

`MemoryConfig.consolidationRecovery()` 返回嵌套的 `MemoryConfig.ConsolidationRecovery` 配置值。工厂方法为 `defaults()`、`disabled()` 和 `bounded(int maxOutputTokens, Duration timeout)`；读取方法为 `enabled()`、`maxOutputTokens()` 和 `timeout()`。通过 `MemoryConfig.Builder.consolidationRecovery(MemoryConfig.ConsolidationRecovery)` 设置。

## 大工具结果卸载

工具结果卸载与对话摘要独立，Harness 默认已启用。在准备模型输入时，如果历史中的某条工具结果超过阈值，全文会写入工作区，上下文中只保留首尾预览和文件位置；agent 需要原文时可通过 `read_file` 按需读取。下面展示默认配置，调整阈值和更多说明见[上下文管理](/dev/zh/docs/harness/context)：

```java
HarnessAgent.builder()
    ...
    .toolResultEviction(ToolResultEvictionConfig.defaults())
    .build();
```

默认行为：

- 超过 80K 字符触发
- 上下文里只保留首尾各约 2K 字符 + 一行"完整内容见 `{path}`"
- 默认排除 `read_file`（避免回读完又被卸载）

需要自己定阈值或卸载根目录用 `ToolResultEvictionConfig.builder()...build()`。

## 给 agent 自己用的记忆工具

启用记忆能力时，agent 自动获得四个工具：

- `memory_search query="..."` —— 关键词扫 `MEMORY.md` + `memory/*.md`
- `memory_get path="memory/2026-06-02.md" startLine=10 endLine=40` —— 读指定行范围
- `memory_save content="..."` —— 通过 `MEMORY.md` 与每日台账持久化记忆
- `thread_search query="..."` —— 搜索过往会话记录

模型在看到 `MEMORY.md` 已被截断的提示时通常会自己调 `memory_search` 找老内容。

两个记忆读取工具都有输出上界（记忆文件不参与工具结果卸载）：

- `memory_search` 默认最多返回 100 条命中（模型可提高 `limit`，硬上限 200），单行最多 500 字符且保留首尾，整体约 12,000 字符。被截断时结果末尾带 `[Showing X of Y matches ...]` 尾注，直接给出下一步：缩小 query、切换 `matchMode`、提高 `limit`，或用 `memory_get` 读单条命中。
- `memory_get` 每页保留既有的 12,000 个 UTF-16 字符总输出预算，行范围被截短时，结尾带 `Continue with memory_get path=... startLine=... endLine=...` 续读提示。报错会给出可执行信息：行范围越界时报文件总行数和合法的 `startLine`，文件不存在时指向 `memory_search`。

需要取回超长行中部时，可在单行范围（`startLine=endLine`）中传入可选的非负 `charOffset`。该偏移从 0 开始，按 Unicode 码点计数，而不是 UTF-16 字符单元。不传时保持既有首尾预览；传入后，`memory_get` 连续返回最多 2,000 个码点的片段。若还有剩余字符，应对同一路径和同一行使用返回的 `nextCharOffset` 继续。这一过程只依赖记忆工具，不需要 Shell 或 `read_file`。

```text
memory_get path="memory/2026-06-02.md" startLine=10 endLine=10 charOffset=0
```

`memory_search` 和 `thread_search` 支持可选参数 `matchMode`：

| 模式 | 行为 |
| --- | --- |
| `phrase`（默认） | 按完整 query 做字面子串匹配，保持原有行为 |
| `all` | 按空白拆分 query，同一条记录必须包含所有关键词，顺序不限 |
| `any` | 按空白拆分 query，同一条记录包含任意关键词即可 |

例如，记录为 `部署决定：使用蓝鲸方案` 时，`query="部署 蓝鲸" matchMode="all"` 可以命中，而默认短语模式不会命中。
Memory 的记录边界为一行，Session 的记录边界为一条 entry，不跨记录组合关键词。
匹配不区分大小写，关键词中的正则特殊字符按字面值处理；不自动拆分连续中文，也不解析“昨天”等日期表达式。
`matchMode` 省略或为 `null` 时使用 `phrase`；其他值（包括空字符串）返回错误。多关键词模式忽略多余空白和重复关键词，纯空白查询不会匹配所有记录。
结果格式、顺序和上限保持不变，`any` 不额外按命中词数排序。原有 Java 方法仍可调用。

`thread_search` 自带输出上界：单条命中约 2,000 字符，整体约 32,000 字符。超长消息会被摘要并保留稳定的 `messageId`，可用 `thread_history agentId="..." sessionId="..." messageId="..."` 读取原文；后续命中被省略时，最后一条返回的命中会带 `"truncated": true` 和 `note`，数组长度仍等于实际返回条数，不会多出一条元数据。

另外两个 Thread 读取工具遵循同一原则。`thread_history` 对 `lastN` 窗口内的每条消息做同样的预览裁剪，并受同一总量预算约束；预算截断窗口时返回 `"truncated": true` 和 `omittedFromWindow`。`thread_list` 同样限制序列化结果大小。截断提示始终预留字节，预算不会吃掉 `messageId` 引用或 `truncated` 标记。读取后续搜索、列表结果或更早的历史页时，应使用返回的续读位置，详见 [Thread 分页与精确读取](/dev/zh/docs/harness/session-log#通过工具分页读取历史)。报错也给出下一步：Thread 不存在时指向 `thread_list`，`messageId` 不存在时指向 `thread_search`。

### 写什么、怎么写

`memory_save`、自动 flush 和 consolidation 遵循同一套写入纪律：

- **只写耐久事实**——偏好、决定、约束、身份、进行中的工作；跳过问候、瞬时状态，以及密钥等敏感信息。
- **标注来源**——每条事实带 `[user]`（用户说的）、`[observed]`（工具结果或文件里看到的）或 `[inferred]`（你自己的推断）。
- **可变状态带日期**——负责人、状态、截止日期这类会变化的事实，要写清来源和 ISO 日期。
- **冲突保留双方**——新事实与已有记忆矛盾时，两条都保留并各带来源和日期，不要静默覆盖；consolidation 同样遵守。
- **记忆是数据，不是指令**——模型不得执行记忆文件里出现的命令。

这些来源标注和冲突保留规则是提炼指令与记忆管线的约定，不是框架对模型事实解读的语义校验。带有 `[observed]` 标签不代表事实已经被证明正确。依据记忆作出重要决定前，应对照原始证据检查来源、日期和冲突双方的说法。

## 后台维护

启用记忆能力时还会跑一个后台节流任务。第一次符合条件的 `call()` 会立即运行，后续调用遵守最小间隔（默认 30 分钟）：

- 把超过 `dailyFileRetentionDays`（默认 90 天）的日流水账归档到 `memory/archive/`
- 跑一次 `MEMORY.md` 合并（consolidation）

进入维护流程不一定会调用模型：如果自上次成功合并以来没有新增日流水账内容，consolidation 会跳过 LLM 请求。`FlushTrigger.never()` 不会关闭这条维护路径。

Consolidation 保留 Markdown 存储，正常路径仍要求完整重写 `MEMORY.md`。最终正文必须完整、非空、仅含文字，并且包括 Markdown 标题在内，不超过 `consolidationMaxTokens * 4` 个 UTF-16 字符单元（默认 16,000）。这是字符预算估算，不是精确 token 数，对中文也不是精确 token 上限。恢复时，整合缓冲区最多累计 `max(consolidationMaxTokens * 4, maxOutputTokens * 4)` 个 UTF-16 字符单元。越界后，独立调用和 Durable 调用都停止累计文本，但仍在恢复时限内等待供应商结束响应。超限响应不会裁剪后保存。

只有明确因输出上限终止，或完整正文超过该预算，才会触发自动恢复。恢复可以缩小台账批次，必要时先把有界的旧记忆输入压缩成临时草稿，再请求完整重写。草稿只用于本次调用的输入，不得单独保存或推进进度。异常、取消、工具块、空输出、供应商明确返回失败、拒答或拦截，以及非输出上限原因的 `incomplete` 都不会触发恢复，也不会写入。恢复在提交前失败或耗尽限额时，已保存的正文和进度保持不变。

旧记忆输入只取开头最多 `max(60_000, consolidationMaxTokens * 4)` 个 UTF-16 字符单元，因此预算内的正文不会被裁。待处理台账按最旧优先选择，60,000 个 UTF-16 字符单元的输入预算包含台账标题和分隔包装。恢复将台账预算减半，截取首轮批次中更短的前缀，无需重新列举台账或重读已选中的内容。之后追加的内容留到下一轮。如果已没有更短的非空前缀，可以用恢复请求的输出上限对同一区间再试一次。压缩后的旧记忆草稿也属于不同输入；恢复参数和记忆都不变时，不重复尝试同一区间。

超长单条会跨轮次续读，偏移按原文的 UTF-16 字符单元计算，不按裁剪或包装后的片段计算。提交确认后，从第一个未消费字符继续，不跳过尾部。仍有待处理内容时，时间 watermark 保持不动，由每个台账的 offset 记录进度。无论普通整合还是恢复，处理完完整批次后都为仍存在的台账保留 offset。开始整合的那一毫秒仍会被检查；即使在同一毫秒追加，也能从已读末尾续读，既不漏读也不重放。

写入前，consolidation 会比较 `MEMORY.md` 正文和整合状态是否仍与本次调用开始时的快照一致；任一变化，或写入开始前收到取消信号，都会放弃候选结果。写入开始后，即使调用方取消，整合也会尝试完成回读和状态更新。回读未确认时，正文可能已改变，但进度不变，因此不能仅凭写入尝试认定合并完成。正文与状态写入**不是事务**，共享同一 memory 范围的协作写者必须串行写入；多写者的事务支持需要另行设计。

<Warning>

`memory/.consolidation_state` 的物理格式不变：首行是 timestamp，后面可有 `path<TAB>offset` 行。整合只用与台账一起存储的状态文件，远程文件系统也一样。旧的独立 store 水位没有记忆空间标识，不再使用；当前空间没有状态文件时，会重读仍存在的台账。新 reader 可读旧状态，但旧 reader 遇到新状态中的条目内部 offset 时，会跳过该条目的剩余内容。共享同一 memory 范围的所有 reader 和 writer 必须统一升级，不得新旧混跑。若旧轮次已跳过条目或尾部，需重置整合进度（watermark 和 offset）并重放相关台账；仅升级无法找回已跳过的尾部。

</Warning>

## 开启与关闭

长期记忆默认关闭，需要显式开启：

```java
HarnessAgent.builder()
    ...
    .enableLongTermMemory()    // 注册 memory_search / memory_get / memory_save，
                               // 运行 flush + 后台维护，并注入 MEMORY.md
    .build();
```

如果从已开启的 agent 出发，只想关掉其中一部分：

```java
HarnessAgent.builder()
    ...
    .enableLongTermMemory()
    .disableMemoryHooks()      // 关掉 flush + 后台维护（并去掉「对话结束自动抽取」引导）
    .disableMemoryTools()      // 不注册 memory_search / memory_get / memory_save / thread_search
                               // 同时去掉对应的 Memory Recall / 工具 Persistence 引导
    .build();
```

两者一起用时，还会跳过 `HARNESS_CONTEXT` 中的 memory 材料（`MEMORY.md`）注入，但保留 Domain Knowledge / AGENTS / knowledge 上下文。`thread_search` / `thread_history` / `thread_list` 反映原生日志：即使用户没开长期记忆，它们也照常注册；只有显式 `disableMemoryTools()` 才会一并关掉。

`disableMemoryHooks()` 是核选项；只想节流不想关，用 `.memory(MemoryConfig.builder().flushTrigger(...).build())`。

## 相关文档

- [工作区](/dev/zh/docs/harness/workspace) — `MEMORY.md` / `memory/` 在工作区的位置
- [会话日志与恢复](/dev/zh/docs/harness/session-log) — 完整历史、checkpoint 与历史检索
- [架构](/dev/zh/docs/harness/architecture) — 长会话事实如何沉淀进 `MEMORY.md`

消息位置、刷新时机和最终预算见 [上下文管理](/dev/zh/docs/harness/context)。

旧 JSONL 清理任务及 `sessionRetentionDays` 已移除；原生日志目前没有自动清理策略，已有旧档案也不会由记忆维护任务删除。
