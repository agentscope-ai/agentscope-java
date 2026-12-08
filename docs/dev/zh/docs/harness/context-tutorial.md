---
title: 教程：看着模型输入变化
sidebarTitle: 教程：观察模型输入
description: 用一段带有 14.5 万字符工具结果的会话，把每一次模型请求都打印出来，用数字看清大结果卸载和对话压缩。
en_link: /dev/en/docs/harness/context-tutorial
---

[模型输入与上下文管理](/dev/zh/docs/harness/context)说明了 Harness 怎样构建每一次模型请求。本教程把这个过程摆到眼前：一个小程序为每次模型请求打印一行，同一段会话运行三次。过程中有一个工具返回了一份大到不能直接发给模型的日志，会话也增长到了需要被总结的长度。

| 运行 | 发送的内容 | 观察什么 |
| --- | --- | --- |
| 1 | “拉取日志，告诉我是哪一行出的问题” | 还没有对话时一次请求有多大；大结果被一条提示替换；Agent 分段读取文件；请求进行到一半时发生压缩 |
| 2 | 一个追问 | 模型输入里的消息比保存下来的历史少 |
| 3 | 再追问一次 | 回答仍然用到了已被总结那部分里的事实 |

## 准备

使用[快速开始](/dev/zh/docs/quickstart)里的 Maven 工程和 `DASHSCOPE_API_KEY`。三次运行都会调用模型，由模型服务商计费。所有命令都在工程目录下执行。程序会写入该目录下的 `context-workspace/`，以及 `~/.agentscope/state/export-assistant/`。

## 程序

把下面的类保存为 `src/main/java/demo/ContextWalkthrough.java`。

```java
package demo;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.context.ContextManifest;
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.ContextTokenEstimator;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

public class ContextWalkthrough {

    public static class ExportTools {
        @Tool(name = "fetch_export_log", description = "Return the full log of the report export job for a date")
        public ToolResultBlock fetchExportLog(
                @ToolParam(name = "date", description = "Date of the export run, e.g. 2026-12-01")
                        String date) {
            StringBuilder log = new StringBuilder();
            for (int row = 1; row <= 3000; row++) {
                if (row == 1517) {
                    log.append(date).append(" ERROR row 48213: amount 1e12 does not fit NUMERIC(10,2)\n");
                } else {
                    log.append(date).append(" INFO  exported batch ").append(row).append(" ok rows=100\n");
                }
            }
            return ToolResultBlock.text(log.toString());
        }
    }

    // Usage: ContextWalkthrough <sessionId> <message...>
    public static void main(String[] args) {
        String sessionId = args[0];
        String message = String.join(" ", Arrays.copyOfRange(args, 1, args.length));

        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new ExportTools());

        AtomicInteger step = new AtomicInteger();
        HarnessAgent.Builder builder = HarnessAgent.builder()
                .name("export-assistant")
                .agentId("export-assistant")
                .sysPrompt("You investigate failures of the nightly report export. Keep answers short.")
                .model("dashscope:qwen-plus")
                .toolkit(toolkit)
                .disableShellTool()
                .workspace(Path.of("context-workspace"))
                .compaction(CompactionConfig.builder()
                        .triggerMessages(12)
                        .keepTokens(0)
                        .keepMessages(4)
                        .build())
                .contextPolicy(new ContextPolicy(
                        0, 0, 0,
                        ContextTokenEstimator.approximate(),
                        manifest -> print(step.incrementAndGet(), manifest)));

        RuntimeContext ctx = RuntimeContext.builder()
                .userId("alice")
                .sessionId(sessionId)
                .build();

        try (HarnessAgent agent = builder.build()) {
            agent.streamEvents(new UserMessage(message), ctx)
                    .doOnNext(event -> {
                        if (event.getType() == AgentEventType.TEXT_BLOCK_DELTA) {
                            System.out.print(((TextBlockDeltaEvent) event).getDelta());
                        } else if (event.getType() == AgentEventType.TOOL_CALL_START) {
                            System.out.println(
                                    "[tool] " + ((ToolCallStartEvent) event).getToolCallName());
                        }
                    })
                    .blockLast();
            System.out.println();
            System.out.println("[journal] messages="
                    + agent.threadTranscript(ctx).messages().size());
        }
    }

    private static void print(int step, ContextManifest manifest) {
        Map<String, Integer> counts = new TreeMap<>();
        manifest.items().forEach(item -> counts.merge(item.sourceType(), 1, Integer::sum));
        System.out.printf("[input %d] purpose=%s tokens=%d/%d %s transforms=%s%n",
                step, manifest.purpose(), manifest.estimatedInputTokens(), manifest.inputLimit(),
                counts, manifest.transforms());
    }
}
```

其中三处和本教程有关。

- **`fetch_export_log` 返回 3,000 行**，约 14.6 万字符，只有第 1,517 行是一条 `ERROR`。开头和结尾各 2,000 字符里全是 `INFO`，所以 Agent 靠预览答不出来。这个工具返回的是 `ToolResultBlock.text(...)`。如果工具直接返回 `String`，结果会被编码成一个 JSON 字符串，换行变成 `\n`，卸载出来的文件只有一行，没法按行号范围读取。
- **压缩被设置为 12 条消息触发**，保留最后 4 条。默认的触发条件是 50 条消息或 token 预算。调低只是为了在一个很短的演示里看到压缩。
- **`ContextPolicy` 的观察回调为每次模型请求打印一行。** 三个 0 表示沿用默认预算。回调拿到的是一个 `ContextManifest`，它描述即将发出的这次请求：估算的大小、上限、由哪些部分组成，以及 Harness 为了让它放得下做了哪些改动。

## 运行 1：一份大到发不出去的结果

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.ContextWalkthrough \
  -Dexec.args="export-1 The export on 2026-12-01 failed. Fetch the log and tell me which row broke it."
```

下面的输出来自一次针对 `2.1.0-beta2`、使用 `qwen-plus` 的实际运行，模型自己说的话做了删节。每一步怎么走由模型决定，所以在你的机器上请求次数和 token 数字会不同。需要对照的是 `transforms` 里的内容。同样的程序也在 `main`（`2.1.0-SNAPSHOT`）的构建上重新运行过，固定开销、上限和两种 `transforms` 都相同；那次运行里模型用的步骤更少，压缩出现在后面的一条消息上。

```text
[input 1] purpose=REASONING tokens=9031/124355 {environment=1, instruction_rules=1, message=1, session_state=1, system_input=1, tool_schema=21} transforms=[]
[tool] fetch_export_log
[input 2] purpose=REASONING tokens=10870/124355 {..., message=3, ...} transforms=[tool_result_offload]
The log is large and truncated. ... I'll read the tail of the log file to locate the first error.
[tool] read_file
[input 3] purpose=REASONING tokens=17626/124355 {..., message=5, ...} transforms=[]
[tool] read_file
[input 4] purpose=REASONING tokens=19068/124355 {..., message=7, ...} transforms=[]
[tool] read_file
[input 5] purpose=REASONING tokens=19290/124355 {..., message=9, ...} transforms=[]
[tool] read_file
[input 6] purpose=REASONING tokens=19489/124355 {..., message=11, ...} transforms=[]
I'll use `grep_files` to scan the log file for error patterns:
[tool] grep_files
[input 7] purpose=REASONING tokens=10977/124355 {..., message=6, ...} transforms=[history_compaction]
Found it. The error is on row 48213 ...
    2026-12-01 ERROR row 48213: amount 1e12 does not fit NUMERIC(10,2)
[journal] messages=15
```

### 输入 1：对话开始之前，一次请求要花多少

第一次请求里只有一条消息，就是用户的问题，估算下来已经有 9,031 个 token。这些几乎都是固定开销：包含 `sysPrompt` 和框架指令的系统消息，以及 21 个工具的 schema。这段会话里的每一次请求都要再付一遍。

124,355 这个上限来自模型。`qwen-plus` 的窗口是 131,072 个 token。Harness 为回复预留 4,096 个，再留出窗口的 2% 也就是 2,621 个作为安全余量，剩下的才是输入可用的空间。估算方式是每 2.5 个字符算一个 token，每条消息和每个工具 schema 再加一个固定值。这是估算值，不是模型服务商的计数。

### 输入 2：日志在模型看到之前就被替换了

工具返回了约 14.6 万字符。按 2.5 个字符一个 token 算，大约是 58,000 个 token，而且之后的每次请求都要再带上它。实际上这次请求只增加了 1,839 个 token，`transforms` 里出现了 `tool_result_offload`。

```mermaid
flowchart LR
    subgraph Before["工具返回的结果"]
        A["145,911 字符<br/>约 58,000 token"]
    end
    subgraph After["模型输入里的内容"]
        B["带文件路径的提示<br/>开头 2,000 字符<br/>结尾 2,000 字符"]
    end
    subgraph File["工作区文件"]
        C["large_tool_results/export-assistant/<br/>call_...-...<br/>完整文本"]
    end
    A -- "超过 80,000 字符" --> B
    A -- "写入一次" --> C
    B -. "read_file、grep_files" .-> C
```

卸载发生在准备下一次请求的时候，不是工具返回的时候。从这以后，对话里保留的是那条提示，完整文本则是一个文件：

```bash
wc -l -c context-workspace/alice/large_tool_results/export-assistant/*
```

```text
    3000  145911 context-workspace/alice/large_tool_results/export-assistant/call_...
```

文件在 `alice/` 下面，因为工作区文件按用户存放。同一个用户的另一个会话可以读到它，另一个用户读不到。

### 输入 3 到 6：Agent 分段读取文件

提示告诉模型使用 `read_file`，它照做了，每次读一段。每次读取增加几百到几千个 token。这次运行里，模型先看了文件的开头和结尾，没有找到，然后用 `grep_files` 搜索整个文件，拿到了它需要的那一行。

处理大输出时应当追求这种方式：全文留在磁盘上，只有用得上的部分进入对话。支持搜索或分页的工具，比一次返回全部内容的工具少走很多步。

### 输入 7：请求进行到一半，对话被总结

`grep_files` 调用之后，对话里有 13 条消息，超过触发值一条。准备输入 7 的时候，Harness 另外发起一次模型请求，把较早的部分总结掉，最近的消息原样保留。请求从 11 条消息、19,489 个 token，变成 6 条消息、10,977 个 token，`transforms` 里出现了 `history_compaction`。

```mermaid
flowchart TB
    subgraph Before["输入 7 之前的对话：13 条消息"]
        direction LR
        U1["用户的问题"] --> T1["fetch_export_log<br/>调用 + 提示"] --> R1["四次 read_file<br/>调用 + 结果"] --> G1["grep_files<br/>调用 + 结果"]
    end
    subgraph After["输入 7 里的对话：6 条消息"]
        direction LR
        S["较早部分的<br/>摘要"] --> K["最近的消息，<br/>保持原样"]
    end
    Before -- "history_compaction" --> After
    Before -. "15 条消息全部留在<br/>Thread 执行日志里" .-> J[("Thread 执行日志")]
```

压缩没有等到请求结束。只要在准备请求时满足触发条件，它就会运行，所以一次很长的请求可能被压缩好几次。

最后一行 `[journal] messages=15` 统计的是这个 Thread 保存下来的历史消息数。模型输入最后只有 6 条。压缩没有删除任何消息：被总结掉的消息仍然在执行日志里，模型用的是缩短后的版本。

有一点要分清。这 15 条消息里，`fetch_export_log` 的那条结果是提示和预览，共 4,331 字符，不是 145,911 字符的全文。卸载发生在这条消息被记入历史之前，所以历史消息和模型看到的一致，全文在卸载文件里。两种记录的先后顺序见[卸载发生在哪一步，执行日志记下了什么](/dev/zh/docs/harness/context#卸载发生在哪一步执行日志记下了什么)。

## 运行 2：下一次请求从缩短后的对话开始

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.ContextWalkthrough \
  -Dexec.args="export-1 Which column type would fit that amount?"
```

```text
[input 1] purpose=REASONING tokens=11200/124355 {..., message=8, ...} transforms=[]
`NUMERIC(10,2)` allows up to 8 digits before the decimal point ... Recommended column type: NUMERIC(15,2)
[journal] messages=17
```

一个新的进程恢复了对话，并加上这个问题。输入里有 8 条消息：摘要、摘要之后保留的消息、上一次的回答和新问题。执行日志里有 17 条。这两个数字之间的差，就是模型现在只能通过摘要了解的那部分对话。

模型仍然答对了，因为结论就在它拿到的内容里：摘要，以及摘要之后保留的消息。

## 运行 3：用到已被总结部分里的事实

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.ContextWalkthrough \
  -Dexec.args="export-1 Write a one-line note about this for the on-call channel."
```

```text
[input 1] purpose=REASONING tokens=11382/124355 {..., message=10, ...} transforms=[]
Export failed on 2026-12-01 at row 48213: `amount = 1e12` exceeds `NUMERIC(10,2)` ...
[journal] messages=19
```

这条通知写出了日期、行号和列类型。四次 `read_file` 的结果已经都不在输入里了，也都用不上了。

摘要保留结论，丢掉细节。如果现在问日志的第 200 批说了什么，答案不在模型输入里。模型仍然可以去找：摘要消息里写明了怎样用 `thread_history` 取回更早的对话，卸载文件也还在工作区里。这两条路都要多走几步，而且模型不一定会去试。某个细节必须留得住时，把它放在明确的地方：一个由 Agent 写下的文件、任务清单，或者一个每次请求都提供它的 `contextSource`。

## 三次运行之后，每个位置各有什么

| 位置 | 内容 | 是否发给模型 |
| --- | --- | --- |
| 下一次请求的模型输入 | 系统消息、21 个工具 schema、摘要、最近的消息 | 是，这就是请求本身 |
| Thread 执行日志 | 19 条消息，包括被总结掉的那些。被卸载的日志在其中是提示和预览 | 否。Agent 可以用 `thread_history` 和 `thread_search` 读取，应用代码可以用 `agent.threadTranscript(ctx)` |
| `large_tool_results/` 下的文件 | 完整日志，145,911 字符 | 否。Agent 用 `read_file` 或 `grep_files` 读取其中一部分 |
| 长期记忆 | 没有内容，这个程序里没有开启 | 不适用 |

## 换个条件再试

- 去掉 `.compaction(...)`，换一个会话 ID 重复运行 1。`history_compaction` 不再出现，消息数一直增加，因为没有达到默认的 50 条触发值。
- 加上 `.disableToolResultEviction()`，换一个会话 ID 重复运行 1。`tool_result_offload` 不再出现，整份日志进入对话，之后的每次请求都会再带上它。这次运行的费用会明显更高。

## 清理

```bash
rm -rf context-workspace
rm -rf ~/.agentscope/state/export-assistant
```

## 接下来

- [模型输入与上下文管理](/dev/zh/docs/harness/context) — 一次请求的完整顺序、预算规则，以及这里用到的每一项配置
- [状态与恢复](/dev/zh/docs/harness/state) — Thread 执行日志是什么、存在哪里
- [记忆](/dev/zh/docs/harness/memory) — 能带到其他会话的事实
