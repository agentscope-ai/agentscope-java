---
title: Session Drift Meter
description: Observe user topic deviation and continuity with bounded asynchronous embedding analysis
zh_link: /dev/zh/docs/building-blocks/session-drift-meter
---

`SessionDriftMeter` is an optional [middleware](/dev/en/docs/building-blocks/middleware) that observes changes in user topics. It keeps side state for each agent thread and exposes immutable snapshots to the application. The meter adds no generative LLM calls. Embedding inference, vector calculations, memory and scheduling still have costs; a remote embedding provider may charge for requests.

These observations are heuristics for an application display or human review. They do not diagnose context pollution, assess answer quality or prove that a topic change is undesirable. The meter does not fork sessions, write observations back into agent context, or emit `CustomEvent`. Applications decide whether and how to show results.

## Attach the meter

Add the extension to your application's dependencies, using the same version as your other AgentScope modules:

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-drift</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

The builder requires an explicit `EmbeddingModel`; it never selects a provider automatically. In this example, `embeddingModel` is your configured embedding model and `chatModel` is the agent's configured chat model:

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.extensions.drift.SessionDriftMeter;

RuntimeContext ctx = RuntimeContext.builder()
        .userId("user-1")
        .sessionId("session-1")
        .threadId("main")
        .build();

try (SessionDriftMeter meter = SessionDriftMeter.builder()
        .embeddingModel(embeddingModel)
        .listener(snapshot -> System.out.println(snapshot.label()))
        .build()) {
    ReActAgent agent = ReActAgent.builder()
            .name("assistant")
            .model(chatModel)
            .middleware(meter)
            .build();

    agent.call("Discuss cache expiration.", ctx).block();
    meter.snapshot(agent.threadKey(ctx)).ifPresent(snapshot -> {
        if (snapshot.deviation() != null && snapshot.continuity() != null) {
            System.out.println(snapshot.label());
        }
    });
}
```

The hook only captures input and submits work. `agent.call(...)` completing does not mean the embedding analysis or listener has finished, so this immediate read can return an empty or older snapshot. Use the listener when you need to react to completed analysis, and compare `processedTurns()` with the expected submitted input count. Blocking calls here are for a command-line application; do not block a reactive event-loop thread. Keep the meter open while observation is needed, then close it to release its workers and retained state. The caller owns the embedding model's lifecycle.

Use `agent.threadKey(ctx)` for `snapshot`, `clear` and `handoff`, with the same user, session and thread identity as the call. A single meter can observe multiple keys, subject to `maxSessions`. Its side state is in memory and is not stored in the agent's state store or restored with a session checkpoint.

## Input and middleware order

The meter participates only in the **synchronous** `onAgentStateReady` notification with `order() == 0`, before input enters the agent pipeline. Embedding and listener work run separately. An observation therefore records an attempted input batch even if the later agent call fails or is cancelled; it is not a record of successful answers.

Each call with eligible text creates one observed turn. The meter joins nonblank prefixes of `TextBlock` content from `USER` messages in that call, up to `maxTextChars`. The scan budget applies to source text including whitespace, so a very large blank block cannot make the synchronous hook scan its entire tail. It ignores assistant, system and tool messages, nontext blocks, and messages whose metadata contains the Boolean value `synthetic=true`. A batch containing several user messages still counts as one turn. It never scans the existing agent context to reconstruct history.

Pass only incremental input on each call. The meter does not deduplicate repeated text or message IDs. If a transport resends full history, use its existing input deduplication middleware before the meter. Middleware runs in descending order: **higher `order()` values execute first**. For example, AG-UI's `InputMessageDeduplicationMiddleware` already deduplicates in `onAgentStateReady` at order `1000`, before this meter at `0`. Any custom normalization, redaction or deduplication that must affect observed text must finish before capture, for example in the same hook with an order greater than `0`. If it should run after AG-UI deduplication, choose an order strictly between `0` and `1000`.

The `onAgent` onion chain has already been entered when state-ready notifications run. An `onAgent` middleware can therefore rewrite the input before delegating to the inner agent flow, and those changes can be visible at capture. Changes made after capture, including pre-call hooks or later pipeline stages, cannot retroactively change the observed text. For predictable redaction ordering against the meter, use a higher-order `onAgentStateReady` hook.

## Read deviation and continuity

The analyzer normalizes each valid embedding to a unit vector `x_t` and uses cosine distance `dist(a,b) = 1 - clamp(dot(a,b), -1, 1)` in `[0, 2]`. The first valid input establishes baseline `b=x_t` and initializes `D=0`; its per-turn distance is `null`. For each subsequent valid input, it first measures distance against the baseline **before any update for that input**, then applies this EWMA:

```text
d_t = dist(b, x_t)
D_t = (1 - deviationAlpha) * D_previous + deviationAlpha * d_t
```

`deviation()` exposes D. Missing inputs do not update D or the baseline, and a rooted transition does not reset D. The most recent D is retained internally across missing inputs, but exposed as `null` until a valid input is processed again. A larger D means greater deviation from the adaptive topic baseline, rather than greater task failure.

### Candidate confirmation and baseline updates

A candidate can start only when the detector is armed, there is no pending candidate, and both `dist(b, x_t) >= shiftDistance` and `dist(previous, x_t) >= shiftDistance`. Here `previous` is the immediately preceding observed input's valid vector; a missing input clears it. The detector starts armed. Creating a candidate marks its turn `PENDING`, disarms the detector, and freezes the baseline.

Let `K=confirmationTurns`. The candidate is judged after exactly the **next K observed turns**, excluding the candidate turn itself. Dropped inputs, failed embeddings and other missing turns consume positions in K, but cannot supply support. A valid following vector supports the candidate when its distance to the **original candidate vector** is at most `supportDistance`; it is not compared with a moving support centroid. At the end of K:

- At least `requiredSupport` supporting following turns make the candidate `ROOTED`, even if other confirmation turns are missing. The new baseline is the normalized sum of the candidate vector and its supporting vectors, excluding nonsupporting inputs. If every sum component has absolute value below `1e-12`, opposing support vectors have cancelled and the baseline falls back to the original candidate vector.
- Insufficient support with all K following vectors valid makes the candidate `ORPHAN`.
- Insufficient support with any of the K vectors missing makes it `INSUFFICIENT_EVIDENCE`. It is excluded from decided transitions.

While a candidate is pending, the baseline remains frozen, including on valid confirmation turns. A failed confirmation (`ORPHAN` or `INSUFFICIENT_EVIDENCE`) leaves the old baseline unchanged. The turn that settles a candidate cannot also start another candidate or rearm the detector. After settlement, a later valid turn with a valid immediate predecessor and adjacent distance **strictly less than** `shiftDistance` rearms it. Gaps clear the predecessor but do not independently rearm the detector. At most one candidate is pending at a time. Consecutive unrelated questions during that confirmation window share the existing candidate and are not counted as separate transitions. For example, after five inputs on A, unrelated inputs B, C and D followed by A produce one orphan candidate for B with the default settings. The tag can remain `EXTEND` during confirmation and become `DRIFT` when the user returns to A. Use this delayed observation together with the retained inputs and evidence count. This version does not emit `pollution-risk`.

For a valid input that neither starts nor observes a pending candidate, the baseline adapts as follows (including a turn that rearms the detector):

```text
v = (1 - baselineAlpha) * b + baselineAlpha * x_t
b = normalize(v)
```

If every component of `v` has absolute value below `1e-12`, the baseline falls back to `x_t`. The baseline and D are streaming state, not recomputed from the recent-turn window.

`continuity()` (**C**) is `ROOTED / (ROOTED + ORPHAN)` over candidates retained in the bounded window. `decidedCount()` is that denominator. **When `decidedCount()==0`, C defaults to `1.0`; this means no decided transition evidence, not demonstrated continuity.** `PENDING`, `NONE` and `INSUFFICIENT_EVIDENCE` do not enter this fraction. Always show the evidence count alongside C.

There are four topic labels, using `highDeviation` and `highContinuity` as inclusive thresholds:

| Label | D | C | Reading |
| --- | --- | --- | --- |
| `DEEP` | Low | High | Inputs remain near the current baseline. |
| `EXTEND` | High | High | Inputs deviate, with continuity under this heuristic. |
| `SPIN` | Low | Low | Recent decided changes lack support despite lower deviation. |
| `DRIFT` | High | Low | Inputs deviate and recent decided changes lack support. |

These labels depend on model choice, language, window and thresholds. Defaults are not calibrated against your business data. Early labels may use the no-evidence C default, and D may remain high immediately after a supported baseline change because it is smoothed.

### Unavailable and delayed results

`UNAVAILABLE` is an availability state, outside the four topic labels. `snapshot(key)` returns `Optional.empty()` before any eligible input is captured, after `clear(key)`, after eviction, or after closing the meter. An existing snapshot can have **`null` D and C**, for example before the first valid embedding, after failed analysis, or while dropped inputs leave an unresolved gap. Do not render those values as zero or reuse an old label as a current diagnosis.

Inspect `submittedTurns`, `processedTurns`, `version`, each turn's `available` flag, and the failure/drop counters. `processedTurns` includes missing turns accounted for by the analyzer, so equality with `submittedTurns` alone does not prove successful embeddings. `turns()` is a bounded recent history; a turn's `distance()` can be `null`, including the initial baseline or missing input. A queued normal input can leave the snapshot showing the previous result until analysis catches up.

## Resource limits and failure behavior

Pass a `DriftConfig` to `.config(...)` to change the limits or heuristic settings. `DriftConfig.defaults()` uses:

| Setting | Default | Effect |
| --- | --- | --- |
| `windowSize` | 32 | Maximum retained turns per key; D's baseline and smoothing state continue beyond this window. |
| `confirmationTurns` / `requiredSupport` | 3 / 2 | Confirmation horizon and required supporting inputs after a candidate. |
| `baselineAlpha` / `deviationAlpha` | 0.2 / 0.25 | Baseline adaptation and deviation smoothing. |
| `shiftDistance` / `supportDistance` | 0.35 / 0.20 | Candidate and support distance thresholds. |
| `highDeviation` / `highContinuity` | 0.35 / 0.5 | Label thresholds. |
| `embeddingTimeout` | 5 seconds | Logical timeout per embedding request. |
| `maxSessions` | 128 | Maximum tracked keys; least recently accessed state is evicted. |
| `queueCapacity` | 64 | Global waiting analysis queue, in addition to active work. |
| `maxTextChars` | 4096 | UTF-16 source scan and captured text budget per input batch, without splitting a surrogate pair. |
| `maxDimensions` | 8192 | Maximum accepted embedding dimensions. |
| `listenerQueueCapacity` | 16 | Global waiting notification queue, in addition to the running callback. |

The configuration requires `windowSize > confirmationTurns >= requiredSupport >= 1`. Resource limits must be positive. Embedding timeout must be positive and no more than one day. Vectors must be finite, nonzero, within the dimension cap and consistent in dimensions for a tracked key; invalid output or provider failures create missing evidence and increment `failedTurns`.

When the analysis queue is full, the meter **drops the new input**, increments `droppedTurns`, and later accounts for the missing turn. It does not wait for space on the agent path. Listener delivery also uses a single worker and a bounded queue: a full queue drops the new notification and increments `droppedNotifications`; runtime exceptions in callbacks increment `listenerFailures`. Polling `snapshot` can recover current state even if a notification was lost. Keep callbacks short; notification snapshots may already be older than a direct read.

All keys share one FIFO analysis queue and one active analysis. A slow key delays the others. At the default five-second timeout, 64 queued requests that each exhaust their timeout can take roughly 320 seconds to drain after the active request completes. Size the queue for acceptable observation latency. Embedding subscription uses a dedicated single provider worker with a bounded queue. Clear, eviction and close signal the analysis worker to cancel outside the control lock, so provider cancellation callbacks do not run on the agent input path. A blocking cancellation callback can still stall that worker and delay later analysis. Timeout, clear, eviction and close request cancellation, but they cannot force an uncooperative provider or external request to stop. Work can remain stuck if a provider ignores interruption or cancellation, and later analyses may fail or time out. Configure provider network timeouts and cancellation as well. These bounds do not constrain a provider's internal memory or threads.

Listener callbacks have no execution timeout. `clear` and eviction remove queued callbacks for the key; `close` shuts down workers and requests interruption. A callback already running can continue if it ignores interruption, so do not treat clear or close as guaranteed termination of external side effects.

## Privacy and handoff

Captured user text is sent to the explicitly supplied embedding provider and retained in bounded in-memory work queues, snapshots and the recent-turn window. Choose a local provider or redact input before the meter if required by your data policy. Give snapshot consumers and listeners appropriate access, and avoid logging user text indiscriminately. Application-held snapshots and text already sent to a provider cannot be revoked by clearing the meter.

`meter.handoff(agent.threadKey(ctx))` returns a Markdown excerpt of the bounded user text currently retained. It marks truncated turns and rooted candidates where present. It makes no model call and does not create a session. **It is not a complete summary**: older or missing inputs, assistant conclusions, tool results and the rest of agent context are absent. Treat it as user-provided text, review it before reuse, and let the application explicitly decide whether to include it in a new conversation. `clear(key)` removes the meter's side state and queued text for that key without clearing the agent's conversation.

## Offline runnable example

[SessionDriftMeterExample.java](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/documentation/src/main/java/io/agentscope/examples/documentation2/middleware/SessionDriftMeterExample.java) supplies both a fake `EmbeddingModel` and a fake `ChatModelBase`. It sends six incremental user inputs through `ReActAgent.middleware(meter)`, waits on a listener latch for final analysis, then reads `meter.snapshot(agent.threadKey(ctx))`. No credentials or services are required. The vectors are scripted to illustrate a supported topic change and do not measure real semantics.

From the repository root, first install the documentation example module and its dependencies into the local Maven repository, then run the example in a separate Java process. The first command skips tests only to prepare the example's runtime dependencies:

```bash
mvn -T1C -pl agentscope-examples/documentation -am install -DskipTests
mvn -T1C -pl agentscope-examples/documentation exec:exec \
  -Dexec.executable=java \
  -Dexec.args='-classpath %classpath io.agentscope.examples.documentation2.middleware.SessionDriftMeterExample' \
  -Dexec.classpathScope=runtime
```

The example checks that all six inputs were processed without drops or embedding failures and prints `EXTEND` with one decided transition, followed by the bounded handoff excerpt. Its latch wait happens on the command-line main thread, and the meter closes only after the final analysis is read. Running it in a separate Java process also lets its shutdown hooks use the full Maven runtime classpath.

## Optional local Ollama embedding

For real local embeddings, install and start Ollama separately and pull an embedding model such as `nomic-embed-text`. `OllamaTextEmbedding` is provided by `agentscope-extensions-rag-simple`. Replace the fake embedding model with an explicitly configured instance. `OllamaTextEmbedding` does not implement `AutoCloseable`; only the meter belongs in try-with-resources here:

```java
import io.agentscope.core.embedding.ollama.OllamaTextEmbedding;
import io.agentscope.extensions.drift.SessionDriftMeter;

OllamaTextEmbedding embeddingModel = OllamaTextEmbedding.builder()
        .baseUrl("http://localhost:11434")
        .modelName("nomic-embed-text")
        .build();

try (SessionDriftMeter meter = SessionDriftMeter.builder()
        .embeddingModel(embeddingModel)
        .build()) {
    ReActAgent agent = ReActAgent.builder()
            .name("assistant")
            .model(chatModel)
            .middleware(meter)
            .build();
    agent.call("Discuss cache expiration.", ctx).block();
    System.out.println(meter.snapshot(agent.threadKey(ctx)));
}
```

Here `chatModel` and `ctx` are your configured chat model and runtime context from the setup above. The immediate snapshot still has the asynchronous availability behavior described earlier. Local inference still consumes computation and memory. A local embedding service does not make a separately configured remote chat model local, and the meter adds no generative model calls of its own.
