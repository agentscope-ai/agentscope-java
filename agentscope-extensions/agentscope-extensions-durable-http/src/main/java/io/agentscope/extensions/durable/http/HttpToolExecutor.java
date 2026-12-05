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

package io.agentscope.extensions.durable.http;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.Executor;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.store.RecordStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Sends durable JSON requests to a host-configured HTTP endpoint that honors Idempotency-Key
 * and returns the original result for repeated requests.
 */
public final class HttpToolExecutor implements Executor {
    private static final String REQUEST = "request";
    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String CONTENT_TYPE = "Content-Type";

    private final RecordStore records;
    private final ToolBinding binding;
    private final URI endpoint;
    private final String method;
    private final Duration timeout;
    private final long replayWindowMillis;
    private final Supplier<Map<String, String>> headers;
    private final HttpClient http;

    /**
     * Creates an executor for one frozen tool binding. Its target must specify a method (POST, PUT,
     * or PATCH) and an absolute HTTP(S) URI. Headers are fetched on each attempt and never stored.
     *
     * @param records durable request storage shared by all executors that can recover this tool
     * @param binding host-configured binding for an endpoint with an idempotency contract
     * @param timeout maximum time to wait for a response, including its body
     * @param replayWindow maximum time from preparation to retry, shorter than the server's
     *     idempotency retention
     * @param headers supplies runtime headers such as Authorization
     */
    public HttpToolExecutor(
            RecordStore records,
            ToolBinding binding,
            Duration timeout,
            Duration replayWindow,
            Supplier<Map<String, String>> headers) {
        this.records = Objects.requireNonNull(records);
        if (!records.capabilities().durable()) {
            throw new IllegalArgumentException("HTTP tool requests require durable storage");
        }
        this.binding = Objects.requireNonNull(binding);
        var target = binding.target();
        this.method = target.required("method").asText();
        this.endpoint = URI.create(target.required("uri").asText());
        if (!List.of("POST", "PUT", "PATCH").contains(method)
                || !("https".equalsIgnoreCase(endpoint.getScheme())
                        || "http".equalsIgnoreCase(endpoint.getScheme()))
                || endpoint.getHost() == null
                || endpoint.getUserInfo() != null
                || endpoint.getFragment() != null) {
            throw new IllegalArgumentException("Invalid HTTP tool method or endpoint");
        }
        this.timeout = Objects.requireNonNull(timeout);
        this.replayWindowMillis = replayWindow.toMillis();
        if (replayWindowMillis <= 0) {
            throw new IllegalArgumentException("HTTP tool replay window must be positive");
        }
        this.headers = Objects.requireNonNull(headers);
        this.http =
                HttpClient.newBuilder()
                        .connectTimeout(timeout)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    @Override
    public Capabilities capabilities() {
        return new Capabilities(true, false, false);
    }

    @Override
    public void validateStart(ExecutionRequest request) {
        binding.verify(request);
        if (!request.call().arguments().isObject()) {
            throw new DurableException(
                    DurableException.Code.INVALID, "HTTP tool arguments must be a JSON object");
        }
    }

    @Override
    public void prepareStart(ExecutionRequest request) {
        validateStart(request);
        String key = key(request);
        String fingerprint = DurableJson.hash(request);
        records.transaction(
                key,
                tx -> {
                    var previous = tx.get(REQUEST);
                    if (previous == null) {
                        tx.put(
                                REQUEST,
                                DurableJson.value(
                                        Map.of(
                                                "fingerprint", fingerprint,
                                                "replayUntil",
                                                        Math.addExact(tx.now(), replayWindowMillis),
                                                "body", request.call().arguments().toString())));
                    } else if (!fingerprint.equals(previous.required("fingerprint").asText())) {
                        throw new DurableException(
                                DurableException.Code.CONFLICT,
                                "HTTP tool request differs from the prepared request");
                    }
                    return null;
                });
    }

    @Override
    public ExecutionResult startExecution(ExecutionRequest request) {
        binding.verify(request);
        String key = key(request);
        String fingerprint = DurableJson.hash(request);
        String body =
                records.snapshot(
                        key,
                        tx -> {
                            var prepared = tx.get(REQUEST);
                            if (prepared == null
                                    || !fingerprint.equals(
                                            prepared.required("fingerprint").asText())
                                    || tx.now() >= prepared.required("replayUntil").asLong()) {
                                return null;
                            }
                            return prepared.required("body").asText();
                        });
        if (body == null) {
            return ExecutionResult.unknown(
                    "Original HTTP tool request is unavailable or outside its replay window");
        }
        var builder =
                HttpRequest.newBuilder(endpoint)
                        .header(CONTENT_TYPE, "application/json")
                        .header(IDEMPOTENCY_KEY, key)
                        .method(method, HttpRequest.BodyPublishers.ofString(body));
        headers.get()
                .forEach(
                        (name, value) -> {
                            if (name.equalsIgnoreCase(IDEMPOTENCY_KEY)
                                    || name.equalsIgnoreCase(CONTENT_TYPE)) {
                                throw new IllegalArgumentException(
                                        "HTTP tool headers must not override " + name);
                            }
                            builder.header(name, value);
                        });

        var pending =
                http.sendAsync(
                        builder.build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        try {
            var response = pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return new ExecutionResult(
                        ExecutionState.SUCCEEDED, null, DurableJson.value(response.body()), null);
            }
            return ExecutionResult.unknown("HTTP tool outcome unconfirmed (status " + status + ")");
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            return ExecutionResult.unknown("HTTP tool response interrupted");
        } catch (TimeoutException expired) {
            pending.cancel(true);
            return ExecutionResult.unknown("HTTP tool response timed out");
        } catch (ExecutionException unavailable) {
            return ExecutionResult.unknown("HTTP tool response unavailable");
        }
    }

    @Override
    public ExecutionResult query(ExecutionRequest request, String handle) {
        return ExecutionResult.unknown("HTTP tool endpoint has no execution lookup");
    }

    @Override
    public ExecutionResult cancel(ExecutionRequest request, String handle) {
        return ExecutionResult.unknown("HTTP tool endpoint cannot confirm cancellation");
    }

    private static String key(ExecutionRequest request) {
        return "http-tool-"
                + DurableJson.hash(
                        List.of(
                                request.thread(),
                                request.turnId(),
                                request.call().callId(),
                                request.executionId()));
    }
}
