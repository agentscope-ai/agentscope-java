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
package io.agentscope.extensions.sandbox.kubernetes.client.internal;

import io.agentscope.extensions.sandbox.kubernetes.client.config.DirectConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.config.GatewayConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.config.InClusterConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.config.LocalTunnelConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.config.SandboxConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.exceptions.SandboxRequestException;
import io.agentscope.extensions.sandbox.kubernetes.client.internal.strategy.ConnectionStrategy;
import io.agentscope.extensions.sandbox.kubernetes.client.internal.strategy.DirectStrategy;
import io.agentscope.extensions.sandbox.kubernetes.client.internal.strategy.GatewayStrategy;
import io.agentscope.extensions.sandbox.kubernetes.client.internal.strategy.InClusterStrategy;
import io.agentscope.extensions.sandbox.kubernetes.client.internal.strategy.PortForwardStrategy;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages HTTP connectivity to the sandbox (via router or in-cluster),
 * including URL discovery, retry logic, and header injection.
 */
public class SandboxConnector {

    private static final Logger log = LoggerFactory.getLogger(SandboxConnector.class);
    private static final int MAX_ATTEMPTS = 6;
    private static final int DEFAULT_BYTE_MAX_ATTEMPTS = 3;
    private static final long BASE_BACKOFF_MS = 500;
    private static final long MAX_BACKOFF_MS = 8000;
    private static final Set<Integer> RETRYABLE_STATUS = Set.of(500, 502, 503, 504);

    /**
     * Default HTTP exchange budget, shared by retry attempts and backoff. Connection
     * discovery and pod IP lookup retain their own timeout behavior.
     */
    private static final Duration DEFAULT_EXCHANGE_TIMEOUT = Duration.ofMinutes(10);

    private final ConnectionStrategy strategy;
    private final String sandboxId;
    private final String namespace;
    private final int serverPort;
    private final Duration requestTimeout;
    private final Duration perAttemptTimeout;
    private final HttpClient httpClient;
    private final HttpClient commandHttpClient;
    private final Supplier<String> podIpSupplier;

    private volatile String baseURL;
    private volatile String podIP;

    public SandboxConnector(
            String sandboxId,
            String namespace,
            SandboxConnectionConfig connectionConfig,
            K8sHelper k8sHelper,
            Supplier<String> podIpSupplier) {
        this(sandboxId, namespace, connectionConfig, k8sHelper, podIpSupplier, null, null);
    }

    public SandboxConnector(
            String sandboxId,
            String namespace,
            SandboxConnectionConfig connectionConfig,
            K8sHelper k8sHelper,
            Supplier<String> podIpSupplier,
            Duration requestTimeout,
            Duration perAttemptTimeout) {
        this.sandboxId = sandboxId;
        this.namespace = namespace;
        this.serverPort = connectionConfig.serverPort();
        this.requestTimeout = requestTimeout != null ? requestTimeout : Duration.ofSeconds(180);
        this.perAttemptTimeout =
                perAttemptTimeout != null ? perAttemptTimeout : Duration.ofSeconds(60);
        this.podIpSupplier = podIpSupplier;
        this.strategy =
                createStrategy(connectionConfig, k8sHelper, sandboxId, namespace, podIpSupplier);
        this.commandHttpClient =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(30))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
        this.httpClient =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(30))
                        // Gateways may redirect encoded multi-segment paths (e.g. %2F
                        // normalization); follow redirects so file API downloads survive.
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build();
    }

    /**
     * Package-private constructor for tests that inject a mock strategy.
     *
     * @param strategy connection strategy
     * @param sandboxId sandbox id
     * @param namespace namespace
     * @param serverPort server port
     */
    SandboxConnector(
            ConnectionStrategy strategy, String sandboxId, String namespace, int serverPort) {
        this.strategy = strategy;
        this.sandboxId = sandboxId;
        this.namespace = namespace;
        this.serverPort = serverPort;
        this.requestTimeout = Duration.ofSeconds(180);
        this.perAttemptTimeout = Duration.ofSeconds(60);
        this.podIpSupplier = null;
        this.commandHttpClient =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(30))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
        this.httpClient =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(30))
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build();
    }

    private static ConnectionStrategy createStrategy(
            SandboxConnectionConfig config,
            K8sHelper k8sHelper,
            String sandboxId,
            String namespace,
            Supplier<String> podIpSupplier) {
        if (config instanceof DirectConnectionConfig direct) {
            return new DirectStrategy(direct);
        }
        if (config instanceof GatewayConnectionConfig gateway) {
            return new GatewayStrategy(k8sHelper.getClient(), gateway);
        }
        if (config instanceof LocalTunnelConnectionConfig tunnel) {
            return new PortForwardStrategy(k8sHelper.getClient(), tunnel);
        }
        if (config instanceof InClusterConnectionConfig inCluster) {
            return new InClusterStrategy(sandboxId, namespace, inCluster, podIpSupplier);
        }
        throw new IllegalArgumentException(
                "Unknown connection configuration type: " + config.getClass().getName());
    }

    /**
     * Discovers the base URL via the connection strategy.
     *
     * @throws Exception if discovery fails
     */
    public void connect() throws Exception {
        String url = strategy.connect();
        this.baseURL = url;
        refreshPodIp();
        log.debug("[sandbox-client] Connector base URL set: {}", url);
    }

    /** Tears down the transport. */
    public void close() {
        this.baseURL = null;
        try {
            strategy.close();
        } catch (Exception e) {
            log.debug("[sandbox-client] Error closing strategy: {}", e.getMessage());
        }
    }

    public boolean isConnected() {
        return baseURL != null;
    }

    public ConnectionStrategy getStrategy() {
        return strategy;
    }

    /**
     * Sends an HTTP request with retry logic and optional sandbox headers.
     *
     * @param method HTTP method
     * @param endpoint path relative to base URL
     * @param body request body, or null for GET
     * @param contentType content type header
     * @param maxRetries max attempts (0 = default)
     * @return HTTP response
     */
    public HttpResponse<String> sendRequest(
            String method,
            String endpoint,
            HttpRequest.BodyPublisher body,
            String contentType,
            int maxRetries)
            throws IOException, InterruptedException {
        return sendRequest(method, endpoint, body, contentType, maxRetries, null);
    }

    /** Returns the configured per-attempt transport timeout. */
    public Duration getPerAttemptTimeout() {
        return perAttemptTimeout;
    }

    /**
     * Sends an HTTP request with retry logic and an exchange deadline shared by HTTP
     * attempts, backoff, and the full response body read.
     * The per-attempt request timeout alone only bounds the wait for response headers, so a
     * sandbox that sends headers and then stalls the body would otherwise block forever.
     *
     * @param method HTTP method
     * @param endpoint path relative to base URL
     * @param body request body, or null for GET
     * @param contentType content type header
     * @param maxRetries max attempts (0 = default)
     * @param exchangeTimeout HTTP exchange budget; null uses the connector default
     * @return HTTP response
     */
    public HttpResponse<String> sendRequest(
            String method,
            String endpoint,
            HttpRequest.BodyPublisher body,
            String contentType,
            int maxRetries,
            Duration exchangeTimeout)
            throws IOException, InterruptedException {
        return sendRequest(method, endpoint, body, contentType, maxRetries, exchangeTimeout, null);
    }

    /**
     * Sends a request with an explicit response-header timeout and a shared exchange deadline.
     * Long-running commands may wait for headers until their command budget expires.
     *
     * @param method HTTP method
     * @param endpoint path relative to base URL
     * @param body request body, or null for GET
     * @param contentType content type header
     * @param maxRetries max attempts (0 = default)
     * @param exchangeTimeout HTTP exchange budget; null uses the connector default
     * @param attemptTimeout response-header timeout; null uses the connector default
     * @return HTTP response
     */
    public HttpResponse<String> sendRequest(
            String method,
            String endpoint,
            HttpRequest.BodyPublisher body,
            String contentType,
            int maxRetries,
            Duration exchangeTimeout,
            Duration attemptTimeout)
            throws IOException, InterruptedException {
        return sendWithRetry(
                method,
                endpoint,
                body,
                contentType,
                maxRetries,
                exchangeTimeout,
                attemptTimeout,
                HttpResponse.BodyHandlers.ofString());
    }

    /**
     * Sends a request and returns the raw byte response (for file downloads).
     *
     * @param method HTTP method
     * @param endpoint path
     * @param body body or null
     * @param contentType content type
     * @return byte response
     */
    public HttpResponse<byte[]> sendRequestForBytes(
            String method, String endpoint, HttpRequest.BodyPublisher body, String contentType)
            throws IOException, InterruptedException {
        return sendRequestForBytes(method, endpoint, body, contentType, null);
    }

    /**
     * Sends a request and returns the raw byte response (for file downloads), bounded by a
     * wall-clock exchange deadline that covers response headers and the full body read.
     * Bodyless {@code GET} requests retry retryable HTTP statuses (500/502/503/504) and
     * transport errors up to {@value #DEFAULT_BYTE_MAX_ATTEMPTS} attempts while the exchange
     * deadline allows; other methods remain single-attempt.
     *
     * @param method HTTP method
     * @param endpoint path relative to base URL
     * @param body request body, or null for GET
     * @param contentType content type header
     * @param exchangeTimeout HTTP exchange budget; null uses the connector default
     * @return byte response
     */
    public HttpResponse<byte[]> sendRequestForBytes(
            String method,
            String endpoint,
            HttpRequest.BodyPublisher body,
            String contentType,
            Duration exchangeTimeout)
            throws IOException, InterruptedException {
        int maxRetries =
                "GET".equalsIgnoreCase(method) && body == null ? DEFAULT_BYTE_MAX_ATTEMPTS : 1;
        return sendWithRetry(
                method,
                endpoint,
                body,
                contentType,
                maxRetries,
                exchangeTimeout,
                requestTimeout,
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private <T> HttpResponse<T> sendWithRetry(
            String method,
            String endpoint,
            HttpRequest.BodyPublisher body,
            String contentType,
            int maxRetries,
            Duration exchangeTimeout,
            Duration attemptTimeout,
            HttpResponse.BodyHandler<T> bodyHandler)
            throws IOException, InterruptedException {
        long deadlineNanos = deadline(exchangeTimeout);
        ensureConnected();
        int limit = maxRetries > 0 ? maxRetries : MAX_ATTEMPTS;
        IOException lastException = null;

        for (int attempt = 0; attempt < limit; attempt++) {
            HttpRequest.Builder reqBuilder =
                    buildRequest(
                            endpoint,
                            contentType,
                            attemptTimeout != null ? attemptTimeout : perAttemptTimeout);
            if (body == null) {
                reqBuilder.GET();
            } else {
                reqBuilder.method(method, body);
            }

            try {
                HttpClient client =
                        "POST".equalsIgnoreCase(method) && "execute".equals(endpoint)
                                ? commandHttpClient
                                : httpClient;
                HttpResponse<T> resp =
                        sendAwait(
                                client,
                                reqBuilder.build(),
                                bodyHandler,
                                remainingBudget(deadlineNanos, endpoint));

                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    return resp;
                }

                if (RETRYABLE_STATUS.contains(resp.statusCode()) && attempt < limit - 1) {
                    long backoffMs = backoff(attempt);
                    if (!backoffFits(deadlineNanos, backoffMs)) {
                        return resp;
                    }
                    log.debug(
                            "[sandbox-client] Retryable status {}, attempt {}/{}",
                            resp.statusCode(),
                            attempt + 1,
                            limit);
                    sleep(backoffMs);
                    continue;
                }
                return resp;
            } catch (IOException e) {
                lastException = e;
                if (attempt < limit - 1) {
                    long backoffMs = backoff(attempt);
                    if (!backoffFits(deadlineNanos, backoffMs)) {
                        break;
                    }
                    log.debug(
                            "[sandbox-client] Request failed, attempt {}/{}: {}",
                            attempt + 1,
                            limit,
                            e.getMessage());
                    sleep(backoffMs);
                }
            }
        }

        if (lastException != null) {
            throw lastException;
        }
        throw new SandboxRequestException("Request failed after " + limit + " attempts");
    }

    /**
     * Transfers a single-use request or response body without retries. Only GET downloads follow
     * the existing gateway redirects; uploads must not replay their request body. The exchange
     * deadline covers response headers, the full body, and writes to the caller-owned sink.
     * Non-success response bodies are discarded without writing to the sink.
     * Cancellation stops the exchange but cannot forcibly interrupt a blocking caller stream.
     */
    public HttpResponse<Void> sendStreamingRequest(
            String method,
            String endpoint,
            HttpRequest.BodyPublisher body,
            String contentType,
            OutputStream sink,
            Duration exchangeTimeout)
            throws IOException, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        long deadlineNanos = deadline(exchangeTimeout);
        ensureConnected();
        HttpRequest.Builder builder =
                buildRequest(
                        endpoint, contentType, body == null ? requestTimeout : perAttemptTimeout);
        builder.method(method, body != null ? body : HttpRequest.BodyPublishers.noBody());
        AtomicBoolean active = new AtomicBoolean(true);
        try {
            return sendAwait(
                    "GET".equalsIgnoreCase(method) ? httpClient : commandHttpClient,
                    builder.build(),
                    info -> {
                        if (info.statusCode() < 200 || info.statusCode() >= 300) {
                            return HttpResponse.BodySubscribers.replacing(null);
                        }
                        return HttpResponse.BodySubscribers.ofByteArrayConsumer(
                                chunk -> {
                                    if (chunk.isPresent()) {
                                        try {
                                            if (!active.get()) {
                                                throw new IOException(
                                                        "File download has been cancelled");
                                            }
                                            sink.write(chunk.get());
                                        } catch (IOException e) {
                                            throw new UncheckedIOException(e);
                                        }
                                    }
                                });
                    },
                    remainingBudget(deadlineNanos, endpoint));
        } finally {
            active.set(false);
        }
    }

    /** Starts the exchange deadline from the given budget, or the connector default. */
    private static long deadline(Duration exchangeTimeout) {
        Duration budget = exchangeTimeout != null ? exchangeTimeout : DEFAULT_EXCHANGE_TIMEOUT;
        return System.nanoTime() + budget.toNanos();
    }

    /** Returns the budget still available, or throws once the deadline has passed. */
    private static Duration remainingBudget(long deadlineNanos, String endpoint)
            throws IOException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
            throw new HttpTimeoutException(
                    "Sandbox exchange budget exhausted before completing request: /" + endpoint);
        }
        return Duration.ofNanos(remainingNanos);
    }

    private static boolean backoffFits(long deadlineNanos, long backoffMs) {
        return (deadlineNanos - System.nanoTime()) / 1_000_000 > backoffMs;
    }

    /**
     * Sends the request asynchronously and blocks until the exchange completes — response
     * headers and body — within {@code budget}. On expiry the underlying future is cancelled,
     * which closes the stalled exchange, and an {@link HttpTimeoutException} is thrown.
     */
    private <T> HttpResponse<T> sendAwait(
            HttpClient client,
            HttpRequest request,
            HttpResponse.BodyHandler<T> bodyHandler,
            Duration budget)
            throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<T>> future = client.sendAsync(request, bodyHandler);
        try {
            return future.get(budget.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            throw asIOException(request, e);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw exchangeTimeout(request, budget);
        } catch (InterruptedException e) {
            future.cancel(true);
            throw e;
        }
    }

    private static IOException asIOException(HttpRequest request, ExecutionException e) {
        Throwable cause = e.getCause() != null ? e.getCause() : e;
        if (cause instanceof IOException ioException) {
            return ioException;
        }
        if (cause instanceof UncheckedIOException ioException) {
            return ioException.getCause();
        }
        return new IOException("Sandbox request failed for " + request.uri(), cause);
    }

    private static HttpTimeoutException exchangeTimeout(HttpRequest request, Duration budget) {
        return new HttpTimeoutException(
                "Sandbox exchange timed out after "
                        + budget.toMillis()
                        + "ms without a complete response: "
                        + request.method()
                        + " "
                        + request.uri());
    }

    private void ensureConnected() throws IOException {
        if (baseURL == null) {
            try {
                connect();
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("Failed to connect sandbox connector", e);
            }
        }
        if (baseURL == null) {
            throw new IOException("Sandbox connector is not connected");
        }
    }

    private HttpRequest.Builder buildRequest(
            String endpoint, String contentType, Duration timeout) {
        String reqURL = baseURL + "/" + endpoint;
        HttpRequest.Builder reqBuilder =
                HttpRequest.newBuilder().uri(URI.create(reqURL)).timeout(timeout);

        if (strategy.shouldInjectRouterHeaders()) {
            reqBuilder
                    .header("X-Sandbox-ID", sandboxId != null ? sandboxId : "")
                    .header("X-Sandbox-Namespace", namespace)
                    .header("X-Sandbox-Port", String.valueOf(serverPort));
            refreshPodIp();
            if (podIP != null && !podIP.isBlank()) {
                reqBuilder.header("X-Sandbox-Pod-IP", podIP);
            }
        }

        if (contentType != null && !contentType.isBlank()) {
            reqBuilder.header("Content-Type", contentType);
        }
        return reqBuilder;
    }

    private void refreshPodIp() {
        if (podIpSupplier != null) {
            try {
                String ip = podIpSupplier.get();
                if (ip != null && !ip.isBlank()) {
                    this.podIP = ip;
                }
            } catch (Exception e) {
                log.debug("[sandbox-client] Failed to refresh pod IP: {}", e.getMessage());
            }
        }
    }

    private static long backoff(int attempt) {
        if (attempt == 0) {
            return 0;
        }
        long d = Math.min((long) (BASE_BACKOFF_MS * Math.pow(2, attempt - 1)), MAX_BACKOFF_MS);
        long jitter = (long) (Math.random() * d / 4) - d / 8;
        return Math.max(d + jitter, 1);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
