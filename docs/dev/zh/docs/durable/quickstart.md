---
title: "快速开始"
description: "将 HarnessAgent 接入 DurableRuntime，跟踪一条消息的处理进度，并在重启后找回同一个 Turn。"
en_link: /dev/en/docs/durable/quickstart
---

## 添加依赖

本例用 `LocalBackend` 将执行进度保存在本地 SQLite 数据库中。准备 JDK 17+ 和 Maven，并在项目中引入 Harness 适配器和 JDBC 扩展。

<Accordion title="Maven 依赖（pom.xml）">

将 `agentscope.version` 设为项目使用的 AgentScope 版本。

```xml
<dependencies>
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
</dependencies>
```

</Accordion>

<Accordion title="Java 导入和离线模型（无需 API Key）">

```java
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import reactor.core.publisher.Flux;
```

在 `main` 方法中定义 `model`，然后依次执行第 1 至 4 步。

```java
Model model = new Model() {
    @Override
    public String getModelName() {
        return "offline-quickstart-demo";
    }

    @Override
    public Flux<ChatResponse> stream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        var reply = TextBlock.builder().text("Durable hello").build();
        return Flux.just(ChatResponse.builder().content(List.of(reply)).build());
    }
};
```

</Accordion>

## 1. 创建 Agent 并启动 Runtime

应用启动时，向 `AgentScopeAdapter.forHarness` 传入一个工厂，每次调用都返回新的 `HarnessAgent.Builder`。这里的 `model` 可以是上面的离线模型，也可以是应用已有的模型。

```java
var dataDir = Path.of("durable-quickstart-data").toAbsolutePath();
var backend = LocalBackend.open(dataDir);
var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder()
                .name("quickstart-demo")
                .workspace(dataDir.resolve("workspace"))
                .model(model),
        List.of());

var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("quickstart-demo", "v1", adapter)
        .build();
runtime.start();
```

`harness` 为 Agent 定义指定名称 `quickstart-demo` 和版本 `v1`。调用 `runtime.start()` 后，Runtime 开始领取就绪的任务。

## 2. 创建 Session

用户第一次打开对话时，用命名空间 `demo` 和会话 ID `conversation` 组成 `SessionKey`，再指定由哪个 Agent 处理消息。

```java
var key = new SessionKey("demo", "conversation");
var session = runtime.createSession(key, "quickstart-demo");
```

`createSession` 将会话的主 Thread 绑定到 `quickstart-demo`。用户在这段对话中继续发消息时，沿用同一个 Session。

## 3. 提交请求

用户发送 `hello`。应用为这条消息分配请求 ID `request-1`，调用 `submit`。

```java
var turn = session.submit("request-1", "hello");
String turnId = turn.turnId();
System.out.println("turn=" + turnId);
```

`submit` 返回时，Durable 已保存请求。记下输出的 `turnId`，重启后用它和 `SessionKey` 找回这次请求。

如果提交回执丢失，在同一 Thread 中用原请求 ID 和相同内容重试，会得到原来的 Turn。用户发送新消息时，使用新的请求 ID。

## 4. 订阅事件，跟踪请求进度

用 `turn.subscribeEvents` 只观察这次请求。默认订阅会先读取该 Turn 仍保留的历史事件，再接收后续事件，因此提交后才订阅也能看到入队记录。

```java
var subscription = turn.subscribeEvents(EventStreamOptions.defaults(), event -> {
    if (event instanceof SessionStreamEvent.Committed committed) {
        System.out.println(committed.event().type());
    }
});
```

一次成功请求的关键事件依次是 `turn.queued`（已入队）、`turn.started`（开始执行）和 `turn.succeeded`（已完成）。关闭订阅只会停止接收事件，不会取消 Turn。

用 `await` 确认最终结果。事件回调异步执行，示例退出时可能还没打印 `turn.succeeded`。看到 `status=SUCCEEDED` 就表示请求已成功完成。

```java
try (backend; runtime; subscription) {
    var result = turn.await(Duration.ofSeconds(15)).toCompletableFuture().join();
    System.out.println("status=" + result.status());
}
```

## 5. 重启后恢复同一个 Turn

新进程按第 1 步启动 Runtime，沿用**同一数据目录**、Agent 名称和版本。将第 3 步打印的 Turn ID 作为第一个命令行参数传入。用 `getSession` 和 `getTurn` 找回原请求，无需再次调用 `submit`。

```java
String savedTurnId = args[0];
try (backend; runtime) {
    var key = new SessionKey("demo", "conversation");
    var session = runtime.getSession(key);
    var turn = session.getTurn(savedTurnId);
    var result = turn.await(Duration.ofSeconds(15)).toCompletableFuture().join();
    System.out.println("turn=" + result.turnId() + " status=" + result.status());
    if (result.output() != null) {
        System.out.println(result.output().path("content").path(0).path("text").asText());
    }
}
```

按第 4 步等到请求完成后再重启，会看到**相同的 Turn ID** 和离线模型的答复 `Durable hello`。这次读取的是已保存的结果，模型不会再次被调用。

如果进程退出时请求还在排队，新的 Runtime 会接手执行。可以运行下面的脚本验证这一点。其他中断场景见[中断与恢复](/dev/zh/docs/durable/features/interruption-recovery)。

<Accordion title="运行完整示例，验证重启恢复">

在 AgentScope Java 仓库根目录运行脚本。

```sh
bash agentscope-examples/durable/integrated/quickstart/run.sh
```

脚本第一次只提交请求就退出，第二次启动 Runtime 处理排队的请求，第三次读取已保存的答复 `Durable hello`。三次输出的 `turn` 相同，`modelInvocations` 依次为 `0`、`1`、`0`。

</Accordion>

[在 GitHub 查看完整示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/integrated/quickstart)
