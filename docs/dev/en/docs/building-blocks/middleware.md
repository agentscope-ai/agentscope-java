---
title: Middleware
description: Intercept and extend agent behavior at key lifecycle points
zh_link: /dev/zh/docs/building-blocks/middleware
---

## Overview

Agent middleware lets you inject custom logic (logging, tracing, input rewriting, access control, …) at key points in an agent's execution flow without modifying the agent or model code.

In AgentScope Java, you can hook into 10 places — covering the full call lifecycle: state binding before the pipeline, the reply flow down to the raw model API call, event production, the final-answer boundary, and post-result completion:

| Position | Type | Description |
|----------|------|-------------|
| `onAgent` | Onion | Wraps a full reply flow, covering all ReAct rounds, tool execution, and the final output |
| `onReasoning` | Onion | Wraps one reasoning step in the ReAct loop (input assembly → model call → streaming decode) |
| `onActing` | Onion | Wraps the execution of a single tool call |
| `onModelCall` | Onion | Wraps a raw `ChatModel` API call — closest to the model |
| `onPreparedModelCall` | Awaited notification | Observes the finalized request after `ModelRequestPreparer` and before provider formatting; read-only, with no `next` |
| `onSystemPrompt` | Transformer | Triggers when the system prompt is assembled; multiple middlewares run in sequence, each transforming the previous output |
| `onAgentStateReady` | Notification | Fires once per call as soon as this call's `AgentState` is ready — before the input enters the pipeline (pre-call hooks, memory, reasoning) |
| `onAgentEvent` | Notification | Synchronously observes `recordEvent` events, excluding the outer lifecycle envelope and external injections; read-only and independent of consumer demand |
| `onFinalAnswer` | Gate | Last word on the final answer before anything ships; the moment any middleware participates, the agent switches to certified delivery (see the [final-answer gate](#final-answer-gate-onfinalanswer) section) |
| `onAgentFinish` | Awaited notification | Returns `Mono<Void>` after the call result and before the native checkpoint and writer release; retains the active call context. |

The four types differ:

- **Onion** — middleware wraps the next handler; you can insert logic before/after `next.apply(input)` and observe the intermediate event stream.
- **Transformer** — middlewares form a pipeline; the previous output is the next input. There's no "inner layer" concept.
- **Notification** — one-way synchronous notification without `next` delegation; middlewares run in sequence at a fixed lifecycle point. `onAgentStateReady` runs once per call; `onAgentEvent` runs for each event passing through `recordEvent` and must not block or mutate the event.
- **Gate** — sequential consultation with the last word on delivery. Unlike the others, it is a mode-switching point: the moment any middleware participates, live answer content is withheld until the chain certifies it.

The diagram below shows how the hooks nest in the agent lifecycle. `onSystemPrompt` is nested inside `onReasoning` because it fires when the reasoning step assembles the system prompt; `onAgentStateReady` fires right after the call's `AgentState` is bound to the `RuntimeContext`, before the input enters the pipeline; `onAgentFinish` runs only after a successful result, at the journal's finalization boundary. `onAgentEvent` follows event production, rather than wrapping a lifecycle step:

```text
onAgent/
├── onAgentStateReady (call-scoped AgentState ready, input not yet in pipeline)
├── ReAct loop (per round)/
│   ├── onReasoning/
│   │   ├── onSystemPrompt (assemble system prompt)
│   │   └── onModelCall (model API call)
│   │       └── onPreparedModelCall (after request preparation, before formatting)
│   └── onActing (per tool call)
├── onFinalAnswer (final-answer exits: normal finish / maxIters summary / returnDirect)
└── onAgentFinish (successful call complete, before journal checkpoint/writer release)

Each event passing through recordEvent:
recordEvent: assign executionIdentity → onAgentEvent → outer BUFFER / forwarding
```

`onFinalAnswer` is the only mode-switching point among these hooks — its activation semantics and the certified-delivery mode it switches on are covered in the [final-answer gate](#final-answer-gate-onfinalanswer) section below.


<Note>

`onActing` only wraps tool executions inside the agent runtime. Tools executed outside the agent via external execution are not tracked by `onActing`.

</Note>


## Equipping middleware

AgentScope packs a set of hooks into a single `MiddlewareBase` implementation — one middleware class can implement any subset of the 10 hooks (onion/transformer hooks not implemented default to `next.apply(input)`; notification hooks default to a no-op / immediate completion; the gate hook defaults to accepting the candidate). Pass the instances to the builder's `middlewares(...)`:

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.tracing.OtelTracingMiddleware;
import java.util.List;

ReActAgent agent =
        ReActAgent.builder()
                .name("assistant")
                .sysPrompt("You are a helpful assistant.")
                .model(model)
                .toolkit(toolkit)
                .middlewares(List.of(new OtelTracingMiddleware()))
                .build();
```

`middleware(...)` (singular) adds one; `middlewares(...)` accepts `List<? extends MiddlewareBase>`. Hooks not implemented by a middleware are skipped at zero cost.

## Built-in middlewares

The built-in middleware classes in `agentscope-core` have different setup requirements when using `ReActAgent`.

| Middleware | What it does | How to enable it |
| --- | --- | --- |
| `GracefulShutdownMiddleware` | Checks for a shutdown request after reasoning and tool execution so the agent can stop between phases. | Installed automatically. |
| `TaskReminderMiddleware` | Keeps current todos or proposed requirements available to the model. | Enable `enableTaskList(true)` or `enableTaskRequirements(true)`. |
| `DynamicSkillMiddleware` | Builds the skill prompt from the repositories and skills visible to the current request. | Configure at least one repository with `skillRepository(...)` or `skillRepositories(...)`. Dynamic skills are enabled by default. |
| `ToolSearchMiddleware` | Lets the model discover tools on demand with `tool_search` within the request's allowed tools. | Pass the same `Toolkit` to `.toolkit(toolkit)` and `.middleware(new ToolSearchMiddleware(toolkit))`. |
| `OtelTracingMiddleware` | Records agent, model and tool spans with OpenTelemetry. | Add `.middleware(new OtelTracingMiddleware())`. |
| `FinalAnswerFilterMiddleware` | Streams answer text only from the final reasoning round. | Add `.middleware(new FinalAnswerFilterMiddleware())`. |
| `PromptCacheDiagnostics` | Reports provider cache usage and local request-prefix changes for diagnosis. | Add `.middleware(PromptCacheDiagnostics.builder().listener(...).build())`. |

<Accordion title="Harness and integration middleware">

`HarnessAgent` wires middleware according to its feature settings. Configure the feature on the builder.

| Feature | Implementations |
| --- | --- |
| [Workspace](/dev/en/docs/harness/workspace) and [sandbox](/dev/en/docs/harness/sandbox) | `WorkspaceContextMiddleware`, `AtPathExpansionMiddleware`, `SandboxLifecycleMiddleware` |
| [Context management](/dev/en/docs/harness/context) | `ContextConventionsMiddleware`, `CompactionMiddleware`, `ToolResultEvictionMiddleware` |
| [Long-term memory](/dev/en/docs/harness/memory) | `MemoryFlushMiddleware`, `MemoryMaintenanceMiddleware` |
| [Skills](/dev/en/docs/harness/skill) and [planning](/dev/en/docs/harness/plan-mode) | `HarnessSkillMiddleware`, `SkillUsageMiddleware`, `SkillCuratorMiddleware`, `PlanModeMiddleware` |
| [Subagents](/dev/en/docs/harness/subagent), messaging and async tools | `SubagentsMiddleware`, `DynamicSubagentsMiddleware`, `TeamsMiddleware`, `InboxMiddleware`, `AsyncToolMiddleware` |
| [Tracing and repeated tool failures](/dev/en/docs/harness/architecture) | `AgentTraceMiddleware`, `RepeatedFailureGuard` |

For protocol and judge integrations, see [AG-UI input deduplication](/dev/en/integration/protocol/agui), [JEV](/dev/en/docs/harness/jev/index) and [OpenAI Decisions](/dev/en/integration/judge/openai-decisions).

</Accordion>

### PromptCacheDiagnostics

`PromptCacheDiagnostics` is an opt-in observer for prompt-cache troubleshooting. It fingerprints the request after `ModelRequestPreparer`, reads the matching `ChatUsage` from `ModelCallEndEvent`, and compares the request with the previous successful call for the same `(userId, sessionId, threadId, purpose)`. The report keeps **Server cache usage** and **Local request diff** separate. Possible causes are only hints: an unchanged local fingerprint does not prove that the server evicted the cache.

System content is fingerprinted block by block (`system[0]`, `system[1]`, …), so a change to a trailing volatile block does not erase the reusable prefix before it. Message fingerprints include request-affecting metadata such as cache-control directives, the system cache-prefix boundary, history-merge overrides, and model-replay controls. Framework-generated message IDs, timestamps, synthetic/reminder labels, and active tool-group names are excluded from the hash and never copied into diagnostics.

```java
import io.agentscope.core.diagnostics.PromptCacheDiagnostics;
import java.time.Duration;

PromptCacheDiagnostics diagnostics =
        PromptCacheDiagnostics.builder()
                .noiseFloorTokens(1024)
                .ttl(Duration.ofMinutes(5))
                .maxTrackedSessions(1024)
                .listener(d -> System.out.println(d.format()))
                .build();

ReActAgent agent =
        ReActAgent.builder()
                .name("assistant")
                .model(model)
                .middleware(diagnostics)
                .build();
```

The middleware is inactive unless registered: without it no fingerprinting runs. Its tracker is in-memory, bounded, and keyed per session and purpose; `REASONING` and `SUMMARY` calls have separate baselines. Only SHA-256 digests, weights, and small counters are kept — never prompt text, tool definitions, image data, or URLs. The report identifies calls by `callId`, `purpose`, and opaque session/agent correlation IDs. It is delivered only to the configured listener, off the event loop; diagnostics failures are isolated from the model call.

A built-in fallback re-runs request preparation for the actual fallback model, and that prepared request is also observed before it starts. The fallback preparation retains the productive call's logical `callId`, replacing the failed primary snapshot; only the outer successful end event commits it. Failed or cancelled calls and a failed fallback therefore do not advance the baseline.

For a credential-free walkthrough of tool-group invalidation, `PromptCacheToolGroupDiagnosticsExample` keeps the same session, activates a second tool group between calls, and uses a deterministic local model to report fixed cache usage.

`onPreparedModelCall` is the read-only hook behind this feature. The request is already finalized, so the hook has no `next` and returns `Mono<Void>`; it cannot replace the request or short-circuit the call. The returned completion signal is awaited before the model starts. `PreparedModelCall.callId()` is the same value as the matching outer event's `replyId`, which lets middleware pair it with `ChatUsage` through `onAgentEvent`. During fallback, the fallback preparation is observed again with that same logical ID; a higher-level caller should treat the final successful end event as the outcome. To compare against a previous baseline, declare both `ON_PREPARED_MODEL_CALL` and `ON_AGENT_EVENT` in `activePoints()`.

### OtelTracingMiddleware

`OtelTracingMiddleware` (`io.agentscope.core.tracing`) wires up [OpenTelemetry](https://opentelemetry.io/docs/specs/semconv/gen-ai/) tracing for the agent lifecycle. It instruments `onAgent`, `onModelCall`, `onActing`, producing nested spans:

- `invoke_agent <name>` — wraps a full reply
- `chat <model>` — wraps each model API call
- `execute_tool <name>` — wraps an acting step. If the step contains multiple calls, the span name includes the first tool name and the number of additional calls.

With the default no-op provider, the hooks still run and the agent proceeds normally. Configure an SDK and exporter to collect spans.

By default, `OtelTracingMiddleware` reads the process-wide `GlobalOpenTelemetry` instance. The no-argument constructor looks that instance up lazily, when a hook runs, so the middleware can be constructed before the global SDK is registered. Applications that export spans themselves need the OpenTelemetry SDK and OTLP exporter in addition to AgentScope. Keep their versions aligned through the OpenTelemetry BOM (the version below matches the one currently used by AgentScope):

```xml
<properties>
    <opentelemetry.version>1.68.0</opentelemetry.version>
</properties>

<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>io.opentelemetry</groupId>
            <artifactId>opentelemetry-bom</artifactId>
            <version>${opentelemetry.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>io.opentelemetry</groupId>
        <artifactId>opentelemetry-sdk</artifactId>
    </dependency>
    <dependency>
        <groupId>io.opentelemetry</groupId>
        <artifactId>opentelemetry-exporter-otlp</artifactId>
    </dependency>
</dependencies>
```

Build and register the SDK once per process before constructing the agent. The optional environment variable in this example can contain a value such as `Basic <base64-credentials>` for a backend that requires an `Authorization` header, including Langfuse:

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.tracing.OtelTracingMiddleware;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;

String endpoint =
        System.getenv().getOrDefault(
                "OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4318/v1/traces");
String authorization = System.getenv("OTEL_EXPORTER_OTLP_AUTHORIZATION");

var exporterBuilder = OtlpHttpSpanExporter.builder().setEndpoint(endpoint);
if (authorization != null && !authorization.isBlank()) {
    exporterBuilder.addHeader("Authorization", authorization);
}

SdkTracerProvider tracerProvider =
        SdkTracerProvider.builder()
                .addSpanProcessor(
                        BatchSpanProcessor.builder(exporterBuilder.build()).build())
                .build();

OpenTelemetrySdk.builder()
        .setTracerProvider(tracerProvider)
        .buildAndRegisterGlobal();
Runtime.getRuntime().addShutdownHook(new Thread(tracerProvider::close));

ReActAgent agent =
        ReActAgent.builder()
                .name("assistant")
                .sysPrompt("You are a helpful assistant.")
                .model(model)
                .toolkit(toolkit)
                .middleware(new OtelTracingMiddleware())
                .build();
```

The SDK must be registered before the middleware is used. If your runtime (for example, Spring Boot OpenTelemetry auto-configuration) already registers `GlobalOpenTelemetry`, reuse it and only add the middleware. Do not call the deprecated `TracerRegistry.register(...)` in the new setup. Close the `SdkTracerProvider` during application shutdown so its batch processor can flush pending spans.

To export through an application-owned SDK instead of the process-wide one, build that SDK with `build()` (not `buildAndRegisterGlobal()`), point an OTLP HTTP exporter at the application's endpoint, and attach the middleware explicitly. This is an opt-in middleware path: the caller owns the SDK lifecycle and shuts the provider down. `ReActAgent.builder().middleware(...)` is already the production wiring; no other builder change is required.

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.tracing.OtelTracingMiddleware;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;

String endpoint =
        System.getenv().getOrDefault(
                "OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4318/v1/traces");

SdkTracerProvider tracerProvider =
        SdkTracerProvider.builder()
                .addSpanProcessor(
                        BatchSpanProcessor.builder(
                                        OtlpHttpSpanExporter.builder()
                                                .setEndpoint(endpoint)
                                                .build())
                                .build())
                .build();

OpenTelemetry appSdk =
        OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).build();
Runtime.getRuntime().addShutdownHook(new Thread(tracerProvider::close));

ReActAgent agent =
        ReActAgent.builder()
                .name("assistant")
                .sysPrompt("You are a helpful assistant.")
                .model(model)
                .toolkit(toolkit)
                .middleware(new OtelTracingMiddleware(appSdk))
                .build();
```

Passing `appSdk` does not replace `GlobalOpenTelemetry` and does not change `StudioManager`. `StudioManager` still installs deprecated `TracerRegistry` tracing on its own during `initialize()`. Vendor instrumentation that rewrites tracer lookup, and a missing Studio call-tree expansion control, need separate verification against the deployment that produces them. This middleware selects which OpenTelemetry SDK records the `onAgent`, `onModelCall`, and `onActing` spans. `OpenTelemetry.noop()` is also a valid argument: the downstream chain still runs, and no spans are recorded.

Constructing `OtelTracingMiddleware` — either `new OtelTracingMiddleware()` or `new OtelTracingMiddleware(appSdk)` — also registers a JVM-wide Reactor hook, `ContextPropagationOperator.registerOnEachOperator()`, the first time any instance is created. From then on, the hook wraps each `Flux` and `Mono` operator as it is assembled, in any code in the process, so parent spans survive `publishOn` / `subscribeOn` hops. It cannot reach chains that were assembled before it was registered: a publisher built earlier and reused later does not gain propagation, so construct the middleware before assembling pipelines that need it. It is independent of which SDK records spans: an application-owned SDK isolates tracer lookup from `GlobalOpenTelemetry`, not this instrumentation side effect. The hook is installed at most once per JVM and is not removed when the middleware or the SDK is closed.

Recorded spans include the agent and model names, message counts, tool names and token usage when the model reports it.

### TaskReminderMiddleware

`enableTaskList(true)` registers both `todo_write` and the reminder middleware. The model sees the latest full tool result when available, or a transient `<TASK_STATE>` when needed. The reminder stays out of conversation history.

```java
import io.agentscope.core.ReActAgent;

ReActAgent agent =
        ReActAgent.builder()
                .name("planner")
                .sysPrompt("You plan tasks step by step.")
                .model(model)
                .enableTaskList(true)
                .build();
```

### FinalAnswerFilterMiddleware

`FinalAnswerFilterMiddleware` exposes only the text from the final ReAct reasoning round. Text from rounds that produce tool calls is suppressed, while tool and other non-text events continue to stream normally.

```java
import io.agentscope.core.middleware.FinalAnswerFilterMiddleware;

ReActAgent agent =
        ReActAgent.builder()
                .name("assistant")
                .model(model)
                .toolkit(toolkit)
                .middleware(new FinalAnswerFilterMiddleware())
                .build();
```

The middleware buffers each round's text until the model call ends, because it cannot know whether the round is final until no tool call is observed.

Division of labor with the [final-answer gate](#final-answer-gate-onfinalanswer): this middleware serves gate-free agents that only want a clean stream. Registering any gate makes it redundant but harmless — the gate's guard already withholds every round's live text and publishes only the certified content, so the per-round buffering simply never matters.

## Custom middleware

Implement `MiddlewareBase` (`io.agentscope.core.middleware`) and override only the hooks you need.

Each onion hook receives a `next` function — calling `next.apply(input)` enters the next layer. You can insert logic before or after, or use Reactor operators (`doOnNext` / `flatMap` / `map`, …) to observe and rewrite the event stream.

```java
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ReasoningInput;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.Function;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Observes agent / reasoning / model_call / system_prompt at the same time. */
public class FullObservabilityMiddleware implements MiddlewareBase {

    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(
                ExtensionPoint.ON_AGENT,
                ExtensionPoint.ON_REASONING,
                ExtensionPoint.ON_MODEL_CALL,
                ExtensionPoint.ON_SYSTEM_PROMPT);
    }

    @Override
    public Flux<AgentEvent> onAgent(
            Agent agent, RuntimeContext ctx, AgentInput input, Function<AgentInput, Flux<AgentEvent>> next) {
        System.out.println("[agent] start for " + agent.getName());
        return next.apply(input)
                .doOnComplete(() -> System.out.println("[agent] end for " + agent.getName()));
    }

    @Override
    public Flux<AgentEvent> onReasoning(
            Agent agent, RuntimeContext ctx, ReasoningInput input, Function<ReasoningInput, Flux<AgentEvent>> next) {
        System.out.println("[reasoning] start");
        return next.apply(input).doOnComplete(() -> System.out.println("[reasoning] end"));
    }

    @Override
    public Flux<AgentEvent> onModelCall(
            Agent agent, RuntimeContext ctx, ModelCallInput input, Function<ModelCallInput, Flux<AgentEvent>> next) {
        System.out.println("[model_call] " + input.model().getClass().getSimpleName());
        return next.apply(input).doOnComplete(() -> System.out.println("[model_call] done"));
    }

    @Override
    public Mono<String> onSystemPrompt(Agent agent, RuntimeContext ctx, String currentPrompt) {
        System.out.println("[system_prompt] length=" + currentPrompt.length());
        return Mono.just(currentPrompt);
    }
}
```

Input record types per hook (under `io.agentscope.core.middleware`):

| Hook | Input record | Fields |
|------|--------------|--------|
| `onAgent` | `AgentInput` | `msgs: List<Msg>` |
| `onReasoning` | `ReasoningInput` | `messages: List<Msg>`, `tools: List<ToolSchema>`, `options: GenerateOptions` |
| `onActing` | `ActingInput` | `toolCalls: List<ToolUseBlock>` |
| `onModelCall` | `ModelCallInput` | `messages`, `tools`, `options`, `model: Model` |
| `onPreparedModelCall` | `PreparedModelCall` | `callId: String`, `purpose: ModelRequestPreparer.Purpose`, `input: ModelCallInput` (returns a `Mono<Void>` completion signal) |
| `onSystemPrompt` | `String` | The current prompt |
| `onAgentStateReady` | — (direct parameters) | `state: AgentState`, `inputMessages: List<Msg>` |
| `onAgentEvent` | — (direct parameters) | `event: AgentEvent` (`io.agentscope.core.event`, read-only) |
| `onFinalAnswer` | `FinalAnswerInput` | `candidate: Msg`, `retryCount: int`, `cumulativeUsage: ChatUsage`, `finishReason: FinishReason` |
| `onAgentFinish` | — (direct parameters) | `result: Msg` (returns a `Mono<Void>` completion signal) |

To replace fields flowing into the next layer, construct a new input record, then call `next.apply(...)`.

Runnable examples: `agentscope-examples/documentation/.../middleware/CustomizedMiddlewareExample.java`, `middleware/ModelCallMiddlewareExample.java`, `middleware/SystemPromptMiddlewareExample.java`, `middleware/PromptCacheDiagnosticsExample.java`, `middleware/PromptCacheToolGroupDiagnosticsExample.java`.

### State-ready notification

`onAgentStateReady` is a notification hook (no `next`): it fires synchronously once per call, right after the call-scoped `AgentState` is bound to the `RuntimeContext` and before the input enters the pipeline. `state` is the same instance as `ctx.getAgentState()` and is never `null` — a brand-new session receives a freshly-created state with an empty context. `inputMessages` is this call's input as a private mutable copy: in-place modification applies to the whole call, while the caller's original list stays untouched.

```java
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.state.AgentState;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** Prepends a profile prompt on a brand-new session. */
public class SessionBootstrapMiddleware implements MiddlewareBase {

    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_AGENT_STATE_READY);
    }

    @Override
    public void onAgentStateReady(
            Agent agent, RuntimeContext ctx, AgentState state, List<Msg> inputMessages) {
        if (state.getContext().isEmpty()) {  // cold start: brand-new session
            inputMessages.add(0, loadUserProfilePrompt(ctx.getUserId()));
        }
    }
}
```

Keep implementations non-blocking: the notification runs on the call's subscription thread (possibly a Reactor event-loop thread in streaming scenarios). Firing is per lifecycle execution (subscription) — re-subscribing a cold stream triggers it again. A thrown exception fails the call unchanged and the remaining middlewares are not invoked. Middlewares that don't override this hook simply run their no-op default; the only fixed cost is one shallow copy of the input list per call, which keeps the caller's list isolated unconditionally. Participation follows `activePoints()` like every extension point: when an explicit set omits `ExtensionPoint.ON_AGENT_STATE_READY`, the middleware is never notified, even if it overrides the hook. Lifecycle window: the notification runs after the call has been admitted and registered for interruption, but before the tracing envelope and the error-event chain are in place — an interrupt issued during the notification is honored, while a thrown exception reaches the caller directly, without ErrorEvent hooks or tracing spans.

### Producer-side event notification

Use `onAgentEvent(Agent agent, RuntimeContext ctx, AgentEvent event)` to observe events synchronously where the runtime produces them. In Core's `recordEvent`, the notification runs after `executionIdentity` is assigned and before the event enters the outer `BUFFER` or is forwarded. It returns `void`, has no `next`, and defaults to a no-op. Participants run in middleware order. Only events passing through `recordEvent` are observed: the outer stream's lifecycle envelope and events injected by external emitters are excluded. Observer `Exception`s are logged and ignored; the remaining observers and event delivery continue, so this notification is not a blocking permission hook.

Declare `ExtensionPoint.ON_AGENT_EVENT` in an explicit `activePoints()` set. If the set omits this point, overriding `onAgentEvent` does not activate it. Without an explicit set (`activePoints()` returns `null`), participation is inferred from overridden hooks, including this one.

```java
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import java.util.EnumSet;
import java.util.Set;

public class EventObservationMiddleware implements MiddlewareBase {
    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_AGENT_EVENT);
    }

    @Override
    public void onAgentEvent(Agent agent, RuntimeContext ctx, AgentEvent event) {
        ctx.put("last_agent_event_type", event.getType());
    }
}
```

The example records only the latest event type in per-call context. Keep notification handling non-blocking and read-only with respect to the event: do not perform blocking I/O, mutate the event or its metadata, or try to replace or suppress it. Register the middleware through the existing builder methods; no new configuration or terminal-result API is needed.

By contrast, `next.apply(input).doOnNext(...)` inside `onAgent` observes **stream consumption**. Buffering and external consumer demand can delay that observation, so it cannot guarantee a control decision is ready before the next reasoning step. Collect observations in `onAgentEvent` and apply the policy in `onReasoning` when you need that ordering; the producer notification does not depend on external consumer demand. A child's own middleware can observe its local event before forwarding attaches a child `source` tag. Parent observers that count only the parent's work should still filter forwarded child sources.

### Prepared-model-call observer (`onPreparedModelCall`)

`onPreparedModelCall(Agent agent, RuntimeContext ctx, PreparedModelCall call)` runs after `ModelRequestPreparer` has finalized the request and before the provider formatter runs — after Harness layout and compaction work. It is read-only: there is no `next` parameter and no event-stream return, so an observer cannot rewrite the request or suppress the model call. The returned `Mono<Void>` is awaited before the model starts. Errors from an observer are logged and ignored, so observation cannot fail the model call. Do CPU-heavy work on `boundedElastic` and treat `call.input()` as read-only.

The hook receives `PreparedModelCall`, whose `callId()`, `purpose()`, and `input()` identify the request. The call ID matches the `replyId` on the outer `ModelCallStartEvent` / `ModelCallEndEvent`; register `ON_AGENT_EVENT` as well to receive the outcome. It runs for both `REASONING` and `SUMMARY` calls that pass through the request preparer, with `purpose()` distinguishing them. A built-in model fallback that re-prepares the request is observed again before the fallback starts, using the same logical call ID.

### Final-answer gate (`onFinalAnswer`)

Compliance review, PII redaction, format validation, fallback rewriting — they all want a look at the final answer *before* it ships. `onFinalAnswer` is that checkpoint: whenever an output is about to become this call's final answer, the gate middleware is consulted first and has the last word on what gets delivered.

All three exits pass the gate — normal finish, the forced summary after maxIters, and a returnDirect short-circuit — distinguished by `input.finishReason()` (`FINAL_ANSWER` / `MAX_ITERATIONS` / `RETURN_DIRECT`). Stops requested by a hook or middleware — an acting stop included — never pass it, nor does the error summary the framework writes when the summary model itself fails. A returnDirect candidate is identifiable both by the input's finish reason and by the `TOOL_RETURN_DIRECT` generate reason on the candidate message itself — a gate that trusts its own tool code can skip such candidates by finish reason.

The decision is entirely yours:

- `FinalAnswerDecision.accept()` — the candidate counts; deliver it unchanged;
- `FinalAnswerDecision.accept(replacement)` — deliver the given assistant message instead: it is fed forward to later gates and, if accepted, memorized and delivered as the chain's output;
- `FinalAnswerDecision.retry(msgs)` — the candidate does not count: the model's original draft is handed back to it with your feedback (user-role messages) and reasoning re-runs. A gate completing empty counts as a plain accept.

```java
public class ComplianceGate implements MiddlewareBase {

    @Override
    public Mono<FinalAnswerDecision> onFinalAnswer(RuntimeContext ctx, FinalAnswerInput input) {
        // Retrying an exhausted summary rarely converges — swap in a fallback instead.
        if (input.finishReason() == FinishReason.MAX_ITERATIONS) {
            return Mono.just(FinalAnswerDecision.accept(fallbackMessage()));
        }
        // Tool-direct output usually comes from your own tool code — skip by finishReason.
        if (input.finishReason() == FinishReason.RETURN_DIRECT) {
            return Mono.just(FinalAnswerDecision.accept());
        }
        return Mono.fromCallable(() -> checker.check(textOf(input.candidate())))
                .subscribeOn(Schedulers.boundedElastic())
                .map(result -> result.passed()
                        ? FinalAnswerDecision.accept()
                        : input.retryCount() >= 3
                                ? FinalAnswerDecision.accept(fallbackMessage())  // your own budget
                                : FinalAnswerDecision.retry(reminder(result.issues())));
    }
}
```

#### Activation and certified delivery

`ON_FINAL_ANSWER` is a mode-switching extension point: the moment any middleware participates there, the agent switches to **certified delivery**. Participation takes the hook, not just the declaration: auto-detection lights up exactly the classes that implement `onFinalAnswer`, and an explicit declaration without the hook — an `EnumSet.allOf(ExtensionPoint.class)` written before this point existed, say — changes nothing. A gate is simply a `MiddlewareBase` overriding the hook, following the same `activePoints()` contract as every other point. The hook never receives the agent, so a stateless gate is a pure function whose single instance safely serves any number of agents and concurrent calls; cross-round state belongs in `RuntimeContext` attributes, never in gate fields.

Under certified delivery, the public event stream behaves as follows:

- Live `TextBlock*` / `ThinkingBlock*` events of every round are withheld from the public stream — dropped, not buffered, so nothing can leak on cancel or error. Real-time streaming is consciously sacrificed; drive a "reviewing…" placeholder UI from the content-free `final_answer.reviewing` custom event.
- The tool-result **content** of a returnDirect-bound batch is withheld too — those outputs are the final-answer candidate. The decision is made up-front from the tool's declaration, so a batch whose tool fails leaves without streamed content. Tool lifecycle events (`ToolResultStart` / `ToolResultEnd`) still stream, and so does the content of batches that cannot short-circuit. An external returnDirect resume records its results in the session journal when they arrive, and ships its `ExternalExecutionResultEvent` only past the verdict.
- When `call(msgs, MyClass.class)` falls back to the `generate_response` tool, that call's arguments are the candidate, so none of its tool events reach the public stream; the certified payload arrives as the projected text.
- After the verdict, the certified message (the chain's output — thinking first, then text) is projected in one burst; rejected candidates never reach the public stream — a session journal, when one is enabled, keeps them for audit.
- `ModelCallEndEvent` still fires live (usage only) and may precede the certified content — assemble text on `TextBlockEnd` / `AgentResultEvent`, never on `ModelCallEnd`.
- Agents without a gate are byte-for-byte unchanged: live token streaming stays, no gate events appear.

The `final_answer.retry` telemetry event carries only `retryCount` and `finishReason`, never candidate text. The `CUSTOM` channel always bypasses the guard, so by convention it carries narrative progress only — never answer content.

#### Retry transcript and history

A retry puts the rejected draft and the gate's feedback pending on the call's state — execution state, not conversation. Every model request of the retry carries them, appended behind the request and marked synthetic (`agentscope_synthetic`) like the structured-output reminder, so the request still ends with a user turn. The context never holds them and no `onReasoning` middleware sees them; a context builder counts them as fixed input. The certified answer clears them, so the session history holds what was delivered: the question, the tool rounds, the answer. They stay pending only while the turn is unfinished: after a suspension (a hook or middleware stop included), a cancel, or a shutdown, the call that goes on with the turn still carries them. A call that ends any other way — completed, failed, or interrupted by the user — clears them, as does a user message passed to a call.

#### Interaction with structured output

`call(msgs, MyClass.class)` exits pass the gate like any other, and the exit's JSON contract always survives the verdict: a gate error fails the whole structured call (never a silent fallback re-run of the model), and a gate replacement is validated against the schema — a replacement breaking the contract fails the call. A retry round must produce the structured answer again, so a plain-text round can never settle as the typed result.

#### Chain semantics

Multiple gates stack, consulted sequentially in `order()` sequence (higher first; registration order within ties):

- **Working draft feeds forward.** Each gate receives the current working draft: the chain head sees the model's original, later gates see their predecessors' replacements.
- **Vetoes never short-circuit.** Every gate is consulted — including on the round that trips the fuse — and all feedback of a round is collected in chain order; one round with multiple vetoes counts as a single retry. The retry leaves the model's **original** draft plus the merged feedback pending for the retry round, and re-enters reasoning ignoring `maxIters`.
- **Dead rounds are discarded whole.** A replacement accepted by a later gate on a vetoed round is fed forward for judging but thrown away at round end.
- **Two valid orderings — not both at once.** Transforms first + veto gates last: the veto certifies exactly what ships (best for compliance sign-off). Veto gates first + transforms last: the veto judges the model's own words (cleanest correction loop; transforms must then be deterministic assembly, not semantic rewrites). Mixing both would need unbounded re-review loops; the framework does not offer them.
- **Fail closed.** A gate error fails the whole call — never a silent pass. The framework fuse honors at most 10 retries per turn (not configurable): the 11th veto terminates the call with an error and zero delivery. The count survives the suspensions and handed-off model calls a turn may span. Graceful exhaustion fallback comes from a gate managing its own budget via `input.retryCount()`. The framework bounds a gate's retries, not its latency: a gate bounds its own, and an interrupt requested while a gate deliberates is honored at the verdict boundary.

Purely observational uses (logging, metrics, audit) should not implement the hook — the event stream and invocation journal already serve them, and becoming a gate sacrifices real-time streaming for nothing. If you only want intermediate-round text suppressed without a verdict, register [`FinalAnswerFilterMiddleware`](#finalanswerfiltermiddleware) on a gate-free agent. `input.retryCount()` reports the retries the turn already honored, and `input.cumulativeUsage()` sums the token usage of this call's attempts.

### Reading RuntimeContext

Every `MiddlewareBase` hook receives the [`RuntimeContext`](/dev/en/docs/building-blocks/agent#runtimecontext-per-call-context) bound for this `call` / `stream` as the second argument — you can read session fields and typed/string attributes, and you can write back to it to forward values to downstream hooks and tools.

```java
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import java.util.function.Function;
import reactor.core.publisher.Flux;

/** Log user / request id and propagate a trace id for downstream tools. */
public class RequestContextMiddleware implements MiddlewareBase {

    @Override
    public Flux<AgentEvent> onAgent(
            Agent agent, RuntimeContext ctx, AgentInput input, Function<AgentInput, Flux<AgentEvent>> next) {
        System.out.printf(
                "[req] user=%s session=%s reqId=%s%n",
                ctx.getUserId(),
                ctx.getSessionId(),
                ctx.get("request_id"));
        ctx.put("trace_id", java.util.UUID.randomUUID().toString());  // visible to later hooks / tools
        return next.apply(input);
    }
}
```

Things to keep in mind:

- The same `RuntimeContext` instance is shared by every hook and tool in the reply; its maps are thread-safe, so `put` from any hook is safe.
- Don't cache per-request state on middleware instance fields — a middleware instance is typically reused across agents / calls. Use `RuntimeContext` or Reactor's `contextWrite` instead.
- If the builder also has a global `toolExecutionContext`, the framework merges it after the per-call context when dispatching to tools (per-call wins on key collisions).

### Execution order

Onion hooks (`onAgent`, `onReasoning`, `onActing`, `onModelCall`) are ordered by `MiddlewareBase.order()` — **higher values are outermost**. The default order is `1`; middlewares with the same order retain their builder registration order:

```
middlewares = [mw1(order=2), mw2(order=1)]
// Order:
// mw1 pre → mw2 pre → inner → mw2 post → mw1 post
```

Override `order()` to move a custom middleware relative to the default order. For example, an order of `0` runs inside middleware that keeps the default order of `1`:

```java
MiddlewareBase lowerPriority = new MiddlewareBase() {
    @Override
    public int order() {
        return 0;
    }
};
```

For streaming onion hooks, the inner middleware sees each emitted event first:

```
mw1_pre → mw2_pre → mw2_event → mw1_event → ... → mw2_post → mw1_post
```

Transformer hooks (`onSystemPrompt`) — **left to right pipeline**:

```
middlewares = [mw1, mw2]
// originalPrompt → mw1.onSystemPrompt() → mw2.onSystemPrompt() → final
```

Synchronous notification hooks run in `order()` sequence — higher values first, matching the onion entry order. `onAgentStateReady` and `onAgentFinish` run once per call; `onAgentEvent` runs for each event passing through `recordEvent`:

```
middlewares = [mw1(order=2), mw2(order=1)]
// onAgentStateReady / onAgentFinish: mw1 → mw2 (once per call)
// onAgentEvent: mw1 → mw2 (per event, before outer BUFFER / forwarding)
```

Gate middlewares (participating at `ON_FINAL_ANSWER`) are consulted in the same `order()` sequence at each final-answer exit; see [the gate section](#final-answer-gate-onfinalanswer) for the chain rules (feed-forward working draft, no veto short-circuit, merged feedback):

```
middlewares = [mw1(order=2), mw2(order=1)]
// onFinalAnswer: mw1 → mw2 → round verdict
```

Overall hook execution order across one reply:

```
onAgent
  ├── onAgentStateReady (state bound to RuntimeContext, before input enters pipeline)
  ├── per ReAct round:
  │     ├── onReasoning
  │     │     ├── prepare model input → onSystemPrompt
  │     │     └── onModelCall
  │     └── onActing (per tool call)
  ├── onFinalAnswer (each final-answer exit: normal finish / maxIters summary / returnDirect)
  └── onAgentFinish (successful call complete, before journal checkpoint/writer release)

Each event passing through recordEvent:
recordEvent: assign executionIdentity → onAgentEvent → outer BUFFER / forwarding
```

### Extension point participation (`activePoints()`)

`MiddlewareBase.activePoints()` declares at which extension points the middleware is active. The default returns `null`, so the framework infers participation from the hooks actually overridden, including inherited implementations. An explicit set is an authoritative **participation switch**, not a statement about which methods are overridden:

| Declaration | Method overridden | Behavior |
|-------------|-------------------|----------|
| Point included | Yes | Participates normally |
| Point included | No | Runs the default (pass-through / no-op) — legal redundancy |
| Point omitted | Yes | The method is never invoked — an intentional opt-out |
| Point omitted | No | The middleware does not exist at this point |

Key semantics:

- **Default infers overridden hooks.** When `activePoints()` returns `null`, participation is inferred from the methods actually overridden, not enabled everywhere. This also applies to `onAgentEvent`.
- **An explicit set takes over.** A non-null returned set is authoritative. A point you forgot to include is silently inactive even though its method is overridden.
- **Empty set is legal.** `EnumSet.noneOf(ExtensionPoint.class)` disables the middleware at every point while keeping its registration — useful as a runtime switch.
- **Frozen at construction.** The agent reads declarations once when it is built; later changes to the returned set have no effect on an already-built agent.
- **Orthogonal to `order()`.** The declaration only answers *whether* a middleware participates at a point, never *in what order* — participants keep the usual `order()` semantics.

```java
import io.agentscope.core.middleware.MiddlewareBase;
import java.util.EnumSet;
import java.util.Set;

MiddlewareBase timingOnly =
        new MiddlewareBase() {
            @Override
            public Set<ExtensionPoint> activePoints() {
                // Active only at onModelCall; skipped at every other point.
                return EnumSet.of(ExtensionPoint.ON_MODEL_CALL);
            }
        };
```

**Recommended practice:** define `activePoints()` accurately for every middleware you write. Precise declarations let the framework skip non-participants entirely — an extension point with no participants builds no wrapper at all (zero wrapper layers, no pipeline assembly), which keeps chains short and the effective execution plan visible at build time. Without an explicit declaration, the framework infers overridden hooks as a compatibility fallback. When adding a declaration later, include every hook you intend to keep active, including `ON_AGENT_EVENT` if you override `onAgentEvent`.

The same applies when subclassing a built-in middleware: shipped classes declare exactly the points they hook, so a subclass that overrides an additional hook (e.g. adding `onModelCall` to `TaskReminderMiddleware`) must extend the inherited `activePoints()` — otherwise the new hook is silently skipped.

## Practical examples

### Timing middleware

The middleware below records the wall-clock time of each model call:

```java
import io.agentscope.core.agent.Agent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import java.util.function.Function;
import reactor.core.publisher.Flux;

public class TimingMiddleware implements MiddlewareBase {
    @Override
    public Flux<AgentEvent> onModelCall(
            Agent agent, ModelCallInput input, Function<ModelCallInput, Flux<AgentEvent>> next) {
        long start = System.nanoTime();
        return next.apply(input)
                .doFinally(sig -> {
                    long ms = (System.nanoTime() - start) / 1_000_000;
                    System.out.println(
                            "[timing] " + agent.getName() + ": " + ms + "ms");
                });
    }
}
```

### Rate-limit middleware

Enforce a minimum interval between two model calls:

```java
import io.agentscope.core.agent.Agent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class RateLimitMiddleware implements MiddlewareBase {

    private final long minIntervalMs;
    private final AtomicLong lastCall = new AtomicLong(0);

    public RateLimitMiddleware(Duration minInterval) {
        this.minIntervalMs = minInterval.toMillis();
    }

    @Override
    public Flux<AgentEvent> onModelCall(
            Agent agent, ModelCallInput input, Function<ModelCallInput, Flux<AgentEvent>> next) {
        long now = System.currentTimeMillis();
        long wait = minIntervalMs - (now - lastCall.get());
        Mono<Void> delay = wait > 0 ? Mono.delay(Duration.ofMillis(wait)).then() : Mono.empty();
        return delay.thenMany(next.apply(input))
                .doOnSubscribe(s -> lastCall.set(System.currentTimeMillis()));
    }
}
```

### Dynamic system-prompt middleware

Inject runtime context into the system prompt. Or reuse the example `middleware/SystemPromptMiddlewareExample.java`:

```java
import io.agentscope.core.agent.Agent;
import io.agentscope.core.middleware.MiddlewareBase;
import java.time.Instant;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;

public class DynamicContextMiddleware implements MiddlewareBase {

    private final Supplier<String> contextFn;

    public DynamicContextMiddleware(Supplier<String> contextFn) {
        this.contextFn = contextFn;
    }

    @Override
    public Mono<String> onSystemPrompt(Agent agent, String currentPrompt) {
        return Mono.just(currentPrompt + "\n\n## Current Context\n" + contextFn.get());
    }
}

// Wire-up:
// .middlewares(List.of(new DynamicContextMiddleware(() -> "Time: " + Instant.now())))
```

### Model-fallback middleware

Swap to a backup model if the primary fails:

```java
import io.agentscope.core.agent.Agent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.Model;
import java.util.function.Function;
import reactor.core.publisher.Flux;

public class ModelFallbackMiddleware implements MiddlewareBase {

    private final Model fallback;

    public ModelFallbackMiddleware(Model fallback) {
        this.fallback = fallback;
    }

    @Override
    public Flux<AgentEvent> onModelCall(
            Agent agent, ModelCallInput input, Function<ModelCallInput, Flux<AgentEvent>> next) {
        return next.apply(input)
                .onErrorResume(err -> {
                    System.err.println("Primary model failed: " + err.getMessage()
                            + ", switching to fallback");
                    return next.apply(
                            new ModelCallInput(
                                    input.messages(),
                                    input.tools(),
                                    input.options(),
                                    fallback));
                });
    }
}
```


<Tip>

For a simple primary→backup fallback, `ReActAgent.Builder` already exposes `fallbackModel(...)` and `maxRetries(...)` directly — no middleware needed. Observing the switch is the same story: it happens below the `onModelCall` seam, so use `ReActAgent.Builder.failoverListener(...)` rather than a middleware.

</Tip>


### Stop agent when all tools are denied

When a user denies all tool calls from a reasoning step via HITL, the agent continues to the next reasoning iteration by default (backward compatible). To stop the agent in this scenario, write an `onActing` middleware that observes `AllToolsDeniedEvent` and emits a `RequestStopEvent`:

```java
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AllToolsDeniedEvent;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import java.util.function.Function;
import reactor.core.publisher.Flux;

public class StopOnAllDeniedMiddleware implements MiddlewareBase {

    @Override
    public Flux<AgentEvent> onActing(
            Agent agent, RuntimeContext ctx, ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {
        return next.apply(input)
                .flatMap(event -> {
                    if (event instanceof AllToolsDeniedEvent) {
                        return Flux.just(
                                event,
                                new RequestStopEvent(
                                        "All tools denied by user",
                                        GenerateReason.ALL_TOOLS_DENIED));
                    }
                    return Flux.just(event);
                });
    }
}
```

Once wired up, the agent stops immediately when all tools are denied, returning `GenerateReason.ALL_TOOLS_DENIED`:

```java
ReActAgent agent =
        ReActAgent.builder()
                .name("guarded")
                .sysPrompt("...")
                .model(model)
                .toolkit(toolkit)
                .middlewares(List.of(new StopOnAllDeniedMiddleware()))
                .build();
```

`onAgentFinish` runs sequentially in middleware order and participates through `ON_AGENT_FINISH`. Harness calls keep their default background memory behavior.
