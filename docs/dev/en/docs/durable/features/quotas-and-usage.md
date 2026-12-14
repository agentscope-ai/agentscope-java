---
title: "Quotas and usage tracking"
description: "Set per-Turn model and token budgets, control request and recovery retries, and track model, summary, and tool usage across hosts."
zh_link: /dev/zh/docs/durable/features/quotas-and-usage
---

One Turn can span several reasoning rounds, tool calls, [context compaction](/dev/en/docs/durable/features/context-compaction), and a change of host. Use `DurableSettings` to limit future calls and `turn.usage()` to read consumption across all Runs. Prior consumption still counts when another instance takes over the same Turn.

**Model accounting and budgets.** `AgentScopeAdapter` supports the budgets, `modelRetry` and usage tracking on this page. Check `adapter.capabilities().features().modelAccounting()` for accounting and budget enforcement. If the adapter lacks this capability, setting `maxModelCallsPerTurn` or `maxTokensPerTurn` fails the Turn before the adapter runs. Read `turn.status().error()` for the reason.

Without limits the Turn can run, and `turn.usage().total().complete()` returns `false`. A zero call count means no calls were recorded. Spring AI and Spring AI Alibaba still report managed tool counts through `turn.usage().tools()`. Track model costs at the call site. All adapters can use `recoveryPolicy`. See the [framework comparison](/dev/en/docs/durable/index#framework-adapters).

## Choose the scope

| What to control | Configuration | When it applies |
| --- | --- | --- |
| Input size for one request | `HarnessAgent.builder().contextPolicy(...)` | Harness selects material and compacts history when preparing each request. |
| Reasoning iterations per task | `maxIters(n)` on the Agent builder | Uses the native reasoning position. Applying a previously obtained tool result on recovery does not consume an extra iteration. |
| Model calls and cumulative tokens per Turn | `maxModelCallsPerTurn` and `maxTokensPerTurn` in `DurableSettings` | `AgentScopeAdapter` checks before each new call, including recorded auxiliary calls such as summaries. |
| Concurrent Threads on one host | `DurableRuntime.builder().parallelism(n)` | Each execution host has its own capacity. |
| Tenant daily budget or account balance | Application quota service | Reserve by tenant and request ID at admission, then reconcile observed usage. |

## Configure budgets and retries

Use `backend` and `adapter` from the [quick start](/dev/en/docs/durable/quickstart). This execution host allows eight model calls per Turn and stops admitting new calls when known input and output reach 60,000 tokens.

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSettings;
import io.agentscope.durable.DurableTypes.RecoveryPolicy;

var settings = DurableSettings.builder()
        .modelRetry(new RecoveryPolicy(1, 500, 2_000))
        .recoveryPolicy(new RecoveryPolicy(2, 1_000, 10_000))
        .maxModelCallsPerTurn(8)
        .maxTokensPerTurn(60_000)
        .build();

var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("quickstart-demo", "v1", adapter)
        .settings(settings)
        .build();
runtime.start();
```

Both limits are off by default. Set either or both to positive values. **Reaching a limit blocks the next call.** A Turn can finish normally if the last call already produced its final answer. If further reasoning is required, the default behavior is to fail the Turn with `FAILED`. Read `turn.status().error()` for the limit that was reached. A new Turn starts with a fresh budget.

For example, a call admitted at 59,000 tokens may consume 2,000 more. Its result is retained, known usage reaches 61,000, and the remaining budget reads zero. In-flight requests, retries within a call, concurrent calls, and missing provider data can all lead to an overrun. For strict spending limits, reserve funds before dispatch and cap individual outputs.

### How the two retry policies interact

In `RecoveryPolicy(maxRetries, initialDelayMillis, maxDelayMillis)`, the first argument counts retries **after the initial attempt**. Set it to `0` to disable retries at that layer. The other arguments set the initial backoff and its upper bound in milliseconds.

| Setting | On failure | Effect in this example |
| --- | --- | --- |
| `modelRetry(...)` | For direct calls, the adapter supplies the policy to models that honor `ExecutionConfig`. Core's standard retry logic checks the error and stops resending once visible content has been emitted. | At most two attempts for a logical call. Both may consume tokens. |
| `recoveryPolicy(...)` | If the invocation still fails with a recoverable error, Runtime records the failure count and retry time, then reschedules the same Turn. | Up to two additional recoveries, after one and two seconds. Invoking the Agent again starts a new Run. |

Omit `modelRetry` to keep the model's own configuration. By default, Runtime allows three additional recoveries, doubling the delay from one second up to a 30-second cap. To configure just this layer, use `DurableRuntime.builder().recoveryPolicy(...)`. Neither policy authorizes repeating an external tool with an uncertain outcome. See [Interruption and recovery](/dev/en/docs/durable/features/interruption-recovery).

For **dynamic settings**, replace `.settings(settings)` with `.settings(key -> policies.get(key.session().namespace()))`. Supply a thread-safe `policies` map with a non-null policy for each namespace. Runtime resolves settings by `ThreadKey` once per claim attempt and uses that snapshot throughout the invocation. Keep the source consistent across hosts. The first recorded execution failure pins the Turn's recovery policy. A replacement respects the recorded retry count and backoff, and compares the current model limits with the Turn's existing usage.

For direct calls, `ReActAgent.builder().modelExecutionConfig(...)` also accepts timeouts, backoff durations and retry predicates. These settings stay local to the process. Changing backoff preserves the replay identity of a committed response. Generation parameters such as temperature and tool choice still affect request matching.

**A separate ModelWorker** uses its own connection and retry settings. The Brain omits API keys, headers, endpoint addresses, query parameters and `ExecutionConfig` from the queued options. Pass the following `executor` to [ModelWorker](/dev/en/docs/durable/features/interruption-recovery). The Agent host still handles Turn admission and recovery.

```java
import io.agentscope.durable.agentscope.ModelExecutor;

var executor = ModelExecutor.using(name -> model, settings);
```

## Read consumption and remaining budget

Call `usage()` after submission or completion. For example, a service can refresh a usage panel on the terminal Turn event and reacquire the same task with `session.getTurn(turnId)` after reconnecting.

```java
var usage = turn.usage();
var total = usage.total();
var remaining = settings.remaining(usage);

System.out.printf("calls=%d requests=%d retries=%d tokens=%d complete=%s%n",
        total.calls(), total.requests(), total.retries(),
        total.knownTokens(), total.complete());
System.out.printf("remaining calls=%s tokens=%s%n",
        remaining.modelCalls(), remaining.tokens());

for (var row : usage.models()) {
    var tokens = row.usage().tokens();
    System.out.printf("%s/%s %s input=%s output=%s%n",
            row.provider(), row.model(), row.purpose(),
            tokens.inputTokens(), tokens.outputTokens());
}
```

A single call with the quick start's offline model prints `calls=1 requests=0 retries=0 tokens=0 complete=false` and leaves `7` calls. That model reports no token counts, so `knownTokens()` only reflects the known portion. Set a call limit as well when a provider may omit usage.

| API | Scope |
| --- | --- |
| `turn.usage(runId)` | One Run. Find its ID with `turn.listRuns(null, 100)`. |
| `turn.usage()` | Every Run of this Turn, including pauses, resumptions, and host changes. Use this scope with `settings.remaining(...)`. |
| `thread.usage()` | All Turns of this Thread. |
| `session.usage()` | All Threads in the Session, including separate child Threads. The parent's Turn budget covers only its own calls. |

For the current task, use `turn.usage()`, `turn.usage(runId)`, and `turn.taskGraph()`. The built-in transactional backend uses a per-Turn index to read tool records for new Turns. Turns created before the upgrade still filter Thread history and require no migration.

Each query aggregates committed records within the selected scope. Unlimited fields in `remaining` return `null`. With dynamic settings, use the same policy as the execution host. The public HTTP operation is `getUsage` with `session` and optional nested selectors `threadId`, `turnId`, and `runId`.

### Read calls, requests, and retries

Suppose the first request fails after reporting four input tokens and one output token. A successful retry reports ten input tokens and five output tokens.

| Field | Value | Meaning |
| --- | --- | --- |
| `calls` | 1 | One logical call started. Replaying committed output or collecting a queued reply consumes no additional call. |
| `requests` / `retries` | 2 / 1 | Two observed provider requests, one of them a retry within the call. |
| `knownTokens()` | 20 | Fourteen input plus six output tokens. Cache and reasoning `details` are already included. |
| `complete()` | `false` | A request failed. Known usage counts, but final charges need reconciliation. |

`models()` breaks down the same totals by provider, model, and purpose. `REASONING` is the primary reasoning call. `SUMMARY` includes conversation and memory summaries. An unobserved provider has a `null` name. For a queued call, the dispatch Run owns the call count and the receiving Run owns the returned tokens. Retries hidden inside a Worker or a custom model cannot be inferred.

<Accordion title="Inspect provider requests for one Run">

Pass `null` as the second argument of `turn.listModelCalls(runId, null, cursor, limit)` to include every call in the Run. Supply a `stepId` to narrow the scope. For a known call ID, use `turn.getModelCall(runId, modelCallId)`.

```java
String cursor = null;
do {
    var page = turn.listModelCalls(runId, null, cursor, 100);
    for (var call : page.items()) {
        System.out.println(call.modelCallId() + " " + call.status()
                + " usage=" + call.usage() + " complete=" + call.usageComplete());
        for (var request : call.requests()) {
            System.out.println(request.requestId() + " attempt=" + request.attempt()
                    + " " + request.status() + " usage=" + request.usage());
        }
    }
    cursor = page.cursor();
} while (cursor != null);
```

`PROVIDER_ATTEMPTS` means individual attempts are observable. `MODEL_CALL` records the logical call only. An empty `requests()` can still incur charges. A lost request has status `LOST` and retains any known partial usage. Missing counts stay `null`. Display completeness alongside the totals so users can recognize missing data.

</Accordion>

## Track tool usage separately

`usage.tools()` groups calls by tool name, counting each tool call ID once. A tool that calls an independent model service can include cumulative tokens for that call in the returned `ToolResultBlock`. Report only additional consumption to avoid duplicating model usage already captured by the framework.

```java
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.durable.DurableTypes.TokenUsage;
import java.util.Map;

var result = ToolResultBlock.success("indexed")
        .withMetadata(Map.of("durable.usage",
                new TokenUsage(1_200L, 80L, Map.of())));
```

For a tool named `index`, read `usage.tools().get("index")`. `calls()` counts tool calls, `reports()` counts calls with valid reports, and `tokens()` sums the latest valid report for each call. Calls without reports are still counted. Tool reports are displayed separately and do not reduce the Turn's model token budget.

## Estimate cost

When every call uses the same rates, estimate charges using prices per million input and output tokens. The example rates are 2 and 8 in your application's currency.

```java
import java.math.BigDecimal;

var estimate = total.estimateCost(new BigDecimal("2.00"), new BigDecimal("8.00"));
System.out.println("estimate=" + estimate + " complete=" + total.complete());
```

For different model prices, iterate over `usage.models()` and price each `row.usage()` separately. The application handles cache discounts, tiered pricing, tool charges, and billing reconciliation. Choose one level for pricing because totals, model breakdowns, and request details cover the same usage.
