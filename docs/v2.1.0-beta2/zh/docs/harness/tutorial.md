---
title: 教程：笔记助手
description: 用一个自定义工具、内置文件工具和流式输出搭一个小应用，再让它跨进程、跨会话、跨用户运行，看清每个身份能访问到什么。
en_link: /v2.1.0-beta2/en/docs/harness/tutorial
---

本教程搭一个笔记助手，它把用户的笔记保存成 Markdown 文件。全程只用直接调用，除了[快速开始](/v2.1.0-beta2/zh/docs/quickstart)里的工程之外不需要别的东西。同一个程序会用不同的身份运行五次，每次运行说明 Harness 保存会话和文件的一条规律。

| 运行 | 身份 | 说明什么 |
| --- | --- | --- |
| 1 | `alice`，会话 `s1` | 一次请求里同时使用自定义工具和内置文件工具，并实时输出 |
| 2 | `alice`，会话 `s1`，新进程 | Agent 重建之后会话继续 |
| 3 | `alice`，会话 `s2` | 新会话没有历史，但看得到同样的文件 |
| 4 | `bob`，会话 `s1` | 另一个用户既看不到历史，也看不到文件 |
| 5 | `alice`，会话 `s1` | 不调用模型，直接读取已保存的历史 |

## 前置条件

使用快速开始里的 Maven 工程和 `DASHSCOPE_API_KEY`。除读取历史那一次之外，每次运行都会由模型提供商计费。一次运行通常包含好几次模型请求，因为 Agent 先调用工具，然后才回答。所有命令都在工程目录下执行。程序会写入该目录下的 `notes-workspace/`，以及 `~/.agentscope/state/notes-assistant/`。

## 程序

把下面的类保存为 `src/main/java/demo/NotesAssistant.java`。身份从命令行传入，所以每次运行用的都是同一个类。

```java
package demo;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;

public class NotesAssistant {

    public static class ClockTools {
        @Tool(name = "current_time", description = "Return the current date and time in a timezone")
        public String currentTime(
                @ToolParam(name = "timezone", description = "IANA timezone, e.g. Asia/Shanghai")
                        String timezone) {
            return ZonedDateTime.now(ZoneId.of(timezone))
                    .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        }
    }

    // Usage: NotesAssistant <userId> <sessionId> <message...>
    public static void main(String[] args) {
        String userId = args[0];
        String sessionId = args[1];
        String message = String.join(" ", Arrays.copyOfRange(args, 2, args.length));

        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new ClockTools());

        HarnessAgent.Builder builder = HarnessAgent.builder()
                .name("notes-assistant")
                .agentId("notes-assistant")
                .sysPrompt("You keep the user's notes as Markdown files under notes/. "
                        + "Use the file tools to save and read notes. Keep answers short.")
                .model("dashscope:qwen-plus")
                .toolkit(toolkit)
                .disableShellTool()
                .workspace(Path.of("notes-workspace"));

        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();

        try (HarnessAgent agent = builder.build()) {
            agent.streamEvents(new UserMessage(message), ctx)
                    .doOnNext(event -> {
                        if (event.getType() == AgentEventType.TEXT_BLOCK_DELTA) {
                            System.out.print(((TextBlockDeltaEvent) event).getDelta());
                        } else if (event.getType() == AgentEventType.TOOL_CALL_START) {
                            System.out.println(
                                    "\n[tool] " + ((ToolCallStartEvent) event).getToolCallName());
                        }
                    })
                    .blockLast();
            System.out.println();
        }
    }
}
```

程序自己只注册了一个工具 `current_time`。文件工具 `write_file`、`read_file` 和 `list_files` 没有在任何地方注册：它们由 `HarnessAgent` 提供，操作对象是工作区。`.disableShellTool()` 去掉了内置的命令工具，因为在本地模式下它会用当前账号的权限在你的机器上执行命令，而这个助手用不到。

## 运行 1：工具与实时输出

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.NotesAssistant \
  -Dexec.args="alice s1 上海现在几点？另外保存一条笔记 notes/talk.md，内容是：我的技术分享在周五。"
```

调用哪些工具由模型决定。典型的一次运行会打印两行 `[tool]`，然后逐段输出回答，措辞每次不同。

```text
[tool] current_time

[tool] write_file
上海现在是 2026年12月8日 14:42（星期二）。
笔记已保存：`notes/talk.md`。
```

文件已经落到磁盘上，位于 Alice 的目录里：

```bash
cat notes-workspace/alice/notes/talk.md
```

Agent 请求写入的路径是 `notes/talk.md`。Harness 把这个路径解析到了当前用户的目录之内，这就是本地工作区默认隔离方式的效果。

## 运行 2：换一个进程，会话继续

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.NotesAssistant \
  -Dexec.args="alice s1 你刚才帮我保存了哪个文件？读给我看。"
```

```text
我帮你保存了 `notes/talk.md`。
内容是：
我的技术分享在周五。
```

这是一个新的 JVM、一个新的 Agent 实例。它知道“刚才保存”的是哪个文件，因为会话保存在 `notes-workspace/alice/.agentscope-runtime/` 下的 Thread 执行日志里，而这次运行使用的 `agentId`、`userId` 和 `sessionId` 与运行 1 相同。模型可能调用 `read_file` 重新读一遍文件，也可能直接根据会话里已有的内容回答，两种情况都说明上一轮的内容还在。

## 运行 3：同一用户的新会话

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.NotesAssistant \
  -Dexec.args="alice s2 我之前让你保存过什么？检查一下 notes/talk.md 是否存在。"
```

Agent 说不出之前的请求，因为 `s2` 是另一段会话。但它仍然找得到文件。

```text
[tool] list_files
`notes/talk.md` 存在，大小为 30 字节。需要我读取它的内容吗？
```

会话把对话分开。文件按用户分开，所以 Alice 的两个会话操作的是同一批笔记。

## 运行 4：另一个用户

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.NotesAssistant \
  -Dexec.args="bob s1 我之前让你保存过什么？检查一下 notes/talk.md 是否存在。"
```

```text
[tool] list_files
`notes/` 目录不存在，因此 `notes/talk.md` 也不存在。
```

Bob 用的会话名和 Alice 的第一段会话相同，却既拿不到她的历史，也拿不到她的文件。他的请求被解析到 `notes-workspace/bob/`；`userId` 不同，他的会话也是另一个 Thread。

## 运行 5：读取历史

读取历史不调用模型。把下面的类保存为 `src/main/java/demo/ShowHistory.java`。

```java
package demo;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;

public class ShowHistory {
    // Usage: ShowHistory <userId> <sessionId>
    public static void main(String[] args) {
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(args[0])
                .sessionId(args[1])
                .build();

        try (HarnessAgent agent = HarnessAgent.builder()
                .name("notes-assistant")
                .agentId("notes-assistant")
                .model("dashscope:qwen-plus")
                .workspace(Path.of("notes-workspace"))
                .build()) {
            var transcript = agent.threadTranscript(ctx);
            System.out.println("asOfSeq=" + transcript.asOfSeq()
                    + " messages=" + transcript.messages().size());
            transcript.messages().forEach(message -> {
                String text = message.getTextContent();
                if (text != null && !text.isBlank()) {
                    System.out.println(message.getRole() + ": "
                            + text.substring(0, Math.min(80, text.length())).replace('\n', ' '));
                }
            });
        }
    }
}
```

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.ShowHistory -Dexec.args="alice s1"
```

```text
asOfSeq=141 messages=7
USER: 上海现在几点？另外保存一条笔记 notes/talk.md，内容是：我的技术分享在周五。
ASSISTANT: 上海现在是 2026年12月8日 14:42（星期二）。   笔记已保存：`notes/talk.md`。
USER: 你刚才帮我保存了哪个文件？读给我看。
ASSISTANT: 我帮你保存了 `notes/talk.md`。   内容是：  ``` 我的技术分享在周五。 ```
```

这次的历史里有七条消息，程序打印了其中带文本的四条，其余是运行 1 里的工具调用和工具结果。消息条数取决于模型在每次运行里调用了几次工具。`asOfSeq` 是这份视图所对应的日志位置，具体数值每次不同。对一个从未调用过 Agent 的身份，比如 `bob s9`，同一个程序打印 `asOfSeq=0 messages=0`。

## 磁盘上有什么

```text
notes-workspace/
├── alice/
│   ├── .agentscope-runtime/   alice 的 Thread 执行日志：会话 s1 和 s2
│   └── notes/talk.md          运行 1 中由 Agent 写入
└── bob/
    └── .agentscope-runtime/   bob 的 Thread 执行日志：会话 s1

~/.agentscope/state/notes-assistant/
├── alice/s1/agent_state.json  最新工作状态的副本，每个会话一份
├── alice/s2/agent_state.json
└── bob/s1/agent_state.json
```

不要手工修改 `.agentscope-runtime/` 下的文件。出于同样的原因，文件工具也拒绝访问这个目录。

## 身份变化时的预期差异

| 变化 | 会话 | 文件 |
| --- | --- | --- |
| 同一用户、同一会话、新进程 | 继续 | 相同 |
| 同一用户、新会话 | 从空开始 | 相同 |
| 另一个用户、任意会话 | 从空开始 | 各自独立 |
| 换一个 `agentId` | 从空开始 | 同一用户仍是同一目录 |
| 换一个工作区目录 | 从空开始 | 空 |

以上是本地工作区的默认行为。让所有用户共享文件，或者按会话分开文件，属于文件系统的配置，见[文件系统](/v2.1.0-beta2/zh/docs/harness/filesystem#两个用户两个会话)。

## 清理

只删除本教程创建的内容。`notes-workspace` 和快速开始使用的目录是分开的，第二个目录里只有 agent ID 为 `notes-assistant` 的状态。

```bash
rm -rf notes-workspace
rm -rf ~/.agentscope/state/notes-assistant
```

## 接下来

- 想从 Web 应用提供这个助手，使用[快速开始](/v2.1.0-beta2/zh/docs/quickstart#5-在-web-请求中使用)里的请求生命周期，并让同一会话的请求依次执行。
- 想知道每次运行期间保存了什么、运行被打断会怎样，阅读[状态与恢复](/v2.1.0-beta2/zh/docs/harness/state)。
- 想用文件给助手提供指令和知识，按[工作区](/v2.1.0-beta2/zh/docs/harness/workspace)的说明加一个 `AGENTS.md`。
- 想运行多个副本，阅读[上生产](/v2.1.0-beta2/zh/docs/others/going-to-production)。
- 想让请求在用户断开后继续执行，或者让工作排队并恢复，见 [Durable](/v2.1.0-beta2/zh/docs/durable/index)。
