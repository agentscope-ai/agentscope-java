---
title: 把已有的 Agent 接入 Durable
sidebarTitle: 接入已有的 Agent
description: 把一个原本直接调用的 Agent 改成持久任务来运行：哪些代码不用动，哪些要改，已有的会话怎么办，每个对象的生命周期归谁管。
en_link: /dev/en/docs/durable/integrate
---

你已经有一个能正常工作的 Agent：请求处理代码构建它、调用它、返回回复。现在任务需要比请求活得更久：用户关掉了页面，服务重启了，或者第一条消息还在处理时第二条已经到了。本页在不重写 Agent 的前提下，把这样一个 Agent 接入 Durable。例子里用的是 `HarnessAgent`，最后一节说明 `ReActAgent` 只有一行不同。

本页的程序在 `2.1.0-beta2` 上实际运行过，输出来自这些运行。同样的程序也在 `main`（`2.1.0-SNAPSHOT`）的构建上重新运行过，结果一致。

## 起点

应用里的 Agent 回答订单相关的问题。它有一个自定义工具、内置的文件工具和一个工作区，全部定义都在一个方法里。

`src/main/java/demo/SupportAgent.java`：

```java
package demo;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;

/** The agent of the application. Both entry points build it from here. */
public final class SupportAgent {

    public static class OrderTools {
        @Tool(name = "lookup_order", description = "Return the status of an order")
        public String lookupOrder(
                @ToolParam(name = "order_id", description = "Order number, e.g. 1042")
                        String orderId) {
            return "Order " + orderId + ": shipped on 2026-12-05 with DHL, tracking JD014600";
        }
    }

    public static HarnessAgent.Builder builder() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new OrderTools());
        return HarnessAgent.builder()
                .name("support-assistant")
                .agentId("support-assistant")
                .sysPrompt("You answer customer questions about orders. "
                        + "Keep notes about a customer as Markdown files under notes/. Keep answers short.")
                .model("dashscope:qwen-plus")
                .toolkit(toolkit)
                .disableShellTool()
                .workspace(Path.of("support-workspace"));
    }

    private SupportAgent() {}
}
```

现在应用是直接调用它的。

`src/main/java/demo/DirectCall.java`：

```java
package demo;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import java.util.Arrays;

public class DirectCall {

    // Usage: DirectCall <userId> <sessionId> <message...>
    public static void main(String[] args) {
        String message = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(args[0])
                .sessionId(args[1])
                .build();

        try (HarnessAgent agent = SupportAgent.builder().build()) {
            Msg reply = agent.call(new UserMessage(message), ctx).block();
            System.out.println(reply.getTextContent());
        }
    }
}
```

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.DirectCall \
  -Dexec.args="alice s1 Tell me where order 1042 is. Also save a note that I prefer DHL."
```

```text
Order 1042 is shipped with DHL (tracking JD014600). I've saved your DHL preference in notes/alice.md.
```

这次调用属于发起它的进程。进程在回复之前停掉，工作就停了，只有应用再次调用时才会继续。

## 哪些不变，哪些要变

| | 直接调用 | 接入 Durable 之后 |
| --- | --- | --- |
| 模型、指令、工具、middleware、权限 | `SupportAgent.builder()` | 同一个方法，不用改 |
| 工作区和文件系统 | 按 builder 上的配置 | 按 builder 上的配置 |
| 谁来构建 Agent | 你的请求处理代码 | 适配器。每次执行都用你提供的工厂构建一次 |
| 身份 | 你用 `userId` 和 `sessionId` 构建 `RuntimeContext` | 你指定一个 `SessionKey(namespace, sessionId)`，`RuntimeContext` 由适配器构建：`namespace` 成为 `userId`，`sessionId` 仍是 `sessionId` |
| 会话存在哪里 | 工作区文件里的 Thread 执行日志 | Durable 后端。适配器会在 builder 上装入自己的日志存储，覆盖你设置的那个 |
| 怎样拿到结果 | `call()` 返回的 `Msg` | Turn 上的 `TurnView`，或 Session 的事件 |
| 实时输出 | `streamEvents()` | `session.subscribeEvents(...)` |
| builder 上声明的本地子 Agent | 在同一个进程里运行 | 不接受。Durable 下的委派使用 Job，见 [Super Agent](/dev/zh/docs/durable/super-agent/index) |

业务代码是不用动的那部分。变的是入口：谁来启动 Agent，以及它的历史存在哪里。

## 添加依赖

版本和 AgentScope 的其他模块保持一致，沿用工程里已有的 `agentscope.version`。本页的程序用 `2.1.0-beta2` 运行，开发版文档的版本约定见[快速开始](/dev/zh/docs/quickstart#版本说明)：

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-durable-adapter-harness-agentscope</artifactId>
    <version>${agentscope.version}</version>
</dependency>
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-durable-jdbc</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

第一个包含 Runtime 和面向 AgentScope Agent 的适配器，第二个包含 SQLite 和 PostgreSQL 后端。

## Durable 入口

`src/main/java/demo/DurableCall.java`：

```java
package demo;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSession;
import io.agentscope.durable.DurableTurn;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;

public class DurableCall {

    // Usage: DurableCall <userId> <sessionId> <requestId> <message...>
    public static void main(String[] args) {
        String message = String.join(" ", Arrays.copyOfRange(args, 3, args.length));

        // 1. The adapter builds the same agent for every invocation.
        var adapter = AgentScopeAdapter.forHarness(binding -> SupportAgent.builder(), Map.of());

        // 2. The backend stores tasks, events and checkpoints. 3. The runtime schedules them.
        try (var backend = LocalBackend.open(Path.of("support-durable"));
                var runtime = DurableRuntime.builder()
                        .backend(backend)
                        .harness("support-assistant", "v1", adapter)
                        .build()) {

            // 4. namespace becomes the agent's userId, sessionId its sessionId.
            SessionKey key = new SessionKey(args[0], args[1]);
            DurableSession session = openSession(runtime, key);

            try (var events = session.subscribeEvents(
                    EventStreamOptions.builder().fromSnapshot().build(),
                    event -> {
                        if (event instanceof SessionStreamEvent.Committed committed) {
                            System.out.println("[event] " + committed.event().type());
                        }
                    })) {
                // 5. Submitting records the task. 6. start() lets this process execute it.
                DurableTurn turn = session.submit(args[2], message);
                runtime.start();

                TurnView result = turn.await(Duration.ofMinutes(2)).toCompletableFuture().join();
                System.out.println("[turn] " + turn.turnId() + " " + result.status());
                System.out.println(result.output().path("content").path(0).path("text").asText());
            }
        }
    }

    private static DurableSession openSession(DurableRuntime runtime, SessionKey key) {
        try {
            return runtime.getSession(key);
        } catch (DurableException e) {
            if (e.code() != DurableException.Code.NOT_FOUND) {
                throw e;
            }
            return runtime.createSession(key, "support-assistant");
        }
    }
}
```

注释里的编号对应每次接入都要做的六件事。

1. **适配器。** `forHarness` 接收的是一个工厂，不是一个 Agent。Runtime 每次需要执行任务的一步时都会调用它，构建 Agent、运行、然后关闭。工厂每次都要返回一个新的 builder，而且要足够轻。第二个参数用来把工具路由到独立的执行器，`Map.of()` 表示所有工具都留在 Agent 内部执行。
2. **后端。** `LocalBackend.open(directory)` 是一个 SQLite 文件加一个存放大对象的目录，适合单机。多实例部署使用 PostgreSQL，见[部署](/dev/zh/docs/durable/deployment)。
3. **Runtime。** `.harness("support-assistant", "v1", adapter)` 用一个名称和一个版本注册 Agent。会话会固定在创建它时使用的定义上。
4. **Session。** 一个 Session 就是一段会话。辅助方法先查找，不存在时才创建。选择 key 时要让 Agent 拿到和以前一样的身份，这里是 `alice` 和 `s1`。
5. **提交。** `submit(requestId, input)` 把任务写入后端后就返回。请求 ID 由你决定，用一个能标识这次用户操作的值，这样 HTTP 请求重试时不会多出一个任务。
6. **启动。** `runtime.start()` 让当前进程执行任务。只负责接收请求的进程可以不调用它，把执行留给别的进程。

`await` 等待 Turn 结束。超时只结束等待，Turn 继续运行。

## 运行

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.DurableCall \
  -Dexec.args="alice s1 req-1 Tell me what I asked you a moment ago, and which carrier I prefer. Check the notes."
```

```text
[event] turn.queued
[event] message.completed
[event] turn.started
[event] run.started
[event] step.started
[event] model.call.started
...
[event] tool.call.updated
...
[event] message.completed
[event] step.ended
[event] run.ended
[turn] turn_a98b1212-dc3e-4216-9563-c361f8c12776 SUCCEEDED
You asked me a moment ago: "Tell me what I asked you a moment ago, and which carrier I prefer. Check the notes."
Your preferred carrier is **DHL**.
```

这些事件就是任务的记录：它进入了队列，被一个进程认领，调用了模型，执行了工具，然后这次 Run 结束。前端也是通过同一个事件流跟进任务的，见[事件流与 SSE](/dev/zh/docs/durable/core/events)。

这个回答反映了两种不同的状态，下一节分别说明。

## 已有的会话怎么办

直接调用和 Durable Turn 用的是同一个用户、同一个会话 ID。结果是：

- **Agent 不记得之前的对话。** 问它刚才用户说了什么，它引用的是当前这条消息。关于 1042 号订单的那次提问记录在直接调用的执行日志里，也就是工作区文件里。Durable Session 把会话保存在后端，是从空开始的。
- **Agent 找到了那条笔记。** `notes/alice.md` 是 `alice/` 目录下的工作区文件。工作区还是 builder 上配置的那个，namespace `alice` 成为了 `userId`，所以 Durable Turn 读到的是同一个目录。

从直接调用到 Durable，会话没有自动迁移，也没有受支持的导入工具。需要事先安排：

- **让旧会话在原来的路径上结束。** 新会话走 Durable，已有的会话继续走直接调用，直到结束。这需要一条按会话决定走哪条路径的规则。
- **把重要的内容当作内容带过去。** 工作区里的文件本来就是共用的，那条笔记就是例子。对于对话本身，在第一个 Durable Turn 里带上一段摘要通常就够了。
- **不要让同一段会话同时走两条路径。** 两条路径各自追加自己的历史，互相看不到对方的消息。

长期记忆、技能、`AGENTS.md` 和其他工作区材料都是文件，和那条笔记一样：只要工作区和用户身份不变，就能重新找到。

## 再提交一次同样的请求

用同样的 `req-1` 把同一条命令再运行一次：

```text
[turn] turn_a98b1212-dc3e-4216-9563-c361f8c12776 SUCCEEDED
You asked me a moment ago: "Tell me what I asked you a moment ago, and which carrier I prefer. Check the notes."
Your preferred carrier is **DHL**.
```

Turn ID 相同，快照之后没有新事件。后端认出了这个请求 ID，返回了已经记录的 Turn，没有调用模型。用同一个请求 ID 提交不同的内容会被拒绝，错误码是 `CONFLICT`。

在同一个 Session 上换一个请求 ID，会话就继续往下走：

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.DurableCall \
  -Dexec.args="alice s1 req-2 Tell me where order 1042 is."
```

```text
...
[turn] turn_36ecd8c8-26a8-4002-9590-43de6a42eb55 SUCCEEDED
Order 1042 was shipped on December 5, 2026, with DHL. Tracking number: JD014600.
```

## 每个对象归谁管，活多久

演示程序在一个 `main` 里打开并关闭了所有东西。服务里，长期存活的对象要保留到服务结束。

| 对象 | 生命周期 | 谁来关闭 |
| --- | --- | --- |
| `SessionBackend` | 整个应用 | 你，在 Runtime 之后关闭。Runtime 不会关闭它 |
| `DurableRuntime` | 整个应用，启动时构建一次 | 你，在停机时关闭 |
| 适配器和它的工厂 | 整个应用 | 不需要关闭 |
| Agent | 一次执行 | 适配器。它用你的工厂构建 Agent，执行结束时关闭 |
| `Model`、HTTP 客户端、工具用到的数据源 | 整个应用 | 你。关闭 Agent 不会关闭模型，所以应当通过工厂共用同一个实例 |
| `DurableSession`、`DurableTurn` | 没有。它们是只保存身份、不保存状态的句柄 | 不需要关闭。在任何请求里都可以用 key 和 Turn ID 重新创建 |
| 事件订阅 | 需要事件的这段时间 | 你，调用 `close()` |

停机时，先停止接收工作，再关闭：

```java
runtime.drain(Duration.ofSeconds(30)); // 不再认领新任务，让正在执行的步骤走到一个已保存的位置
runtime.close();
backend.close();
```

时间用完时 `drain` 返回 `false`。`close` 不会取消已经接受的工作。排队中或进行中的任务留在后端，下一个在同一个后端上启动 Runtime 的进程会继续执行它们。具体哪些会继续、哪些可能执行两次，见[中断与恢复](/dev/zh/docs/durable/recovery)。

放到请求处理代码里，做法是：查找或创建 Session，用客户端传来的请求 ID 调用 `submit`，把 `SessionKey` 和 `turn.turnId()` 存进你自己的业务记录，然后返回。耗时长的任务不要在请求里一直 `await`。之后的请求用 `session.getTurn(turnId).status()` 读取状态，或者跟进事件。

## 如果你的 Agent 是 ReActAgent

只有适配器那一行不同：

```java
var adapter = AgentScopeAdapter.forReAct(
        binding -> ReActAgent.builder().name("assistant").model(model).toolkit(toolkit),
        Map.of());
```

`ReActAgent` 没有工作区，所以也就没有可以重新找到的共用文件。本页的其余内容同样适用。

## 接下来

- [Durable 是怎样组成的](/dev/zh/docs/durable/concepts) — Session、Thread、Turn、Run 以及它们背后的角色
- [Turn 队列与控制](/dev/zh/docs/durable/core/turn-controls) — 对运行中的任务排队、补充要求、暂停和取消
- [交互](/dev/zh/docs/durable/core/interactions) — 等待人来处理的审批
- [搭建第一个 Super Agent](/dev/zh/docs/durable/super-agent/tutorial) — 把工作作为 Job 委派给 Worker
