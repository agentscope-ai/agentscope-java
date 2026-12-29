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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.core.model.transport.HttpTransportFactory;
import io.agentscope.extensions.judge.jev.Answer;
import io.agentscope.extensions.judge.jev.ChoiceAnswer;
import io.agentscope.extensions.judge.jev.ChoiceQuestion;
import io.agentscope.extensions.judge.jev.NoulAnswer;
import io.agentscope.extensions.judge.jev.NoulQuestion;
import io.agentscope.extensions.judge.jev.Question;
import io.agentscope.extensions.judge.jev.ScoreAnswer;
import io.agentscope.extensions.judge.jev.ScoreQuestion;
import io.agentscope.extensions.judge.jev.SystemOneRequest;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

/**
 * Client for the Alibaba Cloud Model Studio (Bailian) decision model.
 *
 * <p>The decision model is not a chat model: one forward pass returns typed {@code noul},
 * {@code choice} and {@code score} answers with probabilities and confidence, and generates no
 * text. This client therefore does not implement AgentScope's {@code Model} contract. It calls
 * {@code POST /compatible-mode/v1/systemone} on a Bailian workspace gateway and reuses the System
 * One question and answer types from {@code agentscope-extensions-jev}.
 *
 * <p>Bailian applies its own limits, which differ from Jev's: 1 to 16 questions per request,
 * 1 to 255 {@code choice} options and 2 to 255 {@code score} levels. They are checked before any
 * request is sent. The context token cap ({@code decision-model}: 268,288 tokens;
 * {@code decision-model-preview}: 65,536 tokens) is enforced by the provider only.
 *
 * <p>Exactly one endpoint source must be configured: {@link Builder#workspace(String, String)},
 * {@link Builder#baseUrl(String)} or {@link Builder#endpoint(String)}.
 *
 * <p>The client never closes the {@link HttpTransport}: a supplied transport stays owned by the
 * caller, and the default transport is shared through {@link HttpTransportFactory}.
 */
public final class BailianDecisionClient {

    public static final String API_KEY_ENV = "DASHSCOPE_API_KEY";
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    public static final String ENDPOINT_PATH = "/v1/systemone";
    public static final int MAX_QUESTIONS = 16;
    public static final int MAX_CHOICE_OPTIONS = 255;
    public static final int MIN_SCORE_LEVELS = 2;
    public static final int MAX_SCORE_LEVELS = 255;

    /** Tolerated drift of a probability sum from 1, per listed option or level. */
    private static final double PROBABILITY_SUM_TOLERANCE_PER_OPTION = 0.00005;

    private static final Pattern HOST_LABEL =
            Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?");

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private interface QuestionMixin {}

    static final ObjectMapper MAPPER =
            new ObjectMapper()
                    .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                    .addMixIn(Question.class, QuestionMixin.class)
                    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final String apiKey;
    private final String url;
    private final String model;
    private final HttpTransport transport;
    private final BailianDecisionRetryPolicy retryPolicy;
    private final Duration timeout;

    private BailianDecisionClient(Builder builder, HttpTransport transport) {
        if (builder.apiKey == null || builder.apiKey.isBlank()) {
            throw new IllegalArgumentException(
                    "apiKey must not be blank; set it on the builder or in " + API_KEY_ENV);
        }
        if (builder.model == null || builder.model.isBlank()) {
            throw new IllegalArgumentException(
                    "model must be selected explicitly, e.g. \"decision-model\"");
        }
        this.apiKey = builder.apiKey;
        this.url = resolveUrl(builder);
        this.model = builder.model;
        this.transport = Objects.requireNonNull(transport, "transport");
        this.retryPolicy = Objects.requireNonNull(builder.retryPolicy, "retryPolicy");
        this.timeout = Objects.requireNonNull(builder.timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The resolved endpoint URL that requests are posted to. */
    public String endpointUrl() {
        return url;
    }

    /** The default model sent when a request does not select one. */
    public String model() {
        return model;
    }

    /**
     * Sends a decision request and returns the validated result.
     *
     * <p>The returned {@link Mono} is cold: every subscription sends a new request. {@code
     * timeout} applies to each attempt; retryable failures are retried according to the {@link
     * BailianDecisionRetryPolicy}. Cancelling the subscription stops further attempts and drops
     * the result of an attempt that is still in flight.
     *
     * @param request the System One request; a non-blank {@link SystemOneRequest#model()}
     *     overrides the client model
     * @return the validated result
     */
    public Mono<BailianDecisionResult> decide(SystemOneRequest request) {
        return Mono.defer(
                () -> {
                    validateRequest(Objects.requireNonNull(request, "request"));
                    return Mono.fromCallable(() -> execute(request))
                            .subscribeOn(Schedulers.boundedElastic())
                            .timeout(timeout, Mono.error(this::attemptTimeout))
                            .retryWhen(retrySpec());
                });
    }

    /** Blocking convenience wrapper for {@link #decide(SystemOneRequest)}. */
    public BailianDecisionResult decideBlocking(SystemOneRequest request) {
        return decide(request).block();
    }

    private BailianDecisionResult execute(SystemOneRequest request) {
        String effectiveModel =
                request.model() == null || request.model().isBlank() ? model : request.model();
        String body;
        try {
            body =
                    MAPPER.writeValueAsString(
                            new SystemOneRequest(
                                    request.state(), effectiveModel, request.questions()));
        } catch (JsonProcessingException e) {
            throw new BailianDecisionException("Failed to serialize decision request", e);
        }

        HttpRequest httpRequest =
                HttpRequest.builder()
                        .url(url)
                        .method("POST")
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Accept", "application/json")
                        .header("Content-Type", "application/json")
                        .body(body)
                        .build();

        HttpResponse response;
        try {
            response = transport.execute(httpRequest);
        } catch (HttpTransportException e) {
            throw new BailianDecisionException(
                    "Bailian decision transport failed: " + e.getMessage(),
                    e,
                    e.getStatusCode(),
                    e.getResponseBody(),
                    null,
                    null,
                    e.isRetryable());
        }
        if (response == null) {
            throw new BailianDecisionException("Bailian decision transport returned no response");
        }
        if (!response.isSuccessful()) {
            throw httpError(response);
        }

        BailianDecisionResult result;
        try {
            result = MAPPER.readValue(response.getBody(), BailianDecisionResult.class);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw invalidResponse("Failed to parse decision response", e, response);
        }
        if (result == null) {
            throw invalidResponse("Decision response must not be null", null, response);
        }
        try {
            validateResult(request, result);
        } catch (BailianDecisionException e) {
            throw invalidResponse(e.getMessage(), null, response, result.requestId());
        }
        return result;
    }

    private Retry retrySpec() {
        return Retry.backoff(retryPolicy.maxRetries(), retryPolicy.initialBackoff())
                .maxBackoff(retryPolicy.initialBackoff().multipliedBy(8))
                .jitter(0.2)
                .filter(
                        error ->
                                error instanceof BailianDecisionException exception
                                        && exception.isRetryable())
                .onRetryExhaustedThrow((spec, signal) -> signal.failure());
    }

    private BailianDecisionException attemptTimeout() {
        String message = "Bailian decision request timed out after " + timeout.toMillis() + "ms";
        return new BailianDecisionException(
                message, new TimeoutException(message), null, null, null, null, true);
    }

    private static BailianDecisionException httpError(HttpResponse response) {
        int status = response.getStatusCode();
        String body = response.getBody();
        String message = null;
        String errorCode = null;
        String requestId = null;
        if (body != null && !body.isBlank()) {
            try {
                JsonNode root = MAPPER.readTree(body);
                if (root != null && root.isObject()) {
                    message = text(root, "message");
                    errorCode = text(root, "error_code");
                    if (errorCode == null) {
                        errorCode = text(root, "code");
                    }
                    requestId = text(root, "request_id");
                }
            } catch (JsonProcessingException e) {
                message = null;
            }
        }
        if (message == null || message.isBlank()) {
            message = "Bailian decision request failed with HTTP " + status;
        }
        boolean retryable = status == 429 || status >= 500;
        return new BailianDecisionException(
                message, null, status, body, errorCode, requestId, retryable);
    }

    private static BailianDecisionException invalidResponse(
            String message, Throwable cause, HttpResponse response) {
        return invalidResponse(message, cause, response, null);
    }

    private static BailianDecisionException invalidResponse(
            String message, Throwable cause, HttpResponse response, String requestId) {
        return new BailianDecisionException(
                message,
                cause,
                response.getStatusCode(),
                response.getBody(),
                null,
                requestId,
                false);
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node != null && node.isTextual() ? node.asText() : null;
    }

    // ---------------------------------------------------------------- request validation

    /**
     * Checks a request against Bailian's documented limits without sending it.
     *
     * @param request the request to check
     * @throws IllegalArgumentException when the request is outside the supported subset
     */
    public static void validateRequest(SystemOneRequest request) {
        Objects.requireNonNull(request, "request");
        if (request.state() == null) {
            throw new IllegalArgumentException("state must not be null");
        }
        if (!request.assets().isEmpty()) {
            throw new IllegalArgumentException("BailianDecisionClient does not support assets");
        }
        Map<String, Question> questions = request.questions();
        if (questions == null || questions.isEmpty()) {
            throw new IllegalArgumentException("questions must not be empty");
        }
        if (questions.size() > MAX_QUESTIONS) {
            throw new IllegalArgumentException(
                    "Bailian accepts at most " + MAX_QUESTIONS + " questions per request");
        }
        for (Map.Entry<String, Question> entry : questions.entrySet()) {
            String id = entry.getKey();
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("question ids must not be blank");
            }
            validateQuestion(id, entry.getValue());
        }
    }

    private static void validateQuestion(String id, Question question) {
        if (question == null) {
            throw new IllegalArgumentException("question '" + id + "' must not be null");
        }
        if (question instanceof ChoiceQuestion choice) {
            int size = choice.criteria() == null ? 0 : choice.criteria().size();
            if (size < 1 || size > MAX_CHOICE_OPTIONS) {
                throw new IllegalArgumentException(
                        "question '"
                                + id
                                + "' criteria must contain 1 to "
                                + MAX_CHOICE_OPTIONS
                                + " options");
            }
            for (Map.Entry<String, Object> option : choice.criteria().entrySet()) {
                if (option.getKey() == null || option.getKey().isBlank()) {
                    throw new IllegalArgumentException(
                            "question '" + id + "' option names must not be blank");
                }
                if (option.getValue() == null) {
                    throw new IllegalArgumentException(
                            "question '"
                                    + id
                                    + "' option '"
                                    + option.getKey()
                                    + "' description must not be null");
                }
            }
        } else if (question instanceof ScoreQuestion score) {
            int size = score.criteria() == null ? 0 : score.criteria().size();
            if (size < MIN_SCORE_LEVELS || size > MAX_SCORE_LEVELS) {
                throw new IllegalArgumentException(
                        "question '"
                                + id
                                + "' criteria must contain "
                                + MIN_SCORE_LEVELS
                                + " to "
                                + MAX_SCORE_LEVELS
                                + " levels");
            }
        } else if (!(question instanceof NoulQuestion)) {
            throw new IllegalArgumentException("question '" + id + "' has unsupported type");
        }
    }

    // --------------------------------------------------------------- response validation

    private static void validateResult(SystemOneRequest request, BailianDecisionResult result) {
        if (result.model() == null || result.model().isBlank()) {
            throw new BailianDecisionException("Decision response model must not be blank");
        }
        if (result.answers() == null) {
            throw new BailianDecisionException("Decision response answers must not be null");
        }
        if (!result.answers().keySet().equals(request.questions().keySet())) {
            throw new BailianDecisionException(
                    "Decision response answer keys do not match request question ids");
        }
        Long inputTokens = result.usage().inputTokens();
        if (inputTokens != null && inputTokens < 0) {
            throw new BailianDecisionException("Decision response usage must not be negative");
        }
        for (Map.Entry<String, Question> entry : request.questions().entrySet()) {
            validateAnswer(entry.getKey(), entry.getValue(), result.answers().get(entry.getKey()));
        }
    }

    private static void validateAnswer(String id, Question question, Answer answer) {
        if (answer == null) {
            throw new BailianDecisionException(
                    "Decision response is missing the answer for question '" + id + "'");
        }
        if (question instanceof NoulQuestion) {
            if (!(answer instanceof NoulAnswer noul)) {
                throw mismatch(id, "noul");
            }
            requireProbability(id, noul.noul());
        } else if (question instanceof ChoiceQuestion choiceQuestion) {
            if (!(answer instanceof ChoiceAnswer choice)) {
                throw mismatch(id, "choice");
            }
            if (choice.choice() == null
                    || !choiceQuestion.criteria().containsKey(choice.choice())) {
                throw new BailianDecisionException(
                        "Decision answer for question '" + id + "' selected an unknown option");
            }
            validateProbabilities(id, choice.probabilities(), choiceQuestion.criteria().keySet());
            requireConfidence(id, choice.confidence());
        } else if (question instanceof ScoreQuestion scoreQuestion) {
            if (!(answer instanceof ScoreAnswer score)) {
                throw mismatch(id, "score");
            }
            int levels = scoreQuestion.criteria().size();
            if (score.score() == null
                    || !Double.isFinite(score.score())
                    || score.score() < 0
                    || score.score() > levels - 1) {
                throw new BailianDecisionException(
                        "Decision answer for question '"
                                + id
                                + "' score must be finite and within the rubric range");
            }
            Set<String> expected = levelKeys(levels);
            if (score.legend() == null || !score.legend().keySet().equals(expected)) {
                throw new BailianDecisionException(
                        "Decision answer for question '"
                                + id
                                + "' legend must describe every rubric level");
            }
            validateProbabilities(id, score.probabilities(), expected);
            requireConfidence(id, score.confidence());
        }
    }

    private static BailianDecisionException mismatch(String id, String expectedType) {
        return new BailianDecisionException(
                "Decision answer for question '" + id + "' must have type " + expectedType);
    }

    private static void validateProbabilities(
            String id, Map<String, Double> probabilities, Set<String> expectedKeys) {
        if (probabilities == null || !probabilities.keySet().equals(expectedKeys)) {
            throw new BailianDecisionException(
                    "Decision answer for question '"
                            + id
                            + "' probabilities must match the question criteria");
        }
        double sum = 0;
        for (Double value : probabilities.values()) {
            requireProbability(id, value);
            sum += value;
        }
        if (Math.abs(sum - 1) > PROBABILITY_SUM_TOLERANCE_PER_OPTION * probabilities.size()) {
            throw new BailianDecisionException(
                    "Decision answer for question '" + id + "' probabilities must sum to 1");
        }
    }

    private static void requireProbability(String id, Double value) {
        if (value == null || !Double.isFinite(value) || value < 0 || value > 1) {
            throw new BailianDecisionException(
                    "Decision answer for question '" + id + "' contains an invalid probability");
        }
    }

    private static void requireConfidence(String id, Double value) {
        if (value == null || !Double.isFinite(value) || value < 0 || value > 1) {
            throw new BailianDecisionException(
                    "Decision answer for question '" + id + "' contains invalid confidence");
        }
    }

    private static Set<String> levelKeys(int size) {
        Set<String> keys = new LinkedHashSet<>();
        for (int i = 0; i < size; i++) {
            keys.add(Integer.toString(i));
        }
        return keys;
    }

    // -------------------------------------------------------------------- endpoint

    private static String resolveUrl(Builder builder) {
        int sources =
                (builder.workspaceId != null ? 1 : 0)
                        + (builder.baseUrl != null ? 1 : 0)
                        + (builder.endpoint != null ? 1 : 0);
        if (sources != 1) {
            throw new IllegalArgumentException(
                    "configure exactly one of workspace(workspaceId, region), baseUrl or"
                            + " endpoint");
        }
        if (builder.workspaceId != null) {
            requireHostLabel(builder.workspaceId, "workspaceId");
            requireHostLabel(builder.region, "region");
            return "https://"
                    + builder.workspaceId
                    + "."
                    + builder.region
                    + ".maas.aliyuncs.com/compatible-mode"
                    + ENDPOINT_PATH;
        }
        if (builder.endpoint != null) {
            return requireHttpUrl(stripTrailingSlashes(builder.endpoint), "endpoint");
        }
        String base = requireHttpUrl(stripTrailingSlashes(builder.baseUrl), "baseUrl");
        if (base.endsWith(ENDPOINT_PATH)) {
            throw new IllegalArgumentException(
                    "baseUrl must not include " + ENDPOINT_PATH + "; use endpoint for a full URL");
        }
        return base + ENDPOINT_PATH;
    }

    private static void requireHostLabel(String value, String name) {
        if (value == null || !HOST_LABEL.matcher(value).matches()) {
            throw new IllegalArgumentException(name + " must be a single DNS label");
        }
    }

    private static String requireHttpUrl(String value, String name) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(name + " must be a valid URI", e);
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || !(scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))
                || uri.getHost() == null
                || uri.getHost().isBlank()) {
            throw new IllegalArgumentException(name + " must be an absolute http(s) URL");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException(name + " must not contain a query or fragment");
        }
        return value;
    }

    private static String stripTrailingSlashes(String value) {
        String trimmed = value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /** Builder for {@link BailianDecisionClient}. */
    public static final class Builder {
        private String apiKey = System.getenv(API_KEY_ENV);
        private String workspaceId;
        private String region;
        private String baseUrl;
        private String endpoint;
        private String model;
        private HttpTransport transport;
        private BailianDecisionRetryPolicy retryPolicy = BailianDecisionRetryPolicy.defaults();
        private Duration timeout = DEFAULT_TIMEOUT;

        private Builder() {}

        /** Sets the DashScope API key. Defaults to the {@code DASHSCOPE_API_KEY} variable. */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /**
         * Targets a workspace gateway: {@code
         * https://{workspaceId}.{region}.maas.aliyuncs.com/compatible-mode/v1/systemone}.
         *
         * @param workspaceId the Bailian workspace id
         * @param region the region id, such as {@code cn-beijing} or {@code ap-southeast-1}
         */
        public Builder workspace(String workspaceId, String region) {
            this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
            this.region = Objects.requireNonNull(region, "region");
            return this;
        }

        /**
         * Sets a base URL to which {@code /v1/systemone} is appended, such as {@code
         * https://{workspaceId}.cn-beijing.maas.aliyuncs.com/compatible-mode}. The value must not
         * already end with the endpoint path; use {@link #endpoint(String)} for a full URL.
         */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /** Sets the full endpoint URL, used exactly as given (trailing slashes removed). */
        public Builder endpoint(String endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        /**
         * Selects the default model, such as {@code decision-model}. There is no implicit
         * default; a request may still override it.
         */
        public Builder model(String model) {
            this.model = model;
            return this;
        }

        /**
         * Sets the HTTP transport. When unset, {@link HttpTransportFactory#getDefault()} is
         * resolved at {@link #build()} time. The client never closes the transport.
         */
        public Builder transport(HttpTransport transport) {
            this.transport = transport;
            return this;
        }

        public Builder retryPolicy(BailianDecisionRetryPolicy retryPolicy) {
            this.retryPolicy = retryPolicy;
            return this;
        }

        /** Sets the timeout for each attempt. Defaults to 30 seconds. */
        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public BailianDecisionClient build() {
            HttpTransport effective =
                    transport != null ? transport : HttpTransportFactory.getDefault();
            return new BailianDecisionClient(this, effective);
        }
    }
}
