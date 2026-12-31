---
title: 模型输入与上下文管理
sidebarTitle: 模型输入与压缩
en_link: /dev/en/docs/harness/context
description: 沿着 ReAct 推理与工具执行过程，组织模型可见的信息、跟进长程任务，并通过工具结果卸载和对话压缩控制上下文大小。
---

用户让 Agent 修复一个问题时，Agent 往往需要先读代码、拟定方案、修改文件，再运行测试。每次决定下一步之前，模型都需要知道：用户要什么、已经做过什么、刚才的工具返回了什么，以及还有哪些工作没完成。任务越长，这些信息越多；把全部内容一直放进请求，既增加开销，也可能超出模型的上下文窗口。

上下文管理就是在这个过程中，持续为模型准备**足以继续工作的输入**。`HarnessAgent` 以 `ReActAgent` 的推理与工具执行循环为基础，内置了材料加载、任务状态展示、预算控制和历史压缩。普通 `ReActAgent` 的循环相同，但不会自动安装这套 Harness 策略。

大多数应用可以先使用默认配置。本页沿着一次任务的执行过程，说明什么时候需要补充业务信息、如何让 Agent 跟进长程任务，以及上下文变长后框架如何处理。

## 模型在每次推理时看到什么

模型拿到的并不是“整段对话”。每次请求模型之前，Harness 都会从几个来源重新组装请求，并按固定顺序发送。

```mermaid
flowchart TB
    subgraph R["一次模型请求"]
        direction TB
        S["1 系统消息<br/>sysPrompt、instruction(...)、框架指令、AGENTS.md<br/>之后是会话信息和子 Agent 状态"]
        K["2 技能目录<br/>每个可用技能的名称和描述"]
        H["3 对话<br/>较早部分的摘要（如果有）<br/>用户和助手消息、工具调用和结果"]
        T["4 当前状态<br/>已完成的后台任务结果、runtime 块<br/>任务清单、PLAN 或 BUILD 模式"]
        M["5 参考材料<br/>MEMORY.md、知识文件、附加文件、reference 块"]
        S --> K --> H --> T --> M
    end
    X["工具 schema<br/>请求里的独立字段，<br/>计入同一份预算"]
```

| 部分 | 来自哪里 | 什么时候读取 | 请求放不下时 |
| --- | --- | --- | --- |
| 系统消息 | `sysPrompt`、`instruction(...)`、`AGENTS.md`、框架指令 | 每次调用一次 | 不会被丢弃 |
| 技能目录 | 技能目录和技能仓库 | 每次调用一次 | 不会被丢弃。目录很大时改用精简索引 |
| 对话 | Thread 的工作对话 | 每一步都在增长 | 先卸载大工具结果，再总结较早的消息 |
| 当前状态 | 任务清单、计划模式、`ContextBlock.runtime` 块、已完成的后台任务 | 每次模型请求之前 | `contextSource` 提供的块可以被丢弃，除非标记了 `required()` |
| 参考材料 | 开启长期记忆时的 `MEMORY.md`、`knowledge/`、附加文件、`ContextBlock.reference` 块 | 工作区文件每次调用一次，`contextSource` 的块每次请求之前 | 最先被丢弃：先记忆，再知识，再其他。附加文件是必需项，会保留 |
| 工具 schema | 这次调用注册的工具 | 每次模型请求之前 | 不会被丢弃 |

“每次调用一次”指每次 `call()` 或 `streamEvents()` 一次。一次调用通常包含多次模型请求，每个推理步骤一次，按调用读取的部分在这些请求之间保持不变。所以修改 `AGENTS.md` 要到下一次调用才生效，而 `contextSource` 在下一步就生效。

### 三个容易混在一起的概念

- **模型输入**就是上表描述的内容。它每次请求都重新构建，而且必须放进预算，所以是三者里最短的。
- **Thread 历史**是这段会话里的全部消息，保存在 Thread 执行日志里。它不会发给模型，缩短模型输入也不会缩短它。Agent 可以用 `thread_history` 和 `thread_search` 查看。
- **长期记忆**默认关闭。开启后，从会话里提取的事实写入 `MEMORY.md`，在之后的调用和其他会话里作为参考材料出现。它不是任何一段会话的副本。

### 预算是怎么花掉的

输入上限等于模型窗口减去为回复预留的空间和安全余量。以窗口为 131,072 个 token 的模型为例：

```text
窗口                           131,072
回复预留  min(4,096, 窗口 / 8)          - 4,096
安全余量  窗口 / 50                     - 2,621
输入上限                              = 124,355
```

大小按每 2.5 个字符一个 token 估算，每条消息和每个工具 schema 再加一个固定值。系统消息和工具 schema 最先从上限里扣除。在[教程](/dev/zh/docs/harness/context-tutorial)里，对话还是空的时候它们就占了大约 9,000 个 token。剩下的空间由对话和可选材料共用。

请求放不下时，Harness 按下面的顺序依次处理，一旦放得下就停止：

1. 把超过 80,000 字符的工具结果卸载到文件。
2. 丢弃可选的参考材料：先记忆，再知识，再其他可选块。
3. 总结对话里较早的部分，保留最近的部分。
4. 以 `ContextBudgetExceededException` 让请求失败。必需的内容不会被悄悄丢掉。

即使没有预算压力，对话达到 50 条消息时也会压缩。[教程：看着模型输入变化](/dev/zh/docs/harness/context-tutorial)用一段会话走过第 1 步和第 3 步，并把数字打印出来。

## 一份很大的工具结果最后在哪里

用一个具体的例子，可以把几个经常被混在一起的存放位置分开。假设 Agent 运行了一个诊断工具，拿到一份 300,000 字符的日志。同一段会话进行了很久之后，用户问起这份日志里的某一行，模型回答说它看不到。这份日志并没有被删除。它同时存在于好几个地方，模型的输入只是其中之一。

| 位置 | 这份日志在这里是什么样 | 默认 | 怎样拿到全文 |
| --- | --- | --- | --- |
| **Thread 执行日志**，已提交的历史 | 作为对话一部分的工具调用及其结果。被卸载的结果在历史消息里通常是缩短后的提示，原因见[下文](#卸载发生在哪一步执行日志记下了什么) | 开启 | `threadTranscript()` 和 `thread_history` 返回的是历史消息。要全文，读取卸载文件 |
| **工作对话**，下一次模型输入就从这个列表构建 | 一条带文件路径的提示，加上开头和结尾各 2,000 字符 | 结果超过 80,000 字符时开启 | 这里拿不到，它是缩短后的视图 |
| 之后每一步的**模型输入** | 同样的提示和预览，直到压缩把这一段对话总结掉 | 开启 | 模型对提示里的路径调用 `read_file` |
| 工作区里的**卸载文件** | 完整文本，位于 `large_tool_results/<agent 名称>/<工具调用 id>-<hash>` | 结果超过 80,000 字符时开启 | `read_file`，或在应用代码里通过工作区读取 |
| **压缩摘要** | 摘要模型认为值得保留的内容，通常是一句关于结论的话 | 开启。对话达到 50 条消息或 token 预算时运行 | 无法从摘要还原，需要回到卸载文件 |
| **长期记忆** | 为之后的会话提取的事实，如果有的话 | 关闭 | 开启后通过 `MEMORY.md` 和 `memory_search` 工具 |

模型看到的、用来代替这份日志的提示如下，后面跟着首尾两段预览：

```text
Tool output was too large (300000 chars) and has been saved to `large_tool_results/...`.
To read the full output, use `read_file` with path `large_tool_results/...`.

Preview (first and last 2,000 chars):
```

从这张表可以得出三点。

缩短模型输入不会删除历史。压缩改变的是工作对话，被总结掉的消息仍然留在执行日志里。模型“忘了”某件事时，要问的是它当时看到的是哪一个缩短后的视图。被总结掉的消息，原文在执行日志里；被卸载的工具结果，完整的副本是那个文件。

卸载文件属于工作区，所以遵循文件隔离规则，默认每个用户一个目录。执行日志属于 Thread。同一个用户的另一个会话可以读到这个文件，但它的历史是另一份。

长期记忆不是会话的副本。它默认关闭，开启后保存的是提取出来的事实，作为参考材料提供给以后的会话。它不能帮助模型想起当前会话里的某个细节。

### 卸载发生在哪一步，执行日志记下了什么

“执行日志里有没有全文”之所以容易答错，是因为执行日志为同一个工具结果写了两种记录，它们写入的时间不同。

1. **工具执行完成。** 执行日志写入一条执行记录，带有工具返回的原始结果。这条记录是给恢复用的：进程中断之后，Harness 靠它知道这次调用已经有了结果。
2. **准备下一次模型请求。** 结果超过阈值时，Harness 先把全文写成文件，文件写成功之后，再把工作对话里的那条工具结果消息换成提示和预览。消息的 ID 不变。
3. **记录对话消息。** 同样在准备这次请求时，工作对话里新增的消息被写入执行日志。此时那条消息通常已经是提示和预览。

所以，从“历史消息”这个角度去读，看到的是模型实际看到的内容：

| 读取方式 | 对一条被卸载的工具结果，返回什么 |
| --- | --- |
| 应用代码调用 `agent.threadTranscript(ctx)` | 这条消息，内容是提示和首尾预览 |
| Agent 调用 `thread_history`、`thread_search` | 同上，它们读的是同一份历史消息 |
| 提示里给出的卸载文件 | 全文 |

在[教程](/dev/zh/docs/harness/context-tutorial)的运行里，145,911 字符的日志在 `threadTranscript()` 返回的消息中是 4,331 字符，而工具完成时的那条执行记录有 149,531 字符，包含全文。

哪些可以依赖，哪些不要依赖：

- **可以依赖：** 被卸载的结果有一个完整的文件副本，替换它的提示里写着文件路径；文件写入成功之后才会替换消息；`threadTranscript()` 和 `thread_history` 返回历史消息。
- **不要依赖：** 执行记录里带有原始结果。这是恢复机制当前的实现方式。用 `agent.threadJournal(ctx)` 逐条扫描事件能看到它，但它的格式和是否保留都不作承诺。
- **不要依赖：** 历史消息里一定是提示。消息也可能在卸载之前被记录，例如结果由外部提交的工具，那时记下的是全文。应用需要全文时，按提示里的路径读取文件，不要按历史消息的长度做判断。

后面的章节按处理顺序展开。两个缩短步骤的配置见[把大工具结果留在文件中，按需读取](#把大工具结果留在文件中按需读取)和[保留近期工作，把早期对话整理成摘要](#保留近期工作把早期对话整理成摘要)。

## 从一次推理开始理解上下文

一次 `call` 可能包含多轮模型推理和工具调用。Harness 在**每次请求模型之前**重新准备上下文，而不是在任务开始时拼一次提示词，之后一直沿用。

```mermaid
flowchart TD
    A["开始调用：加载会话状态与工作区材料"] --> B["准备本轮输入：历史、最新业务信息与任务进度"]
    B --> C["控制大小：卸载大结果、选择材料、按需压缩历史"]
    C --> D["校验后请求模型"]
    D --> E{"下一步"}
    E -->|调用工具| F["执行工具，把调用与结果加入历史"]
    F --> B
    E -->|回复用户| G["结束本次调用，保存工作状态"]
```

这里需要区分“保存的状态”和“发给模型的内容”。`AgentState` 保存会话历史、任务、计划模式等工作状态；模型收到的是从这些状态和外部材料中组织出的本轮输入。`RuntimeContext` 则携带用户、会话等调用信息，其中任意一个属性都不会自动变成模型提示。关于状态如何保存和恢复，见[上下文与 AgentState](/dev/zh/docs/building-blocks/context)。

后台通知按收件顺序，以独立的 USER 角色上下文消息进入下一次模型请求。每条消息说明自动来源，并在 metadata 中保留原通知 ID 和来源；收到通知不代表获得用户授权。`@./README.md` 这样的文件引用会在原消息的文字和图片之后追加预览，遇到行数或字符限制时标明截断，供 Agent 继续读取原路径。

模型达到输出上限时，尚未完成的工具调用起始块会得到错误结果，避免以空参数执行；同批已经完整的调用仍可执行。工具参数即使以合法对象开头，后面存在非法 JSON 尾串也会被拒绝。输出上限错误会提示模型拆分大任务或缩短参数，而不是原样重试同一个调用。

下面以修复问题的助手为例。应用启动时配置共享 Builder，每次请求创建一个 Agent；保持稳定的用户、Agent 和会话身份，才能延续同一段对话。`model` 是已经配置好的[模型](/dev/zh/docs/building-blocks/model)。

```java
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;

HarnessAgent.Builder builder = HarnessAgent.builder()
        .name("项目助手")
        .agentId("project-assistant")
        .model(model)
        .workspace(Path.of("/data/project-workspace"));

// 每次请求创建实例，执行结束后关闭。
try (HarnessAgent agent = builder.build()) {
    RuntimeContext ctx = RuntimeContext.builder()
            .userId("alice").sessionId("fix-login-001").build();
    Msg input = Msg.builder().role(MsgRole.USER)
            .textContent("修复登录失败的问题，完成后运行相关测试。").build();
    Msg reply = agent.call(input, ctx).block();
    System.out.println(reply.getTextContent());
}
```

后续示例均在应用启动、第一次 build 之前配置 builder。上下文管理可用于普通直接调用；后台排队、运行中补充要求和暂停恢复使用 [Durable](/dev/zh/docs/durable/index)。

<span id="材料与稳定指令" />

## 开始调用：准备规则与已有材料

修复问题之前，Agent 首先要了解项目约定。稳定的角色和行为规则可以写在 `sysPrompt` 或工作区的 `AGENTS.md` 中，也可以通过 `instruction` 添加可信的业务指令：

```java
builder.instruction("test-policy", "修改代码后运行相关测试；无法运行时说明原因。");
```

<Note>
`instruction` 从 AgentScope Java 2.1 起提供，已发布的 2.0.x 版本没有该方法；在 2.0.x 中请保留原有系统提示，并将同样的规则并入 `sysPrompt`：

```java
builder.sysPrompt("修改代码后运行相关测试；无法运行时说明原因。");
```
</Note>

这些规则进入 System。Harness 还会加入内置工作原则、环境信息，以及当前模式的行为规则。工作区中的 `MEMORY.md`、知识材料和额外上下文文件则作为**参考资料**提供，不会因为来自文件就成为 System 指令。

工作区材料在一次 Agent 调用开始时加载。因此，执行期间修改 `AGENTS.md` 或 `MEMORY.md`，不会自动改变本次调用已经加载的材料；下一次调用才会重新读取。若某项业务数据需要在工具执行后立即刷新，应使用下一节的动态来源。

Harness 将当前日期（`session_state`）和子代理能力/状态目录合入首条 System 消息。工作区中间件将内部会话 ID 留在 `RuntimeContext` 中，不写入 `session_state`。同一天、配置相同的会话可以复用相同的提示词前缀，各自的对话历史仍然隔离。

稳定指令保留在第一个文本块，易变框架状态放在第二个文本块，`MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS = 1` 将第一个块标记为稳定前缀。易变状态更新时，稳定指令仍可参与自动前缀缓存和 Anthropic 显式系统断点缓存（`AnthropicBaseFormatter`）。第二个块的变化也会影响其后所有消息的前缀复用。普通 `ContextBlock.runtime(...)` 数据、参考材料、团队通知和子代理结果继续沿用原有数据通道。输入预算不足时，Harness 可以省略日期。重新编译时会替换旧日期，不向对话历史追加日期。

当会话跨越多个自然日（或在新的一天恢复历史会话）时，Harness 会在请求副本上为历史压缩摘要、每个自然日分组的首条真实用户消息以及跨日工具恢复消息前置不可变的 `<CONVERSATION_DATE>` 日期锚点，不改写持久化历史也不增加额外消息。同日会话保持零改动；单次调用开始时会冻结当轮解析日期，避免跨午夜工具循环破坏前缀缓存；输入预算紧张时日期锚点会在报错前优雅省略。历史压缩摘要也会保留所覆盖消息的时间戳与日期范围。

<span id="模型会看到什么" />
<span id="请求内容示例" />

## 每轮推理：让模型看到当前需要的信息

假设 Agent 已经读过代码，并得到一次失败的测试结果。下一轮请求模型时，Harness 会按照下面的顺序组织输入：

| 顺序 | 内容 | 修复问题时的例子 |
| --- | --- | --- |
| System | 合并后的指令、项目规则、当前日期和子代理能力/状态目录 | 项目编码约定、当前日期、可用子代理 |
| 技能目录 | Harness 生成的临时 User 消息 `<available_skills>` | 本轮可见的技能 |
| 工作区知识 | `knowledge/KNOWLEDGE.md` 与排序后的 `knowledge/` 文件清单 | 领域规范、参考资料索引 |
| 对话历史 | 用户输入、Assistant 消息、工具调用与结果；必要时包含历史摘要 | 用户报告的问题、已读代码、刚才的测试结果 |
| 任务与计划 | 任务和计划状态投影，渲染在对话之后 | 当前待办、计划模式 |
| 当前状态 | `ContextBlock.runtime`，渲染在对话之后 | 最新构建状态 |
| 其他参考材料 | 工作区 `MEMORY.md`、额外上下文文件与动态参考资料 | 项目背景、相关文档片段 |

如果按此顺序排列会让请求以 Assistant 消息结尾，Harness 会把工作区知识（若无工作区知识，则把技能目录）放到对话历史之后，让请求以 User 消息结尾。工具 Schema 随请求单独提供，也占用上下文预算。模型能否选择某个工具，取决于这一轮暴露的工具集合；工具能否真正执行，还由权限系统检查。

稳定的 System 来源合并为一个文本块，来源之间用一个空行分隔；同时存在易变框架状态（当前日期或子代理状态）时，它们放在随后的第二个文本块，使显式系统缓存断点仍停留在稳定前缀上。来源内部的原文保留；重新准备请求时会替换框架材料，不会重复叠加旧内容。

任务与计划状态分别以 `TASK_STATE`、`RUNTIME_STATE` 等标记展示，技能目录、工作区知识、业务材料和其他参考资料放在 `HARNESS_CONTEXT` 中，跨日会话的日期边界以 `CONVERSATION_DATE` 标明。这些内容只在本轮请求中呈现，不写入持久化对话历史；工作区知识仍属于可选参考材料，受预算淘汰策略约束。应用通过 API 提供内容即可，不需要自行拼接这些标记。

来自框架不等于只在当前请求有效。已持久化的子 Agent 任务通知和空回答提醒仍保留在原来的对话位置，并参与历史压缩；请求级状态投影不会写入工作历史。溢出恢复从最新历史重建，不会把已进入摘要的旧通知重新带回来。

已持久化通知按消息 ID 识别，复制或反序列化不会改变其生命周期。请求内改写的内容或元数据不会因此持久化：只有模型视图仍与 canonical 对话一致时，压缩结果才会替换工作历史。

Harness 在放置自动缓存断点时会跳过对话末尾的请求级投影，包括为避免以 Assistant 消息结尾而移到末尾的技能目录。若调用方未指定缓存指令，Harness 会在请求副本上设置 `MessageMetadataKeys.CACHE_CONTROL = false`。启用 `GenerateOptions.cacheControl(true)` 时，Anthropic、DashScope 和 OpenAI 兼容 formatter 会向前寻找最近一条可缓存的消息。多 Agent formatter 会保留可缓存对话前缀与尾部投影之间的边界，包括调用方手动指定消息断点的情况。

这也给出了控制模型可见内容的几个入口：稳定规则放进指令，最新业务事实由动态来源读取，长篇资料按相关性选择片段，工具则通过工具配置和权限控制。**来源读取时仍应按用户和会话校验访问权限。** 将内容标为“参考资料”、设置优先级或关闭某项状态展示，都不会清除已经写入历史的内容，也不能替代权限检查。

<span id="接入动态业务信息" />

### 接入会变化的业务信息

例如，修复助手需要在每次推理时了解当前构建状态。可以注册一个 `contextSource`；下面先用固定值演示返回结构，实际应用中将它替换为按当前用户和会话查询业务服务的逻辑：

```java
import io.agentscope.harness.agent.context.ContextBlock;
import java.util.List;
import reactor.core.publisher.Mono;

builder.contextSource("build-status", request -> Mono.just(List.of(
        ContextBlock.runtime("latest", "当前构建：测试失败，登录模块有 2 项失败。")
)));
```

注册和 `build()` 不会执行查询。Harness 在每次推理请求准备时调用来源，因此工具完成工作后，下一轮可以读到更新的数据。来源收到的 `ContextRequest` 包含 `agentId`、`userId`、`sessionId`、模型调用 `callId` 和用途 `purpose`，可以据此选择数据，但业务服务仍需自行鉴权。

使用 `ContextBlock.runtime` 提供当前事实，例如审批状态或剩余额度；使用 `ContextBlock.reference` 提供文档、检索片段等参考材料。动态来源不能创建 System 指令。需要稳定业务规则时，使用前面的 `instruction`。

对于参考资料，可以附上版本并设置取舍优先级：

```java
builder.contextSource("project-guide", request -> Mono.just(List.of(
        ContextBlock.reference("login", "登录接口约定：会话过期后返回 401。")
                .withRevision("guide-v3")
                .withPriority(20)
)));
```

预算不足时，同一类可选材料中较低优先级的内容先被省略。如果某块材料缺失就不能正确工作，可以调用 `.required()`，要求构建时保留它；但过大的必需材料仍可能导致整个请求超出预算。优先传入精简、相关的内容，不要将整份业务数据库标为必需上下文。

<span id="超时与失败" />

### 来源失败时如何处理

如果构建状态是作出决定的必要依据，查询失败就应停止准备请求。动态来源默认采用这一行为，超时为 5 秒。对于可有可无的推荐材料，可以允许失败时跳过：

```java
import io.agentscope.harness.agent.context.SourceFailurePolicy;
import java.time.Duration;

builder.contextSource("related-notes", request -> Mono.just(List.of(
        ContextBlock.reference("note", "历史排查记录：优先检查会话过期处理。")
)), options -> options
        .timeout(Duration.ofSeconds(2))
        .onFailure(SourceFailurePolicy.OMIT));
```

`OMIT` 会省略这次失败的来源，不会悄悄沿用上次读取的旧值；它也不能用于包含 `required` 块的来源。重复 ID、非法块等结构错误仍会报错。

来源应只读，并能安全地重复调用。一次执行可能准备多个模型请求，回退或重新准备请求时也可能再次读取；不要在这里扣费、更新订单或执行其他业务动作。共享 Builder 中的来源回调和它依赖的客户端，也应支持并发访问。

<Accordion title="动态来源的返回约定">

`ContextSource.load(ContextRequest)` 返回 `Mono<List<ContextBlock>>`。没有相关内容时返回空列表；`Mono.empty()` 不等同于“没有材料”，会作为来源加载失败处理。

来源名必须唯一，同一来源中的块 ID 也必须唯一。未指定 `revision` 时使用内容哈希，便于诊断同一块资料是否发生变化。多个来源按注册顺序加载；取消后的外部查询能否及时结束，取决于业务客户端的取消支持。

</Accordion>

### 有界材料视图

小规模 Skills 目录保留完整表示。较大的默认 Skills 目录使用精简索引（目标为 12,000 字符），缩短描述，将 files-root 详情延后到 `load_skill_through_path` 返回。通过 `load_skill_through_path(query="", offset=...)` 继续读取目录，或用 `query` 搜索名称、ID 和描述。发现与加载使用同一调用的目录及权限过滤。精简索引保留代码执行约定（含自定义说明）；当前调用的 Skills 加载工具被隐藏或替换为外部工具时，保留完整目录。显式 `exposeAllMetadata=true` 仍保留完整元数据表示。

默认内容哈希版本保留在 manifest 和程序状态中，不再渲染到模型正文标签；显式语义版本仍可见。消息角色和顺序保持原有行为。

正常压缩和超窗恢复都只有在启用长期记忆后才执行压缩前记忆提取；`flushBeforeCompact=false` 可关闭该提取，不影响对话摘要。`disableMemoryTools()` 独立控制工具可见性，即使长期记忆关闭，general-purpose 和声明式子代理也继承此开关。

<span id="可选任务信息" />

## 工具执行之后：持续跟进长程任务

修复登录问题可能经历“定位原因、调整实现、补充测试、验证结果”多个步骤。仅靠很早以前的一条用户消息或一段计划，模型容易忘记哪些已经完成。可以开启任务列表，让 Agent 用 `todo_write` 更新工作进度：

```java
builder.enableTaskList();
```

对于模型容易在多批长任务中途只播报进度而漏调工具的场景，可按需通过 `builder.maxIncompleteTaskContinuations(1)` 开启有界未完成任务续跑（默认 `0` 关闭，自动构建的子 Agent 不继承）；在需要带着未完成待办主动收尾的自定义中间件或工具中，可调用 `ReActAgent.suppressIncompleteTaskContinuation(ctx)` 关闭本轮剩余续跑提醒。

Todo 保存在结构化任务状态中。`todo_write` 更新状态后返回不可变的短回执，回执中记录版本号和本次接受的参数摘要，历史中的回执原样保留，便于复用请求前缀。版本号是最新的、且最新调用的参数仍能与回执中的摘要对上时，Harness 会直接使用它们。如果调用缺失或参数与摘要对不上、回执缺失或丢失了跟踪用的 metadata、回执过期，Harness 会从当前状态重新生成 `<TASK_STATE>`。只替换回执文本（例如卸载大结果时）不会触发重建。即使对话被压缩，模型也能看到当前进度。

如果工作需要先确定方案再执行，可以结合 [Plan Mode](/dev/zh/docs/harness/plan-mode)：计划文件保存较完整的方案，Todo 跟踪正在做的步骤，当前模式和计划文件路径帮助模型知道接下来应如何行动。框架不会自动把 `PLAN.md` 中的段落同步成 Todo，二者需要由 Agent 的工具操作或应用明确维护。

业务对完成标准有更严格要求时，还可以展示任务目标、已确认要求和验证结果：

```java
import io.agentscope.harness.agent.context.TaskContextOptions;

builder.taskContext(TaskContextOptions.builder()
        .includeRequirements()
        .includeVerificationResults()
        .build());
```

这两个开关默认关闭，彼此独立；开启任意一个后也会展示已设置的任务范围和目标。它们决定模型能看到什么，并不会自动从用户消息中提取要求或自动执行验证。应用通过 `TaskContextState.beginTask` 设置目标，可信业务逻辑确认或拒绝要求，并显式调用 `VerificationService` 记录检查结果。需要模型提出候选要求时，可以额外使用 `allowRequirementProposals()`；提出候选不等于批准。

例如，“补充登录测试”这一条 Todo 已完成，只能说明该工作项被标记完成；测试是否通过，应看实际验证结果。代码之后再次变化，旧的验证结论也可能不再适用，需要应用更新被验证对象的版本并重新检查。不要仅根据 Todo 全部完成就判定整个业务任务成功。

## 请求变长时：先减少负担，再压缩历史

随着代码片段和测试输出不断累积，上下文大小也会增长。Harness 默认启用大工具结果卸载与对话压缩，并在最终模型请求中一起计算消息、工具 Schema 等内容的预算。通常不需要先写配置，遇到明确的成本、窗口或保留需求时再调整。

<span id="harnessagent-内置的几种策略" />
<span id="2-大工具结果卸载-toolresultevictionmiddleware" />

### 把大工具结果留在文件中，按需读取

一次测试可能输出很长的日志。准备下一轮模型请求时，Harness 会把超大的工具结果写入 Workspace Filesystem，在上下文中保留首尾预览和文件位置，模型需要细节时再通过 `read_file` 分段读取。这个文件可以位于本地或分布式后端，取决于 [Filesystem 配置](/dev/zh/docs/harness/filesystem)。

转存只处理文字。图片、音频等非文本块仍按原顺序保留，留下的文字也保持在对应媒体的原来一侧。同一结果的所有文本块共用首尾预览额度，文件中保存完整文字；写入失败时保留原结果。

默认阈值为 80,000 字符，预览保留首尾各 2,000 字符，文件位于工作区逻辑路径 `large_tool_results/` 下。需要更小的预览时，可以调整：

```java
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;

builder.toolResultEviction(ToolResultEvictionConfig.builder()
        .maxResultChars(40000)
        .previewChars(1000)
        .build());
```

排除跟随工具自身的注册声明：内置的 `read_file`、`write_file`、`edit_file`、`memory_search` 和 `memory_get` 在注册处声明 `@Tool(evictable = false)`——它们的结果小或自带分页——因此与这些工具同名的自定义工具若未做同样声明，仍会被卸载。`execute`、`thread_search` 等工具仍可卸载；`excludedToolNames(...)` 可按名称追加豁免。读取工具本身应合理分页，避免一次读回全部内容又占满窗口。

<span id="配置预算与观测" />

### 为必要信息和模型输出留出空间

处理大结果后，Harness 会检查整体预算。空间不足时，先省略可选的记忆和知识材料，再省略其他可选材料；保留 System 与标为 `required` 的块，并为任务状态和工具 Schema 等内容计入开销。剩下的空间才是对话历史可以使用的预算。

`ContextPolicy` 中配置的估算器也用于压缩触发、按 token 保留近期消息和轻量裁剪。每份候选按消息逐条估算，只带入模型和调用选项，因此工具 schema 等固定材料只计一次，不再随每份候选重复计费；固定成本只从可用输入空间中扣除一次。因此，图片会按最终检查使用的同一规则参与压缩判断，自定义估算器也会贯穿这些步骤。这些数值仍是估算，不是供应商返回的实际用量。

工具输出的保护额度和裁剪阈值只计算该结果自身的成本，排除无关的任务投影和固定请求开销。减少消息可能需要重新投影任务状态，因此保留的每个候选后缀都会在投影后检查。

默认预算根据模型报告的窗口大小，为输出和安全余量预留空间；模型没有报告窗口时，输入预算回退到 64,000 token。若请求仍然溢出，框架会从供应商报错中解析真实窗口并记住它，后续请求改用该值，不再使用回退值。估算不是供应商的精确计数，尤其是包含图片等内容时，应给实际请求留有余量。若希望主动限制输入成本，可以配置：

```java
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.ContextTokenEstimator;

builder.contextPolicy(new ContextPolicy(
        24000,  // 最大输入预算
        4096,   // 为模型输出预留
        1024,   // 安全余量
        ContextTokenEstimator.approximate(),
        manifest -> System.out.println("本轮估算 token：" + manifest.estimatedInputTokens())));
```

最终输入上限还会受到模型窗口与输出设置约束。`maxContextTokens` 是工作区材料的加载预算，不是整个模型请求的总上限，不要用它替代 `contextPolicy`。

<span id="1-对话摘要压缩-compactionmiddleware" />

### 保留近期工作，把早期对话整理成摘要

默认情况下，水位以下的压缩流程保留历史工具参数和结果，避免这两类历史改写导致前缀缓存失效。估算输入达到模型窗口或配置的输入上限的 80% 时，Harness 尝试摘要较早的历史，保留近期消息，并保持工具调用与结果配对。即使连续的工具步骤占满了近期保留窗口，内置摘要策略仍会原样保留最新一条真实用户输入，排在保留的工具步骤之前。

默认摘要包含会话目标、用户偏好与纠正、全部真实用户消息、重要结论、文件或其他产物、命令与错误、待办任务、当前工作与可选的下一步；仍然生效的约束（包括安全相关规则）按用户原话保留，历史压缩生成的旧摘要与框架注入的消息不会被视为用户消息。对于修复任务，模型可以据此知道之前定位了什么、修改过哪些文件、还需要验证什么，而不必每轮重新阅读完整的早期日志。摘要之后的近期消息按原文保留，摘要消息会说明切分点之后的近期消息比摘要本身更新（若原样顺延了最新一条用户输入，也会说明它已被纳入摘要）。

默认关闭条数触发（`triggerMessages = 0`），动态水位使用 `triggerRatio = 0.80`。尾部按同一预算基数的 10% 保留，最多为可用对话预算的一半，可显式设置 `keepTokensMin` 和 `keepTokensMax`。对 1M 等超大窗口，可用 `builder.contextPolicy(ContextPolicy.fromMap(Map.of("maxInputTokens", 128_000)))` 给整份推理请求设估算 token 硬上限。正数 `triggerTokens` 控制开始压缩的历史 token 阈值。下例按消息条数触发并保留近期内容。

```java
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;

builder.compaction(CompactionConfig.builder()
        .triggerMessages(30)
        .keepTokens(0)       // 使用消息条数决定保留范围
        .keepMessages(10)
        .build());
```

在图片较多的会话中，可通过 `CompactionConfig.builder().maxImages(4)` 设置上限。请求准备时，Harness 会在消息和工具结果中保留最近的四张内联图片；更早的 Base64 图片保存到当前隔离工作区的 `large_tool_results/context-images/` 下，并用带文件路径的文字替换。不会主动读取 URL 或提供商文件 ID 指向的图片；超出上限的此类图片，或未配置文件系统时的图片，会替换为不带路径的提示。如果任一图片解码或上传失败，本轮不会替换任何图片。若达到压缩阈值，仍会对原始消息执行常规压缩。默认值 `maxImages(0)` 不限制图片数量。

如需让一条合成消息不进入内置压缩摘要和压缩前记忆提取的模型输入，请在消息元数据中将 `Msg.METADATA_SYNTHETIC` 和 `ConversationCompactor.EXCLUDE_FROM_MODEL_INPUT_METADATA_KEY` 都设为布尔值 `true`。常规压缩和超窗恢复都遵守此标记。消息仍在工作历史中时，可继续用于正常推理；此标记不会删除旧摘要里已复述的文字。

`keepMessages` 仅在 `keepTokens(0)` 时生效。压缩还会维护工具调用与结果的配对，保留范围不能把一次工具交互随意切开。摘要默认使用 Agent 主模型，也可以通过 `CompactionConfig.builder().model(summaryModel)` 指定辅助模型；自定义 `summaryPrompt` 时需保留 `{messages}` 占位符。

摘要只有完整且确实更小时才会替换对话。任一批次达到供应商输出上限、明确报告 `incomplete` 或 `content_filter`、返回工具调用或没有文字时，Harness 会拒绝该批摘要并停止后续批次。未报告终止原因的输出不会因此被判为失败。完整候选——摘要包装、合并后的既有摘要与保留的尾部——使用与最终请求检查相同的已配置估算器计量，只有确实更小的候选才会替换当前对话。无论保留设置多么激进，最新一条消息始终原样保留，最终请求不会只剩摘要。如果摘要输入超过摘要模型的本地预算，Harness 在同一模型上分批摘要，并让上一批的摘要随下一批输入传递。摘要被拒绝或分批后仍无法满足本地预算时，Harness 可保留已有摘要和近期尾部，并附上 `thread_history` 回查提示。若待移除的旧消息暂不可读，Harness 会提交当前工作历史的检查点并再次核验。只有通过同一入口能查回所有待移除消息的原文时才会截断。如果 ID 相同但内容不同，Harness 仅保留已完成的轻量处理。供应商报告上下文溢出时沿用现有模型错误处理。

<span id="4-预压缩参数截断-可选" />

<Accordion title="进一步减少旧工具参数和结果的开销">

累计工具结果裁剪（`CompactionConfig.PruneConfig`）默认关闭（`null`），以避免在缓存热期改写历史前缀；若部署在无前缀缓存的推理后端上，可通过 `.prune(CompactionConfig.PruneConfig.defaults())` 或自定义 `PruneConfig` 显式开启。开启后的默认配置会保护最近约 40,000 token 的工具输出；更早的可裁剪内容累计达到约 20,000 token 时，将旧结果缩为预览。裁剪豁免跟随工具注册处的声明：声明 `@Tool(prunable = false)` 的工具结果不参与裁剪（内置的 `read_file`、`memory_search`、`memory_get` 和 `thread_search` 已声明），`PruneConfig` 的 `excludedTools(...)` 可按名称追加豁免。一条消息包含多个工具结果时，每个结果独立计入这些预算。这与单个大结果写入文件是两种处理：裁剪不会为每条旧结果额外生成可回读文件，需要完整事实时应查询 Thread 日志。

这种裁剪同样只缩短文字，非文本块与保留的文字仍按原顺序排列。同一结果的所有文本块共用一份首尾文字额度，调用 ID、工具名、元数据、状态和执行信息均保留。留下的媒体仍计入最终请求预算。

对于 `write_file` 等参数很长的工具，还可以在摘要前开启参数截断：

```java
import io.agentscope.harness.agent.memory.compaction.CompactionConfig.TruncateArgsConfig;

builder.compaction(CompactionConfig.builder()
        .truncateArgs(TruncateArgsConfig.builder()
                .maxArgLength(2000)
                .build())
        .build());
```

它只处理保留范围之外的旧消息，不改变已经执行的工具参数。`maxArgLength` 是触发替换的长度阈值；超过阈值的字符串会替换为带机器哨兵前缀的占位文本（`<<AGENTSCOPE_HISTORY_ARG_OMITTED original_chars=...>> (...)`），不再保留前 20 个原始字符，并写入 `agentscope.tool_args_truncated` 元数据防止重复改写。内置的 `write_file`、`edit_file`（`new_string`）与 `execute` 会在执行前拦截被模型复述回填的占位符参数。此项默认关闭，开启前应确认应用不依赖模型逐字回看这些旧参数。

参数截断会保留消息 ID、时间戳、元数据和用量，以及工具调用的元数据和执行状态。格式化请求时，会根据截断后的输入重新生成原始参数 JSON。供应商 server tool 调用保持不变，因为其供应商持有的回放元数据可能是权威数据。

</Accordion>

### 在子任务结束时请求压缩

在 `CompactionConfig.builder()` 调用链中加入 `.enableCompactContext(0.2)`，允许模型提前请求摘要。只有显式开启且未禁用压缩时，Harness 才注册 `compact_context`。缓冲比例必须大于 0 且小于 1。仅 token 阈值提前生效。默认关闭按消息条数触发的自动压缩。如果配置了 `.triggerMessages(50)`，即使设置了缓冲比例，也仍需达到 50 条才能按条数触发。

Java 按有效对话 token 阈值的比例降低门槛。例如窗口为 100,000 token、有效阈值为 80,000 时，缓冲比例 0.2 将阈值降至 64,000（80,000 × 0.8）。Python 从触发比例中减去缓冲比例，同例得到 60,000（(0.8 − 0.2) × 100,000）。Java 中正数 `triggerTokens` 受可用对话预算限制，默认值为 0。此时 Harness 先取模型窗口与已配置输入上限中的较小值，乘以 `triggerRatio`（默认 0.80），扣除固定输入开销，并将结果限制在可用对话预算内，再应用缓冲比例。模型未声明窗口且尚未从溢出中获知窗口时，Harness 以 64,000 token 为备用输入预算，再扣除固定输入开销。

例如，`not_long_enough estimated_tokens=11400 threshold_tokens=64000` 显示轻量裁剪后的对话 token 估算值和缓冲后的阈值。达到阈值后仍需安全截断点。调查尚未结束或仍需精确引用早期细节时，建议保留完整上下文。

工具立即返回 `pending: compact_context`。同批工具完成后，Harness 在准备下一次模型请求时合并处理本批压缩请求。原始日志保留待处理回执。通过校验的请求和活跃历史会显示最终结果。压缩成功时返回 `compressed` 和压缩前后的消息数，未达到阈值或没有安全截断点时返回 `not_long_enough`，摘要生成或校验失败时返回 `failed`。提前请求摘要失败不会单独触发历史截断。如果同时达到自动压缩阈值，仍可在验证 `thread_history` 可读后回退到截断流程。如果后续没有准备模型请求，待处理回执不能视为压缩成功。

工具结果之后的 Inbox 后台通知会与工具批次一起保留。若中间件只改动了模型请求，或达到迭代上限后追加了总结指令，主动压缩会返回 `failed`，这些临时改动不会写入活跃历史。自动压缩仍可缩减模型输入。

<span id="3-上下文溢出兜底" />

### 超出窗口时如何继续

发送前，Harness 会检查最终预算以及工具调用与结果的配对。检查通过、准备期间状态也没有发生冲突，才会采用压缩后的工作历史并发出请求。如果 System、必需材料或其他内容仍然放不下，会抛出 `ContextBudgetExceededException`，此时需要缩小材料、工具定义或调整预算。

估算通过后，供应商仍可能报告上下文溢出。启用压缩时，Harness 会尝试强制压缩，并在**同一次执行中重试当前推理一次**。原生 Thread 日志和旧版 StateStore 下的 `call()`、`streamEvents()` 都使用这一恢复路径。重试保留请求的输出约束，并使用已执行工具的结果继续推理。如果压缩已禁用、无法缩减上下文，或重试仍失败，错误会返回给调用方。

会话摘要优先使用通过 `CompactionConfig.model(...)` 配置的专用模型。未配置时，使用本次调用的有效模型，包括 `RuntimeContext` 中覆盖的模型。没有覆盖时，使用 Agent 配置的模型。普通压缩和溢出恢复遵循相同规则，适用于原生 Thread 日志和旧版 StateStore。

<span id="什么时候刷新" />

## 继续任务：哪些信息会重新读取

完成一次工具执行后，新的调用与结果进入对话历史，下一轮重新走上面的准备过程。

`ON_ACTING` 中间件请求普通停止时，已经完成的工具结果会先写入对话历史，再结束调用。停止不会撤销已执行的操作，也不需要重跑该操作来找回结果。`GenerateReason.PERMISSION_ASKING` 则维持操作挂起，批准前不会执行，应通过权限确认流程继续。无论使用 `call()` 还是 `streamEvents()`，都应结合类型化的 `GenerateReason` 和工具执行状态解释结果。`returnDirect` 工具可以不经过下一轮推理直接返回成功结果，但不会把失败、未执行或待批准的操作转为成功。

达到 `GenerateReason.MAX_ITERATIONS` 时，结束回复只是事实收尾，不会执行剩余计划，也不宣告业务成功。回复应区分已执行、未执行、待确认和未完成的工作。例如，“文件已修改；测试未运行；部署待批准”说明了下一步，但不声称改动已验证。继续未完成工作前，应检查已记录结果，并取得所需批准。

不同内容的更新时间取决于它的来源：

| 内容 | 何时更新 |
| --- | --- |
| `AGENTS.md`、`MEMORY.md` 和工作区知识材料 | 下一次 Agent 调用开始时重新加载 |
| `contextSource` 业务来源 | 每次准备推理请求时重新读取 |
| Todo、要求、验证和计划模式 | 工具或应用先更新状态，下一轮准备时读取当前快照 |
| 工具调用与结果 | 执行后加入历史，供下一轮推理使用 |

模型回退或重试如果重新经过请求准备，也会重新读取动态来源；不能把这一点等同于所有底层网络重试都会重新加载。摘要和长期记忆提取使用辅助模型请求，不会递归加载这套动态业务来源或重复展示任务状态。达到迭代上限后的总结兜底走同一套请求准备，同样会卸载大工具结果、超预算时压缩历史，而不是在恰恰触发它的长会话上直接失败。

<span id="压缩与-memory-的联动" />
<span id="压缩不会触碰的内容" />
<span id="用-agent-自己查历史会话" />

### 摘要、长期记忆和完整历史各用在什么地方

压缩后的工作历史用于“接着做”。Todo、计划模式和权限等结构化状态独立保存，不会被当作普通对话一起摘要掉；子 Agent 的任务记录也独立保存，但已经进入对话的子 Agent 工具结果仍会参与上下文处理。

长期记忆用于“以后还值得记住”。默认摘要前会尝试从待压缩部分提取长期事实到 Memory，供后续会话使用。摘要和记忆提取都可能遗漏细节，不能代替完整记录，具体配置见[记忆](/dev/zh/docs/harness/memory)。

完整执行历史用于“回看当时发生了什么”。默认原生 Thread 日志保存消息与执行事实，压缩只改变模型继续工作的上下文，不会删除这些已提交记录。需要精确回看一段输出时，Agent 可以在工具已启用且权限允许的情况下使用 `thread_history`、`thread_search`，也可以通过 `thread_list` 查找历史会话。应用展示历史、恢复页面或从 checkpoint 继续时，应使用[会话日志 API](/dev/zh/docs/harness/session-log)，而不是把摘要当成完整聊天记录。

<span id="当前边界与排查" />

## 检查模型实际拿到了什么

当模型似乎没看到某条信息时，可以用 `ContextManifest` 检查这次请求准备了哪些材料、用了多少预算，以及哪些内容被省略。它是 Harness 自动生成的**上下文构建清单**，不包含提示词正文，也不需要业务代码自行创建。

一次 `agent.call()` 可能经历多轮推理和工具执行；每次准备模型请求都会产生各自的 Manifest。因此，要检查的是出现问题的那一轮，而不是只看整个任务的最后一条记录。`validation = passed` 表示上下文准备通过，并不表示模型请求已成功，或模型一定采用了其中的信息。

### 在应用中获取清单

最直接的方式是在构建 Agent 前，为 `ContextPolicy` 配置观察回调。下面沿用前文的预算，打印每轮结果、保留的材料以及处理记录；用该 `builder.build()` 创建 Agent 后，正常调用 `call` 或消费 `streamEvents` 即会触发回调。

```java
import io.agentscope.harness.agent.context.ContextManifest;
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.ContextTokenEstimator;

builder.contextPolicy(new ContextPolicy(
        24000, 4096, 1024,
        ContextTokenEstimator.approximate(),
        (ContextManifest manifest) -> {
            System.out.printf("call=%s purpose=%s validation=%s tokens=%d/%d%n",
                    manifest.callId(), manifest.purpose(), manifest.validation(),
                    manifest.estimatedInputTokens(), manifest.inputLimit());
            manifest.items().forEach(item -> System.out.printf(
                    "  source=%s revision=%s placement=%s%n",
                    item.sourceId(), item.revision(), item.placement()));
            manifest.transforms().forEach(change -> System.out.println("  " + change));
        }));
```

`contextPolicy(...)` 会替换整份配置；已有自定义预算时，请保留原来的数值和估算器，只替换回调。共享 Builder 时回调也会被复用，应保证线程安全、尽快返回；生产环境可将这些元数据交给应用的观测系统，不要在回调中执行耗时操作。

### 从清单定位问题

先看 `validation()` 和预算，再按 `sourceId()` 找具体材料，通常就能区分“没有加载”和“加载后被省略”。

| 读取什么 | 如何理解 |
| --- | --- |
| `callId()`、`purpose()`、`model()` | 标识这次模型请求准备及其用途、模型。`callId` 不是 `sessionId`、`turnId` 或 `runId` |
| `estimatedInputTokens()`、`inputLimit()` | 整个请求的估算输入量与最终可用输入上限；不是供应商账单中的实际 token 用量。`countingMethod()` 和 `exact()` 说明计数方式及是否精确 |
| `items()` | 本轮保留的消息、工具 Schema 和材料元数据。材料可通过 `sourceId`、`revision`、`contentHash` 核对来源与版本，通过 `placement` 查看放置位置；消息和工具条目的版本、位置可能为空 |
| `transforms()` | 准备期间做过的处理，例如 `tool_result_offload`（大结果卸载）、`history_compaction`（历史压缩处理），以及材料省略或来源失败记录 |
| `validation()` | `passed` 为准备通过；`budget_exceeded` 为超出预算；`invalid_tool_pairs` 为工具调用与结果配对异常；`state_conflict` / `history_conflict` 为准备期间状态或历史发生冲突；`build_failed` 为其他构建失败 |

例如，前文注册的 `project-guide` 来源返回了 `login` 块，它在清单中的 ID 是 `source/project-guide/login`。如果在 `items()` 中找到它，版本是 `guide-v3`，且校验通过，说明这份约定已经纳入本轮准备好的请求；若回答仍不符合约定，应进一步检查内容和指令是否清晰。

如果没有找到它，就看 `transforms()`：出现 `omitted_for_budget:source/project-guide/login`，说明材料因预算不足被省略，可以缩短材料或调整预算、优先级；出现 `source_unavailable:source/project-guide/:...`，说明配置为 `OMIT` 的来源读取失败，应检查数据源或超时。两种记录都没有时，再检查来源是否返回空列表、是否到了刷新时机，以及本轮请求是否会加载该来源。

构建过早失败时，清单可能没有条目，token 数和上限为 `-1`、计数方式为 `unavailable`，表示尚未获得统计结果。这时应结合调用抛出的异常排查，不能据此认定所有材料都被预算策略省略了。

### 在事件流和会话日志中查看

如果应用已经消费 `streamEvents`，也可以直接在现有流中处理 `context_build` 自定义事件，无需额外发起一次 Agent 调用。下面展示一次完整的订阅；业务中的文本、工具等事件仍按原来的方式处理。

```java
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.context.ContextManifest;

RuntimeContext ctx = RuntimeContext.builder()
        .userId("alice").sessionId("fix-login-001").build();

try (HarnessAgent agent = builder.build()) {
    agent.streamEvents(new UserMessage("继续排查登录问题"), ctx)
            .doOnNext(event -> {
                if (event instanceof CustomEvent custom
                        && "context_build".equals(custom.getName())
                        && custom.getValue().get("context_manifest")
                                instanceof ContextManifest manifest) {
                    System.out.printf("session=%s call=%s validation=%s%n",
                            ctx.getSessionId(), manifest.callId(), manifest.validation());
                }
            })
            .blockLast();
}
```

`context_build` 在上下文准备成功或失败时都会发出，先于实际模型请求。上面的类型判断适用于 SDK 进程内的实时事件；事件经过 JSON 存储或传输后，应按 JSON 对象读取 `context_manifest`。

默认原生 Thread 日志 会把它保存为 `context/build`。通过 `SessionEvent.data()` 解码记录载荷后，清单位于其中的 `event.value.context_manifest`。需要事后排查某个会话时，通过 `agent.threadJournal(ctx)` 读取记录，并结合日志中的会话、turn 和 run 信息定位，具体见[会话操作、事件与恢复](/dev/zh/docs/harness/session-log)。Manifest 只保存元数据，不能用来重放完整提示词或恢复会话；来源 ID 也可能包含文件名，导出诊断记录时应按业务需要控制访问范围。

如果可选材料的默认取舍顺序不适合业务，可以进一步配置 `contextSelectionPolicy`；它只决定可省略材料的顺序，不能移除 System 或 `required` 内容。通常先精简来源返回值、减少无关工具 Schema，再调整这类策略，会更容易理解和维护。

<span id="压缩生命周期事件" />

### 显示压缩进度

会话摘要本身就是一次模型调用，耗时可能不亚于一次推理。`context_build` 要等它结束才会发出，只依赖该事件的界面无法区分"正在长压缩"和"Agent 卡住"。因此每次压缩都会在同一个 `streamEvents` 流中、在触发压缩的那一轮回复之前，通过两个自定义事件告知进度：

- `context_compaction_started`：触发阈值满足后立即发出，早于记忆抽取和摘要调用。字段：`compactionId`、`beforeMsgCount`、`beforeTokenCount`。
- `context_compaction_finished`：压缩结束时发出。额外包含 `status`：`completed`、`failed`（摘要模型报错）或 `cancelled`（调用被取消）。压缩成功时还会带上 `afterMsgCount` 和 `afterTokenCount`。

```java
agent.streamEvents(request, ctx)
        .doOnNext(event -> {
            if (event instanceof CustomEvent custom) {
                switch (custom.getName()) {
                    case "context_compaction_started" ->
                            view.showStatus("正在压缩上下文…");
                    case "context_compaction_finished" -> {
                        Map<String, Object> value = custom.getValue();
                        if ("completed".equals(value.get("status"))) {
                            Object after = value.get("afterMsgCount");
                            view.showStatus(after == null
                                    ? "已压缩 " + value.get("beforeMsgCount") + " 条消息"
                                    : "已压缩 " + value.get("beforeMsgCount")
                                            + " → " + after + " 条消息");
                        } else {
                            view.showStatus("压缩" + value.get("status"));
                        }
                    }
                    default -> { }
                }
            }
        })
        .blockLast();
```

普通压缩、溢出恢复以及直接经压缩中间件触发的压缩都会发出这两个事件，与是否启用原生日志无关。消息数不含 System 前缀，token 数是扣除固定输入开销后的净值（均按所配置的估算器计算）。压缩完成时若估算器抛错，`afterMsgCount`/`afterTokenCount` 可能缺席。`completed` 只表示压缩计算流程正常走完——事件可能早于 journal 提交对应记录，应视作进度信号而非持久化确认。摘要模型超时记为 `failed`，不是 `cancelled`。`failed` 只表示本次压缩失败；普通摘要失败时，中间件仍可用原输入继续推理。`cancelled` 在取消路径上发出，面向其他订阅者或事后排查——发起取消的客户端自己大概率看不到它。未知事件名应忽略，与其他自定义事件一致。

## 相关文档

- [工作区](/dev/zh/docs/harness/workspace)：组织项目规则、知识和记忆文件。
- [计划模式](/dev/zh/docs/harness/plan-mode)：先形成方案，再推进执行。
- [上下文与 AgentState](/dev/zh/docs/building-blocks/context)：访问、保存和恢复结构化状态。
- [记忆](/dev/zh/docs/harness/memory)：跨会话积累长期事实。
- [会话操作、事件与恢复](/dev/zh/docs/harness/session-log)：后台任务、完整历史与中断续做。
