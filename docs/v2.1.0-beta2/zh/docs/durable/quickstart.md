---
title: "快速开始"
description: "创建 Agent 和 Session，提交 Turn、订阅事件，并控制排队或运行中的任务。"
en_link: /v2.1.0-beta2/en/docs/durable/quickstart
---

## 先运行离线示例

为了快速上手，示例采用本地模式，用 SQLite 保存任务，使用离线模型，无需配置数据库服务或模型凭据。准备好 JDK 17 或以上版本和 Maven 后，在仓库根目录执行以下命令。首次运行时使用空数据目录，两次启动共用该目录。

```sh
mvn -B -T1C -pl :agentscope-durable-example-quickstart -am package -DskipTests
quickstart_jar=agentscope-examples/durable/integrated/quickstart/target/agentscope-durable-example-quickstart.jar
for run in 1 2; do
  java -jar "$quickstart_jar" --durable.quickstart.data-directory=./durable-demo
done
```

两次输出应有相同的 `turn` 和 `status=SUCCEEDED`。第一次的 `modelInvocations=1`，第二次为 `0`。第二次提交找回了已经完成的 Turn；执行中接管的行为见[故障恢复](/v2.1.0-beta2/zh/docs/durable/recovery)。

## 把自己的 Agent 接入 Runtime

在应用中引入与当前源码同版本的 `io.agentscope:agentscope-durable-adapter-harness-agentscope` 和 `io.agentscope:agentscope-extensions-durable-jdbc`。下面的方法接收应用已有的 `Model`。工厂每次返回新的 Agent builder，适配器在构建前注入该 Thread 的原生日志。`Map.of()` 表示这里没有需要路由给 Hands 的工具。

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.Model;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

static void runLocal(Path directory, Model model) {
    var adapter = AgentScopeAdapter.forReAct(
            binding -> ReActAgent.builder().name("assistant").model(model), Map.of());
    try (var backend = LocalBackend.open(directory);
            var runtime = DurableRuntime.builder().backend(backend)
                    .harness("assistant", "v1", adapter).build()) {
        var key = new SessionKey("demo", "workspace-review");
        var session = runtime.createSession(key, "assistant");
        try (var events = session.subscribeEvents(
                EventStreamOptions.builder().fromSnapshot().build(),
                event -> {
                    if (event instanceof SessionStreamEvent.SnapshotReset reset) {
                        System.out.println("Turns in snapshot: " + reset.snapshot().turns().size());
                    } else if (event instanceof SessionStreamEvent.Committed committed) {
                        System.out.println(committed.event().type());
                    }
                })) {
            var turn = session.submit("review-1", "Reply with a short greeting.");
            runtime.start();
            var outcome = turn.await(Duration.ofSeconds(60)).toCompletableFuture().join();
            System.out.println(turn.turnId() + " " + outcome.status());
        }
    }
}
```

`createSession` 建立带主 Thread 的会话。`submit` 持久受理任务，`start()` 让 Brain 开始调度。订阅先取得快照，再接收新事件。保存 `SessionKey` 和 `turn.turnId()`，下次请求就能查询原任务。等待超时仅结束这次等待。长期运行的服务在启动时装配并启动一个 Runtime，在服务关闭时释放资源。

## 排队、插话和取消

下面是处理后续用户操作的代码。`session` 属于仍在运行的服务，`savedTurnId` 对应已经开始、尚未结束的长任务。离线示例的短回答通常在用户有机会插话前就已完成。

```java
var active = session.getTurn(savedTurnId);
var followUp = session.submit("summary-2", "Write a follow-up report.");
active.steer("scope-2", "Cover only the failing checks.");
followUp.cancel("cancel-summary-2");
```

同一 Thread 的第二次 `submit` 会排队。`steer` 在原任务下一次可接收输入的推理边界补充指令。此处取消的是队列中的后续报告；若取消活动任务，还需等待已派发工具结清。操作与完成竞争时，重新读取 `active.status()`。提交回执丢失时用原请求 ID 和原输入重试。[Turn 控制](/v2.1.0-beta2/zh/docs/durable/core/turn-controls) · [SSE 与断线重连](/v2.1.0-beta2/zh/docs/durable/core/events)
