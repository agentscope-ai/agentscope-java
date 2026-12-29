/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.judge.bailian;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.core.model.transport.HttpTransportFactory;
import io.agentscope.extensions.judge.jev.ChoiceAnswer;
import io.agentscope.extensions.judge.jev.ChoiceQuestion;
import io.agentscope.extensions.judge.jev.ImageAsset;
import io.agentscope.extensions.judge.jev.NoulAnswer;
import io.agentscope.extensions.judge.jev.NoulQuestion;
import io.agentscope.extensions.judge.jev.ScoreAnswer;
import io.agentscope.extensions.judge.jev.ScoreQuestion;
import io.agentscope.extensions.judge.jev.SystemOneRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.Disposable;
import reactor.test.StepVerifier;

class BailianDecisionClientTest {

    private static final String URL =
            "https://ws-123.cn-beijing.maas.aliyuncs.com/compatible-mode/v1/systemone";

    private final HttpTransport transport = mock(HttpTransport.class);

    private BailianDecisionClient.Builder builder() {
        return BailianDecisionClient.builder()
                .apiKey("sk-test")
                .workspace("ws-123", "cn-beijing")
                .model("decision-model")
                .transport(transport)
                .retryPolicy(new BailianDecisionRetryPolicy(2, Duration.ofMillis(1)));
    }

    private BailianDecisionClient client() {
        return builder().build();
    }

    private static HttpResponse response(int status, String body) {
        return HttpResponse.builder().statusCode(status).body(body).build();
    }

    /** Ticket triage request from the Bailian documentation. */
    private static SystemOneRequest triageRequest() {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("billing", "支付、退款和账单问题");
        options.put("technical", "产品故障和集成问题");
        return SystemOneRequest.builder()
                .state(Map.of("ticket_id", "T-1001", "content", "订单支付后超过 24 小时仍未到账"))
                .question("department", new ChoiceQuestion("应该由哪个团队处理？", options))
                .question("escalate", new NoulQuestion("是否需要立即通知值班人员？", null))
                .question(
                        "severity",
                        new ScoreQuestion(
                                "这个问题有多严重？",
                                List.of(
                                        "轻微问题，不影响功能",
                                        "部分功能受影响，但存在替代方案",
                                        "核心功能不可用，没有替代方案",
                                        "造成严重业务或安全影响")))
                .build();
    }

    /** Ticket triage response from the Bailian documentation. */
    private static String triageResponse() {
        return """
        {
          "model": "decision-model",
          "request_id": "7b986c65-b223-9341-b5f0-b988e27ecaac",
          "answers": {
            "department": {
              "type": "choice",
              "choice": "billing",
              "confidence": 0.88,
              "probabilities": {"billing": 0.94, "technical": 0.06}
            },
            "escalate": {"type": "noul", "noul": 0.99},
            "severity": {
              "type": "score",
              "score": 2.25,
              "confidence": 0.91,
              "legend": {
                "0": "轻微问题，不影响功能",
                "1": "部分功能受影响，但存在替代方案",
                "2": "核心功能不可用，没有替代方案",
                "3": "造成严重业务或安全影响"
              },
              "probabilities": {"0": 0.0, "1": 0.01, "2": 0.73, "3": 0.26}
            }
          },
          "usage": {"input_tokens": 125},
          "latency_ms": 52.9
        }
        """;
    }

    private static SystemOneRequest choiceRequest(Map<String, Object> options) {
        return SystemOneRequest.builder()
                .state("ticket")
                .question("team", new ChoiceQuestion("Which team?", options))
                .build();
    }

    private static String choiceResponse(String choice, Map<String, Double> probabilities)
            throws Exception {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("type", "choice");
        answer.put("choice", choice);
        answer.put("confidence", 0.9);
        answer.put("probabilities", probabilities);
        return BailianDecisionClient.MAPPER.writeValueAsString(
                Map.of(
                        "model",
                        "decision-model",
                        "answers",
                        Map.of("team", answer),
                        "usage",
                        Map.of("input_tokens", 10)));
    }

    // ---------------------------------------------------------------- happy path

    @Test
    void sendsDocumentedRequestAndParsesAllAnswerTypes() throws Exception {
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, triageResponse()));

        BailianDecisionResult result = client().decideBlocking(triageRequest());

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).execute(captor.capture());
        HttpRequest sent = captor.getValue();
        assertEquals(URL, sent.getUrl());
        assertEquals("POST", sent.getMethod());
        assertEquals("Bearer sk-test", sent.getHeaders().get("Authorization"));
        assertEquals("application/json", sent.getHeaders().get("Content-Type"));

        JsonNode body = BailianDecisionClient.MAPPER.readTree(sent.getBody());
        assertEquals("decision-model", body.get("model").asText());
        assertEquals("T-1001", body.get("state").get("ticket_id").asText());
        JsonNode questions = body.get("questions");
        assertEquals("choice", questions.get("department").get("type").asText());
        assertEquals(
                "产品故障和集成问题", questions.get("department").get("criteria").get("technical").asText());
        assertEquals("noul", questions.get("escalate").get("type").asText());
        assertFalse(questions.get("escalate").has("criteria"), "null criteria must be omitted");
        assertEquals("score", questions.get("severity").get("type").asText());
        assertEquals(4, questions.get("severity").get("criteria").size());

        assertEquals("decision-model", result.model());
        assertEquals("7b986c65-b223-9341-b5f0-b988e27ecaac", result.requestId());
        assertEquals(52.9, result.latencyMs());
        assertEquals(125L, result.usage().inputTokens());

        ChoiceAnswer department =
                assertInstanceOf(ChoiceAnswer.class, result.answers().get("department"));
        assertEquals("billing", department.choice());
        assertEquals(0.88, department.confidence());
        assertEquals(0.94, department.probabilities().get("billing"));

        NoulAnswer escalate = assertInstanceOf(NoulAnswer.class, result.answers().get("escalate"));
        assertEquals(0.99, escalate.noul());

        ScoreAnswer severity =
                assertInstanceOf(ScoreAnswer.class, result.answers().get("severity"));
        assertEquals(2.25, severity.score());
        assertEquals(0.91, severity.confidence());
        assertEquals("核心功能不可用，没有替代方案", severity.legend().get("2"));
        assertEquals(0.73, severity.probabilities().get("2"));
    }

    @Test
    void preservesExplicitStateNullsAndOmitsAbsentProtocolFields() throws Exception {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("approved", null);
        SystemOneRequest request =
                SystemOneRequest.builder()
                        .state(state)
                        .question("team", new ChoiceQuestion(null, Map.of("other", "Other")))
                        .build();
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(response(200, choiceResponse("other", Map.of("other", 1.0))));

        client().decideBlocking(request);

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).execute(captor.capture());
        JsonNode body = BailianDecisionClient.MAPPER.readTree(captor.getValue().getBody());
        assertTrue(body.at("/state/approved").isNull());
        assertFalse(body.has("assets"));
        assertFalse(body.at("/questions/team").has("instructions"));
    }

    @Test
    void requestModelOverridesClientModel() throws Exception {
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, triageResponse()));
        SystemOneRequest base = triageRequest();
        SystemOneRequest request =
                new SystemOneRequest(base.state(), "decision-model-preview", base.questions());

        client().decideBlocking(request);

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).execute(captor.capture());
        JsonNode body = BailianDecisionClient.MAPPER.readTree(captor.getValue().getBody());
        assertEquals("decision-model-preview", body.get("model").asText());
    }

    @Test
    void acceptsSingleOptionChoice() throws Exception {
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(response(200, choiceResponse("other", Map.of("other", 1.0))));

        BailianDecisionResult result =
                client().decideBlocking(choiceRequest(Map.of("other", "Anything else")));

        assertEquals("other", ((ChoiceAnswer) result.answers().get("team")).choice());
    }

    @Test
    void acceptsScoreWiderThanTenLevels() throws Exception {
        int levels = 12;
        List<Object> criteria = new ArrayList<>();
        Map<String, String> legend = new LinkedHashMap<>();
        Map<String, Double> probabilities = new LinkedHashMap<>();
        for (int i = 0; i < levels; i++) {
            criteria.add("level " + i);
            legend.put(Integer.toString(i), "level " + i);
            probabilities.put(Integer.toString(i), i == 7 ? 1.0 : 0.0);
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("type", "score");
        answer.put("score", 7.0);
        answer.put("confidence", 0.95);
        answer.put("legend", legend);
        answer.put("probabilities", probabilities);
        String body =
                BailianDecisionClient.MAPPER.writeValueAsString(
                        Map.of("model", "decision-model", "answers", Map.of("rating", answer)));
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, body));

        BailianDecisionResult result =
                client().decideBlocking(
                                SystemOneRequest.builder()
                                        .state("review")
                                        .question("rating", new ScoreQuestion("Rate it", criteria))
                                        .build());

        assertEquals(7.0, ((ScoreAnswer) result.answers().get("rating")).score());
    }

    @Test
    void missingUsageIsReportedAsUnknownNotZero() throws Exception {
        String body =
                """
                {"model":"decision-model","answers":{"escalate":{"type":"noul","noul":0.2}}}
                """;
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, body));

        BailianDecisionResult result =
                client().decideBlocking(
                                SystemOneRequest.builder()
                                        .state("x")
                                        .question("escalate", new NoulQuestion("Escalate?", null))
                                        .build());

        assertNull(result.usage().inputTokens());
        assertNull(result.requestId());
        assertNull(result.latencyMs());
    }

    // ------------------------------------------------------------ provider limits

    @Test
    void acceptsSixteenQuestionsAndRejectsSeventeenBeforeSending() {
        SystemOneRequest.Builder sixteen = SystemOneRequest.builder().state("x");
        for (int i = 0; i < 16; i++) {
            sixteen.question("q" + i, new NoulQuestion("Q" + i, null));
        }
        BailianDecisionClient.validateRequest(sixteen.build());

        SystemOneRequest.Builder seventeen = SystemOneRequest.builder().state("x");
        for (int i = 0; i < 17; i++) {
            seventeen.question("q" + i, new NoulQuestion("Q" + i, null));
        }
        StepVerifier.create(client().decide(seventeen.build()))
                .expectErrorMatches(
                        e ->
                                e instanceof IllegalArgumentException
                                        && e.getMessage().contains("at most 16"))
                .verify();
        verify(transport, never()).execute(any(HttpRequest.class));
    }

    @Test
    void rejectsAssetsOnTextQuestionsBeforeSending() {
        SystemOneRequest request =
                SystemOneRequest.builder()
                        .state(Map.of("attachment", "screenshot"))
                        .question("q", new NoulQuestion("Is the order paid?", null))
                        .asset("screenshot", new ImageAsset("png", "iVBORw=="))
                        .build();

        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class, () -> client().decideBlocking(request));

        assertTrue(error.getMessage().contains("assets"));
        verify(transport, never()).execute(any(HttpRequest.class));
    }

    @Test
    void rejectsNullChoiceDescriptionsBeforeSending() {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("billing", "payment");
        options.put("other", null);
        SystemOneRequest request = choiceRequest(options);

        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class, () -> client().decideBlocking(request));

        assertTrue(error.getMessage().contains("other"));
        verify(transport, never()).execute(any(HttpRequest.class));
    }

    @Test
    void enforcesChoiceOptionBounds() {
        assertThrows(
                IllegalArgumentException.class,
                () -> BailianDecisionClient.validateRequest(choiceRequest(Map.of())));
        Map<String, Object> max = new LinkedHashMap<>();
        for (int i = 0; i < 255; i++) {
            max.put("o" + i, "option " + i);
        }
        BailianDecisionClient.validateRequest(choiceRequest(max));
        max.put("o255", "one too many");
        assertThrows(
                IllegalArgumentException.class,
                () -> BailianDecisionClient.validateRequest(choiceRequest(max)));
    }

    @Test
    void enforcesScoreLevelBounds() {
        assertThrows(IllegalArgumentException.class, () -> validateScore(1));
        validateScore(2);
        validateScore(255);
        assertThrows(IllegalArgumentException.class, () -> validateScore(256));
    }

    private static void validateScore(int levels) {
        List<Object> criteria = new ArrayList<>();
        for (int i = 0; i < levels; i++) {
            criteria.add("level " + i);
        }
        BailianDecisionClient.validateRequest(
                SystemOneRequest.builder()
                        .state("x")
                        .question("rating", new ScoreQuestion("Rate", criteria))
                        .build());
    }

    @Test
    void rejectsMissingStateAndEmptyQuestions() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        BailianDecisionClient.validateRequest(
                                SystemOneRequest.builder()
                                        .question("q", new NoulQuestion("Q", null))
                                        .build()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        BailianDecisionClient.validateRequest(
                                SystemOneRequest.builder().state("x").build()));
    }

    // ---------------------------------------------------------- malformed answers

    @Test
    void rejectsDuplicateAnswerKeysWithoutRetrying() {
        String body =
                """
                {"model":"decision-model","answers":{
                    "q":{"type":"noul","noul":0},
                    "q":{"type":"noul","noul":1}
                }}
                """;
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, body));
        SystemOneRequest request =
                SystemOneRequest.builder()
                        .state("ticket")
                        .question("q", new NoulQuestion("Escalate?", null))
                        .build();

        BailianDecisionException error =
                assertThrows(
                        BailianDecisionException.class, () -> client().decideBlocking(request));

        assertFalse(error.isRetryable());
        assertEquals(200, error.getStatusCode());
        assertEquals(body, error.getResponseBody());
        verify(transport).execute(any(HttpRequest.class));
    }

    @Test
    void rejectsMismatchedAnswerKeysWithoutRetrying() {
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(
                        response(
                                200,
                                """
                                {"model":"decision-model","request_id":"r-1",
                                 "answers":{"other":{"type":"noul","noul":0.5}}}
                                """));

        BailianDecisionException error =
                assertThrows(
                        BailianDecisionException.class,
                        () ->
                                client().decideBlocking(
                                                SystemOneRequest.builder()
                                                        .state("x")
                                                        .question(
                                                                "escalate",
                                                                new NoulQuestion("Q", null))
                                                        .build()));

        assertTrue(error.getMessage().contains("answer keys"));
        assertFalse(error.isRetryable());
        assertEquals("r-1", error.getRequestId());
        assertEquals(200, error.getStatusCode());
        verify(transport, times(1)).execute(any(HttpRequest.class));
    }

    @Test
    void rejectsAnswerOfWrongType() {
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(
                        response(
                                200,
                                """
                                {"model":"decision-model",
                                 "answers":{"team":{"type":"noul","noul":0.5}}}
                                """));

        BailianDecisionException error =
                assertThrows(
                        BailianDecisionException.class,
                        () -> client().decideBlocking(choiceRequest(Map.of("a", "A", "b", "B"))));
        assertTrue(error.getMessage().contains("must have type choice"));
    }

    @Test
    void rejectsUnknownChoiceAndBadProbabilities() throws Exception {
        Map<String, Object> options = Map.of("a", "A", "b", "B");
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(response(200, choiceResponse("c", Map.of("a", 0.5, "b", 0.5))))
                .thenReturn(response(200, choiceResponse("a", Map.of("a", 0.5, "b", 0.2))))
                .thenReturn(response(200, choiceResponse("a", Map.of("a", 1.0))));

        assertTrue(
                assertThrows(
                                BailianDecisionException.class,
                                () -> client().decideBlocking(choiceRequest(options)))
                        .getMessage()
                        .contains("unknown option"));
        assertTrue(
                assertThrows(
                                BailianDecisionException.class,
                                () -> client().decideBlocking(choiceRequest(options)))
                        .getMessage()
                        .contains("sum to 1"));
        assertTrue(
                assertThrows(
                                BailianDecisionException.class,
                                () -> client().decideBlocking(choiceRequest(options)))
                        .getMessage()
                        .contains("match the question criteria"));
    }

    @Test
    void rejectsScoreOutsideRubricRange() {
        String body =
                """
                {"model":"decision-model","answers":{"rating":{"type":"score","score":2.5,
                 "confidence":0.9,"legend":{"0":"low","1":"high"},
                 "probabilities":{"0":0.5,"1":0.5}}}}
                """;
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, body));

        BailianDecisionException error =
                assertThrows(
                        BailianDecisionException.class,
                        () ->
                                client().decideBlocking(
                                                SystemOneRequest.builder()
                                                        .state("x")
                                                        .question(
                                                                "rating",
                                                                new ScoreQuestion(
                                                                        "Rate",
                                                                        List.of("low", "high")))
                                                        .build()));
        assertTrue(error.getMessage().contains("rubric range"));
    }

    @Test
    void rejectsUnparseableBody() {
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, "not json"));

        BailianDecisionException error =
                assertThrows(
                        BailianDecisionException.class,
                        () -> client().decideBlocking(triageRequest()));
        assertTrue(error.getMessage().contains("parse"));
        assertEquals("not json", error.getResponseBody());
        assertFalse(error.isRetryable());
    }

    // ---------------------------------------------------------------- HTTP errors

    @Test
    void parsesProviderErrorAndDoesNotRetryClientErrors() {
        String body =
                """
                {"code":"InvalidParameter","error_code":"ASSET_UNREFERENCED",
                 "message":"Asset tracking_page has no matching full-string reference.",
                 "details":{"stage":"references"},
                 "request_id":"0cd8d01b-a8c2-4ceb-9f11-f8dbc6a31d6b"}
                """;
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(400, body));

        BailianDecisionException error =
                assertThrows(
                        BailianDecisionException.class,
                        () -> client().decideBlocking(triageRequest()));

        assertEquals(400, error.getStatusCode());
        assertEquals("ASSET_UNREFERENCED", error.getErrorCode());
        assertEquals("0cd8d01b-a8c2-4ceb-9f11-f8dbc6a31d6b", error.getRequestId());
        assertTrue(error.getMessage().contains("no matching full-string reference"));
        assertFalse(error.isRetryable());
        verify(transport, times(1)).execute(any(HttpRequest.class));
    }

    @Test
    void fallsBackToGenericCodeAndStatusMessage() {
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(response(401, "{\"code\":\"InvalidApiKey\"}"))
                .thenReturn(response(403, ""));

        BailianDecisionException first =
                assertThrows(
                        BailianDecisionException.class,
                        () -> client().decideBlocking(triageRequest()));
        assertEquals("InvalidApiKey", first.getErrorCode());
        assertTrue(first.getMessage().contains("HTTP 401"));

        BailianDecisionException second =
                assertThrows(
                        BailianDecisionException.class,
                        () -> client().decideBlocking(triageRequest()));
        assertNull(second.getErrorCode());
        assertTrue(second.getMessage().contains("HTTP 403"));
    }

    @Test
    void retriesServerErrorsThenSucceeds() {
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(response(500, "{\"code\":\"ResponseTimeout\"}"))
                .thenReturn(response(503, "{\"code\":\"ServiceUnavailable\"}"))
                .thenReturn(response(200, triageResponse()));

        BailianDecisionResult result = client().decideBlocking(triageRequest());

        assertEquals("decision-model", result.model());
        verify(transport, times(3)).execute(any(HttpRequest.class));
    }

    @Test
    void surfacesLastRetryableErrorWhenRetriesAreExhausted() {
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(response(429, "{\"code\":\"Throttling\",\"message\":\"slow down\"}"));

        BailianDecisionException error =
                assertThrows(
                        BailianDecisionException.class,
                        () -> client().decideBlocking(triageRequest()));

        assertEquals(429, error.getStatusCode());
        assertTrue(error.isRetryable());
        verify(transport, times(3)).execute(any(HttpRequest.class));
    }

    @Test
    void retriesRetryableTransportFailures() {
        when(transport.execute(any(HttpRequest.class)))
                .thenThrow(new HttpTransportException("connection reset", 502, "bad gateway"))
                .thenReturn(response(200, triageResponse()));

        client().decideBlocking(triageRequest());

        verify(transport, times(2)).execute(any(HttpRequest.class));
    }

    // ---------------------------------------------------- timeout and cancellation

    @Test
    void timesOutSlowAttempt() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        when(transport.execute(any(HttpRequest.class)))
                .thenAnswer(
                        invocation -> {
                            release.await(2, TimeUnit.SECONDS);
                            return response(200, triageResponse());
                        });
        BailianDecisionClient client =
                builder()
                        .retryPolicy(BailianDecisionRetryPolicy.none())
                        .timeout(Duration.ofMillis(50))
                        .build();

        try {
            StepVerifier.create(client.decide(triageRequest()))
                    .expectErrorMatches(
                            e ->
                                    e instanceof BailianDecisionException ex
                                            && ex.isRetryable()
                                            && ex.getMessage().contains("timed out after 50ms"))
                    .verify(Duration.ofSeconds(2));
        } finally {
            release.countDown();
        }
    }

    @Test
    void cancellationStopsFurtherAttempts() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch called = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(transport.execute(any(HttpRequest.class)))
                .thenAnswer(
                        invocation -> {
                            calls.incrementAndGet();
                            called.countDown();
                            release.await(2, TimeUnit.SECONDS);
                            return response(503, "{}");
                        });
        AtomicReference<Object> signal = new AtomicReference<>();

        Disposable subscription =
                client().decide(triageRequest())
                        .subscribe(signal::set, signal::set, () -> signal.set("complete"));
        assertTrue(called.await(2, TimeUnit.SECONDS), "transport was not called");
        subscription.dispose();
        release.countDown();
        Thread.sleep(100);

        assertEquals(1, calls.get(), "a cancelled call must not be retried");
        assertNull(signal.get(), "a cancelled call must not emit");
    }

    @Test
    void eachSubscriptionSendsANewRequest() {
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, triageResponse()));
        var mono = client().decide(triageRequest());

        mono.block();
        mono.block();

        verify(transport, times(2)).execute(any(HttpRequest.class));
    }

    // --------------------------------------------------------------- configuration

    @Test
    void resolvesEndpointFromBaseUrlOrFullEndpoint() {
        assertEquals(URL, client().endpointUrl());
        assertEquals(
                URL,
                BailianDecisionClient.builder()
                        .apiKey("k")
                        .model("decision-model")
                        .transport(transport)
                        .baseUrl("https://ws-123.cn-beijing.maas.aliyuncs.com/compatible-mode/")
                        .build()
                        .endpointUrl());
        assertEquals(
                "http://gateway.internal/decide",
                BailianDecisionClient.builder()
                        .apiKey("k")
                        .model("decision-model")
                        .transport(transport)
                        .endpoint("http://gateway.internal/decide/")
                        .build()
                        .endpointUrl());
    }

    @Test
    void rejectsAmbiguousOrInvalidEndpoints() {
        assertThrows(
                IllegalArgumentException.class,
                () -> builder().baseUrl("https://example.com").build());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        BailianDecisionClient.builder()
                                .apiKey("k")
                                .model("decision-model")
                                .transport(transport)
                                .build());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        BailianDecisionClient.builder()
                                .apiKey("k")
                                .model("decision-model")
                                .transport(transport)
                                .baseUrl(URL)
                                .build());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        BailianDecisionClient.builder()
                                .apiKey("k")
                                .model("decision-model")
                                .transport(transport)
                                .endpoint("ftp://example.com/systemone")
                                .build());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        BailianDecisionClient.builder()
                                .apiKey("k")
                                .model("decision-model")
                                .transport(transport)
                                .workspace("ws-123", "evil.com/x")
                                .build());
    }

    @Test
    void requiresApiKeyModelAndPositiveTimeout() {
        assertThrows(IllegalArgumentException.class, () -> builder().apiKey(" ").build());
        assertThrows(IllegalArgumentException.class, () -> builder().model(null).build());
        assertThrows(
                IllegalArgumentException.class, () -> builder().timeout(Duration.ZERO).build());
    }

    @Test
    void resolvesDefaultTransportAtBuildTimeAndNeverClosesIt() {
        HttpTransport first = mock(HttpTransport.class);
        HttpTransport second = mock(HttpTransport.class);
        HttpTransport original = HttpTransportFactory.getDefault();
        try {
            HttpTransportFactory.setDefault(first);
            BailianDecisionClient.Builder builder =
                    BailianDecisionClient.builder()
                            .apiKey("k")
                            .model("decision-model")
                            .workspace("ws-123", "cn-beijing");
            HttpTransportFactory.setDefault(second);
            when(second.execute(any(HttpRequest.class)))
                    .thenReturn(response(200, triageResponse()));

            builder.build().decideBlocking(triageRequest());

            verify(second).execute(any(HttpRequest.class));
            verify(first, never()).execute(any(HttpRequest.class));
            verify(second, never()).close();
        } finally {
            HttpTransportFactory.setDefault(original);
            HttpTransportFactory.unregister(first);
            HttpTransportFactory.unregister(second);
        }
    }
}
