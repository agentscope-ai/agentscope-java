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

package io.agentscope.durable.worker;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.ExecutionMessages.Command;
import io.agentscope.durable.ExecutionMessages.Kind;
import io.agentscope.durable.Executor;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.http.DurableHttp;
import io.agentscope.durable.http.HandsProtocol.Delivery;
import io.agentscope.durable.http.HandsProtocol.Receipt;
import io.agentscope.durable.store.RecordStore;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/** One outbound command stream and a durable execution ledger for multiple Sessions. */
public final class SseHandsWorker implements AutoCloseable {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration STREAM_IDLE_TIMEOUT = Duration.ofSeconds(30);

    private final URI endpoint;
    private final String route;
    private final HttpClient client;
    private final Consumer<HttpRequest.Builder> headers;
    private final Consumer<Command> authorizer;
    private final Consumer<Throwable> errors;
    private final TransactionalExecutionStore store;
    private final WorkerRuntime worker;
    private final Duration pollInterval;
    private final ExecutorService connection =
            Executors.newSingleThreadExecutor(task -> daemon(task, "durable-hands-sse-stream"));
    private final ScheduledExecutorService background =
            Executors.newScheduledThreadPool(
                    2, task -> daemon(task, "durable-hands-sse-background"));
    private final AtomicReference<InputStream> activeStream = new AtomicReference<>();
    private volatile long lastActivity;
    private volatile boolean running;
    private volatile boolean accepting;
    private boolean admitting;
    private boolean draining;
    private boolean closed;

    private SseHandsWorker(Builder builder) {
        endpoint = builder.endpoint;
        route = builder.route;
        client = builder.client;
        headers = builder.headers;
        authorizer = builder.authorizer;
        errors = builder.errors;
        pollInterval = builder.pollInterval;
        store = new TransactionalExecutionStore(builder.records, route, key -> {});
        worker =
                workerBuilder(builder)
                        .executionStore(store)
                        .resolver(builder.resolver)
                        .authorizeStart(builder.authorizeStart)
                        .parallelism(builder.parallelism)
                        .recoveryParallelism(builder.recoveryParallelism)
                        .discoveryInterval(pollInterval)
                        .onError(errors)
                        .build();
    }

    private static WorkerRuntime.Builder workerBuilder(Builder builder) {
        var worker = WorkerRuntime.builder();
        return builder.liveEvents == null ? worker : worker.liveEvents(builder.liveEvents);
    }

    public static Builder builder(
            URI endpoint,
            String route,
            RecordStore records,
            Function<ExecutionRequest, Executor> resolver) {
        return new Builder(endpoint, route, records, resolver);
    }

    public synchronized void start() {
        if (closed) throw new IllegalStateException("SSE Hands worker is closed");
        if (draining) throw new IllegalStateException("SSE Hands worker is draining");
        if (running) return;
        accepting = true;
        worker.start();
        running = true;
        connection.execute(this::connect);
        background.scheduleWithFixedDelay(
                this::publish, 0, pollInterval.toMillis(), TimeUnit.MILLISECONDS);
        background.scheduleWithFixedDelay(this::checkConnection, 1, 1, TimeUnit.SECONDS);
    }

    private void connect() {
        long retryMillis = pollInterval.toMillis();
        while (accepting) {
            long openedAt = System.nanoTime();
            try {
                receiveStream();
                retryMillis = pollInterval.toMillis();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException | RuntimeException failure) {
                if (accepting) errors.accept(failure);
                if (System.nanoTime() - openedAt >= Duration.ofSeconds(5).toNanos())
                    retryMillis = pollInterval.toMillis();
            }
            if (!accepting) return;
            try {
                Thread.sleep(retryMillis);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            retryMillis = Math.min(5_000, retryMillis * 2);
        }
    }

    private void receiveStream() throws IOException, InterruptedException {
        var request =
                request("commands/stream").header("Accept", "text/event-stream").GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        var body = response.body();
        try (var input = new BufferedInputStream(body)) {
            if (response.statusCode() != 200
                    || !response.headers()
                            .firstValue("Content-Type")
                            .orElse("")
                            .startsWith("text/event-stream"))
                throw unavailable("Hands stream unavailable: HTTP " + response.statusCode());
            lastActivity = System.nanoTime();
            activeStream.set(body);
            String frame = null;
            while (accepting) {
                String line = readLine(input);
                if (line == null) return;
                lastActivity = System.nanoTime();
                if (line.startsWith("data:")) {
                    if (frame != null) throw new IOException("Unexpected multiline Hands frame");
                    frame = line.substring(line.startsWith("data: ") ? 6 : 5);
                } else if (line.isEmpty() && frame != null) {
                    synchronized (this) {
                        if (!accepting) return;
                        admitting = true;
                    }
                    try {
                        accept(DurableJson.convert(DurableJson.parse(frame), Delivery.class));
                    } finally {
                        synchronized (this) {
                            admitting = false;
                        }
                    }
                    frame = null;
                }
            }
        } finally {
            activeStream.compareAndSet(body, null);
        }
    }

    private static String readLine(InputStream input) throws IOException {
        var line = new ByteArrayOutputStream();
        int next;
        while ((next = input.read()) != -1 && next != '\n') {
            if (line.size() == DurableHttp.MAX_REQUEST_BYTES + 6)
                throw new IOException("Hands frame exceeds size limit");
            line.write(next);
        }
        return next == -1 ? null : line.toString(StandardCharsets.UTF_8);
    }

    private void accept(Delivery delivery) throws IOException, InterruptedException {
        var message = Objects.requireNonNull(delivery.message());
        message.validate(route);
        var receipt = new Receipt(message.id(), delivery.token(), message.session());
        var commands =
                message.batch() == null
                        ? List.of(message.control())
                        : message.batch().requests().stream()
                                .map(request -> ExecutionMessages.command(Kind.EXECUTE, request))
                                .toList();
        commands.forEach(authorizer);
        for (var command : commands) {
            var admitted = store.receive(command);
            if (command.kind() == Kind.CANCEL) worker.wakeCancellation(admitted.key());
            if (admitted.runnable()) worker.offer(admitted.key(), admitted.recovery());
        }
        // A replay of a partially admitted batch resumes admission of the missing children.
        post("receipts", receipt);
    }

    private void checkConnection() {
        if (accepting && System.nanoTime() - lastActivity >= STREAM_IDLE_TIMEOUT.toNanos())
            closeStream();
    }

    private void publish() {
        try {
            for (var key : store.pendingPublications(32)) {
                if (!running) return;
                try {
                    var events = store.pendingEvents(key, 16);
                    int confirmed = 0;
                    try {
                        for (var event : events) {
                            if (!running) break;
                            post("events", event);
                            confirmed++;
                        }
                    } finally {
                        if (confirmed > 0) store.published(events.subList(0, confirmed));
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (IOException | RuntimeException failure) {
                    if (running) {
                        store.deferPublication(key, pollInterval);
                        errors.accept(failure);
                    }
                }
            }
        } catch (RuntimeException failure) {
            if (running) errors.accept(failure);
        }
    }

    private HttpRequest.Builder request(String path) {
        var request = HttpRequest.newBuilder(endpoint.resolve(path)).timeout(REQUEST_TIMEOUT);
        headers.accept(request);
        return request;
    }

    private void post(String path, Object body) throws IOException, InterruptedException {
        var bytes = DurableJson.value(body).toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > DurableHttp.MAX_REQUEST_BYTES)
            throw new DurableException(DurableException.Code.INVALID, "Hands event is too large");
        var request =
                request(path)
                        .header("Content-Type", "application/json; charset=utf-8")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                        .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200)
            throw unavailable("Hands " + path + " not confirmed: HTTP " + response.statusCode());
        var acknowledgement = DurableJson.parse(response.body());
        if (!DurableHttp.VERSION.equals(acknowledgement.path("version").asText())
                || !acknowledgement.path("result").isBoolean()
                || ("events".equals(path) && !acknowledgement.path("result").booleanValue()))
            throw unavailable("Hands " + path + " returned an invalid acknowledgement");
    }

    private static DurableException unavailable(String message) {
        return new DurableException(DurableException.Code.UNAVAILABLE, message);
    }

    public WorkerRuntime.Status status() {
        return worker.status();
    }

    public ExecutionStore.Statistics statistics(int limit) {
        return worker.statistics(limit);
    }

    /**
     * Stop command intake, finish the current receipt and provider calls, then wait for confirmed
     * publication. A timeout leaves delivery running until close. Detached jobs and queued starts
     * remain in the shared ledger for a replacement. A draining worker cannot be restarted.
     */
    public boolean drain(Duration timeout) throws InterruptedException {
        if (timeout.isNegative()) throw new IllegalArgumentException("Negative drain timeout");
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (this) {
            if (closed) throw new IllegalStateException("SSE Hands worker is closed");
            draining = true;
            accepting = false;
            worker.quiesceForHandoff();
            // Interrupt a blocked connect/read, never a frame already being durably admitted.
            if (admitting) connection.shutdown();
            else connection.shutdownNow();
        }
        closeStream();
        if (!connection.awaitTermination(
                        Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
                || !worker.drain(Duration.ofNanos(Math.max(0, deadline - System.nanoTime()))))
            return false;
        while (!store.publicationsDrained(deadline)) {
            long left = deadline - System.nanoTime();
            if (left <= 0 || !running) return false;
            TimeUnit.NANOSECONDS.sleep(Math.min(left, TimeUnit.MILLISECONDS.toNanos(25)));
        }
        return true;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        accepting = false;
        running = false;
        connection.shutdownNow();
        background.shutdownNow();
        closeStream();
        worker.close();
    }

    private void closeStream() {
        var input = activeStream.getAndSet(null);
        if (input == null) return;
        try {
            input.close();
        } catch (IOException ignored) {
            // The command lease remains replayable.
        }
    }

    private static Thread daemon(Runnable task, String name) {
        var thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    public static final class Builder {
        private LiveEvents liveEvents;

        public Builder liveEvents(LiveEvents value) {
            liveEvents = Objects.requireNonNull(value);
            return this;
        }

        private final URI endpoint;
        private final String route;
        private final RecordStore records;
        private final Function<ExecutionRequest, Executor> resolver;
        private HttpClient client = HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT).build();
        private Consumer<HttpRequest.Builder> headers = request -> {};
        private Consumer<Command> authorizer = command -> {};
        private Function<ExecutionRequest, Optional<String>> authorizeStart =
                request -> Optional.empty();
        private Consumer<Throwable> errors =
                error ->
                        System.getLogger(SseHandsWorker.class.getName())
                                .log(
                                        System.Logger.Level.WARNING,
                                        "Durable SSE Hands transfer failed",
                                        error);
        private Duration pollInterval = Duration.ofMillis(250);
        private int parallelism = 16;
        private int recoveryParallelism = 8;

        private Builder(
                URI endpoint,
                String route,
                RecordStore records,
                Function<ExecutionRequest, Executor> resolver) {
            Objects.requireNonNull(endpoint);
            if (!("http".equalsIgnoreCase(endpoint.getScheme())
                            || "https".equalsIgnoreCase(endpoint.getScheme()))
                    || endpoint.getHost() == null
                    || endpoint.getRawQuery() != null
                    || endpoint.getRawFragment() != null
                    || endpoint.getRawUserInfo() != null
                    || !endpoint.getPath().endsWith("/"))
                throw new IllegalArgumentException("Hands base URI must end with '/'");
            this.endpoint = endpoint;
            this.route = DurableJson.text(route, "Hands route");
            this.records = Objects.requireNonNull(records);
            this.resolver = Objects.requireNonNull(resolver);
        }

        /** Configure HTTPS transport with a rotating bearer credential. Replaces prior transport settings. */
        public Builder bearerTokenFile(HttpClient client, java.nio.file.Path path) {
            return transport(client, new HandsBearerTokenFile(endpoint, client, path));
        }

        public Builder transport(HttpClient client, Consumer<HttpRequest.Builder> headers) {
            this.client = Objects.requireNonNull(client);
            this.headers = Objects.requireNonNull(headers);
            return this;
        }

        /** Reject commands outside the Worker pool's authorized Session scope before admission. */
        public Builder authorize(Consumer<Command> value) {
            authorizer = Objects.requireNonNull(value);
            return this;
        }

        public Builder authorizeStart(Function<ExecutionRequest, Optional<String>> value) {
            authorizeStart = Objects.requireNonNull(value);
            return this;
        }

        public Builder parallelism(int value, int recovery) {
            if (value < 1 || recovery < 1)
                throw new IllegalArgumentException("Positive Worker limits required");
            parallelism = value;
            recoveryParallelism = recovery;
            return this;
        }

        public Builder pollInterval(Duration value) {
            if (value.toMillis() < 1)
                throw new IllegalArgumentException("Positive interval required");
            pollInterval = value;
            return this;
        }

        public Builder onError(Consumer<Throwable> value) {
            errors = Objects.requireNonNull(value);
            return this;
        }

        public SseHandsWorker build() {
            return new SseHandsWorker(this);
        }
    }
}
