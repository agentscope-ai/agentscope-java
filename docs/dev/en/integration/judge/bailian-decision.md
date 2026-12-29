---
title: Bailian Decision Model
description: Call the Alibaba Cloud Model Studio (Bailian) decision model with System One requests.
zh_link: /dev/zh/integration/judge/bailian-decision
---

The Alibaba Cloud Model Studio (Bailian) decision model answers questions about a shared `state` with a probability, a fixed choice, or a rubric score. The `agentscope-extensions-bailian-decision` extension lives under `agentscope-extensions-judge`, reuses the System One request and answer types from JEV, and exposes `BailianDecisionClient` independently of the chat model APIs.

Use `decision-model`. If you previously used `decision-model-preview`, update the model name in both the client configuration and any per-request overrides. The preview model was scheduled for retirement on December 14, 2026.

The provider enforces the [268,288-token input limit](https://help.aliyun.com/zh/model-studio/decision-model-stable) and reports violations as HTTP errors. The client does not count tokens.

## Dependency

With the AgentScope BOM, omit the version.

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-bailian-decision</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## First decision

Set `DASHSCOPE_API_KEY`, or pass `apiKey(...)` to the builder, which takes precedence. Running the following code sends the state and questions to Alibaba Cloud and may incur charges.

```java
import io.agentscope.extensions.judge.bailian.BailianDecisionClient;
import io.agentscope.extensions.judge.bailian.BailianDecisionResult;
import io.agentscope.extensions.judge.jev.ChoiceAnswer;
import io.agentscope.extensions.judge.jev.ChoiceQuestion;
import io.agentscope.extensions.judge.jev.NoulQuestion;
import io.agentscope.extensions.judge.jev.SystemOneRequest;
import java.util.Map;

BailianDecisionClient client = BailianDecisionClient.builder()
        .workspace("ws-xxxxxxxx", "cn-beijing")
        .model("decision-model")
        .build();
SystemOneRequest request = SystemOneRequest.builder()
        .state(Map.of("content", "My payment has not arrived 24 hours after checkout."))
        .question("department", new ChoiceQuestion("Which team should handle this?",
                Map.of("billing", "Payments and refunds", "technical", "Product issues")))
        .question("escalate", new NoulQuestion("Should on-call be paged now?", null))
        .build();
BailianDecisionResult result = client.decideBlocking(request);
ChoiceAnswer department = (ChoiceAnswer) result.answers().get("department");
System.out.println(department.choice() + " " + department.probabilities());
```

`decide()` returns a cold `Mono`: each subscription sends a new request. `decideBlocking()` is a convenience for non-reactive threads. A non-blank `model` on the request overrides the client model.

## Endpoint

Set exactly one of the following on the builder:

| Builder method | Resulting URL |
| --- | --- |
| `workspace(workspaceId, region)` | `https://{workspaceId}.{region}.maas.aliyuncs.com/compatible-mode/v1/systemone` |
| `baseUrl(url)` | `url` + `/v1/systemone`, for example `https://ws-xxx.cn-beijing.maas.aliyuncs.com/compatible-mode` |
| `endpoint(url)` | `url` as given, for a gateway or proxy |

The workspace ID and region must be DNS labels. Documented regions include `cn-beijing`, `ap-southeast-1`, `us-east-1`, `eu-central-1`, `ap-northeast-1` and `cn-hongkong`. URLs must be absolute `http` or `https` URLs without a query or fragment. A `baseUrl` that already ends with `/v1/systemone` is rejected so the path is not appended twice.

## Questions, answers and limits

| Question | Criteria | Answer |
| --- | --- | --- |
| `NoulQuestion` | none | `NoulAnswer.noul()`: probability in [0, 1] |
| `ChoiceQuestion` | 1–255 named options | `ChoiceAnswer`: `choice`, `probabilities` per option, `confidence` |
| `ScoreQuestion` | 2–255 ordered levels | `ScoreAnswer`: `score` in [0, levels − 1], `legend` and `probabilities` keyed `"0"`…, `confidence` |

A request needs a non-null `state` and 1–16 questions. The client preserves explicit `null` values inside `state`, such as `{"approved": null}`. Each choice option needs a non-null description. The client does not support image inputs and rejects non-empty `assets` before sending the request, even for text questions.

The client rejects duplicate JSON keys in a decision response. Each question ID must have exactly one answer of the expected type. A chosen option must exist, probability keys must match the criteria, probabilities must sum to 1, and scores must stay inside the rubric. A response that fails these checks raises a non-retryable `BailianDecisionException`.

## Result metadata

`BailianDecisionResult` exposes `model()`, `requestId()`, `answers()`, `usage()` and `latencyMs()`. The service reports only `usage().inputTokens()`. When usage is absent, `inputTokens()` is `null` rather than `0`, so callers can tell "not reported" from "free". `requestId()` and `latencyMs()` may also be `null`.

## Errors, retries, timeout and cancellation

Provider errors become `BailianDecisionException` with `getStatusCode()`, `getErrorCode()` (the provider's `error_code`, or `code` when absent), `getRequestId()`, `getResponseBody()` and `isRetryable()`. Most validation failures are HTTP 400 and are not retried.

`retryPolicy(...)` controls retries; the default is `BailianDecisionRetryPolicy.defaults()` (2 retries, 500 ms initial exponential backoff with jitter). HTTP 429, HTTP 5xx, retryable transport failures and attempt timeouts are retried. Use `BailianDecisionRetryPolicy.none()` to disable retries. When retries are exhausted, the last error is raised.

`timeout(...)` (default 30 seconds) applies to each attempt. Disposing the subscription cancels the pending attempt and stops further retries.

## Transport ownership

Without `transport(...)`, the builder takes `HttpTransportFactory.getDefault()` when `build()` is called. The client never closes the transport, whether passed in or shared, so the application keeps control of its lifecycle.

See `BailianDecisionExample` in `agentscope-examples/documentation` for a runnable example.
