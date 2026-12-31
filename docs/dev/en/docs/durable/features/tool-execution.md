---
title: "Tool execution environments"
description: "Run tools in the application, on a client, in a job service, or in a sandbox. Learn how long-running calls return results and how a tool resumes at a saved phase."
zh_link: /dev/zh/docs/durable/features/tool-execution
---

A product lookup can run as a Java method. Taking a photo requires the user's phone. A half-hour regression suite may need its own environment. The Agent requests a tool call in each case. **Durable saves the call and the Turn waiting for it. The execution environment provides access to resources, performs the work, and returns the result.** Another Agent instance can pick up the original call.

## Choose where to run a tool

The examples use `AgentScopeAdapter`. Spring AI `forTools` and Spring AI Alibaba `DurableGraphTool` can reuse Durable executors. Route ordinary client callbacks or graph tools through an executor for independent tracking and recovery. See the [framework comparison](/dev/en/docs/durable/index#framework-adapters).

Start with the resource the tool needs. Then identify who can establish the outcome if the process exits. Most applications can start with in-process tools and choose another option for individual calls.

| Integration | What the application provides | How results return |
| --- | --- | --- |
| [In-process Java method](#run-tools-in-the-agent-process) | An `@Tool` implementation and replay policy | Harness calls the method and saves the result |
| [Phone camera](#run-tools-on-a-client) | Schema, request relay, and capture UI | `respondTool` delivers the photo by interaction ID |
| [Existing job service](#run-long-tools-asynchronously) | A contract and start, lookup, and cancellation APIs | An `Executor` tracks the same execution |
| [Sandbox commands and files](#persistent-sandbox-bindings) | Operation, workspace contents, and resource binding | The sandbox executor reattaches and queries the original operation |
| [Separate execution host](#deploy-an-optional-hands-worker) | Shared contract, transport, implementation, and authorization | Hands accepts work and returns results by execution ID |
| [Multi-phase business tool](#define-a-resumable-tool) | Phase decisions, child operations, business state, and callbacks | `defineTool` resumes the original call at its saved phase |
| [MCP service](#integrate-existing-tools-and-mcp) | Server endpoint, allowed tools, credentials, and optionally a frozen contract | Harness calls the server directly or `McpExecutor` delivers the result |

![HarnessAgent, Toolkit and DurableRuntime in the application, connected to a client, executor and sandbox](/imgs/durable-deployment/tool-execution-en.svg)

**Choose the execution environment and the recovery boundary separately.** A test can run asynchronously in a sandbox. A refund tool can call an existing payment service. Deploying a separate Hands Worker is optional.

### Dependencies and example setup

Start with `agentscope-durable-adapter-harness-agentscope` and `agentscope-extensions-durable-jdbc` from the [quickstart](/dev/en/docs/durable/quickstart). The following Maven modules share the same version and `io.agentscope` group ID. Add each module to the process that uses it.

| Capability | Additional artifactId | Process |
| --- | --- | --- |
| Local methods, client interactions, native MCP, resumable phases, custom executors | None | Agent application |
| Sandbox commands and files | `agentscope-extensions-durable-sandbox` | Host constructing `SandboxOperation` or managing sandboxes |
| Contract-based MCP | `agentscope-extensions-durable-mcp` | Host discovering tools or creating `McpExecutor` |
| Workers and per-tool routing | `agentscope-durable-worker` | Embedded worker or independent Hands |
| SSE split example | `agentscope-durable-webflux-spring-boot-starter` | Brain hosting the private HTTP routes |
| RocketMQ split deployment | `agentscope-extensions-durable-rocketmq` | Brain and Hands |

Each integration creates its own Runtime. Prepare the local backend and workspace path, then choose one integration. Try the offline model below first or keep the same tool registration with your own tool-capable model.

```java
var dataDir = Path.of("durable-tools").toAbsolutePath();
var workspace = dataDir.resolve("workspace");
var backend = LocalBackend.open(dataDir);
```

<Accordion title="Common imports and offline tool-calling model">

Use JDK 17+. Place the imports at the top of the Java file, `demoModel` in the class, and setup and execution snippets in `public static void main(String[] args) throws Exception`. This offline model requests one tool and echoes its result so you can verify the integration.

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

The command-line examples use `await` to observe a result. Servers can subscribe to [Session events](/dev/en/docs/durable/features/session-events). An observation timeout only ends that wait. The offline model handles one request in a fresh Session. Use a new data directory for each independent test or integration to avoid reusing a previous tool result. Keep the directory and IDs unchanged for recovery. At shutdown, call `runtime.close()` first. Close any workers, connection pools, and sandbox managers you created, then close their stores and `backend`.

## Run tools in the Agent process

Keep existing `@Tool` methods in the Harness `Toolkit`. This product lookup is read-only and safe to repeat.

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

Start Runtime, create a Session, and submit a request. Look for `Camera` in the output. To add more local tools, register their implementations in the same `Toolkit`.

```java
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "v1", adapter).build();
runtime.start();
var session = runtime.createSession(new SessionKey("demo", "catalog-1"), "assistant");
var turn = session.submit("lookup-1", "Look up SKU A42");
var result = turn.await(Duration.ofSeconds(30)).toCompletableFuture().get();
System.out.println(result.status() + " " + result.output());
```

If the process exits during a method call, the Java stack is lost. A saved result can be reused. **The replay policy matters when dispatch was recorded but the outcome is missing.**

- `SAFE` allows another instance to repeat the operation with the original call identity and approved arguments.
- `NEVER` is the default. For a charge or another side effect, check the business system first. If the outcome remains uncertain, the Turn waits for an authorized operator.

Passing `null` disables model-assisted checks. With `NativeToolRecovery.ModelCheck`, a model suggests where to look and a read-only `EvidenceLookup` checks independent records. See [Interruption and recovery](/dev/en/docs/durable/features/interruption-recovery).

## Run tools on a client

A user working on a laptop asks the Agent to assess a scene. The camera is on their phone. The application describes `takePhoto` to the model and implements capture on the phone.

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

Register only the schema, leaving the method and automatic executor unbound. Once the call is authorized, Durable saves a pending interaction. The Turn waits for a reply.

```mermaid
sequenceDiagram
    participant A as Agent
    participant D as DurableRuntime
    participant S as Application
    participant P as Phone
    A->>D: Request takePhoto
    D->>D: Save interaction, Turn waits
    D-->>S: interaction.requested
    S->>P: Request a photo
    P-->>S: Photo and interaction ID
    S->>D: turn.respondTool(...)
    D-->>A: Resume the Turn with the photo
```

1. Subscribe to [Session events](/dev/en/docs/durable/features/session-events). On `interaction.requested`, forward the request to an authorized phone. After reconnecting, use `turn.answerableInteractions()` to find outstanding requests.
2. The phone requests camera access and uploads the photo with the original interaction ID. The server checks the user, Turn, interaction type, and file contents, and verifies that the client should handle this call.
3. Deliver the result with `respondTool`. The `false` error flag indicates success. Here, `jpegBase64` contains the Base64-encoded JPEG.

<Accordion title="Where does interactionId come from?">

On the event, find the pending interaction and send the Session, Thread, Turn, and interaction IDs to the phone. This example selects a single photo request. For concurrent requests, match the exact interaction ID from the event.

```java
var request = turn.answerableInteractions().stream()
        .filter(i -> "external_execution".equals(i.kind())
                && "takePhoto".equals(i.call().path("name").asText()))
        .findFirst().orElseThrow();
var interactionId = request.id();
```

</Accordion>

When the phone replies, retrieve `turn` by its original IDs in an authenticated handler. Generate a `responseRequestId` for this reply.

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

Once the result is saved, a compatible Agent instance can insert the image at the original tool call and continue the analysis. If the acknowledgement is lost, retry with the same `responseRequestId`, interaction ID, and result. The user can keep the original photo. If the user declines, return an error `ToolResponse` explaining why.

## Run long tools asynchronously

A regression suite takes half an hour. An independent test service can run the job while the Agent releases its inference capacity. The user can close the page and come back to the same Turn for the report.

```mermaid
sequenceDiagram
    participant A as Agent A
    participant D as DurableRuntime
    participant E as Execution service
    participant B as Agent B
    A->>D: Request tests
    D->>D: Commit intent and checkpoint
    D->>E: Start by executionId
    E-->>D: Accepted, return job handle
    Note over A,D: Turn waits, A can exit
    alt Service pushes the result
        E-->>D: Deliver by executionId
    else Runtime polls
        D->>E: Query the original job
        E-->>D: Return status and result
    end
    D->>D: Save result and check the group
    D->>B: Resume the original Turn
    B->>B: Apply results in call order, reason again
```

### Connect an existing job service

Suppose your CI service can submit and inspect test jobs. Supply a `TestJobs` implementation for that service. The model chooses a test suite and the service selects the command. The application defines the following interface and methods.

| Method to implement | Contract |
| --- | --- |
| `startOnce` | Authorize the requested suite. Create a job idempotently by `executionId` and return the same job ID on retries |
| `lookup` | Query the job ID. If the start response was lost, `handle` may be null. Locate the job by `executionId` |
| `cancel` | Request a stop and verify the outcome. Return `ExecutionResult.unknown(...)` if uncertain |

Wrap the service in an `io.agentscope.durable.Executor`. This example assumes idempotent start and lookup by execution ID. It leaves cancellation disabled. Set the third flag to `true` only if the service can confirm termination.

<Accordion title="Implement the executor and try a simulated service">

```java
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.Executor;
import io.agentscope.durable.ToolBinding;
```

Place the interface and static factory in the class. In production, use an authorized service client and check the tenant and project for each request.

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

Supply `jobs` in `main`. This simulated service succeeds on the first lookup to exercise both start and query.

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

**Wire the tool to its executor.** A `ToolBinding` fixes the name, version, route, schema, and private target. `List.of(tests)` exposes `run_tests` to the Agent. `.executor(tests.executor(), executor)` connects the `ci` route to the implementation. `demoModel` supplies a sample input.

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

With the simulated service, `run_tests` in `turn.taskGraph().tools()` has an `executionId` and the final result contains `ok`.

```java
var result = turn.await(Duration.ofSeconds(60)).toCompletableFuture().get();
System.out.println(result.status() + " " + result.output());
```

**Track the same execution.** Before dispatch, Runtime commits the call intent and the Agent checkpoint together. The executor associates the job with an `executionId`. It can return a terminal result immediately or return `RUNNING` with a job handle. The execution channel can push the result or Runtime can query it through the executor. A blocking method still occupies the thread that runs it.

A single model response might request both a test run and a code diff. Calls can finish in any order. Once all required outcomes are available, the Agent receives them **in the order the model requested them**, including failures and denials. A different Run and Step may apply the results. The Turn and tool call identities stay the same.

<Accordion title="How can I tell whether the Agent has used a finished job's result?">

Use `turn.getToolCall(callId)` for the Agent's request and `turn.getToolExecution(executionId)` for the external operation. `DISPATCHED` marks a recorded dispatch attempt. `RUNNING` means the executor has observed work in progress. After a result arrives, `applied` tells you whether the Agent has incorporated it. The acknowledgement and the checkpoint containing the result commit together.

A custom `Executor` advertises idempotent start, lookup by execution ID, cancellation, and output support through `capabilities()`. A network timeout cannot prove that a job is absent. Keep an uncertain outcome or cancellation at `UNKNOWN` to avoid duplicating work. Treat live progress as a preview and include artifact references in the final result for reports users will need later.

</Accordion>

If the Agent should reply first and follow up later, use a [detached job](/dev/en/docs/durable/applications/super-agent#detached-jobs).

## Run tools in a sandbox

Tests need source code, dependencies, and reports. Durable keeps the execution record. The sandbox hosts the workspace and runs commands. **To retrieve the report after failover, the replacement instance also needs access to the original sandbox and files.**

### Run the cross-process example

With JDK 17+, Maven, a POSIX shell, and Python 3 installed, run the [sandbox example](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/integrated/tool-in-sandbox) from the repository root.

```sh
bash agentscope-examples/durable/integrated/tool-in-sandbox/run.sh
```

The script starts two JVMs in sequence with an offline model and a local sandbox. Check that both output lines show the same `turn` and `resource` values.

| Phase | Turn | Command | What to expect |
| --- | --- | --- | --- |
| `START` | `WAITING` | `RUNNING` | The first JVM exits. The command keeps running and the workspace remains available |
| `RESUME` | `SUCCEEDED` | `SUCCEEDED` | The second JVM retrieves the result. The model replies `Sandbox result applied: recovered` and the example cleans up the sandbox |

<Warning>
`LocalSandboxClient` runs commands with host privileges. Use it only in a trusted development environment. Choose a sandbox service with the isolation guarantees your production deployment requires.
</Warning>

### Persistent Sandbox bindings

**1. Choose an operation and workspace.** `SandboxOperation.EXEC.bind(...)` creates the model-facing contract. `SandboxBindings.Binding` identifies the resource using a namespace, resource ID, version, and configuration. The application supplies initial files in a `WorkspaceSpec` and selects an authorized workspace for each Session. This example serves only `demo/tests-1` and uses the offline model to run a fixed script.

<Accordion title="Additional imports for the sandbox">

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

**2. Register and verify.** Declare `tests` on the adapter and register its executor on Runtime. Look for `PASS` and exit code `0` in the result. Use `sandboxes.status(environment)` to check the resource ID and readiness.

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

On first use, `SandboxBindings` records the resource identity and provisions the environment. On recovery, it reconnects to that environment and checks the physical identity and workspace marker. With the local client both processes need the same filesystem. An empty replacement directory cannot recover a lost command.

**3. Add operations as needed.** Call `.bind(...)` for each operation and add its contract to the same adapter. Create each executor with `sandboxes.executor(environment, binding)`. Give directly registered executors distinct routes. Use the same `environment` for operations that share a workspace.

| SandboxOperation | Arguments from the model | Result |
| --- | --- | --- |
| `EXEC` | `command`, optional `timeout_seconds` | Output, exit code, and truncation flag. The default is 30 seconds. Set a longer timeout for a half-hour suite |
| `UPLOAD` | `path`, Base64 `content` | Writes the file and returns its path |
| `DOWNLOAD` | `path` | Returns the path and Base64 content |
| `PUBLISH` | `path` | Exports content, byte count, and SHA-256. The application stores the artifact and creates a download link |

<Accordion title="How do I expose a command and a file tool in one sandbox?">

After step 1 replace the adapter and Runtime wiring in step 2 with the following. `run_tests` uses the `sandbox` route. `read_report` uses `sandbox-files` to read from the same workspace.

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

For a smoke test, change the step 1 model to `demoModel("read_report", Map.of("path", "check.py"))`. Submit a file request with the Session from step 2 and inspect the returned `path` and Base64 content. For a real report, have the command write it to the workspace before asking the model to read its path.

</Accordion>

`EXEC` can run arbitrary input. Restrict commands, paths, and permissions on the execution host when using a real model. The next section shows how to allow only `python3 check.py`. If you already own a stable Harness `Sandbox` connection, use `new DirectSandboxExecutor(sandboxId, sandbox)`, reconnect to the same resource yourself, and use a supported operation name such as `sandbox.exec`.

<Accordion title="How do I prewarm, reconnect to, and release sandboxes?">

- **Preparation.** The `resolver` resolves configuration and credentials and returns a target. The framework controls creation. To prewarm on Session admission, call `requestPreparation(binding)`. The persistent queue is processed by `start()` or a host calling `tickPreparation()`. The worker records first dispatch once the sandbox is ready.
- **Reconnection.** For cloud resources, use `Target.using(client, workspace, options, physicalIdentity)` with keepalive and idempotent destruction. For an uncertain creation outcome, an authorized host can submit independent evidence of the original connection with `reconcileCreation`. Encrypt connection state with `protect(encrypt, decrypt)` and keep plaintext credentials out of bindings.
- **Release.** `requestDeletion(binding)` records deletion intent and rejects new starts. Configure `.canDelete(...)` to confirm every Session and execution sharing the binding has settled. Deletion is denied by default. Queries and cancellation remain available during the wait. `close()` stops maintenance and drops cached connections while preserving the sandbox.

</Accordion>

## Deploy an optional Hands Worker

When tests need a private network, dedicated credentials, or separate scaling, deploy a Hands Worker in that environment. The component that drives the Agent, checks permissions, and advances the Turn is called the Brain in this topology.

![Brain dispatches a call to Hands, which executes it in the target environment and returns the result by execution ID](/imgs/durable-deployment/brain-and-hands-en.svg)

| Wiring | Runtime connects to | When to use it |
| --- | --- | --- |
| Direct | `Executor` | The application can reach an existing job service or sandbox |
| In-process worker | `worker.localExecutor()` | Separate execution records and scheduling in one application |
| Independent Hands Worker | SSE or MQ transport | Separate networking, credentials, or scaling |

<Accordion title="How do I switch to an in-process worker?">

Keep `adapter`, `tests`, and `executor` from the sandbox example. Replace Runtime construction and startup with this code. Import `io.agentscope.durable.worker.WorkerRuntime`. The worker stores execution records in `hands.db` and Runtime uses the original route.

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

### Deploy a sandbox tool on independent Hands

Keep the HarnessAgent and `check.py` from the previous section. With SSE the Brain routes calls to `hands` and Hands selects a workspace by Session. Configure these components on each side.

| Location | What you supply | APIs |
| --- | --- | --- |
| Shared | Identical tool name, version, route, schema, and target | `ToolBinding` in a shared module or versioned JSON |
| Brain | Model, Agent, Session storage, private HTTP routes, access policy | `forHarness`, `SseHandsExecutor`, `web.hands` |
| Hands | Durable execution ledger, environment and credentials, implementation, admission policy | `HandsToolResolver`, `SseHandsWorker`, `authorizeStart` |

<Accordion title="Verify the SSE transport with two processes">

Build the [SSE sandbox example](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/brain-hands/sse-sandbox-tests) from the repository root. Use the same prerequisites as the local sandbox.

```sh
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh --compile-only
```

Start the Brain in terminal one.

```sh
java -jar agentscope-examples/durable/brain-hands/sse-sandbox-tests/target/agentscope-durable-example-sse-sandbox-tests-brain.jar
```

Once you see `Brain listening at http://127.0.0.1:8088/hands/`, start Hands in terminal two within two minutes.

```sh
java -jar agentscope-examples/durable/brain-hands/sse-sandbox-tests/target/agentscope-durable-example-sse-sandbox-tests-hands.jar
```

The example uses an offline ReAct Agent to call `run_tests` on the bundled `calculations.py`. The Brain prints `2 passed.` and `Test passed.` and exits. Stop Hands with Ctrl+C.

</Accordion>

**1. Share a tool declaration.** Put this field in a shared class and reference the same `tests` on both sides. When moving the route from `sandbox` to `hands`, use the updated declaration in both processes.

```java
static final ToolBinding tests = SandboxOperation.EXEC.bind(
        "run_tests", "v1", "hands", "Run the workspace test suite");
```

<Accordion title="Additional imports to select by process">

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

<Accordion title="2. Register the remote executor and private routes on the Brain">

Supply `SessionBackend` and `Model` beans in a Spring Boot WebFlux service. Locally, use `LocalBackend.open(dataDir)` and `demoModel("run_tests", Map.of("command", "python3 check.py"))`. Set `server.address=127.0.0.1` and `server.port=8088` for this loopback example. `SseHandsExecutor` requires a backend with direct durable storage access.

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

Mount the same `remote` at `/hands/`. The authorizer below is for a loopback demo. In production, use a private endpoint with TLS and check worker identity and Session permissions on each request.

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

<Accordion title="3. Select a workspace, restrict commands, and connect Hands">

Use a separate `dataDir` on Hands for `records` and `sandboxes`. This is the local setup with the same `WorkspaceSpec` as above. Replicas in one Hands pool need shared execution records and access to the original workspaces.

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

`authorize` checks each command's binding and tenant. `authorizeStart` inspects arguments for new operations and returns a denial reason if needed. Keep the endpoint's trailing `/`. Use `.transport(client, headers)` to supply production credentials.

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

`start()` connects in the background. Keep the host process alive and call `worker.close()` on shutdown.

</Accordion>

**4. Verify the call.** After both processes start, obtain the `DurableRuntime` bean on the Brain and submit the sandbox request with `createSession` and `submit` from the previous section. Look for the workspace on Hands and `PASS` in the result on the Brain. If the Turn keeps waiting, compare `tests.digest()`, the route, and endpoint on both hosts, then check authorization and worker connectivity.

**For RocketMQ**, keep the contract and resolver. Register a `RocketMqRemoteExecutor` on the same Brain route. On Hands use `RocketMqWorker.builder().resolver("hands", resolver)`. Configure the same MQ namespace and each side's client credentials. See [Wire Brain and Hands](/dev/en/docs/durable/deployment/sse-and-mq#wire-brain-and-hands) and [split deployment](/dev/en/docs/durable/deployment/brain-and-hands).

## Define a resumable tool

A phone can deliver a photo as the final result. A refund involves more work. Once the bank accepts the request, the tool waits for a receipt, verifies the refund ID, and queries the bank if the receipt is late. Use `defineTask` to describe the phases and `defineTool` to attach them to an Agent tool call. All phases belong to the original Turn. They require no separate workflow.

| Phase | Action | Where execution continues |
| --- | --- | --- |
| `start` | Request submission and save the refund ID | Enter `submitted` when the operation finishes |
| `submitted` | Check acceptance and write `WAITING_BANK` | Enter `verify` when a receipt arrives or four hours pass |
| `verify` | Check the receipt or query the original refund on timeout | Return the result or advance to `report` after the query |
| `report` | Check the query result | Report success, rejection, or an unconfirmed outcome |

### 1. Declare the tool, child operations, and business state

The application has already created refund request `R42`. The model supplies its ID. The payment service verifies ownership, amount, and eligibility. Use the Harness and storage configuration from the quickstart.

<Accordion title="Java imports for the refund example">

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

`latestRefund` holds the most recent refund in this Thread. Later Turns can read it. Each call also has its own private checkpoint for the refund ID it is processing. Only the refund tool can invoke `submitRefund` and `queryRefund` in this configuration.

### 2. Define the decision at each phase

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

`call` records the operation intent and next phase before the executor dispatches the request. The slots `submit` and `query` identify two child operations within the parent call. On re-entry, `ctx.execution()` exposes the corresponding outcome. Successful submission means the bank accepted the request. The receipt or query establishes the final refund status.

When `submitted` returns `await`, the framework saves the following values **in one commit**.

| Data | Value in this example | Purpose |
| --- | --- | --- |
| Next phase and private checkpoint | `verify`, `R42` | Tell a replacement instance where to resume and which refund to check |
| Wait condition | `x.refund.R42` and an absolute deadline four hours away | Wake on the matching signal or the deadline |
| Thread business state | `latestRefund = {refundId: "R42", status: "WAITING_BANK"}` | Let other Turns and authorized applications read the status |

A matching signal takes precedence when both the signal and deadline are visible. Only a timeout triggers `queryRefund`. If the query cannot confirm a final outcome, the example reports `UNCONFIRMED` for reconciliation.

Use `next(phase, checkpoint)` to advance immediately. `complete` and `fail` return success or error to the Agent, which can continue reasoning. A phase may run again after an interruption before commit. The payment service must validate authorization, handle the refund ID idempotently, and support lookup of the original operation.

### 3. Register the tool with HarnessAgent and DurableRuntime

`AgentScopeAdapter` exposes `refund` to the model. Runtime routes both child operations to `bankExecutor` on the `bank` route. In production the executor validates the tool contract, accesses the payment system, and tracks the external operation.

<Accordion title="Use a simulated bank executor locally">

This executor simulates acceptance and a successful lookup so you can try both branches without issuing a payment. Place the code before constructing Runtime.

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

Instance A creates a Session and submits the request. Keep the Thread and Turn identifiers so the callback handler can locate them.

```java
var key = new SessionKey("demo", "refund-42");
var turn = runtime.createSession(key, "support").submit("request-1", "Process refund R42");
var threadId = turn.threadKey().threadId();
var turnId = turn.turnId();
```

When the model calls `refund` and the bank accepts the request, the original Turn waits for the receipt. Instance A can exit. The application needs a durable mapping from the refund ID to the Session, Thread, and Turn.

### 4. Handle the receipt on a replacement instance

Instance B starts a Runtime called `replacement` with the same Agent and tool versions, execution routes, and access to the original backend records. The application verifies the callback signature, refund ID, and ownership before sending a signal to the **original Turn**.

```java
var thread = replacement.getSession(key).getThread(threadId);
var sameTurn = thread.getTurn(turnId);
sameTurn.signal("event-R42-1", "x.refund.R42",
        DurableJson.value(Map.of("refundId", "R42", "status", "SUCCEEDED")));
```

`event-R42-1` identifies this callback request. Reuse it on redelivery. Runtime schedules a compatible instance to read the checkpoint and receipt in `verify`. It checks `R42`, updates business state, and delivers the tool result. No new `submit` or explicit `resume` is needed.

When `signal` returns, the tool may still be waiting for scheduling. Follow `tool.call.updated` for the parent `callId` to see phase and status changes, or read the business state and call graph directly.

```java
var state = thread.state(latest);
System.out.println(state.value());
var graph = sameTurn.taskGraph();
graph.tools().forEach(tool -> System.out.printf(
        "%s call=%s parent=%s phase=%s status=%s%n",
        tool.name(), tool.callId(), tool.parentCallId(), tool.phase(), tool.status()));
```

You can also inspect `turn.taskGraph()` before instance A exits. Compare the two views to see where the replacement picked up the call.

| Observation | Parent `refund` phase / status | Child operations | `latestRefund` status |
| --- | --- | --- | --- |
| Waiting for the receipt | `verify` / `WAITING` | `submitRefund` | `WAITING_BANK` |
| Successful receipt | `verify` / `SUCCEEDED` | `submitRefund` | `SUCCEEDED` |
| Successful lookup after timeout | `report` / `SUCCEEDED` | `submitRefund`, `queryRefund` | `SUCCEEDED` |

The waiting call already shows `verify` as its `phase` because that is where it will resume. Both recovery paths keep the original parent `callId` and submit the refund once.

<Accordion title="What can the application observe?">

`thread.state(latest)` returns the value and revision, starting at revision zero. `ctx.write` uses the revision read by the phase. The state change, consumption of any signal, and phase decision commit together. After `x.state.changed`, read the value again by name and version. Restoring a native Agent checkpoint keeps the current business value. A forked Thread starts with its own initial value.

`turn.taskGraph()` shows completed calls and active waits, including Runs, Steps, models, tools, blockers, and child Turn references. A tool's `phase` identifies the business stage. Its `status` is the framework execution status, and `waiting` identifies the wait condition. `parentCallId` links a child operation to its parent. The execution host reads the private checkpoint.

</Accordion>

## Approvals and execution hooks

A refund may require user approval before submission and redaction before the result reaches the model. Configure a policy and a result normalizer for these two points. The following policy requests confirmation for `refund`. Pass `guarded` to `.harness(...)` when registering the adapter.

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

- **Before execution**, a policy can rewrite arguments, deny a call, or request confirmation. Native permission checks still apply. The adapter saves the decision and actual arguments used for approval. Policy errors and timeouts deny the call.
- **After execution**, the `Normalizer` returns only the refund tool's execution status to the model. Return selected business fields if the model needs to distinguish rejection from an unconfirmed outcome. It runs before results enter the model context. Saved normalized results can be reused. The Hands execution record retains the original result.

Configure the same hook version and behavior on replacement instances. Avoid external side effects in hooks. See the [permission system](/dev/en/docs/building-blocks/permission-system).

When the approval arrives, check the approver's permissions, interaction ID, and the arguments presented to the user. Pass the user's decision as `approved`, using `false` for denial.

```java
var approval = turn.answerableInteractions().stream()
        .filter(i -> i.id().equals(interactionId) && "confirmation".equals(i.kind())
                && "refund".equals(i.call().path("name").asText()))
        .findFirst().orElseThrow();
turn.respond(responseRequestId, approval.id(), approved);
```

### When should the application respond?

| Waiting for | Who acts | Action on the original Turn |
| --- | --- | --- |
| Permission to issue a refund | Authorized approver | `turn.respond(requestId, interactionId, approved)` records the decision |
| Photo from a phone | Client through the application | `turn.respondTool(requestId, interactionId, result)` delivers the tool result |
| Bank receipt | Application after verifying the callback | `turn.signal(requestId, key, value)` wakes the matching phase |
| Test completion | Execution channel or Runtime | Push or query automatically. The client has no reply to send |
| User to lift a pause | Authorized caller | `turn.resume(requestId, expectedRevision)` lifts the pause and rechecks existing waits |

## Integrate existing tools and MCP

### Deploy a Java method on Hands

Reuse `CatalogTools` from the local example. Use `io.agentscope.durable.agentscope.AgentScopeToolExecutor` to derive the schema at build time. Use `ToolBinding` and `DurableJson` from `io.agentscope.durable` to load and serialize the contract. Distribute the same `lookup-v1.json` to both hosts.

```java
var toolkit = new Toolkit();
toolkit.registerTool(new CatalogTools());
var lookup = AgentScopeToolExecutor.onHands(toolkit, "lookup", "v1", "hands");
Files.writeString(Path.of("lookup-v1.json"), DurableJson.value(lookup).toString());
```

<Accordion title="How do both hosts use the same Java contract?">

Load the deployed contract on each side. On the Brain, pass `List.of(lookup)` to `forHarness` and register the remote transport on `lookup.executor()`. The model still calls `lookup` with `sku`.

```java
var lookup = DurableJson.convert(
        DurableJson.parse(Files.readString(Path.of("lookup-v1.json"))), ToolBinding.class);
```

On Hands, register the Java implementation and pass this `resolver` to `SseHandsWorker` or `RocketMqWorker`. Replace the sandbox command rule with checks on the caller, arguments, and catalog access. Verify that `sku=A42` returns `Camera`.

```java
var toolkit = new Toolkit();
toolkit.registerTool(new CatalogTools());
var catalogExecutor = new AgentScopeToolExecutor(
        toolkit, List.of(lookup), Duration.ofSeconds(10));
var resolver = new HandsToolResolver(Map.of(lookup, r -> catalogExecutor));
```

</Accordion>

`onHands` records the native tool's `readOnly` declaration in the binding. This lets the Brain admit `lookup` in plan mode while Hands still executes it. A schema alone defaults to non-read-only. Normal permission checks still apply.

`AgentScopeToolExecutor` checks the implementation against the deployed schema at startup. Java methods stop with the worker process. For operations that must remain queryable after restart, use a job service or sandbox with that capability.

### Choose an MCP integration

| Requirement | Application configuration | Who calls `listTools` |
| --- | --- | --- |
| The Agent process can reach the server directly | Use `ToolsConfig` for the URL, credentials, and allowed tools | Harness discovers tools when registering the client |
| Pin a version and route, track each execution by ID | Select the descriptor and create a `ToolBinding` and `McpExecutor` | Discover at deployment or startup, or load an existing catalog. The executor also checks the live descriptor on invocation |
| Only Hands can reach the server | The Brain reads an offline contract. Hands owns connections and credentials | The deployer or Hands obtains the catalog. The Brain needs no MCP connection |

Both examples query the same `get_service_status` tool with `{"service":"billing"}`. The expected result is `billing: operational`.

<Accordion title="Start a local MCP server">

Run the [example server](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/durable/brain-hands/mcp-tool/status_server.py) from the repository root with Python 3.10+. Leave this terminal open. The examples below connect locally and require no MQ.

```sh
python3 -m venv /tmp/durable-mcp-venv
/tmp/durable-mcp-venv/bin/python -m pip install 'mcp==1.26.0'
/tmp/durable-mcp-venv/bin/python agentscope-examples/durable/brain-hands/mcp-tool/status_server.py
```

</Accordion>

<Accordion title="Option 1 · Let Harness discover and call tools">

Use the common setup and add these imports. `setEnableTools` selects remote names. `setPrefixToolNames(true)` adds `directory__` to the name visible to the model. Native MCP permissions and recovery policies apply.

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

The example server supplies no read-only hint. Under the default policy the call requests `confirmation`. On `interaction.requested`, show the request to an authorized user. Use the interaction ID, a request ID for this reply, and the user's decision.

```java
var pending = turn.answerableInteractions().stream()
        .filter(i -> i.id().equals(interactionId)
                && "confirmation".equals(i.kind())
                && "directory__get_service_status".equals(i.call().path("name").asText()))
        .findFirst().orElseThrow();
turn.respond(responseRequestId, pending.id(), approved);
```

Inspect the outcome after the reply. If the user declines, the tool does not run.

```java
var result = turn.await(Duration.ofSeconds(60)).toCompletableFuture().get();
System.out.println(result.status() + " " + result.output());
```

</Accordion>

### Option 2 · Return results through McpExecutor

**1. Discover and select tools.** Borrow a connection from `McpConnections` at startup, list the catalog, and select an allowed tool. Freeze the server reference and descriptor in `status` and expose the alias `service_status`. Keep resolved credentials out of the binding.

<Accordion title="Additional imports for executor mode">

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

**2. Provide connections and register the route.** Resolve credentials by tenant and service. This executor permits only `demo` and borrows a connection per call. `pooled` releases each lease. Stop Runtime before calling `connections.close()` at shutdown.

```java
var mcp = McpExecutor.pooled(status, request -> {
    if (!"demo".equals(request.session().namespace())) {
        throw new SecurityException("Unknown tenant");
    }
    return connections.borrow("demo/directory", config);
}, timeout);
```

**Default approval for MCP aliases.** For a new alias registered through `McpExecutor.binding`, AgentScopeAdapter uses the descriptor captured at discovery. In default permission mode, only a Boolean `annotations.readOnlyHint` of `true` marks the tool as read-only. If the hint is missing or false, the Brain asks for confirmation before dispatch. Explicit deny rules still apply. Hands must also authorize access to the resource. Existing native and custom tools retain their own permission checks.

<Accordion title="How do I require confirmation even for a read-only MCP alias?">

Insert this policy after creating `adapter` in step 3. Use `.harness("directory", "v1", guarded)`. On `confirmation`, reuse the handler from option 1 with the expected name changed to `service_status`.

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

**3. Submit a request and check the result.** Run this code against the local example service.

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

In `turn.taskGraph().tools()`, look for `service_status` with an `executionId`. A disconnect can still leave an ordinary MCP operation at `UNKNOWN` if the server cannot look it up.

<Accordion title="How do I reuse connections and declare MCP recovery capabilities?">

Scope `McpConnections` identities by tenant and server. Hold a lease throughout discovery or execution. When configuration rotates, the old connection closes after its last borrower releases it. Initializing and retiring connections count against pool capacity. Active borrowers can finish after pool closure.

The host resolves credentials. Bindings store configuration references. Both `streamable_http` and `sse` support `headers`, `queryParams`, `propagateMeta`, and ISO-8601 `timeout` and `initializationTimeout` values.

A remote tool can declare version 1 of the extension in `_meta["io.agentscope.durable/execution"]`, with a `queryTool` declaring `readOnlyHint`, optional `cancelTool`, and explicit `idempotentStart`. Discovery freezes both the primary and control tool descriptions. Control responses must match the execution identity and pass schema validation. Invalid observations remain `UNKNOWN`. Once cancellation is accepted, confirm that the operation actually stopped. See the [protocol](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-durable/protocol/README.md).

</Accordion>

### Route multiple tools to the same Hands Worker

If MCP is reachable only from a private network, store the chosen `tools/list` descriptor in versioned JSON. Deploy [get_service_status.json](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/durable/brain-hands/mcp-tool/src/main/resources/get_service_status.json) to both working directories. This tool has no additional recovery controls.

Use the executor imports above and `io.agentscope.durable.ToolBinding` on both sides. Alternatively, create the binding at deployment and distribute its serialized form as in the Java example. The Brain can then just load it.

```java
var descriptor = DurableJson.convert(
        DurableJson.parse(Files.readString(Path.of("get_service_status.json"))),
        McpSchema.Tool.class);
var status = McpExecutor.binding("service_status", "v1", "hands",
        DurableJson.value(Map.of("name", "directory")), descriptor, List.of(descriptor));
```

**Brain** loads the `lookup`, `tests`, and `status` contracts, all on `hands`. Register that route once with one remote executor.

```java
var adapter = AgentScopeAdapter.forHarness(
        b -> HarnessAgent.builder().name("assistant").model(model).workspace(workspace),
        List.of(lookup, tests, status));
```

**Hands** builds `McpExecutor.pooled(...)` with the `hands` version of `status` and the `connections`, `config`, and `timeout` from option 2. Combine the Java, sandbox, and MCP executors in one `HandsToolResolver`. It checks the tool name, route, and binding digest before selecting an executor.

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

Replace the single-tool worker resolver with this one. In `authorize`, verify the contract for the requested tool. In `authorizeStart`, check the command, service argument, or SKU as appropriate. Install tools and policies on Hands before exposing them on the Brain. See the [RocketMQ Hands and MCP example](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/brain-hands/mcp-tool).

**Registering several executors.** On one Worker, chain `.executor("ci", ciExecutor).executor("directory", mcp)` to add fixed routes. You can also add batches with `.providers(Map.of(...))`. A duplicate route name rejects the entire registration. To dispatch within a route by binding or Session, configure a single `.resolver(resolver)`. A dynamic resolver cannot be combined with fixed routes. Replacement Workers must be able to resolve the original routes.

<Accordion title="How do I control batch concurrency?">

For batches, `BatchExecutor` supports ordered or bounded parallel execution. Admission fixes the mode, concurrency bound, and child call identities. A replacement instance continues the original batch and results follow manifest order. Authorize each entry individually.

</Accordion>
