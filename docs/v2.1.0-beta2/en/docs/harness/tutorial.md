---
title: 'Tutorial: a notes assistant'
description: Build one small application with a custom tool, the built-in file tools and live output, then run it across processes, sessions and users to see what each identity can reach.
zh_link: /v2.1.0-beta2/zh/docs/harness/tutorial
---

This tutorial builds a notes assistant that saves Markdown files for its user. It uses direct calls only and needs nothing beyond the project from the [Quickstart](/v2.1.0-beta2/en/docs/quickstart). You will run it five times with different identities, and each run shows one property of how Harness keeps conversations and files.

| Run | Identity | Shows |
| --- | --- | --- |
| 1 | `alice`, session `s1` | A custom tool and a built-in file tool in one request, with live output |
| 2 | `alice`, session `s1`, new process | The conversation continues after the agent is rebuilt |
| 3 | `alice`, session `s2` | A new session has no history, but sees the same files |
| 4 | `bob`, session `s1` | Another user sees neither the history nor the files |
| 5 | `alice`, session `s1` | Reading the stored history without calling the model |

## Prerequisites

Use the Maven project and the `DASHSCOPE_API_KEY` from the Quickstart. Every run except the history read is billed by the provider. One run usually makes several model requests, because the agent calls a tool and then answers. Run all commands from the project directory. The program writes to `notes-workspace/` in that directory and to `~/.agentscope/state/notes-assistant/`.

## The program

Save this class as `src/main/java/demo/NotesAssistant.java`. The identity comes from the command line, so one class serves every run.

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

The program registers one tool of its own, `current_time`. The file tools `write_file`, `read_file` and `list_files` are not registered anywhere: a `HarnessAgent` provides them, and they operate on the workspace. `.disableShellTool()` removes the built-in command tool, because in local mode it runs commands on your machine with your account's permissions and this assistant does not need it.

## Run 1: tools and live output

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.NotesAssistant \
  -Dexec.args="alice s1 What time is it in Asia/Shanghai? Also save a note notes/talk.md saying my tech talk is on Friday."
```

The model decides which tools to call. A typical run prints two `[tool]` lines and then the answer, piece by piece. The wording varies.

```text
[tool] current_time

[tool] write_file
It is 14:26:01 in Asia/Shanghai.
Your note “my tech talk is on Friday.” has been saved to `notes/talk.md`.
```

The file now exists on disk, inside Alice's directory:

```bash
cat notes-workspace/alice/notes/talk.md
```

The agent asked for `notes/talk.md`. Harness resolved that path inside the directory of the current user, which is how the default isolation works for a local workspace.

## Run 2: the conversation continues in a new process

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.NotesAssistant \
  -Dexec.args="alice s1 Which file did you just save for me? Read it back."
```

```text
The file saved is `notes/talk.md`.

[tool] read_file
`notes/talk.md` contains:
“my tech talk is on Friday.”
```

This is a new JVM and a new agent instance. It knows which file was "just saved" because the conversation is stored in the Thread journal under `notes-workspace/alice/.agentscope-runtime/`, and the run used the same `agentId`, `userId` and `sessionId` as run 1. The model may call `read_file` to read the file again, or answer from what the conversation already contains. Either way the previous turn is still there.

## Run 3: a new session of the same user

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.NotesAssistant \
  -Dexec.args="alice s2 What did I ask you to save earlier? Check whether notes/talk.md exists."
```

The agent has no earlier request to refer to, because `s2` is a different conversation. It still finds the file.

```text
[tool] list_files
The file `notes/talk.md` exists and is 26 bytes in size. ...
```

A session separates conversations. Files are separated by user, so both of Alice's sessions work on the same notes.

## Run 4: another user

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.NotesAssistant \
  -Dexec.args="bob s1 What did I ask you to save earlier? Check whether notes/talk.md exists."
```

```text
[tool] list_files
The `notes/` directory doesn't exist in the current workspace. ...
```

Bob uses the same session name as Alice's first conversation and gets neither her history nor her file. His requests resolve to `notes-workspace/bob/`, and his conversation is a different Thread because the `userId` differs.

## Run 5: read the history

Reading history does not call the model. Save this class as `src/main/java/demo/ShowHistory.java`.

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
asOfSeq=186 messages=9
USER: What time is it in Asia/Shanghai? Also save a note notes/talk.md saying my tech
ASSISTANT: It is 14:26:01 in Asia/Shanghai.   Your note “my tech talk is on Friday.” has be
USER: Which file did you just save for me? Read it back.
ASSISTANT: The file saved is `notes/talk.md`.   Here’s its content:
ASSISTANT: `notes/talk.md` contains:   “my tech talk is on Friday.”
```

This transcript holds nine messages, and the program prints the five that carry text. The others are the tool calls and tool results of both runs. The count depends on how many tools the model called. `asOfSeq` is the position in the journal that this view reflects, and it also differs between runs. For an identity that never called the agent, such as `bob s9`, the same program prints `asOfSeq=0 messages=0`.

## What is on disk

```text
notes-workspace/
├── alice/
│   ├── .agentscope-runtime/   Thread journals of alice: sessions s1 and s2
│   └── notes/talk.md          written by the agent in run 1
└── bob/
    └── .agentscope-runtime/   Thread journal of bob: session s1

~/.agentscope/state/notes-assistant/
├── alice/s1/agent_state.json  copy of the latest working state, one per session
├── alice/s2/agent_state.json
└── bob/s1/agent_state.json
```

Do not edit files under `.agentscope-runtime/`. The file tools refuse to touch that directory for the same reason.

## Expected differences when the identity changes

| Change | Conversation | Files |
| --- | --- | --- |
| Same user, same session, new process | Continues | Same |
| Same user, new session | Starts empty | Same |
| Another user, any session | Starts empty | Separate |
| Another `agentId` | Starts empty | Same directory for the same user |
| Another workspace directory | Starts empty | Empty |

These are the defaults for a local workspace. Sharing files across all users, or separating them by session, is a filesystem setting described in [Filesystem](/v2.1.0-beta2/en/docs/harness/filesystem#two-users-two-sessions).

## Clean up

Delete only what this tutorial created. `notes-workspace` is separate from the directory the Quickstart uses, and the second directory holds only the state of the agent ID `notes-assistant`.

```bash
rm -rf notes-workspace
rm -rf ~/.agentscope/state/notes-assistant
```

## Where to go next

- To serve this assistant from a web application, use the request lifecycle in the [Quickstart](/v2.1.0-beta2/en/docs/quickstart#5-use-it-in-a-web-request), and order requests for the same session.
- To understand what was saved during each run and what would happen if a run were interrupted, read [State and recovery](/v2.1.0-beta2/en/docs/harness/state).
- To give the assistant instructions and knowledge as files, add an `AGENTS.md` as described in [Workspace](/v2.1.0-beta2/en/docs/harness/workspace).
- To run several replicas, read [Going to production](/v2.1.0-beta2/en/docs/others/going-to-production).
- To keep a request running after the user disconnects, or to queue and resume work, see [Durable](/v2.1.0-beta2/en/docs/durable/index).
