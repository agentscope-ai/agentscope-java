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

package io.agentscope.extensions.judge.jev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import io.agentscope.core.model.transport.HttpTransportFactory;
import io.agentscope.extensions.judge.jev.evaluation.JevTextBackend;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.test.StepVerifier;

class JevClientTest {

    private final HttpTransport transport = mock(HttpTransport.class);

    private JevClient client() {
        return JevClient.builder()
                .apiKey("test-key")
                .baseUrl("http://typesafe.test")
                .model("jev-latest")
                .transport(transport)
                .retryPolicy(new JevRetryPolicy(2, Duration.ofMillis(1)))
                .build();
    }

    private SystemOneRequest request() {
        return SystemOneRequest.builder()
                .state("My payouts are failing")
                .question(
                        "team",
                        new ChoiceQuestion(
                                "Which team should handle this?",
                                Map.of("billing", "Payments", "technical", "Bugs")))
                .build();
    }

    private static HttpResponse response(int status, String body) {
        return HttpResponse.builder().statusCode(status).body(body).build();
    }

    private static String successBody() {
        return """
        {
          "model": "jev-1.13.0",
          "answers": {
            "team": {
              "type": "choice",
              "choice": "technical",
              "probabilities": {
                "billing": 0.2,
                "technical": 0.8
              },
              "confidence": 0.77
            }
          },
          "usage": {
            "input_tokens": 100,
            "output_tokens": 20
          }
        }
        """;
    }

    @Test
    void sendsInlineImagesAndReadsMixedAnswers() throws Exception {
        var image = ImageAsset.fromBytes("png", new byte[] {(byte) 0x89, 0x50, 0x4e, 0x47});
        var request =
                SystemOneRequest.builder()
                        .model("jev-1.14.0")
                        .state(Map.of("screen", "screen-1"))
                        .asset("screen-1", image)
                        .asset("icon-2", new ImageAsset("jpeg", "/9j/"))
                        .question("visible", new NoulQuestion("Does the screen show icon-2?", null))
                        .question("location", new BoxQuestion("Locate icon-2 in the screen"))
                        .build();
        String json =
                """
                {
                  "model": "jev-1.14.0",
                  "answers": {
                    "visible": {"type": "noul", "noul": 0.99},
                    "location": {"type": "box", "confidence": 0.9,
                                 "box": {"top": 0, "bottom": 0.4, "left": 0.5, "right": 1}}
                  },
                  "usage": {"input_tokens": 120, "output_tokens": 10}
                }
                """;
        when(transport.execute(any())).thenReturn(response(200, json));

        var result = client().systemOneBlocking(request);
        var captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).execute(captor.capture());
        var sent = captor.getValue();
        assertEquals("true", sent.getHeaders().get("TypeSafe-Danger-Zone-Images"));
        var body = JevClient.MAPPER.readTree(sent.getBody());
        assertEquals("jev-1.14.0", body.path("model").asText());
        assertEquals("screen-1", body.at("/state/screen").asText());
        assertEquals("image", body.at("/assets/screen-1/type").asText());
        assertEquals("png", body.at("/assets/screen-1/format").asText());
        assertEquals("iVBORw==", body.at("/assets/screen-1/data_base64").asText());
        assertEquals("/9j/", body.at("/assets/icon-2/data_base64").asText());
        assertEquals("box", body.at("/questions/location/type").asText());
        assertEquals(request, JevClient.MAPPER.readValue(sent.getBody(), SystemOneRequest.class));
        assertFalse(request.toString().contains(image.dataBase64()));
        assertEquals(new NoulAnswer(0.99), result.answers().get("visible"));
        assertEquals(
                new BoxAnswer(new BoxAnswer.Box(0.0, 0.4, 0.5, 1.0), 0.9),
                result.answers().get("location"));
    }

    @Test
    void enablesImagesForExistingQuestionsWithoutChangingTheClientDefault() throws Exception {
        var request =
                SystemOneRequest.builder()
                        .state("image-1")
                        .asset("image-1", new ImageAsset("jpg", "/9j/"))
                        .questions(request().questions())
                        .build();
        when(transport.execute(any())).thenReturn(response(200, successBody()));
        var client = client();
        client.systemOneBlocking(request);
        client.systemOneBlocking(request());
        var captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport, times(2)).execute(captor.capture());
        var first = captor.getAllValues().get(0);
        assertEquals("true", first.getHeaders().get("TypeSafe-Danger-Zone-Images"));
        var body = JevClient.MAPPER.readTree(first.getBody());
        assertEquals("jev-latest", body.path("model").asText());
        assertEquals("jpg", body.at("/assets/image-1/format").asText());
        var second = captor.getAllValues().get(1);
        assertFalse(second.getHeaders().containsKey("TypeSafe-Danger-Zone-Images"));
        assertFalse(JevClient.MAPPER.readTree(second.getBody()).has("assets"));
    }

    @Test
    void rejectsInvalidImageRequestsBeforeTransport() {
        assertThrows(IllegalArgumentException.class, () -> new ImageAsset("gif", "YQ=="));
        for (String data : List.of("", "YQ", "YQ =", "Y===", "data:image/png;base64,YQ==")) {
            assertThrows(IllegalArgumentException.class, () -> new ImageAsset("png", data));
        }
        var image = new ImageAsset("jpg", "/9j/");
        assertThrows(
                IllegalArgumentException.class,
                () -> SystemOneRequest.builder().asset(" ", image).build());
        var builder =
                SystemOneRequest.builder()
                        .state("img-1")
                        .question("loc", new BoxQuestion("Locate the mug"));
        var client = client();
        assertThrows(
                IllegalArgumentException.class, () -> client.systemOneBlocking(builder.build()));
        var request = builder.asset("img-1", image).build();
        var backend =
                new JevTextBackend(
                        "text",
                        body -> {
                            throw new AssertionError("unexpected text request");
                        });
        StepVerifier.create(backend.apply(request))
                .expectError(IllegalArgumentException.class)
                .verify();
        verify(transport, never()).execute(any());
    }

    @Test
    void rejectsMissingInvertedOrOutOfRangeBoxesAndWrongAnswerTypes() {
        var request =
                SystemOneRequest.builder()
                        .state("img-1")
                        .asset("img-1", new ImageAsset("jpg", "/9j/"))
                        .question("loc", new BoxQuestion("Locate the mug"))
                        .build();
        var valid = new BoxAnswer.Box(0.0, 1.0, 0.0, 1.0);
        for (Answer answer :
                List.of(
                        new NoulAnswer(0.9),
                        new BoxAnswer(null, 1.0),
                        new BoxAnswer(valid, null),
                        new BoxAnswer(valid, 1.1),
                        new BoxAnswer(new BoxAnswer.Box(null, 0.5, 0.1, 0.4), 0.9),
                        new BoxAnswer(new BoxAnswer.Box(0.5, 0.5, 0.1, 0.4), 0.9),
                        new BoxAnswer(new BoxAnswer.Box(0.1, 0.5, 0.7, 0.4), 0.9),
                        new BoxAnswer(new BoxAnswer.Box(-0.1, 0.5, 0.1, 0.4), 0.9),
                        new BoxAnswer(new BoxAnswer.Box(0.1, 0.5, 0.1, 1.2), 0.9),
                        new BoxAnswer(new BoxAnswer.Box(0.1, Double.NaN, 0.1, 0.4), 0.9))) {
            var result = new SystemOneResult("jev-1.14.0", Map.of("loc", answer), new Usage(1, 1));
            assertThrows(JevException.class, () -> JevClient.validateResponse(request, result));
        }
    }

    @Test
    void sendsValidatedHttpRequestAndParsesResponse() throws Exception {
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, successBody()));

        SystemOneResult result = client().systemOneBlocking(request());

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).execute(captor.capture());
        HttpRequest httpRequest = captor.getValue();
        assertEquals("http://typesafe.test/v1/systemone", httpRequest.getUrl());
        assertEquals("POST", httpRequest.getMethod());
        assertEquals("Bearer test-key", httpRequest.getHeaders().get("Authorization"));
        assertEquals("application/json", httpRequest.getHeaders().get("Content-Type"));

        JsonNode body = JevClient.MAPPER.readTree(httpRequest.getBody());
        assertEquals("My payouts are failing", body.get("state").asText());
        assertEquals("jev-latest", body.get("model").asText());
        assertEquals("choice", body.get("questions").get("team").get("type").asText());

        assertEquals("jev-1.13.0", result.model());
        ChoiceAnswer answer = (ChoiceAnswer) result.answers().get("team");
        assertEquals("technical", answer.choice());
        assertEquals(0.8, answer.probabilities().get("technical"));
        assertEquals(100, result.usage().inputTokens());
    }

    @Test
    void supportsBaseUrlWithVersionAndFullEndpoint() {
        JevClient versioned =
                JevClient.builder()
                        .apiKey("test-key")
                        .baseUrl("http://typesafe.test/v1/")
                        .transport(transport)
                        .build();
        assertTrue(versioned != null);

        JevClient full =
                JevClient.builder()
                        .apiKey("test-key")
                        .baseUrl("http://typesafe.test/v1/systemone")
                        .transport(transport)
                        .build();
        assertTrue(full != null);
    }

    @Test
    void postsToCustomEndpointPath() {
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, successBody()));

        JevClient client =
                JevClient.builder()
                        .apiKey("test-key")
                        .baseUrl("http://typesafe.test")
                        .endpointPath("/v1/decisions")
                        .transport(transport)
                        .retryPolicy(new JevRetryPolicy(0, Duration.ofMillis(1)))
                        .build();
        client.systemOneBlocking(request());

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).execute(captor.capture());
        assertEquals("http://typesafe.test/v1/decisions", captor.getValue().getUrl());
    }

    @Test
    void doesNotDuplicateVersionPrefixInCustomEndpointPath() {
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, successBody()));

        JevClient client =
                JevClient.builder()
                        .apiKey("test-key")
                        .baseUrl("http://typesafe.test/v1")
                        .endpointPath("/v1/decisions")
                        .transport(transport)
                        .retryPolicy(new JevRetryPolicy(0, Duration.ofMillis(1)))
                        .build();
        client.systemOneBlocking(request());

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).execute(captor.capture());
        assertEquals("http://typesafe.test/v1/decisions", captor.getValue().getUrl());
    }

    @Test
    void doesNotDuplicateCustomEndpointPathAlreadyInBaseUrl() {
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, successBody()));

        JevClient client =
                JevClient.builder()
                        .apiKey("test-key")
                        .baseUrl("http://typesafe.test/v1/decisions")
                        .endpointPath("/v1/decisions")
                        .transport(transport)
                        .retryPolicy(new JevRetryPolicy(0, Duration.ofMillis(1)))
                        .build();
        client.systemOneBlocking(request());

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).execute(captor.capture());
        assertEquals("http://typesafe.test/v1/decisions", captor.getValue().getUrl());
    }

    @Test
    void normalizesEndpointPathWithoutLeadingSlash() {
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, successBody()));

        JevClient client =
                JevClient.builder()
                        .apiKey("test-key")
                        .baseUrl("http://typesafe.test")
                        .endpointPath("v1/decisions")
                        .transport(transport)
                        .retryPolicy(new JevRetryPolicy(0, Duration.ofMillis(1)))
                        .build();
        client.systemOneBlocking(request());

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).execute(captor.capture());
        assertEquals("http://typesafe.test/v1/decisions", captor.getValue().getUrl());
    }

    @Test
    void rejectsBlankEndpointPath() {
        IllegalArgumentException exception =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                JevClient.builder()
                                        .apiKey("test-key")
                                        .endpointPath("   ")
                                        .transport(transport)
                                        .build());
        assertEquals("endpointPath must not be blank", exception.getMessage());
    }

    @Test
    void mapsNonRetryableHttpError() {
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(response(401, "{\"message\":\"invalid key\"}"));

        JevException exception =
                assertThrows(JevException.class, () -> client().systemOneBlocking(request()));
        assertEquals("invalid key", exception.getMessage());
        assertEquals(401, exception.getStatusCode());
        assertTrue(!exception.isRetryable());
        verify(transport).execute(any(HttpRequest.class));
    }

    @Test
    void retriesRateLimitThenSucceeds() {
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(response(429, "{\"message\":\"slow down\"}"))
                .thenReturn(response(200, successBody()));

        SystemOneResult result = client().systemOneBlocking(request());

        assertTrue(result.answers().containsKey("team"));
        verify(transport, times(2)).execute(any(HttpRequest.class));
    }

    @Test
    void retriesOverloadedThenFailsAfterMaxRetries() {
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(response(529, "{\"message\":\"overloaded\"}"));

        JevException exception =
                assertThrows(JevException.class, () -> client().systemOneBlocking(request()));
        assertTrue(exception.getMessage().contains("overloaded"));
        verify(transport, times(3)).execute(any(HttpRequest.class));
    }

    @Test
    void rejectsResponseWithUnknownAnswerKey() {
        String body =
                """
                {
                  "model": "jev-1.13.0",
                  "answers": {
                    "other": {
                      "type": "choice",
                      "choice": "technical",
                      "probabilities": {
                        "billing": 0.2,
                        "technical": 0.8
                      },
                      "confidence": 0.77
                    }
                  },
                  "usage": {
                    "input_tokens": 100,
                    "output_tokens": 20
                  }
                }
                """;
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, body));

        JevException exception =
                assertThrows(JevException.class, () -> client().systemOneBlocking(request()));
        assertTrue(exception.getMessage().contains("answer keys do not match"));
    }

    @Test
    void rejectsInvalidProbability() {
        String body =
                """
                {
                  "model": "jev-1.13.0",
                  "answers": {
                    "team": {
                      "type": "choice",
                      "choice": "technical",
                      "probabilities": {
                        "billing": 0.8,
                        "technical": 0.8
                      },
                      "confidence": 0.77
                    }
                  },
                  "usage": {
                    "input_tokens": 100,
                    "output_tokens": 20
                  }
                }
                """;
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, body));

        JevException exception =
                assertThrows(JevException.class, () -> client().systemOneBlocking(request()));
        assertTrue(exception.getMessage().contains("probabilities must sum to 1"));
    }

    @Test
    void rejectsAnswerQuestionTypeMismatch() {
        String body =
                """
                {
                  "model": "jev-1.13.0",
                  "answers": {
                    "team": {
                      "type": "noul",
                      "noul": 1.0
                    }
                  },
                  "usage": {
                    "input_tokens": 100,
                    "output_tokens": 20
                  }
                }
                """;
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, body));

        JevException exception =
                assertThrows(JevException.class, () -> client().systemOneBlocking(request()));
        assertTrue(exception.getMessage().contains("must have type choice"));
    }

    @Test
    void validatesScoreLegendAndLevels() {
        SystemOneRequest request =
                SystemOneRequest.builder()
                        .state("message")
                        .question(
                                "score",
                                new ScoreQuestion("How urgent is this?", List.of("Low", "High")))
                        .build();
        String body =
                """
                {
                  "model": "jev-1.13.0",
                  "answers": {
                    "score": {
                      "type": "score",
                      "score": 1.0,
                      "legend": {
                        "0": "Low"
                      },
                      "probabilities": {
                        "0": 1.0
                      },
                      "confidence": 1.0
                    }
                  },
                  "usage": {
                    "input_tokens": 100,
                    "output_tokens": 20
                  }
                }
                """;
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, body));

        JevException exception =
                assertThrows(JevException.class, () -> client().systemOneBlocking(request));
        assertTrue(exception.getMessage().contains("probabilities must cover every rubric level"));
    }

    @Test
    void rejectsNullResponseBody() {
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, "null"));

        JevException exception =
                assertThrows(JevException.class, () -> client().systemOneBlocking(request()));
        assertTrue(exception.getMessage().contains("must not be null"));
    }

    @Test
    void scalesProbabilitySumToleranceWithOptionCount() {
        Map<String, Object> criteria = new LinkedHashMap<>();
        for (int i = 0; i < 255; i++) {
            criteria.put("option_" + i, "Option " + i);
        }
        SystemOneRequest request =
                SystemOneRequest.builder()
                        .state("Pick one")
                        .question("choice", new ChoiceQuestion("Pick one", criteria))
                        .build();

        Map<String, Double> probabilities = new LinkedHashMap<>();
        for (int i = 0; i < 255; i++) {
            double probability = 1.0 / 255;
            if (i == 0) {
                probability += 0.00001;
            }
            probabilities.put("option_" + i, probability);
        }
        String body =
                JevClient.MAPPER
                        .valueToTree(
                                Map.of(
                                        "model", "jev-1.13.0",
                                        "answers",
                                                Map.of(
                                                        "choice",
                                                        Map.of(
                                                                "type",
                                                                "choice",
                                                                "choice",
                                                                "option_0",
                                                                "probabilities",
                                                                probabilities,
                                                                "confidence",
                                                                0.9)),
                                        "usage", Map.of("input_tokens", 100, "output_tokens", 20)))
                        .toString();
        when(transport.execute(any(HttpRequest.class))).thenReturn(response(200, body));

        SystemOneResult result = client().systemOneBlocking(request);

        assertTrue(result.answers().containsKey("choice"));
    }

    @Test
    void acceptsProbabilitiesRoundedToApiPrecision() {
        // 34 options whose 4-decimal probabilities sum to 1.0001; captured from a real
        // System One response that the previous tolerance (1e-6 per option) rejected.
        double[] captured = {
            0.0064, 0.0165, 0.0061, 0.0232, 0.0411, 0.007, 0.0357, 0.0227, 0.022,
            0.0074, 0.0187, 0.0224, 0.0051, 0.0081, 0.0105, 0.0402, 0.0076, 0.0081,
            0.02, 0.256, 0.0152, 0.1152, 0.0562, 0.0145, 0.0038, 0.0036, 0.0232,
            0.0427, 0.0079, 0.0116, 0.01, 0.0072, 0.0223, 0.0819
        };
        Map<String, Double> probabilities = new LinkedHashMap<>();
        for (int i = 0; i < captured.length; i++) {
            probabilities.put("option_" + i, captured[i]);
        }
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(response(200, choiceBody("option_19", probabilities)));

        SystemOneResult result = client().systemOneBlocking(choiceRequest(34));

        assertTrue(result.answers().containsKey("choice"));
    }

    @Test
    void rejectsProbabilitySumDriftBeyondRoundingError() {
        // Same shape, but option_0 is inflated by 0.01: the sum becomes 1.0101, far
        // beyond n * 5e-5 = 1.7e-3, so the answer must still be rejected.
        Map<String, Double> probabilities = new LinkedHashMap<>();
        for (int i = 0; i < 34; i++) {
            probabilities.put("option_" + i, 1.0 / 34);
        }
        probabilities.put("option_0", 1.0 / 34 + 0.01);
        when(transport.execute(any(HttpRequest.class)))
                .thenReturn(response(200, choiceBody("option_0", probabilities)));

        JevException exception =
                assertThrows(
                        JevException.class, () -> client().systemOneBlocking(choiceRequest(34)));
        assertTrue(exception.getMessage().contains("probabilities must sum to 1"));
    }

    private static String choiceBody(String choice, Map<String, Double> probabilities) {
        return JevClient.MAPPER
                .valueToTree(
                        Map.of(
                                "model",
                                "jev-1.13.0",
                                "answers",
                                Map.of(
                                        "choice",
                                        Map.of(
                                                "type",
                                                "choice",
                                                "choice",
                                                choice,
                                                "probabilities",
                                                probabilities,
                                                "confidence",
                                                0.9)),
                                "usage",
                                Map.of("input_tokens", 100, "output_tokens", 20)))
                .toString();
    }

    private static SystemOneRequest choiceRequest(int optionCount) {
        Map<String, Object> criteria = new LinkedHashMap<>();
        for (int i = 0; i < optionCount; i++) {
            criteria.put("option_" + i, "Option " + i);
        }
        return SystemOneRequest.builder()
                .state("Pick one")
                .question("choice", new ChoiceQuestion("Pick one", criteria))
                .build();
    }

    @Test
    void validatesClientAndRequestInput() {
        IllegalArgumentException missingKey =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                JevClient.builder()
                                        .apiKey(" ")
                                        .baseUrl("http://typesafe.test")
                                        .build());
        assertTrue(missingKey.getMessage().contains("apiKey"));

        IllegalArgumentException invalidUrl =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                JevClient.builder()
                                        .apiKey("k")
                                        .baseUrl("not-a-url")
                                        .transport(transport)
                                        .build());
        assertTrue(invalidUrl.getMessage().contains("absolute http(s)"));

        IllegalArgumentException missingState =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> client().systemOneBlocking(SystemOneRequest.builder().build()));
        assertTrue(missingState.getMessage().contains("state"));

        IllegalArgumentException invalidChoice =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                client().systemOneBlocking(
                                                SystemOneRequest.builder()
                                                        .state("x")
                                                        .question(
                                                                "one",
                                                                new ChoiceQuestion(
                                                                        "Pick", Map.of("a", 1)))
                                                        .build()));
        assertTrue(invalidChoice.getMessage().contains("2 to 255"));
    }

    @Test
    void blankPrimaryApiKeyFallsBackToJevApiKey() {
        assertEquals("fallback", JevClient.Builder.defaultApiKey(" ", "fallback"));
        assertEquals("primary", JevClient.Builder.defaultApiKey("primary", "fallback"));
    }

    @Test
    void requestValidationFlowsThroughMono() {
        StepVerifier.create(client().systemOne(SystemOneRequest.builder().build()))
                .expectError(IllegalArgumentException.class)
                .verify();
    }

    @Test
    void timesOutSlowTransport() throws Exception {
        CountDownLatch called = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(transport.execute(any(HttpRequest.class)))
                .thenAnswer(
                        invocation -> {
                            called.countDown();
                            if (!release.await(2, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("test transport stalled");
                            }
                            return response(200, successBody());
                        });

        JevClient client =
                JevClient.builder()
                        .apiKey("test-key")
                        .baseUrl("http://typesafe.test")
                        .model("jev-latest")
                        .transport(transport)
                        .retryPolicy(new JevRetryPolicy(0, Duration.ofMillis(1)))
                        .timeout(Duration.ofMillis(50))
                        .build();

        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1);
        client.systemOne(request())
                .doOnError(
                        e -> {
                            error.set(e);
                            finished.countDown();
                        })
                .subscribe();

        assertTrue(called.await(2, TimeUnit.SECONDS), "transport was not called");
        assertTrue(finished.await(2, TimeUnit.SECONDS), "timeout did not fire");
        assertTrue(error.get().getMessage().contains("timed out"));
        release.countDown();
    }

    @Test
    void resolvesDefaultTransportAtBuildTime() {
        HttpTransport first = mock(HttpTransport.class);
        HttpTransport second = mock(HttpTransport.class);
        HttpTransport original = HttpTransportFactory.getDefault();
        try {
            HttpTransportFactory.setDefault(first);
            JevClient.Builder builder =
                    JevClient.builder()
                            .apiKey("test-key")
                            .baseUrl("http://typesafe.test")
                            .model("jev-latest");
            HttpTransportFactory.setDefault(second);
            when(second.execute(any(HttpRequest.class))).thenReturn(response(200, successBody()));

            builder.build().systemOneBlocking(request());

            verify(second).execute(any(HttpRequest.class));
            verify(first, never()).execute(any(HttpRequest.class));
        } finally {
            HttpTransportFactory.setDefault(original);
            HttpTransportFactory.unregister(first);
            HttpTransportFactory.unregister(second);
        }
    }
}
