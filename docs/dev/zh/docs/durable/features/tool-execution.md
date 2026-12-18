---
title: "工具执行环境"
description: "选择在应用、客户端、作业服务或沙箱中执行工具，了解长任务如何交回结果，以及工具如何从业务阶段恢复。"
en_link: /dev/en/docs/durable/features/tool-execution
---

查询商品信息可以直接调用 Java 方法，拍照需要用户的手机，半小时的回归测试可能要在专用环境中运行。对 Agent 来说，这些都是一次工具调用。**Durable 保存调用和等待它的 Turn，执行方负责访问资源、完成操作并提供结果。** 等待期间即使 Agent 换了实例，结果仍能交回原调用。

## 选择工具执行方式

本页示例使用 `AgentScopeAdapter`。Spring AI 的 `forTools` 和 Spring AI Alibaba 的 `DurableGraphTool` 可以复用 Durable 执行器。普通客户端回调或图内工具需要显式改为执行器路由，才能独立跟踪和恢复。详见[框架适配对照表](/dev/zh/docs/durable/index#框架适配)。

先确定工具需要访问哪里的资源，再看谁能在进程退出后确认原操作的结果。大多数应用可以从进程内工具开始，按需为个别工具配置其他执行方式。

| 接入场景 | 应用要提供什么 | 框架如何接回结果 |
| --- | --- | --- |
| [进程内 Java 方法](#在-agent-进程内执行工具) | `@Tool` 实现和重放策略 | Harness 调用方法并保存结果 |
| [手机拍照](#在客户端执行工具) | 工具 Schema、请求转发和拍摄页面 | `respondTool` 按交互 ID 交付照片 |
| [已有作业服务](#异步执行长周期工具) | 工具契约和服务的启动、查询、取消接口 | `Executor` 跟踪同一次执行 |
| [沙箱命令和文件](#持久-sandbox-绑定) | 操作类型、工作区内容和资源绑定 | 沙箱执行器重连原工作区、查询原操作 |
| [独立执行端](#使用独立的-hands-worker) | 两端一致的契约、执行通道、执行实现和鉴权 | Hands 按执行 ID 受理并回传结果 |
| [多阶段业务工具](#自定义可恢复工具) | 阶段决定、子操作、业务状态和回调 | `defineTool` 让原调用从已保存的阶段继续 |
| [MCP 服务](#接入已有工具和-mcp) | 服务地址、允许的工具和凭据，按需固定工具契约 | Harness 直接调用，或由 `McpExecutor` 交付结果 |

![应用进程内的 HarnessAgent、Toolkit 和 DurableRuntime 如何与客户端、执行器及沙箱协作](/imgs/durable-deployment/tool-execution-zh.svg)

**执行环境和恢复粒度可以分别选择。** 测试可以在沙箱里异步运行，退款工具也可以调用已有的支付服务。接入这些能力时，Hands Worker 是可选组件。

### 准备依赖和示例环境

沿用[快速开始](/dev/zh/docs/durable/quickstart)的 `agentscope-durable-adapter-harness-agentscope` 和 `agentscope-extensions-durable-jdbc`。下列模块使用同一版本，Maven 的 `groupId` 均为 `io.agentscope`。只在使用该能力的进程中添加相应依赖。

| 需要的能力 | 额外的 artifactId | 加在哪里 |
| --- | --- | --- |
| 本地方法、客户端交互、原生 MCP、可恢复阶段、自定义 Executor | 无 | Agent 应用 |
| 沙箱命令与文件操作 | `agentscope-extensions-durable-sandbox` | 构造 `SandboxOperation` 或管理沙箱的一侧 |
| 按契约调用 MCP | `agentscope-extensions-durable-mcp` | 发现工具或创建 `McpExecutor` 的一侧 |
| Worker、按工具分派 | `agentscope-durable-worker` | 同进程 Worker 或独立 Hands |
| SSE 分离示例 | `agentscope-durable-webflux-spring-boot-starter` | 承载私有 HTTP 路由的 Brain |
| RocketMQ 分离部署 | `agentscope-extensions-durable-rocketmq` | Brain 和 Hands |

下面各接入方式分别创建 Runtime。先创建本地存储和工作区路径，再选择一种接法。首次试跑可使用下方的离线模型。接入自己的模型后，保留工具注册代码即可。

```java
var dataDir = Path.of("durable-tools").toAbsolutePath();
var workspace = dataDir.resolve("workspace");
var backend = LocalBackend.open(dataDir);
```

<Accordion title="示例公共导入和离线工具调用模型">

使用 JDK 17+。把导入放在 Java 文件顶部，`demoModel` 放在类中，初始化和运行片段放在 `public static void main(String[] args) throws Exception` 中。离线模型只请求指定工具一次，再回显工具结果。它适合验证调用链。

```java
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.durable.agentscope.NativeToolRecovery;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Flux;
```

```java
static Model demoModel(String name, Map<String, Object> args) {
    return new Model() {
        public String getModelName() { return "offline-tools"; }

        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            var results = messages.stream()
                    .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream()).toList();
            if (results.isEmpty()) {
                var call = ToolUseBlock.builder().id("call-1").name(name).input(args).build();
                return Flux.just(ChatResponse.builder().content(List.of(call)).build());
            }
            var result = results.get(0);
            var text = result.getState() + " " + result.getOutput();
            var reply = TextBlock.builder().text(text).build();
            return Flux.just(ChatResponse.builder().content(List.of(reply)).build());
        }
    };
}
```

</Accordion>

以下示例在命令行使用 `await` 观察结果。服务端可改用[会话事件](/dev/zh/docs/durable/features/session-events)。等待超时只会结束当前观察。离线模型按一个新 Session 中的一次请求设计。独立试跑或更换接入方式时，换用新的数据目录，避免读到上一次的工具结果。验证恢复时保留原目录和标识。应用退出时先调用 `runtime.close()`，再关闭自建的 Worker、连接池和沙箱管理器，最后关闭存储和 `backend`。

## 在 Agent 进程内执行工具

已有的 `@Tool` 方法可以继续放在 Harness 的 `Toolkit` 中。下面的商品查询只读，可以安全地重复执行。

```java
var model = demoModel("lookup", Map.of("sku", "A42"));

class CatalogTools {
    @Tool(name = "lookup", description = "Look up a product name by SKU", readOnly = true)
    public String lookup(@ToolParam(name = "sku", description = "Product SKU") String sku) {
        return Map.of("A42", "Camera").getOrDefault(sku, "Unknown SKU");
    }
}

var adapter = AgentScopeAdapter.forHarness(binding -> {
    var toolkit = new Toolkit();
    toolkit.registerTool(new CatalogTools());
    return HarnessAgent.builder().name("assistant").workspace(workspace)
            .model(model).toolkit(toolkit);
}, List.of()).withNativeToolRecovery(
        Map.of("lookup", NativeToolRecovery.Replay.SAFE), null);
```

再启动 Runtime，创建 Session 并提交请求。可以在输出中看到 `Camera`。后续添加本地工具时，在同一个 `Toolkit` 注册实现即可。

```java
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "v1", adapter).build();
runtime.start();
var session = runtime.createSession(new SessionKey("demo", "catalog-1"), "assistant");
var turn = session.submit("lookup-1", "Look up SKU A42");
var result = turn.await(Duration.ofSeconds(30)).toCompletableFuture().get();
System.out.println(result.status() + " " + result.output());
```

如果进程在方法执行期间退出，Java 调用栈随之消失。已持久化的结果可以直接使用。**只有已派发但缺少结果时，才需要判断能否重做。**

- `SAFE` 允许接管实例使用原调用身份和已批准的参数重新执行。
- `NEVER` 是默认值。对扣款等有副作用的操作，先从业务系统核实结果。无法核实时，Turn 等待授权人员处理。

示例中的 `null` 关闭模型辅助核实。启用 `NativeToolRecovery.ModelCheck` 时，模型提供查询线索，由应用的只读 `EvidenceLookup` 核对独立记录。详见[中断与恢复](/dev/zh/docs/durable/features/interruption-recovery)。

## 在客户端执行工具

用户在电脑上请 Agent 分析现场情况，只有手机能拍照。应用向模型声明 `takePhoto` 的参数，在手机端提供拍摄能力。

```java
var model = demoModel("takePhoto", Map.of());
var photo = ToolSchema.builder().name("takePhoto")
        .description("Ask the user to take a photo on their phone")
        .parameters(Map.of("type", "object", "properties", Map.of()))
        .build();
var adapter = AgentScopeAdapter.forHarness(binding -> {
    var toolkit = new Toolkit();
    toolkit.registerSchema(photo);
    return HarnessAgent.builder().name("assistant").workspace(workspace)
            .model(model).toolkit(toolkit);
}, List.of());
```

```java
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "v1", adapter).build();
runtime.start();
var session = runtime.createSession(new SessionKey("demo", "camera-1"), "assistant");
var turn = session.submit("photo-1", "Take a photo of the scene");
```

这里只注册 Schema，不绑定 Java 方法或自动执行器。调用获准后，Durable 保存一条需要客户端答复的交互，原 Turn 进入等待。

```mermaid
sequenceDiagram
    participant A as Agent
    participant D as DurableRuntime
    participant S as 应用服务
    participant P as 手机
    A->>D: 请求 takePhoto
    D->>D: 保存交互，Turn 等待
    D-->>S: interaction.requested
    S->>P: 转发拍摄请求
    P-->>S: 返回照片和交互 ID
    S->>D: turn.respondTool(...)
    D-->>A: 恢复原 Turn，交付照片
```

1. 应用订阅[会话事件](/dev/zh/docs/durable/features/session-events)。收到 `interaction.requested` 后，按用户权限把拍摄请求转给手机。断线重连时，可通过 `turn.answerableInteractions()` 找回未完成的请求。
2. 手机取得相机授权，上传照片并带回原交互 ID。服务端校验用户、Turn、交互类型和文件内容，确认该请求由客户端处理。
3. 服务端用 `respondTool` 交付结果。这里的 `false` 表示工具执行成功，`jpegBase64` 是 JPEG 图片的 Base64 数据。

<Accordion title="怎样取得 interactionId？">

收到事件后从待办中取出原交互，向手机发送 Session、Thread、Turn 和交互 ID。下面只取一个拍照请求。并发时按事件中的交互 ID 精确匹配，避免把照片交给另一次调用。

```java
var request = turn.answerableInteractions().stream()
        .filter(i -> "external_execution".equals(i.kind())
                && "takePhoto".equals(i.call().path("name").asText()))
        .findFirst().orElseThrow();
var interactionId = request.id();
```

</Accordion>

手机回传后，在已鉴权的服务端处理器里用原标识找回 `turn`，`responseRequestId` 由应用为这次答复生成。

```java
var pending = turn.answerableInteractions().stream()
        .filter(i -> i.id().equals(interactionId)
                && "external_execution".equals(i.kind())
                && "takePhoto".equals(i.call().path("name").asText()))
        .findFirst().orElseThrow();
var image = new DurableMessages.Image(new DurableMessages.Base64("image/jpeg", jpegBase64));
turn.respondTool(responseRequestId, pending.id(),
        new DurableMessages.ToolResponse(false, List.of(image)));
```

结果保存后，兼容的 Agent 实例会把照片放回原工具调用的位置，继续分析。若提交应答时网络中断，使用相同的 `responseRequestId`、交互 ID 和结果重试，避免要求用户重新拍摄。用户拒绝拍摄时，也可以返回带错误说明的 `ToolResponse`。

## 异步执行长周期工具

一次回归测试需要半小时。让测试服务独立运行作业，Agent 交出执行后就能释放本次推理占用的资源。用户可以关闭页面，稍后回到同一个 Turn 查看报告。

```mermaid
sequenceDiagram
    participant A as Agent 实例 A
    participant D as DurableRuntime
    participant E as 执行方
    participant B as Agent 实例 B
    A->>D: 请求运行测试
    D->>D: 提交调用意图和恢复点
    D->>E: 按 executionId 启动
    E-->>D: 已受理，返回作业标识
    Note over A,D: Turn 等待，实例 A 可以退出
    alt 执行方主动回传
        E-->>D: 按 executionId 交回结果
    else Runtime 查询
        D->>E: 查询原作业
        E-->>D: 返回状态和结果
    end
    D->>D: 保存结果，检查本轮调用是否齐备
    D->>B: 恢复原 Turn
    B->>B: 按调用顺序应用结果，继续推理
```

### 接入自己的作业服务

假设已有 CI 服务可以提交测试并查询进度。应用提供访问该服务的 `TestJobs` 实现。模型只选择测试套件，服务端决定运行哪条命令。下面的接口和方法由应用定义。

| 开发者要实现的操作 | 约定 |
| --- | --- |
| `startOnce` | 校验当前用户是否能运行该套件。用 `executionId` 幂等创建作业，重复请求返回同一个作业号 |
| `lookup` | 用作业号查询。若启动时回包丢失，`handle` 可能为空，此时按 `executionId` 找回原作业 |
| `cancel` | 请求停止并核实状态。无法确认时返回 `ExecutionResult.unknown(...)` |

将服务调用封装成 `io.agentscope.durable.Executor`。示例假定服务支持幂等启动和按执行 ID 查询，取消能力保持关闭。只有能确认停止后才把第三个能力标记设为 `true`。

<Accordion title="实现执行器并用模拟作业服务试跑">

```java
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.Executor;
import io.agentscope.durable.ToolBinding;
```

把接口和静态工厂方法放在类中。生产接入时让 `TestJobs` 使用已授权的服务客户端，按租户和项目校验请求。

```java
interface TestJobs {
    String startOnce(String executionId, String suite);
    ExecutionResult lookup(String executionId, String handle);
    ExecutionResult cancel(String executionId, String handle);
}

static Executor testExecutor(ToolBinding binding, TestJobs jobs) {
    return new Executor() {
        public Capabilities capabilities() { return new Capabilities(true, true, false); }

        public ExecutionResult startExecution(ExecutionRequest request) {
            binding.verify(request);
            var id = request.executionId();
            var suite = request.call().arguments().required("suite").asText();
            var handle = jobs.startOnce(id, suite);
            return new ExecutionResult(ExecutionState.RUNNING, handle, null, null);
        }

        public ExecutionResult query(ExecutionRequest request, String handle) {
            binding.verify(request);
            return jobs.lookup(request.executionId(), handle);
        }

        public ExecutionResult cancel(ExecutionRequest request, String handle) {
            binding.verify(request);
            return jobs.cancel(request.executionId(), handle);
        }
    };
}
```

在 `main` 方法中提供 `jobs`。下面的模拟服务第一次查询就返回成功，便于验证启动和查询两个步骤。

```java
TestJobs jobs = new TestJobs() {
    public String startOnce(String id, String suite) { return "job-" + id; }

    public ExecutionResult lookup(String id, String handle) {
        return new ExecutionResult(ExecutionState.SUCCEEDED, handle,
                DurableJson.value(Map.of("ok", true)), null);
    }

    public ExecutionResult cancel(String id, String handle) {
        return ExecutionResult.unknown("Cancellation not confirmed");
    }
};
```

</Accordion>

**把工具和执行器接起来。** `ToolBinding` 固定名称、版本、执行路由、Schema 和私有目标。`List.of(tests)` 让 Agent 看到 `run_tests`，`.executor(tests.executor(), executor)` 把它的 `ci` 路由连接到实现。`demoModel` 使用模拟输入。

```java
var model = demoModel("run_tests", Map.of("suite", "regression"));
var tests = new ToolBinding("run_tests", "v1", "ci",
        DurableJson.value(Map.of(
                "name", "run_tests", "description", "Run a test suite",
                "parameters", Map.of("type", "object",
                        "properties", Map.of("suite", Map.of("type", "string")),
                        "required", List.of("suite")))),
        DurableJson.value(Map.of()));
var executor = testExecutor(tests, jobs);
var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder().name("tester").workspace(workspace).model(model),
        List.of(tests));
var runtime = DurableRuntime.builder().backend(backend)
        .harness("tester", "v1", adapter).executor(tests.executor(), executor).build();
runtime.start();
var session = runtime.createSession(new SessionKey("demo", "ci-1"), "tester");
var turn = session.submit("ci-1", "Run the regression suite");
```

模拟服务运行后，`turn.taskGraph().tools()` 中的 `run_tests` 应有 `executionId`，最终结果包含 `ok`。

```java
var result = turn.await(Duration.ofSeconds(60)).toCompletableFuture().get();
System.out.println(result.status() + " " + result.output());
```

**跟踪同一次执行。** Runtime 在派发前一起保存调用意图和 Agent 恢复点。执行器用 `executionId` 关联作业，既可直接返回终态，也可返回 `RUNNING` 和作业标识。结果可以经执行通道主动送回，或由 Runtime 通过执行器查询。普通阻塞方法仍会占用执行它的线程。

一轮推理可能同时请求运行测试和获取代码差异。各调用可以乱序完成。等本轮所需结果到齐，Agent 按**模型发起调用的顺序**接收结果，包括失败和拒绝。应用结果时的 Run 和 Step 可以与发起时不同，Turn 和工具调用身份保持不变。

<Accordion title="如何区分作业执行完成和 Agent 已使用结果？">

用 `turn.getToolCall(callId)` 查工具调用，用 `turn.getToolExecution(executionId)` 查外部执行。前者标识 Agent 的请求，后者标识执行方接手的操作。`DISPATCHED` 表示已记录派发尝试，`RUNNING` 表示已观察到运行。结果保存后，`applied` 表明 Agent 是否已经应用结果。应用确认与包含该结果的恢复点一起提交。

自定义 `Executor` 应通过 `capabilities()` 如实声明幂等启动、按执行 ID 查询、取消和输出能力。网络超时无法证明作业不存在。结果或取消状态无法确认时应保留 `UNKNOWN`，避免重复启动。实时进度只用于展示，需要事后下载的报告应在最终结果中返回制品引用。

</Accordion>

如果需要先答复用户，稍后再由后台任务单独跟进，可使用[独立运行的 Job](/dev/zh/docs/durable/applications/super-agent#独立运行的-job)。

## 在 Sandbox 中执行工具

测试命令需要访问源代码、依赖和测试报告。Durable 保存执行记录，Sandbox 保存工作区并运行命令。**要在换实例后取回报告，接管方还需要能访问原来的沙箱和文件。**

### 运行跨进程示例

准备 JDK 17+、Maven、POSIX shell 和 Python 3，在仓库根目录运行[沙箱示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/integrated/tool-in-sandbox)。

```sh
bash agentscope-examples/durable/integrated/tool-in-sandbox/run.sh
```

脚本先后启动两个 JVM，使用离线模型和本地沙箱。对照输出中的 `turn` 和 `resource`，两次应完全相同。

| 阶段 | Turn | 命令 | 可以观察到的结果 |
| --- | --- | --- | --- |
| `START` | `WAITING` | `RUNNING` | 第一个 JVM 退出，命令继续运行，工作区保留 |
| `RESUME` | `SUCCEEDED` | `SUCCEEDED` | 第二个 JVM 接回结果，模型答复 `Sandbox result applied: recovered`，示例随后清理沙箱 |

<Warning>
`LocalSandboxClient` 使用宿主机权限运行命令，仅适合在可信的开发环境中体验。生产环境需要隔离时，请选择具备相应隔离能力的沙箱服务。
</Warning>

### 持久 Sandbox 绑定

**1. 选择操作和工作区。** `SandboxOperation.EXEC.bind(...)` 创建模型可见的工具契约。`SandboxBindings.Binding` 标识命令实际运行的资源，由命名空间、资源 ID、版本和配置组成。应用通过 `WorkspaceSpec` 准备初始文件，并为每个已授权的 Session 选择工作区。下面只服务于 `demo/tests-1`，使用离线模型运行固定脚本。

<Accordion title="Sandbox 示例的额外导入">

```java
import io.agentscope.durable.DurableJson;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.extensions.durable.sandbox.LocalSandboxClient;
import io.agentscope.extensions.durable.sandbox.SandboxBindings;
import io.agentscope.extensions.durable.sandbox.SandboxOperation;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.layout.FileEntry;
```

</Accordion>

```java
var model = demoModel("run_tests", Map.of("command", "python3 check.py"));
var tests = SandboxOperation.EXEC.bind(
        "run_tests", "v1", "sandbox", "Run a command in the test workspace");
var records = JdbcRecordStore.sqlite(dataDir.resolve("sandbox.db"));
var local = new LocalSandboxClient(dataDir.resolve("sandboxes"));
var spec = new WorkspaceSpec();
spec.getEntries().put("check.py", new FileEntry("assert 2 + 2 == 4\nprint('PASS')\n"));
var environment = new SandboxBindings.Binding(
        "demo", "tests-1", "v1", DurableJson.value(Map.of("provider", "local")));
var sandboxes = SandboxBindings.builder()
        .stateStore(records)
        .resolver(binding -> local.target(spec))
        .build();
sandboxes.start();
var executor = sandboxes.executor(environment, tests);
```

**2. 注册并验证。** 在 Adapter 中声明 `tests`，在 Runtime 上注册对应的执行器。请求完成后，输出应包含 `PASS` 和退出码 `0`。`sandboxes.status(environment)` 可以查看资源 ID 和就绪状态。

```java
var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder().name("tester").workspace(workspace).model(model),
        List.of(tests));
var runtime = DurableRuntime.builder().backend(backend)
        .harness("tester", "v1", adapter).executor(tests.executor(), executor).build();
runtime.start();
var session = runtime.createSession(new SessionKey("demo", "tests-1"), "tester");
var turn = session.submit("tests-1", "Use run_tests to run python3 check.py");
System.out.println(turn.await(Duration.ofMinutes(1)).toCompletableFuture().get().output());
System.out.println(sandboxes.status(environment));
```

首次执行时，`SandboxBindings` 记录资源身份并创建环境。恢复时，它根据绑定重新连接原环境，校验物理身份和工作区标记。使用本地适配器时，两个进程必须能访问同一文件系统。目录丢失后，创建一个空目录无法恢复原命令。

**3. 按需增加工具。** 每个操作单独调用 `.bind(...)`，将得到的契约加入同一 Adapter。用 `sandboxes.executor(environment, binding)` 为每个操作创建执行器。直接注册时为不同执行器使用不同路由，多个操作共享工作区时使用同一 `environment`。

| SandboxOperation | 模型传入的参数 | 执行结果 |
| --- | --- | --- |
| `EXEC` | `command`，可选 `timeout_seconds` | 输出、退出码和截断标记。默认超时 30 秒，半小时任务应显式设置更长的超时 |
| `UPLOAD` | `path`、Base64 格式的 `content` | 写入工作区并返回路径 |
| `DOWNLOAD` | `path` | 返回文件路径和 Base64 内容 |
| `PUBLISH` | `path` | 导出内容、字节数和 SHA-256。由应用保存到制品库并生成下载链接 |

<Accordion title="如何在同一沙箱同时提供命令和文件工具？">

在第 1 步后，用下面的代码替换第 2 步的 Adapter 和 Runtime 配置。`run_tests` 在 `sandbox` 路由执行，`read_report` 在 `sandbox-files` 路由读取同一工作区的文件。

```java
var download = SandboxOperation.DOWNLOAD.bind(
        "read_report", "v1", "sandbox-files", "Read the test report");
var files = sandboxes.executor(environment, download);
var adapter = AgentScopeAdapter.forHarness(
        b -> HarnessAgent.builder().name("tester").workspace(workspace).model(model),
        List.of(tests, download));
var runtime = DurableRuntime.builder().backend(backend)
        .harness("tester", "v1", adapter)
        .executor(tests.executor(), executor)
        .executor(download.executor(), files).build();
runtime.start();
```

可将第 1 步的模型改成 `demoModel("read_report", Map.of("path", "check.py"))`。沿用第 2 步的 Session 提交一次读取文件的请求，检查返回的 `path` 和 Base64 内容。真实测试要先让命令把报告写入工作区，再让模型读取报告路径。

</Accordion>

`EXEC` 可以执行任意传入的命令。使用真实模型时，在执行端限制命令、路径和权限。下节给出了只允许执行 `python3 check.py` 的做法。已有稳定的 Harness `Sandbox` 连接时，也可使用 `new DirectSandboxExecutor(sandboxId, sandbox)`，由应用重连原实例，并使用执行器支持的操作名，如 `sandbox.exec`。

<Accordion title="如何预热、重连和回收沙箱？">

- **准备环境。** `resolver` 解析配置和凭据，返回目标。由框架控制创建时机。可在 Session 准入时调用 `requestPreparation(binding)` 预热，`start()` 处理持久化队列，也可由宿主调用 `tickPreparation()`。Worker 在沙箱就绪后才记录首次派发。
- **恢复连接。** 云环境可使用 `Target.using(client, workspace, options, physicalIdentity)`，配置保活和幂等销毁。创建结果不确定时，授权宿主可用 `reconcileCreation` 提交独立核实的原连接证据。用 `protect(encrypt, decrypt)` 加密连接状态，避免在绑定中存放明文凭据。
- **释放资源。** `requestDeletion(binding)` 记录删除意图并拒绝新的启动。通过 `.canDelete(...)` 确认所有共享该绑定的 Session 和执行均已结束，才允许删除。默认拒绝删除。等待期间仍可查询和取消原操作。`close()` 停止维护、释放连接缓存，沙箱仍保留。

</Accordion>

## 使用独立的 Hands Worker

当测试只能在企业内网运行，或需要单独管理凭据、并发和算力时，可以把执行端部署为 Hands Worker。此时调用 Agent、做权限判断并推进 Turn 的一侧称为 Brain。

![Brain 通过执行通道派发工具，Hands 在目标环境执行并按原执行 ID 回传结果](/imgs/durable-deployment/brain-and-hands-zh.svg)

| 装配方式 | Runtime 连接到哪里 | 适用场景 |
| --- | --- | --- |
| 直接接入 | `Executor` | 已有作业服务或可直接访问沙箱 |
| 同进程 Worker | `worker.localExecutor()` | 需要独立的执行记录和调度，仍由一个应用部署 |
| 独立 Hands Worker | SSE 或 MQ 执行通道 | 执行端需要单独的网络、凭据或扩缩容策略 |

<Accordion title="同进程 Worker 如何替换直接注册？">

保留上一节的 `adapter`、`tests`、`executor`，用下面的代码替换创建和启动 Runtime 的部分。引入 `io.agentscope.durable.worker.WorkerRuntime`。Worker 在 `hands.db` 保存执行记录，Runtime 仍通过原来的工具路由派发。

```java
var handsRecords = JdbcRecordStore.sqlite(dataDir.resolve("hands.db"));
var worker = WorkerRuntime.builder().recordStore(handsRecords)
        .executor(tests.executor(), executor).build();
var runtime = DurableRuntime.builder().backend(backend)
        .harness("tester", "v1", adapter)
        .executor(tests.executor(), worker.localExecutor()).build();
worker.start();
runtime.start();
```

</Accordion>

### 将沙箱工具部署到独立的 Hands

以 SSE 为例，保留上节的 HarnessAgent 和 `check.py`。Brain 把调用发往 `hands` 路由，Hands 根据 Session 选择工作区。开发者要在两侧配置以下内容。

| 位置 | 应用提供什么 | 使用的 API |
| --- | --- | --- |
| 两端共享 | 完全一致的工具名、版本、路由、Schema 和目标 | `ToolBinding`，可放在共享模块或版本化 JSON 中 |
| Brain | 模型、Agent、会话存储、私有 HTTP 路由和访问策略 | `forHarness`、`SseHandsExecutor`、`web.hands` |
| Hands | 持久执行账本、环境和凭据、工具实现、准入规则 | `HandsToolResolver`、`SseHandsWorker`、`authorizeStart` |

<Accordion title="用仓库里的两个进程验证 SSE 通道">

在仓库根目录构建 [SSE 沙箱示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/brain-hands/sse-sandbox-tests)。环境要求与上面的本地沙箱相同。

```sh
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh --compile-only
```

终端一启动 Brain。

```sh
java -jar agentscope-examples/durable/brain-hands/sse-sandbox-tests/target/agentscope-durable-example-sse-sandbox-tests-brain.jar
```

看到 `Brain listening at http://127.0.0.1:8088/hands/` 后，在两分钟内从终端二启动 Hands。

```sh
java -jar agentscope-examples/durable/brain-hands/sse-sandbox-tests/target/agentscope-durable-example-sse-sandbox-tests-hands.jar
```

仓库示例用离线 ReAct Agent 调用 `run_tests`，执行内置的 `calculations.py`。Brain 打印 `2 passed.` 和 `Test passed.` 后退出。按 Ctrl+C 关闭 Hands。

</Accordion>

**1. 两端共用一份工具声明。** 将下面的字段放在共享类中，两侧引入同一个 `tests`。把路由从 `sandbox` 改为 `hands` 时，两个进程要同时使用新声明。

```java
static final ToolBinding tests = SandboxOperation.EXEC.bind(
        "run_tests", "v1", "hands", "Run the workspace test suite");
```

<Accordion title="两端用到的额外导入，按进程选用">

```java
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.http.SseHandsExecutor;
import io.agentscope.durable.worker.HandsToolResolver;
import io.agentscope.durable.worker.SseHandsWorker;
import io.agentscope.extensions.durable.webflux.DurableWebFlux;
import java.net.URI;
import java.util.Optional;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
```

</Accordion>

<Accordion title="2. Brain 注册远端执行器并挂载私有路由">

在 Spring Boot WebFlux 配置类中提供 `SessionBackend` 和 `Model` Bean。单机可用 `LocalBackend.open(dataDir)` 和 `demoModel("run_tests", Map.of("command", "python3 check.py"))`。使用 `server.address=127.0.0.1` 和 `server.port=8088` 限制本地监听地址。`SseHandsExecutor` 需要能直接访问持久存储的 Backend。

```java
@Bean
SseHandsExecutor handsTransport() {
    return new SseHandsExecutor();
}

@Bean(initMethod = "start", destroyMethod = "close")
DurableRuntime testerRuntime(SessionBackend backend, SseHandsExecutor remote, Model model) {
    var adapter = AgentScopeAdapter.forHarness(
            b -> HarnessAgent.builder().name("tester").workspace(Path.of("workspace")).model(model),
            List.of(tests));
    return DurableRuntime.builder().backend(backend)
            .harness("tester", "v1", adapter).executor(tests.executor(), remote).build();
}
```

把同一个 `remote` 挂到 `/hands/`。下面的鉴权只适合本机示例。生产环境使用私有地址和 TLS，并在每次请求上校验 Worker 身份和 Session 权限。

```java
@Bean
RouterFunction<ServerResponse> handsRoutes(DurableWebFlux web, SseHandsExecutor remote) {
    return web.hands("/hands/", remote, (request, operation, session) -> {
        var address = request.remoteAddress().orElseThrow(SecurityException::new).getAddress();
        if (address == null || !address.isLoopbackAddress()
                || session != null && !"demo".equals(session.namespace())) {
            throw new SecurityException("Local demo only");
        }
    });
}
```

</Accordion>

<Accordion title="3. Hands 选择工作区、限制命令并连接 Brain">

在 Hands 进程中用自己的 `dataDir` 和上节的 `WorkspaceSpec` 初始化 `records` 和 `sandboxes`。这里给出完整的本地初始化。独立部署时，同一 Hands 池的副本应共享执行账本和可恢复的工作区。

```java
var records = JdbcRecordStore.sqlite(dataDir.resolve("sandbox.db"));
var local = new LocalSandboxClient(dataDir.resolve("sandboxes"));
var spec = new WorkspaceSpec();
spec.getEntries().put("check.py", new FileEntry("assert 2 + 2 == 4\nprint('PASS')\n"));
var sandboxes = SandboxBindings.builder()
        .stateStore(records)
        .resolver(binding -> local.target(spec))
        .build();
sandboxes.start();
```

`authorize` 检查每条命令的契约和租户。`authorizeStart` 检查新操作的实际参数，不符合要求时返回拒绝原因。端点末尾保留 `/`。生产中可通过 `.transport(client, headers)` 提供认证信息。

```java
var resolver = new HandsToolResolver(Map.of(tests, request -> {
    var session = request.session();
    var resource = new SandboxBindings.Binding(
            session.namespace(), session.sessionId(), "v1", DurableJson.value(Map.of()));
    return sandboxes.executor(resource, tests);
}));
var worker = SseHandsWorker.builder(
        URI.create("http://127.0.0.1:8088/hands/"), tests.executor(), records, resolver)
        .authorize(command -> {
            var request = command.request();
            tests.verify(request);
            if (!"demo".equals(request.session().namespace())) throw new SecurityException();
        })
        .authorizeStart(request -> DurableJson.value(Map.of("command", "python3 check.py"))
                .equals(request.call().arguments())
                ? Optional.empty() : Optional.of("Only python3 check.py is allowed"))
        .build();
worker.start();
```

`start()` 在后台连接 Brain。由应用托管 Worker，保持进程运行，关闭时调用 `worker.close()`。

</Accordion>

**4. 验证调用。** 启动两个进程后，在 Brain 上获取 `DurableRuntime` Bean，沿用上一节的 `createSession` 和 `submit` 提交测试请求。Hands 进程应出现沙箱工作区，Brain 的工具结果应包含 `PASS`。若一直等待，先核对两端 `tests.digest()`、路由名和端点，再检查授权和 Worker 连接。

**使用 RocketMQ 时**，保留契约与选择执行器的逻辑。Brain 在相同路由注册 `RocketMqRemoteExecutor`，Hands 将 `resolver` 交给 `RocketMqWorker.builder().resolver("hands", resolver)`。两侧配置同一 MQ 命名空间和各自的客户端凭据。参见[装配 Brain 与 Hands](/dev/zh/docs/durable/deployment/sse-and-mq#装配-brain-与-hands)和[分离部署](/dev/zh/docs/durable/deployment/brain-and-hands)。

## 自定义可恢复工具

客户端拍完照就能交付最终结果。退款的流程更长，银行受理后还需要等待回执、核对退款单，超时后还要主动查询。用 `defineTask` 描述这些阶段，用 `defineTool` 把阶段绑定到 Agent 的一次工具调用。整个过程属于原 Turn，无需单独启动工作流。

| 当前阶段 | 工具做什么 | 下次从哪里继续 |
| --- | --- | --- |
| `start` | 请求提交退款，保存退款单号 | 提交操作结束后进入 `submitted` |
| `submitted` | 确认银行已受理，写入 `WAITING_BANK` | 收到回执或等待满四小时后进入 `verify` |
| `verify` | 有回执就核对，超时则查询原退款单 | 有回执时返回结果，发起查询后进入 `report` |
| `report` | 核对查询结果 | 交付成功、拒绝或尚未确认的结果 |

### 1. 声明工具、子操作和业务状态

业务系统已经创建退款单 `R42`。模型只需提供单号，金额、归属和可退条件由支付服务核验。以下代码沿用快速开始的 Harness 和存储配置。

<Accordion title="退款示例所需的 Java 导入">

```java
import io.agentscope.core.model.ToolSchema;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.Executor;
import io.agentscope.durable.ThreadState;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.durable.agentscope.DurableTool;
import io.agentscope.harness.agent.HarnessAgent;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
```

</Accordion>

```java
record RefundState(String refundId, String status) {}
var latest = ThreadState.defineState("latestRefund", "1", RefundState.class,
        new RefundState("", "NONE"));
Map<String, Object> parameters = Map.of(
        "type", "object",
        "properties", Map.of("refundId", Map.of("type", "string", "minLength", 1)),
        "required", List.of("refundId"), "additionalProperties", false);
var schema = ToolSchema.builder().name("refund")
        .description("Process an existing refund request by ID")
        .parameters(parameters).build();
Function<String, ToolBinding> operation = name -> new ToolBinding(
        name, "v1", "bank", DurableJson.value(Map.of("name", name, "parameters", parameters)),
        DurableJson.value(Map.of()));
var submit = operation.apply("submitRefund");
var lookup = operation.apply("queryRefund");
```

`latestRefund` 保存这个 Thread 最近处理的退款，后续 Turn 也能读取。每次工具调用另有自己的私有 checkpoint，用来记住这次操作的单号。`submitRefund` 和 `queryRefund` 只供退款工具调用。

### 2. 定义阶段以及每次提交的决定

```java
var task = DurableTool.defineTask("refund", "v1", ctx -> {
    var state = ctx.state(latest);
    return switch (ctx.phase()) {
        case "start" -> {
            var id = ctx.arguments().required("refundId").asText();
            yield DurableTool.call("submitted", id, "submit", submit.name(),
                    Map.of("refundId", id));
        }
        case "submitted" -> {
            if (ctx.execution().state() != ExecutionState.SUCCEEDED) {
                yield DurableTool.fail("Refund submission not confirmed");
            }
            var id = ctx.checkpoint().asText();
            ctx.write(latest, state.revision(), new RefundState(id, "WAITING_BANK"));
            yield DurableTool.await("verify", id, "x.refund." + id,
                    ctx.now() + Duration.ofHours(4).toMillis());
        }
        case "verify", "report" -> {
            var id = ctx.checkpoint().asText();
            if (ctx.timedOut()) {
                yield DurableTool.call("report", id, "query", lookup.name(),
                        Map.of("refundId", id));
            }
            var receipt = ctx.signal() != null ? ctx.signal().value()
                    : ctx.execution().result();
            boolean valid = (ctx.signal() != null
                    || ctx.execution().state() == ExecutionState.SUCCEEDED)
                    && receipt != null && id.equals(receipt.path("refundId").asText());
            var status = valid ? receipt.path("status").asText() : "UNCONFIRMED";
            if (!List.of("SUCCEEDED", "REJECTED").contains(status)) {
                status = "UNCONFIRMED";
            }
            ctx.write(latest, state.revision(), new RefundState(id, status));
            yield "SUCCEEDED".equals(status) ? DurableTool.complete("Refund " + id + " succeeded")
                    : DurableTool.fail("Refund " + id + " " + status);
        }
        default -> throw new IllegalStateException(ctx.phase());
    };
});
var refund = DurableTool.defineTool(schema, task, submit, lookup);
```

`call` 先记录操作意图和下一阶段，再由执行器派发。`submit` 和 `query` 分别标识父调用内的两次子操作。恢复时，`ctx.execution()` 给出相应子操作的结果。这里只把提交操作成功解释为银行已受理，最终退款状态取自回执或查询。

在 `submitted` 返回 `await` 时，框架在**同一次提交**中保存以下内容。

| 数据 | 本例的值 | 用途 |
| --- | --- | --- |
| 下一阶段和私有 checkpoint | `verify`、`R42` | 接管实例知道从哪里继续、核对哪张退款单 |
| 等待条件 | `x.refund.R42` 和四小时后的绝对时间 | 匹配到信号或到期即可唤醒 |
| Thread 业务状态 | `latestRefund = {refundId: "R42", status: "WAITING_BANK"}` | 其他 Turn 和有权限的应用可以查询 |

如果匹配的信号和超时同时可见，优先处理信号。只有超时才调用 `queryRefund`。查询未能确认结果时，示例返回 `UNCONFIRMED`，由业务方核实原单。

不需要等待时，用 `next(phase, checkpoint)` 直接推进。`complete` 和 `fail` 分别把成功或错误结果交回 Agent，模型仍可以继续推理。阶段提交前发生中断时，该阶段可能再次执行。支付服务应校验调用权限，按退款单号幂等处理，并支持查询原操作。

### 3. 在 HarnessAgent 和 DurableRuntime 中注册

`AgentScopeAdapter` 把 `refund` 暴露给模型。Runtime 把两个子操作都交给 `bank` 路由上的 `bankExecutor`。实际接入时，执行器负责核验工具契约、访问支付系统和关联外部操作。

<Accordion title="本地体验可使用模拟银行执行器">

下面的执行器模拟受理和查询成功，方便验证两个分支。它不发起真实支付。把这段代码放在创建 Runtime 之前。

```java
var bankExecutor = new Executor() {
    public Capabilities capabilities() { return new Capabilities(true, true, false); }

    public ExecutionResult startExecution(ExecutionRequest r) {
        return query(r, r.executionId());
    }

    public ExecutionResult query(ExecutionRequest r, String handle) {
        boolean sending = submit.name().equals(r.call().name());
        (sending ? submit : lookup).verify(r);
        var id = r.call().arguments().required("refundId").asText();
        var reply = Map.of("refundId", id, "status", sending ? "ACCEPTED" : "SUCCEEDED");
        return new ExecutionResult(ExecutionState.SUCCEEDED, handle, DurableJson.value(reply), null);
    }

    public ExecutionResult cancel(ExecutionRequest r, String handle) {
        return query(r, handle);
    }
};
```

</Accordion>

```java
var model = demoModel("refund", Map.of("refundId", "R42"));
var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder().name("support").workspace(workspace).model(model),
        List.of()).withDurableTools(refund);
var runtime = DurableRuntime.builder().backend(backend)
        .harness("support", "v1", adapter).executor("bank", bankExecutor).build();
runtime.start();
```

实例 A 创建 Session 并提交请求。记录原 Thread 和 Turn 的标识，以便回调处理器找到它们。

```java
var key = new SessionKey("demo", "refund-42");
var turn = runtime.createSession(key, "support").submit("request-1", "Process refund R42");
var threadId = turn.threadKey().threadId();
var turnId = turn.turnId();
```

当模型调用 `refund` 且银行已受理时，原 Turn 等待回执。此时实例 A 可以退出。业务系统需要保存退款单号到 Session、Thread 和 Turn 的映射。

### 4. 在另一个实例上接收回执

实例 B 用相同的 Agent 和工具版本、执行路由以及可访问原记录的 Backend 启动 Runtime，下面称为 `replacement`。业务服务校验银行回调的签名、单号和归属后，向**原 Turn** 提交信号。

```java
var thread = replacement.getSession(key).getThread(threadId);
var sameTurn = thread.getTurn(turnId);
sameTurn.signal("event-R42-1", "x.refund.R42",
        DurableJson.value(Map.of("refundId", "R42", "status", "SUCCEEDED")));
```

`event-R42-1` 是本次回调请求的稳定 ID。重复投递时沿用该 ID。Runtime 调度可用的实例，从 `verify` 读取 checkpoint 和回执。它会核对 `R42`，写入业务状态并交付工具结果。此时无需再次 `submit` 或调用 `resume`。

`signal` 返回时，工具可能仍在等待调度。订阅 `tool.call.updated`，根据父调用的 `callId` 观察阶段和状态变化，也可以直接读取业务状态和调用关系。

```java
var state = thread.state(latest);
System.out.println(state.value());
var graph = sameTurn.taskGraph();
graph.tools().forEach(tool -> System.out.printf(
        "%s call=%s parent=%s phase=%s status=%s%n",
        tool.name(), tool.callId(), tool.parentCallId(), tool.phase(), tool.status()));
```

在实例 A 退出前也可以查看 `turn.taskGraph()`。对比两次查询，就能看出接管实例从哪个阶段继续。

| 观察时机 | 父调用 `refund` 的 phase / status | 已执行的子操作 | `latestRefund` 的状态 |
| --- | --- | --- | --- |
| 等待回执 | `verify` / `WAITING` | `submitRefund` | `WAITING_BANK` |
| 收到成功回执 | `verify` / `SUCCEEDED` | `submitRefund` | `SUCCEEDED` |
| 超时后查到退款成功 | `report` / `SUCCEEDED` | `submitRefund`、`queryRefund` | `SUCCEEDED` |

等待时 `phase` 已经是 `verify`，表示下次执行的位置。两条恢复路径都沿用原来的 `callId`，只提交一次退款。

<Accordion title="哪些状态对应用可见？">

`thread.state(latest)` 返回业务值和修订号。首次读取的修订号为零。`ctx.write` 按读到的修订号更新。业务变更、已用信号的消费和阶段决定一起提交。收到 `x.state.changed` 后可按状态名和版本重读。恢复 Agent 的原生检查点时保留当前业务值，新分叉的 Thread 从初始值开始。

`turn.taskGraph()` 同时展示已完成的调用和当前等待，包含 Run、Step、模型、工具、阻塞原因和子 Turn 引用。工具的 `phase` 标识业务位置，`status` 表示框架执行状态，`waiting` 说明在等什么。`parentCallId` 将子操作关联到父调用。私有 checkpoint 由执行宿主读取。

</Accordion>

## 工具审批与执行 Hooks

提交退款前需要用户确认，返回结果后希望隐藏敏感字段，可以分别配置执行前策略和结果处理器。下面的策略对 `refund` 要求审批。注册 Runtime 时将 `guarded` 传给 `.harness(...)`。

```java
import io.agentscope.durable.agentscope.AgentScopeToolHooks;
```

```java
var guarded = adapter.withToolHooks(new AgentScopeToolHooks(
        "v1", Duration.ofSeconds(2),
        List.of(input -> "refund".equals(input.call().getName())
                ? new AgentScopeToolHooks.Decision(AgentScopeToolHooks.Effect.CONFIRM, null)
                : AgentScopeToolHooks.Decision.allow()),
        List.of(input -> {
            if (!"refund".equals(input.call().getName())) return input.result().getOutput();
            return List.of(TextBlock.builder()
                    .text("Refund outcome: " + input.result().getState()).build());
        })));
```

- **执行前**，策略可改写参数、拒绝或要求确认。原生权限检查仍生效。Adapter 保存审批所依据的决定和实际参数。策略报错或超时会拒绝调用。
- **执行后**，示例中的 `Normalizer` 只向模型返回退款工具的执行状态。业务上需要区分拒绝和待核实时，可返回经过筛选的业务字段。结果进入模型上下文前完成处理，已保存的处理结果可以复用。Hands 账本保留原始结果。

接管实例应使用相同版本和配置的 Hooks。避免在回调中产生额外的外部副作用。参见[权限系统](/dev/zh/docs/building-blocks/permission-system)。

在服务端收到审批答复后，先校验审批人权限、交互 ID 和用户看到的参数。下面的 `approved` 来自用户选择。拒绝时传 `false`。

```java
var approval = turn.answerableInteractions().stream()
        .filter(i -> i.id().equals(interactionId) && "confirmation".equals(i.kind())
                && "refund".equals(i.call().path("name").asText()))
        .findFirst().orElseThrow();
turn.respond(responseRequestId, approval.id(), approved);
```

### 什么时候需要应用主动答复

| 等待原因 | 由谁处理 | 对原 Turn 的操作 |
| --- | --- | --- |
| 用户确认是否允许退款 | 有权限的审批人 | `turn.respond(requestId, interactionId, approved)` 提交决定 |
| 手机已拍照 | 客户端经应用服务 | `turn.respondTool(requestId, interactionId, result)` 交付工具结果 |
| 银行回执到达 | 已验证回调的业务服务 | `turn.signal(requestId, key, value)` 唤醒匹配的工具阶段 |
| 测试作业结束 | 执行通道或 Runtime | 自动交付或查询，客户端无需答复 |
| 用户主动暂停后要求继续 | 有权限的调用方 | `turn.resume(requestId, expectedRevision)` 解除暂停，继续检查原等待条件 |

## 接入已有工具和 MCP

### 将已有 Java 方法部署到 Hands

沿用本地示例的 `CatalogTools`。构建契约时引入 `io.agentscope.durable.agentscope.AgentScopeToolExecutor`，从实际实现提取 Schema。读写契约分别使用 `io.agentscope.durable` 包中的 `ToolBinding` 和 `DurableJson`。部署时，将同一份 `lookup-v1.json` 交给两端。

```java
var toolkit = new Toolkit();
toolkit.registerTool(new CatalogTools());
var lookup = AgentScopeToolExecutor.onHands(toolkit, "lookup", "v1", "hands");
Files.writeString(Path.of("lookup-v1.json"), DurableJson.value(lookup).toString());
```

<Accordion title="两端如何使用同一份 Java 工具契约？">

两端各自读取部署的契约。在 Brain 的 `forHarness` 中传入 `List.of(lookup)`，将 `lookup.executor()` 指向上一节的远端执行通道。模型仍调用 `lookup`，参数仍是 `sku`。

```java
var lookup = DurableJson.convert(
        DurableJson.parse(Files.readString(Path.of("lookup-v1.json"))), ToolBinding.class);
```

在 Hands 注册 Java 实现，将下方 `resolver` 交给 `SseHandsWorker` 或 `RocketMqWorker`。授权策略应检查本工具允许的用户、参数和目录范围，替换沙箱示例中的命令限制。使用 `sku=A42` 验证结果为 `Camera`。

```java
var toolkit = new Toolkit();
toolkit.registerTool(new CatalogTools());
var catalogExecutor = new AgentScopeToolExecutor(
        toolkit, List.of(lookup), Duration.ofSeconds(10));
var resolver = new HandsToolResolver(Map.of(lookup, r -> catalogExecutor));
```

</Accordion>

`onHands` 会把原生工具的 `readOnly` 声明写入绑定。这样，Brain 在计划模式下可以放行 `lookup`，实际调用仍由 Hands 执行。仅提供 Schema 的工具默认不视为只读。常规权限检查仍然生效。

`AgentScopeToolExecutor` 在启动时校验实现和已部署 Schema。Java 方法随 Worker 进程退出而停止。要在重启后查询已提交的操作，请把该操作接到可查询的作业服务或沙箱。

### 选择 MCP 接入方式

| 需求 | 开发者配置 | 谁调用 `listTools` |
| --- | --- | --- |
| Agent 所在进程可以直接访问 MCP | 用 `ToolsConfig` 配置地址、凭据和工具白名单 | Harness 注册客户端时自动发现 |
| 固定工具版本和路由，按执行 ID 跟踪 | 选择工具描述，创建 `ToolBinding` 和 `McpExecutor` | 应用在部署或启动时发现，也可加载已有目录。执行器在调用时还会核对远端描述 |
| 只有 Hands 能访问 MCP | Brain 读取离线契约，Hands 持有连接和凭据 | 部署方或 Hands 获取目录，Brain 无需连接 MCP |

以下两种接法都查询同一个服务。测试工具为 `get_service_status`，参数为 `{"service":"billing"}`，成功时返回 `billing: operational`。

<Accordion title="启动本地 MCP 服务">

从仓库根目录运行[示例服务](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/durable/brain-hands/mcp-tool/status_server.py)，需要 Python 3.10+。保持这个终端运行。以下示例直接连接本地服务，无需 MQ。

```sh
python3 -m venv /tmp/durable-mcp-venv
/tmp/durable-mcp-venv/bin/python -m pip install 'mcp==1.26.0'
/tmp/durable-mcp-venv/bin/python agentscope-examples/durable/brain-hands/mcp-tool/status_server.py
```

</Accordion>

<Accordion title="方式一 · 由 Harness 自动发现并执行">

使用公共初始化代码，再加入以下导入。`setEnableTools` 选择远端原名，`setPrefixToolNames(true)` 给模型可见名称加上 `directory__`。工具作为原生 MCP 工具运行，遵循原生权限和恢复策略。

```java
import io.agentscope.harness.agent.tools.McpServerConfig;
import io.agentscope.harness.agent.tools.ToolsConfig;
```

```java
var model = demoModel("directory__get_service_status", Map.of("service", "billing"));
var adapter = AgentScopeAdapter.forHarness(binding -> {
    var server = new McpServerConfig();
    server.setTransport("http");
    server.setUrl("http://127.0.0.1:8765/mcp");
    server.setEnableTools(List.of("get_service_status"));
    server.setPrefixToolNames(true);
    server.setRequired(true);
    var config = new ToolsConfig();
    config.setMcpServers(Map.of("directory", server));
    return HarnessAgent.builder().name("directory").workspace(workspace)
            .model(model).toolsConfig(config);
}, List.of());
var runtime = DurableRuntime.builder().backend(backend)
        .harness("directory", "v1", adapter).build();
runtime.start();
var session = runtime.createSession(new SessionKey("demo", "directory-1"), "directory");
var turn = session.submit("status-1", "Check the billing service");
```

示例服务未声明只读。默认权限下会产生 `confirmation`。收到 `interaction.requested` 后，向有权限的用户展示请求。用事件中的交互 ID、这次答复的请求 ID 和用户决定处理审批。

```java
var pending = turn.answerableInteractions().stream()
        .filter(i -> i.id().equals(interactionId)
                && "confirmation".equals(i.kind())
                && "directory__get_service_status".equals(i.call().path("name").asText()))
        .findFirst().orElseThrow();
turn.respond(responseRequestId, pending.id(), approved);
```

答复后查看结果。若用户拒绝，工具不会执行。

```java
var result = turn.await(Duration.ofSeconds(60)).toCompletableFuture().get();
System.out.println(result.status() + " " + result.output());
```

</Accordion>

### 方式二 · 通过 McpExecutor 交付结果

**1. 发现并选择工具。** 在启动线程中使用 `McpConnections` 借出连接，读取工具目录，选择允许调用的工具。将服务标识和描述固定到 `status`，对模型使用别名 `service_status`。不要将已解析的认证信息放进绑定。

<Accordion title="执行器方式的额外导入">

```java
import io.agentscope.durable.DurableJson;
import io.agentscope.extensions.durable.mcp.McpConnections;
import io.agentscope.extensions.durable.mcp.McpExecutor;
import io.modelcontextprotocol.spec.McpSchema;
```

</Accordion>

```java
var connections = new McpConnections();
var config = DurableJson.value(Map.of(
        "name", "directory", "url", "http://127.0.0.1:8765/mcp",
        "transport", "streamable_http"));
var timeout = Duration.ofSeconds(30);
List<McpSchema.Tool> catalog;
try (var lease = connections.borrow("demo/directory", config)) {
    catalog = lease.client().listTools().block(timeout);
}
var remoteTool = catalog.stream().filter(t -> "get_service_status".equals(t.name()))
        .findFirst().orElseThrow();
var status = McpExecutor.binding("service_status", "v1", "directory",
        DurableJson.value(Map.of("name", "directory")), remoteTool, catalog);
```

**2. 提供连接并注册路由。** 在应用中按租户和服务解析凭据。以下执行器只允许 `demo`，每次调用借用一条连接。`pooled` 在使用后释放借用。应用关闭时先停 Runtime，再调用 `connections.close()`。

```java
var mcp = McpExecutor.pooled(status, request -> {
    if (!"demo".equals(request.session().namespace())) {
        throw new SecurityException("Unknown tenant");
    }
    return connections.borrow("demo/directory", config);
}, timeout);
```

**MCP 别名的默认审批。** 通过 `McpExecutor.binding` 新注册别名时，AgentScopeAdapter 使用发现时保存的工具描述。默认权限模式下，只有 `annotations.readOnlyHint` 为布尔值 `true` 才按只读工具处理。字段缺失或为 `false` 时，Brain 在派发前请求确认。显式拒绝规则仍然生效，Hands 也要校验实际资源权限。已有的原生工具和自定义工具保留自己的权限检查。

<Accordion title="如何让只读 MCP 别名也要求确认？">

在第 3 步创建 `adapter` 后插入此策略。将 `guarded` 传给 `.harness("directory", "v1", guarded)`。收到 `confirmation` 后沿用方式一的审批处理器，把工具名判断改成 `service_status`。

```java
import io.agentscope.durable.agentscope.AgentScopeToolHooks;
```

```java
var guarded = adapter.withToolHooks(new AgentScopeToolHooks(
        "v1", Duration.ofSeconds(2),
        List.of(input -> "service_status".equals(input.call().getName())
                ? new AgentScopeToolHooks.Decision(AgentScopeToolHooks.Effect.CONFIRM, null)
                : AgentScopeToolHooks.Decision.allow()),
        List.of()));
```

</Accordion>

**3. 提交请求并检查结果。** 使用上方的本地示例服务，可直接运行以下代码。

```java
var model = demoModel("service_status", Map.of("service", "billing"));
var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder().name("directory").workspace(workspace).model(model),
        List.of(status));
var runtime = DurableRuntime.builder().backend(backend)
        .harness("directory", "v1", adapter).executor(status.executor(), mcp).build();
runtime.start();
var session = runtime.createSession(new SessionKey("demo", "directory-1"), "directory");
var turn = session.submit("status-1", "Check the billing service");
System.out.println(turn.await(Duration.ofSeconds(60)).toCompletableFuture().get().output());
```

查看 `turn.taskGraph().tools()`，应能看到名为 `service_status` 且带 `executionId` 的调用。普通 MCP 服务若无法查询原操作，断线后仍可能得到 `UNKNOWN`。

<Accordion title="如何复用连接和声明 MCP 恢复能力？">

按租户和服务器设置 `McpConnections` 的连接身份。发现和执行期间持有 Lease，配置轮换后旧连接等最后一个使用者释放再关闭。初始化和退出中的连接也占连接池容量。关闭池后已有借用者可完成调用。

凭据由宿主解析，工具绑定只保存配置引用。连接支持 `streamable_http` 和 `sse`，可以配置 `headers`、`queryParams`、`propagateMeta` 以及 ISO-8601 格式的 `timeout` 和 `initializationTimeout`。

远端可在 `_meta["io.agentscope.durable/execution"]` 声明版本 1 的扩展，提供声明了 `readOnlyHint` 的 `queryTool`、可选的 `cancelTool` 和明确的 `idempotentStart`。发现时冻结主工具和控制工具描述。控制响应须匹配执行身份并通过 Schema 校验。无效观察保持 `UNKNOWN`，受理取消后还需确认操作已经停止。[协议说明](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-durable/protocol/README.md)

</Accordion>

### 在同一 Hands 路由上接入多种工具

如果 MCP 服务只能从内网访问，把 `tools/list` 中选定的描述保存成版本化 JSON。下面使用仓库的 [get_service_status.json](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/durable/brain-hands/mcp-tool/src/main/resources/get_service_status.json)。部署时把文件放在两侧的工作目录。这里的工具没有额外的恢复控制接口。

在两端加入执行器方式的导入和 `io.agentscope.durable.ToolBinding`。如果仅在部署时生成契约，也可以像 Java 工具一样分发序列化后的 `ToolBinding`，让 Brain 只负责加载。

```java
var descriptor = DurableJson.convert(
        DurableJson.parse(Files.readString(Path.of("get_service_status.json"))),
        McpSchema.Tool.class);
var status = McpExecutor.binding("service_status", "v1", "hands",
        DurableJson.value(Map.of("name", "directory")), descriptor, List.of(descriptor));
```

**Brain** 读取 `lookup`、`tests`、`status` 三份契约，均使用 `hands` 路由。用一个远端执行器注册该路由即可。

```java
var adapter = AgentScopeAdapter.forHarness(
        b -> HarnessAgent.builder().name("assistant").model(model).workspace(workspace),
        List.of(lookup, tests, status));
```

**Hands** 用 `hands` 版 `status` 创建 `McpExecutor.pooled(...)`，沿用上文的 `connections`、`config` 和 `timeout`。把 Java 执行器、沙箱和 MCP 执行器放入同一个 `HandsToolResolver`。它先校验工具名、路由和绑定摘要，再选择执行器。

```java
var resolver = new HandsToolResolver(Map.of(
        lookup, r -> catalogExecutor,
        tests, r -> {
            var session = r.session();
            var resource = new SandboxBindings.Binding(session.namespace(),
                    session.sessionId(), "v1", DurableJson.value(Map.of()));
            return sandboxes.executor(resource, tests);
        },
        status, r -> mcp));
```

用这个 `resolver` 替换上面单工具 Worker 的解析器。`authorize` 应按工具名检查对应契约，`authorizeStart` 按工具分别检查命令、服务参数或 SKU。先在 Hands 安装工具和权限，再向 Brain 开放。可对照[通过 RocketMQ Hands 访问 MCP 的示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/brain-hands/mcp-tool)。

**多个执行器如何注册？** 在同一个 Worker 上用 `.executor("ci", ciExecutor).executor("directory", mcp)` 逐个添加固定路由，也可以混用 `.providers(Map.of(...))` 批量添加。重复的路由名会使本次注册失败。若同一路由要按工具绑定或会话选择不同的实现，可单独配置一次 `.resolver(resolver)`。动态解析器与固定路由不能混用。替换实例需提供能解析原路由的配置。

<Accordion title="批量执行时如何选择并发方式？">

批量工具可使用 `BatchExecutor` 选择顺序或有界并行执行。受理时固定模式、并发上限和子调用身份，替换实例沿用原批次，最终结果按清单顺序返回。宿主应逐项授权。

</Accordion>
