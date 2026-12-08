---
title: Quickstart
description: Create a Maven project, get a first reply, then add a second turn, live output, a tool and a web request lifecycle.
zh_link: /dev/zh/docs/quickstart
---

This page starts from an empty directory and ends with an agent that answers, remembers the previous turn after the process restarts, streams its output and calls a tool. Each step adds one thing, and each can be run on its own.

## Before you start

You need JDK 17 or newer and Maven 3.9 or newer. The examples call the DashScope `qwen-plus` model, so you also need a DashScope API key, and every run is billed by the provider. One run makes at least one model request, and a run in which the agent uses a tool makes several. To use another provider, replace the model extension and the model id as described in [Model](/dev/en/docs/building-blocks/model).

```bash
java -version    # 17 or newer
mvn -version     # 3.9 or newer
export DASHSCOPE_API_KEY=your_api_key
```

<span id="installation" />

## 1. Create the project

Create a directory, and save the following as `pom.xml` in it. `agentscope-harness` provides `HarnessAgent` and brings in `agentscope-core`. Model providers ship as separate `agentscope-extensions-model-*` modules, so the DashScope extension is listed next to it.

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>
    <groupId>demo</groupId>
    <artifactId>harness-first-agent</artifactId>
    <version>1.0-SNAPSHOT</version>

    <properties>
        <maven.compiler.release>17</maven.compiler.release>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <agentscope.version>2.1.0-beta2</agentscope.version>
    </properties>

    <dependencies>
        <dependency>
            <groupId>io.agentscope</groupId>
            <artifactId>agentscope-harness</artifactId>
            <version>${agentscope.version}</version>
        </dependency>
        <dependency>
            <groupId>io.agentscope</groupId>
            <artifactId>agentscope-extensions-model-dashscope</artifactId>
            <version>${agentscope.version}</version>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.5.0</version>
            </plugin>
        </plugins>
    </build>
</project>
```

<span id="versions" />

**Which version these pages describe.** The development documentation tracks the `main` branch, where the version is `2.1.0-SNAPSHOT`. The getting-started examples set `agentscope.version` to `2.1.0-beta2`, the latest published release, so that they run without building anything. Replace it with a newer release when [Release Notes](/dev/en/docs/others/release-notes) lists one.

- Some APIs and runtime behavior may differ from a published release. When you use a specific release, follow the documentation of that version.
- An API marked "requires the development version" exists only on `main`. Before you use one, run `mvn install -DskipTests` in the repository root and set `agentscope.version` to the version in the root `pom.xml`, currently `2.1.0-SNAPSHOT`. These marks do not cover every difference.
- All AgentScope modules use one version. Later tutorials add dependencies as `${agentscope.version}`. Do not mix `2.1.0-beta2` and `2.1.0-SNAPSHOT` modules in one project.

If you only need the `ReActAgent` reasoning loop and want to assemble the surrounding capabilities yourself, depend on `agentscope-core` instead. [Harness architecture](/dev/en/docs/harness/architecture) explains what `HarnessAgent` adds.

<span id="your-first-agent" />

## 2. Get a first reply

Save this class as `src/main/java/demo/FirstAgent.java`.

```java
package demo;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;

public class FirstAgent {
    public static void main(String[] args) {
        HarnessAgent.Builder builder = HarnessAgent.builder()
                .name("quickstart-notes")
                .agentId("quickstart-notes")
                .sysPrompt("You are a note-taking assistant. Answer in one or two sentences.")
                .model("dashscope:qwen-plus")
                .workspace(Path.of("quickstart-workspace"));

        RuntimeContext ctx = RuntimeContext.builder()
                .userId("alice")
                .sessionId("first-session")
                .build();

        try (HarnessAgent agent = builder.build()) {
            Msg reply = agent.call(new UserMessage(String.join(" ", args)), ctx).block();
            System.out.println("[reply] " + reply.getTextContent());
        }
    }
}
```

Run it from the project directory:

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FirstAgent \
  -Dexec.args="My name is Alice and I am preparing a tech talk for Friday."
```

The wording of the answer varies between runs, but it is one line that starts with `[reply]` and acknowledges the name and the talk:

```text
[reply] Got it, Alice — preparing a tech talk for Friday. Let me know the topic, audience level, ...
```

Three parts of the code matter for everything that follows. The `Builder` holds configuration that stays the same for every request: the model, the instructions and the workspace directory. The `RuntimeContext` says whose conversation this request belongs to. `call` returns a `Mono<Msg>`, and one call may contain several reasoning steps and tool calls before it produces the final message. A command-line program uses `block()` to wait for it.

If the run fails with `Environment variable DASHSCOPE_API_KEY is required to auto-create model`, the key is not visible to the Maven process. Export it in the same shell and run again.

## 3. Ask a second question in a new process

Run the same class again with a question about the previous turn. This is a new JVM and a new `HarnessAgent` instance.

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FirstAgent \
  -Dexec.args="What is my name and what am I preparing?"
```

```text
[reply] Your name is Alice, and you are preparing a tech talk for Friday.
```

The agent answers from the first run because three things did not change: the `agentId`, the `userId` plus `sessionId` in `RuntimeContext`, and the workspace directory where Harness stores its records. A new agent instance does not start a new conversation. Changing any one of the three does. Try `.sessionId("second-session")` and the agent no longer knows the name.

### What the runs left on disk

| Location | Content | Created by |
| --- | --- | --- |
| `quickstart-workspace/alice/.agentscope-runtime/` | The Thread journal: every message, tool fact and checkpoint of Alice's conversations. Harness restores the conversation from here. | This example, under the directory passed to `.workspace(...)` |
| `~/.agentscope/state/quickstart-notes/alice/first-session/agent_state.json` | A copy of the latest working state, written at the end of each call. | The default state store, keyed by `agentId` |

The `alice` directory appears because files are separated by user by default. [State and recovery](/dev/en/docs/harness/state) describes every kind of state, where it lives and what continues after a restart.

To start over, delete the two locations this example created. `quickstart-workspace` is used by this page only, and the second directory holds only the state of the agent ID `quickstart-notes`. Check both paths before running the commands if you changed either name.

```bash
rm -rf quickstart-workspace
rm -rf ~/.agentscope/state/quickstart-notes
```

<span id="streaming-reasoning-and-tool-calls" />

## 4. Show output while it is generated, and add a tool

`streamEvents` runs the same agent loop as `call` but returns a `Flux<AgentEvent>`, so the program can print text as the model produces it and show which tool is running. Save this second class as `src/main/java/demo/StreamingAgent.java`. It also registers one tool, a method annotated with `@Tool` whose description tells the model when to call it.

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

public class StreamingAgent {

    public static class ClockTools {
        @Tool(name = "current_time", description = "Return the current date and time in a timezone")
        public String currentTime(
                @ToolParam(name = "timezone", description = "IANA timezone, e.g. Asia/Shanghai")
                        String timezone) {
            return ZonedDateTime.now(ZoneId.of(timezone))
                    .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        }
    }

    public static void main(String[] args) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new ClockTools());

        HarnessAgent.Builder builder = HarnessAgent.builder()
                .name("quickstart-notes")
                .agentId("quickstart-notes")
                .sysPrompt("You are a note-taking assistant. Answer in one or two sentences.")
                .model("dashscope:qwen-plus")
                .toolkit(toolkit)
                .workspace(Path.of("quickstart-workspace"));

        RuntimeContext ctx = RuntimeContext.builder()
                .userId("alice")
                .sessionId("first-session")
                .build();

        try (HarnessAgent agent = builder.build()) {
            agent.streamEvents(new UserMessage(String.join(" ", args)), ctx)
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

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.StreamingAgent \
  -Dexec.args="What time is it in Asia/Shanghai, and how should I use the rest of today to prepare?"
```

The `[tool]` line appears first, then the answer prints piece by piece. Because this class uses the same identity as step 3, the answer still refers to the Friday talk.

```text
[tool] current_time
It’s currently 2:25 PM in Asia/Shanghai. Since your tech talk is on Friday, ...
```

Choose `call` or `streamEvents` per request according to the output you need. Calling one and then the other with the same input runs the request twice. [Messages and events](/dev/en/docs/building-blocks/message-and-event) lists the event types, and [Tool](/dev/en/docs/building-blocks/tool) covers tool registration, MCP and the built-in tools. A `HarnessAgent` also has file and shell tools of its own, which the [tutorial](/dev/en/docs/harness/tutorial) uses.

<span id="use-it-in-a-web-request" />
<span id="when-to-use-durable" />

## 5. Use it in a web request

In a server, create the `Builder` once at startup and share it. Build an agent for each request and close it when that request's execution ends. The `RuntimeContext` is also created per request, from the authenticated user and the conversation the request addresses.

The following handler body assumes a shared `AGENT_BUILDER` configured as in step 2 and the variables `userId`, `sessionId` and `userInput` taken from the request.

```java
import reactor.core.publisher.Mono;

RuntimeContext ctx = RuntimeContext.builder()
        .userId(userId).sessionId(sessionId).build();
return Mono.using(
        AGENT_BUILDER::build,
        agent -> agent.call(new UserMessage(userInput), ctx),
        HarnessAgent::close);
```

`Mono.using` builds the agent when the response is subscribed and closes it on completion, error or cancellation. Returning an unsubscribed `Mono` from a try-with-resources block would close the agent before it runs.

Three rules keep requests from affecting each other. Take `userId` from the authenticated identity and check that this user may access `sessionId`, because the two values select which stored conversation is loaded. Do not call setters on the shared `Builder` from a handler. Send requests for the same session one after another: a second concurrent call on the same conversation is rejected rather than queued, as explained in [State and recovery](/dev/en/docs/harness/state#concurrent-calls-on-one-conversation). Different sessions can run in parallel.

When the response stream of `streamEvents` is returned directly as the HTTP response, a client disconnect cancels the execution. That fits a request whose work belongs to the open connection. Work that must continue after the page closes, wait in a durable queue, accept guidance while it runs, or be taken over by another node belongs to [Durable](/dev/en/docs/durable/index#when-to-use-durable), which runs the same `ReActAgent` or `HarnessAgent` under a task runtime.

## Next steps

- [Tutorial: a notes assistant](/dev/en/docs/harness/tutorial) continues this project with file tools, two users and two sessions, and reading history back.
- [Harness architecture](/dev/en/docs/harness/architecture) follows one request through the agent, step by step.
- [State and recovery](/dev/en/docs/harness/state) explains what is stored where, and what continues after a restart or on another replica.
- [Workspace](/dev/en/docs/harness/workspace) shows how `AGENTS.md`, skills, subagent specs and tool configuration are loaded from files.
- [Agent](/dev/en/docs/building-blocks/agent) is the reference for direct calls, structured output and human-in-the-loop interactions.
