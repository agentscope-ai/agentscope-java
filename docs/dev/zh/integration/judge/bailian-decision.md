---
title: 百炼决策模型
description: 通过 System One 请求调用阿里云百炼的决策模型。
en_link: /dev/en/integration/judge/bailian-decision
---

阿里云百炼的决策模型针对一份共享的 `state` 回答问题，返回概率、固定选项或量表评分。扩展 `agentscope-extensions-bailian-decision` 位于 `agentscope-extensions-judge` 下，复用 JEV 中的 System One 请求和答案类型，通过独立于聊天模型 API 的 `BailianDecisionClient` 使用。

请使用 `decision-model`。预览模型 `decision-model-preview` 的计划下线日期为 2026 年 12 月 14 日。迁移时，请同时检查客户端配置和单次请求中指定的模型名。

服务端校验 [268,288 个 token 的输入上限](https://help.aliyun.com/zh/model-studio/decision-model-stable)，超限时返回 HTTP 错误。客户端不统计 token。

## 依赖

使用 AgentScope BOM 时可以省略版本。

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-bailian-decision</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## 第一次决策

设置 `DASHSCOPE_API_KEY`，或在 builder 上调用 `apiKey(...)`，后者优先。运行下面的代码会把 state 和问题发送到阿里云，可能产生费用。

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
        .state(Map.of("content", "订单支付后超过 24 小时仍未到账"))
        .question("department", new ChoiceQuestion("应该由哪个团队处理？",
                Map.of("billing", "支付、退款和账单问题", "technical", "产品故障和集成问题")))
        .question("escalate", new NoulQuestion("是否需要立即通知值班人员？", null))
        .build();
BailianDecisionResult result = client.decideBlocking(request);
ChoiceAnswer department = (ChoiceAnswer) result.answers().get("department");
System.out.println(department.choice() + " " + department.probabilities());
```

`decide()` 返回冷 `Mono`，每次订阅都会发送一次新请求。`decideBlocking()` 供非响应式线程使用。请求上非空的 `model` 会覆盖客户端的模型。

## 接入地址

builder 上必须且只能设置以下一种：

| Builder 方法 | 实际 URL |
| --- | --- |
| `workspace(workspaceId, region)` | `https://{workspaceId}.{region}.maas.aliyuncs.com/compatible-mode/v1/systemone` |
| `baseUrl(url)` | `url` + `/v1/systemone`，例如 `https://ws-xxx.cn-beijing.maas.aliyuncs.com/compatible-mode` |
| `endpoint(url)` | 原样使用 `url`，适用于网关或代理 |

业务空间 ID 和地域必须是合法的 DNS label。文档列出的地域有 `cn-beijing`、`ap-southeast-1`、`us-east-1`、`eu-central-1`、`ap-northeast-1` 和 `cn-hongkong`。URL 必须是绝对的 `http` 或 `https` 地址，不能带查询参数或片段。`baseUrl` 如果已经以 `/v1/systemone` 结尾会被拒绝，避免路径重复拼接。

## 问题、答案与限制

| 问题 | 选项 | 答案 |
| --- | --- | --- |
| `NoulQuestion` | 无 | `NoulAnswer.noul()`：[0, 1] 之间的概率 |
| `ChoiceQuestion` | 1–255 个具名选项 | `ChoiceAnswer`：`choice`、每个选项的 `probabilities`、`confidence` |
| `ScoreQuestion` | 2–255 个有序等级 | `ScoreAnswer`：`score` 位于 [0, 等级数 − 1]，`legend` 和 `probabilities` 的键为 `"0"`…，以及 `confidence` |

请求必须有非空的 `state`，问题数为 1–16。客户端会保留 `state` 中显式传入的 `null`，例如 `{"approved": null}`。每个选择题选项的描述都不能为 `null`。客户端暂不支持图片输入，即使是文本问题，只要 `assets` 非空，客户端就会在发送前拒绝请求。

客户端会拒绝包含重复 JSON 键的决策响应。每个问题 ID 必须恰好对应一个类型匹配的答案，所选选项必须存在，概率的键必须与选项一致，概率之和必须为 1，评分不能超出量表范围。不满足这些条件的响应会抛出不可重试的 `BailianDecisionException`。

## 结果元数据

`BailianDecisionResult` 提供 `model()`、`requestId()`、`answers()`、`usage()` 和 `latencyMs()`。服务端只返回 `usage().inputTokens()`。缺少 usage 时 `inputTokens()` 为 `null` 而不是 `0`，调用方可以区分“未上报”和“零消耗”。`requestId()` 和 `latencyMs()` 也可能为 `null`。

## 错误、重试、超时与取消

服务端错误会转成 `BailianDecisionException`，可通过 `getStatusCode()`、`getErrorCode()`（服务端的 `error_code`，缺失时取 `code`）、`getRequestId()`、`getResponseBody()` 和 `isRetryable()` 读取。大多数参数校验错误是 HTTP 400，不会重试。

`retryPolicy(...)` 控制重试，默认为 `BailianDecisionRetryPolicy.defaults()`（重试 2 次，初始退避 500 ms，指数退避并带抖动）。HTTP 429、HTTP 5xx、可重试的传输层错误和单次超时会重试。使用 `BailianDecisionRetryPolicy.none()` 可关闭重试。重试用尽后抛出最后一次的错误。

`timeout(...)`（默认 30 秒）作用于每一次尝试。取消订阅会中止当前尝试，并停止后续重试。

## Transport 所有权

未调用 `transport(...)` 时，builder 在 `build()` 时取 `HttpTransportFactory.getDefault()`。无论 transport 是传入的还是共享的，客户端都不会关闭它，生命周期由应用自己管理。

可运行示例见 `agentscope-examples/documentation` 中的 `BailianDecisionExample`。
