---
title: 'Tutorial: watch the model input change'
sidebarTitle: 'Tutorial: watch the model input'
description: Run one conversation with a 145,000-character tool result and print every model request, to see large-result offloading and conversation compaction in numbers.
zh_link: /dev/zh/docs/harness/context-tutorial
---

[Model input and context management](/dev/en/docs/harness/context) describes how Harness builds each model request. This tutorial makes that visible. One small program prints a line for every model request, and you run it three times on the same conversation. Along the way a tool returns a log far too large to send to the model, and the conversation grows past the point where it gets summarized.

| Run | What you send | What to look for |
| --- | --- | --- |
| 1 | "Fetch the log and tell me which row broke it" | The request size before any conversation exists, the large result replaced by a notice, the agent reading the file in parts, and a compaction in the middle of the request |
| 2 | A follow-up question | The model input holds fewer messages than the stored history |
| 3 | Another follow-up | The answer still uses a fact from the summarized part |

## Prerequisites

Use the Maven project and the `DASHSCOPE_API_KEY` from the [Quickstart](/dev/en/docs/quickstart). All three runs call the model and are billed by the provider. Run the commands from the project directory. The program writes to `context-workspace/` in that directory and to `~/.agentscope/state/export-assistant/`.

## The program

Save this class as `src/main/java/demo/ContextWalkthrough.java`.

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

Three parts of it matter for this tutorial.

- **`fetch_export_log` returns 3,000 lines**, about 146,000 characters, with a single `ERROR` line at line 1,517. The first and last 2,000 characters contain nothing but `INFO` lines, so the agent cannot answer from a preview. The tool returns `ToolResultBlock.text(...)`. A tool that returns a plain `String` has it encoded as a JSON string, which turns the line breaks into `\n` and leaves the offloaded file with a single line that cannot be read by line range.
- **Compaction is set to trigger at 12 messages** and keep the last 4. The default trigger is 50 messages or the token budget. The lower value only makes compaction happen within a short demo.
- **The `ContextPolicy` observer prints one line per model request.** The three zeros keep the default budget. The observer receives a `ContextManifest`, which describes the request that is about to be sent: its estimated size, the limit, what it is made of, and what Harness changed to make it fit.

## Run 1: a result too large to send

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.ContextWalkthrough \
  -Dexec.args="export-1 The export on 2026-12-01 failed. Fetch the log and tell me which row broke it."
```

The output below is from one run against `2.1.0-beta2` with `qwen-plus`, with the model's own text shortened. The model chooses its own steps, so the number of requests and the token figures will differ on your machine. The `transforms` entries are what to compare. The same program was also run against a build of `main` (`2.1.0-SNAPSHOT`), with the same fixed cost, the same limit and both `transforms`. In that run the model needed fewer steps, so compaction appeared on a later message.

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

### Input 1: what a request costs before the conversation starts

The first request holds one message, the user's question, and is already estimated at 9,031 tokens. Almost all of that is fixed: the system message with your `sysPrompt` and the framework's instructions, and the schemas of 21 tools. Every request in this conversation pays this cost again.

The limit of 124,355 tokens comes from the model. `qwen-plus` has a window of 131,072 tokens. Harness reserves 4,096 for the reply and 2 percent of the window, 2,621, as a safety margin, and the rest is available for input. The estimate counts 2.5 characters per token plus a fixed amount per message and per tool schema. It is an estimate, not the provider's count.

### Input 2: the log is replaced before the model sees it

The tool returned about 146,000 characters. At 2.5 characters per token that is roughly 58,000 tokens, and it would be sent again with every later request. Instead the request grew by 1,839 tokens, and `transforms` shows `tool_result_offload`.

```mermaid
flowchart LR
    subgraph Before["Tool result as returned"]
        A["145,911 characters<br/>about 58,000 tokens"]
    end
    subgraph After["What the model input contains"]
        B["Notice with the file path<br/>first 2,000 characters<br/>last 2,000 characters"]
    end
    subgraph File["Workspace file"]
        C["large_tool_results/export-assistant/<br/>call_...-...<br/>the complete text"]
    end
    A -- "over 80,000 characters" --> B
    A -- "written once" --> C
    B -. "read_file, grep_files" .-> C
```

Offloading runs while the next request is being prepared, not when the tool returns. From then on the conversation holds the notice, and the complete text exists as a file:

```bash
wc -l -c context-workspace/alice/large_tool_results/export-assistant/*
```

```text
    3000  145911 context-workspace/alice/large_tool_results/export-assistant/call_...
```

The file sits under `alice/` because workspace files are kept per user. Another session of the same user can read it. Another user cannot.

### Inputs 3 to 6: the agent reads the file in parts

The notice tells the model to use `read_file`, and it does, a range at a time. Each read adds a few hundred to a few thousand tokens. In this run the model looked at the start and the end of the file, found nothing, and then searched the whole file with `grep_files`, which returned the one line it needed.

This is the pattern to aim for with large outputs: the full text stays on disk, and only the parts that matter enter the conversation. A tool that supports search or paging gets there in fewer steps than one that returns everything.

### Input 7: the conversation is summarized in the middle of the request

After the `grep_files` call the conversation held 13 messages, one over the trigger. While preparing input 7, Harness summarized the older part with a separate model request and kept the most recent messages word for word. The request went from 11 messages and 19,489 tokens to 6 messages and 10,977 tokens, and `transforms` shows `history_compaction`.

```mermaid
flowchart TB
    subgraph Before["Conversation before input 7: 13 messages"]
        direction LR
        U1["user question"] --> T1["fetch_export_log<br/>call + notice"] --> R1["four read_file<br/>calls + results"] --> G1["grep_files<br/>call + result"]
    end
    subgraph After["Conversation in input 7: 6 messages"]
        direction LR
        S["summary of the<br/>earlier part"] --> K["latest messages,<br/>unchanged"]
    end
    Before -- "history_compaction" --> After
    Before -. "all 15 messages stay<br/>in the Thread journal" .-> J[("Thread journal")]
```

Compaction did not wait for the request to finish. It runs whenever a request is being prepared and the trigger is met, so one long request can be compacted several times.

The last line, `[journal] messages=15`, counts the messages in the stored history of this Thread. The model input ended with 6. Compaction deleted no message: the summarized messages are still in the journal, and the model works from the shortened version.

One distinction matters here. Among these 15 messages, the result of `fetch_export_log` is the notice and the previews, 4,331 characters, not the full 145,911. Offload happened before the message was recorded in the history, so the history shows what the model saw, and the full text is in the offloaded file. [When offload happens, and what the journal records](/dev/en/docs/harness/context#when-offload-happens-and-what-the-journal-records) gives the order of the two records.

## Run 2: the next request starts from the shortened conversation

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.ContextWalkthrough \
  -Dexec.args="export-1 Which column type would fit that amount?"
```

```text
[input 1] purpose=REASONING tokens=11200/124355 {..., message=8, ...} transforms=[]
`NUMERIC(10,2)` allows up to 8 digits before the decimal point ... Recommended column type: NUMERIC(15,2)
[journal] messages=17
```

A new process restored the conversation and added the question. The input has 8 messages: the summary, the messages kept after it, the previous answer and the new question. The journal has 17. The gap between the two numbers is the part of the conversation that the model now knows only through the summary.

The model still answers correctly, because the finding is in what it was given: the summary and the messages kept after it.

## Run 3: a fact from the summarized part

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.ContextWalkthrough \
  -Dexec.args="export-1 Write a one-line note about this for the on-call channel."
```

```text
[input 1] purpose=REASONING tokens=11382/124355 {..., message=10, ...} transforms=[]
Export failed on 2026-12-01 at row 48213: `amount = 1e12` exceeds `NUMERIC(10,2)` ...
[journal] messages=19
```

The note names the date, the row and the column type. None of the four `read_file` results is in the input any more, and none was needed.

A summary keeps conclusions and drops detail. If you now ask what batch 200 of the log said, the answer is not in the model input. The model can still look for it: the summary message says how to retrieve the earlier conversation with `thread_history`, and the offloaded file is still in the workspace. Both take extra steps, and neither is certain to be tried. When a detail has to survive for certain, keep it somewhere explicit: a file the agent writes, the task list, or a `contextSource` that supplies it with every request.

## What each place holds after the three runs

| Place | Contents | Sent to the model |
| --- | --- | --- |
| Model input of the next request | System message, 21 tool schemas, the summary, the recent messages | Yes, this is the request |
| Thread journal | 19 messages, including the summarized ones. The offloaded log is the notice and the previews there | No. The agent can read it with `thread_history` and `thread_search`, your code with `agent.threadTranscript(ctx)` |
| `large_tool_results/` file | The complete log, 145,911 characters | No. The agent reads parts of it with `read_file` or `grep_files` |
| Long-term memory | Nothing. It is off in this program | Not applicable |

## Try a variation

- Remove the `.compaction(...)` call and repeat run 1 with a new session ID. The `history_compaction` entry disappears and the message count keeps growing, because the default trigger of 50 messages is not reached.
- Add `.disableToolResultEviction()` and repeat run 1 with a new session ID. No `tool_result_offload` appears, the whole log enters the conversation, and every later request carries it again. This run costs noticeably more.

## Clean up

```bash
rm -rf context-workspace
rm -rf ~/.agentscope/state/export-assistant
```

## Where to go next

- [Model input and context management](/dev/en/docs/harness/context) — the complete order of a request, the budget rules and every setting used here
- [State and recovery](/dev/en/docs/harness/state) — what the Thread journal is and where it is stored
- [Memory](/dev/en/docs/harness/memory) — facts that carry over to other sessions
