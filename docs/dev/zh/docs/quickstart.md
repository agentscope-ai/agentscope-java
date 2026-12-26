---
title: 快速开始
description: 从空 Maven 工程开始，拿到第一次回复，再依次加入第二轮对话、流式输出、工具和 Web 请求生命周期。
en_link: /dev/en/docs/quickstart
---

本页从一个空目录开始，最后得到这样一个 Agent：能回答问题，进程重启后还记得上一轮说过什么，能边生成边输出，还能调用工具。每一步只增加一件事，每一步都可以单独运行。

## 开始之前

需要 JDK 17 及以上版本和 Maven 3.9 及以上版本。示例调用 DashScope 的 `qwen-plus` 模型，所以还需要一个 DashScope API Key，每次运行都会由模型提供商计费。一次运行至少发起一次模型请求，Agent 用到工具时会发起好几次。使用其他模型提供商时，按[模型](/dev/zh/docs/building-blocks/model)一文替换模型扩展和模型标识。

```bash
java -version    # 17 or newer
mvn -version     # 3.9 or newer
export DASHSCOPE_API_KEY=your_api_key
```

<span id="安装" />

## 1. 创建工程

新建一个目录，把下面的内容保存为其中的 `pom.xml`。`agentscope-harness` 提供 `HarnessAgent`，并会带入 `agentscope-core`。模型提供商以独立的 `agentscope-extensions-model-*` 模块发布，所以 DashScope 扩展要单独声明。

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

<span id="版本说明" />

**这套文档对应哪个版本。** 开发版文档跟随 `main` 分支，`main` 上的版本号是 `2.1.0-SNAPSHOT`。入门示例里的 `agentscope.version` 默认写最新发布的 `2.1.0-beta2`，方便直接运行。[Release Notes](/dev/zh/docs/others/release-notes) 列出更新的版本时，请换成那个版本。

- 部分 API 和运行行为可能与已发布的版本不同。使用某个发布版本时，以该版本的文档为准。
- 页面上写明“需要开发版本”的 API 只在 `main` 上存在。使用它们之前，在仓库根目录执行 `mvn install -DskipTests`，再把 `agentscope.version` 改成根 `pom.xml` 里的版本号，目前是 `2.1.0-SNAPSHOT`。这类标注没有覆盖全部差异。
- 所有 AgentScope 模块使用同一个版本。后面的教程新增依赖时都写 `${agentscope.version}`，不要让 `2.1.0-beta2` 和 `2.1.0-SNAPSHOT` 的模块出现在同一个工程里。

如果只需要 `ReActAgent` 的推理循环，并打算自己组装周边能力，改为依赖 `agentscope-core` 即可。`HarnessAgent` 多做了哪些事，见 [Harness 架构](/dev/zh/docs/harness/architecture)。

<span id="第一个智能体" />

## 2. 拿到第一次回复

把下面的类保存为 `src/main/java/demo/FirstAgent.java`。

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

在工程目录下运行：

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FirstAgent \
  -Dexec.args="我叫 Alice，正在准备周五的技术分享。"
```

每次运行的措辞会不同，但输出是以 `[reply]` 开头的一行，并且提到了名字和分享这件事：

```text
[reply] 很高兴认识你，Alice！祝你周五的技术分享顺利成功。需要我帮你准备讲稿、整理要点、生成示例代码、设计幻灯片大纲，还是做其他支持？
```

这段代码里有三处和后面所有内容有关。`Builder` 保存每个请求都相同的配置：模型、指令和工作区目录。`RuntimeContext` 说明这次请求属于谁的哪个会话。`call` 返回 `Mono<Msg>`，一次调用在给出最终消息之前可能包含多步推理和多次工具调用，命令行程序用 `block()` 等待它完成。

如果运行时报 `Environment variable DASHSCOPE_API_KEY is required to auto-create model`，说明 Maven 进程读不到这个环境变量。在同一个终端里 export 之后重新运行。

## 3. 换一个进程问第二个问题

再运行同一个类，这次问上一轮的内容。这是一个新的 JVM，也是一个新的 `HarnessAgent` 实例。

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.FirstAgent \
  -Dexec.args="我叫什么名字？我在准备什么？"
```

```text
[reply] 你叫 Alice，正在准备周五的技术分享。
```

Agent 能根据第一次运行的内容作答，是因为三样东西没有变：`agentId`、`RuntimeContext` 里的 `userId` 加 `sessionId`，以及 Harness 存放记录的工作区目录。新建一个 Agent 实例并不会开启新会话，改变这三者中的任何一个才会。把代码改成 `.sessionId("second-session")` 再运行，Agent 就不知道名字了。

### 这两次运行在磁盘上留下了什么

| 位置 | 内容 | 由谁创建 |
| --- | --- | --- |
| `quickstart-workspace/alice/.agentscope-runtime/` | Thread 执行日志：Alice 各个会话的全部消息、工具事实和检查点。Harness 从这里恢复会话 | 本示例，位于传给 `.workspace(...)` 的目录下 |
| `~/.agentscope/state/quickstart-notes/alice/first-session/agent_state.json` | 最新工作状态的一份副本，每次调用结束时写入 | 默认的状态存储，按 `agentId` 分目录 |

出现 `alice` 这一层目录，是因为文件默认按用户分开存放。[状态与恢复](/dev/zh/docs/harness/state)逐项说明了每一类状态、它存在哪里，以及重启之后哪些还能继续。

想从头再来，删除本示例创建的这两个位置即可。`quickstart-workspace` 只有本页在用，第二个目录里只有 agent ID 为 `quickstart-notes` 的状态。如果你改过其中任何一个名字，执行命令之前先核对这两个路径。

```bash
rm -rf quickstart-workspace
rm -rf ~/.agentscope/state/quickstart-notes
```

<span id="流式查看推理与工具调用" />

## 4. 边生成边输出，并加入一个工具

`streamEvents` 运行的 Agent 循环和 `call` 相同，但返回 `Flux<AgentEvent>`，程序可以在模型生成文本的同时打印出来，并显示正在执行哪个工具。把第二个类保存为 `src/main/java/demo/StreamingAgent.java`。它还注册了一个工具：一个带 `@Tool` 注解的方法，注解里的描述告诉模型什么时候该调用它。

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
  -Dexec.args="上海现在几点？今天剩下的时间我该怎么准备？"
```

先出现 `[tool]` 一行，随后回答逐段打印出来。这个类和第 3 步使用相同的身份，所以回答里仍然会提到周五的分享。

```text
[tool] current_time
现在是北京时间 2026年12月8日（星期二）下午 2:41。距离周五还有约两天半，建议你：
聚焦核心内容，梳理逻辑主线 → 准备 3–5 页精炼幻灯片……
```

每个请求按需要的输出形式选择 `call` 或 `streamEvents`。对同一个输入先后调用两者，这个请求会被执行两次。事件类型见[消息与事件](/dev/zh/docs/building-blocks/message-and-event)，工具注册、MCP 和内置工具见[工具](/dev/zh/docs/building-blocks/tool)。`HarnessAgent` 自带文件和命令工具，[教程](/dev/zh/docs/harness/tutorial)里会用到。

<span id="在-web-请求中使用" />
<span id="什么时候使用-durable" />

## 5. 在 Web 请求中使用

在服务端，`Builder` 在启动时创建一次并共享。每个请求构建一个 Agent，在这次请求的执行结束时关闭它。`RuntimeContext` 同样按请求创建，取自已认证的用户和这次请求指向的会话。

下面这段处理逻辑假设有一个按第 2 步方式配置好的共享 `AGENT_BUILDER`，变量 `userId`、`sessionId` 和 `userInput` 来自请求。

```java
import reactor.core.publisher.Mono;

RuntimeContext ctx = RuntimeContext.builder()
        .userId(userId).sessionId(sessionId).build();
return Mono.using(
        AGENT_BUILDER::build,
        agent -> agent.call(new UserMessage(userInput), ctx),
        HarnessAgent::close);
```

`Mono.using` 在响应被订阅时构建 Agent，在完成、出错或取消时关闭它。如果在 try-with-resources 块里返回一个尚未订阅的 `Mono`，Agent 会在真正运行之前就被关闭。

有三条规则可以避免请求之间互相影响。`userId` 取自已认证的身份，并且要校验该用户是否有权访问 `sessionId`，因为这两个值决定了加载哪一段已保存的会话。不要在请求处理代码里调用共享 `Builder` 的 setter。同一个会话的请求要依次发送：同一会话上的第二个并发调用会被拒绝，不会排队，原因见[状态与恢复](/dev/zh/docs/harness/state#同一会话上的并发调用)。不同会话可以并行执行。

如果把 `streamEvents` 的事件流直接作为 HTTP 响应返回，客户端断开连接会取消这次执行。这适合执行本身就属于当前连接的请求。页面关闭后仍要继续的工作、需要持久排队的工作、运行中要接收引导的工作，或者要由其他节点接手的工作，应当交给 [Durable](/dev/zh/docs/durable/index#什么时候使用-durable)，它在任务运行时之下运行同一个 `ReActAgent` 或 `HarnessAgent`。

## 下一步

- [教程：笔记助手](/dev/zh/docs/harness/tutorial)在这个工程上继续，加入文件工具、两个用户和两个会话，并读取历史。
- [Harness 架构](/dev/zh/docs/harness/architecture)一步一步跟踪一次请求在 Agent 内部的经过。
- [状态与恢复](/dev/zh/docs/harness/state)说明什么存在哪里，以及重启后或换一个副本后哪些还能继续。
- [工作区](/dev/zh/docs/harness/workspace)介绍如何用文件提供 `AGENTS.md`、技能、子 Agent 规格和工具配置。
- [智能体](/dev/zh/docs/building-blocks/agent)是直接调用、结构化输出和人机交互的参考文档。
