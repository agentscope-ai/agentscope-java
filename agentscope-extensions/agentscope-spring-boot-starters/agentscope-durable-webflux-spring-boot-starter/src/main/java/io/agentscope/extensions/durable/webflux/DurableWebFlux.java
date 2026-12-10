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

package io.agentscope.extensions.durable.webflux;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.Executor;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionEventStream.PollStatus;
import io.agentscope.durable.http.DurableHttp;
import io.agentscope.durable.http.DurableHttpApi;
import io.agentscope.durable.http.DurableHttpApi.Authorizer;
import io.agentscope.durable.http.DurableHttpApi.InternalAuthorizer;
import io.agentscope.durable.http.DurableHttpResponse;
import io.agentscope.durable.http.DurableSseStream;
import io.agentscope.durable.http.ExecutorHandler;
import io.agentscope.durable.http.RemoteSubagentWebhookHandler;
import io.agentscope.durable.http.SessionBackendHandler;
import io.agentscope.durable.http.SseHandsExecutor;
import io.agentscope.durable.store.ObjectStore;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/** Durable routes for WebFlux hosts. */
public final class DurableWebFlux {
    private final Scheduler blockingIo;
    private final Duration eventConnectionAge;
    private final Duration eventPollInterval;

    public DurableWebFlux() {
        this(Schedulers.boundedElastic());
    }

    /** The host owns the lifecycle of a supplied blocking I/O scheduler. */
    public DurableWebFlux(Scheduler blockingIo) {
        this(blockingIo, Duration.ofSeconds(30), Duration.ofMillis(250));
    }

    /** Configure the lifetime and fallback poll interval of public Session SSE connections. */
    public DurableWebFlux(
            Scheduler blockingIo, Duration eventConnectionAge, Duration eventPollInterval) {
        this.blockingIo = Objects.requireNonNull(blockingIo);
        if (eventConnectionAge.toMillis() < 1 || eventPollInterval.toMillis() < 1)
            throw new IllegalArgumentException("Positive stream intervals required");
        this.eventConnectionAge = eventConnectionAge;
        this.eventPollInterval = eventPollInterval;
    }

    /** Mount public Runtime operations and events together. */
    public RouterFunction<ServerResponse> publicApi(
            String apiPath,
            String eventsPath,
            DurableRuntime runtime,
            Authorizer<ServerRequest> authorizer,
            EventDeltaType... defaultDeltas) {
        return operations(apiPath, runtime, authorizer)
                .and(events(eventsPath, runtime, authorizer, defaultDeltas));
    }

    /** Mount versioned public Runtime operations. */
    public RouterFunction<ServerResponse> operations(
            String path, DurableRuntime runtime, Authorizer<ServerRequest> authorizer) {
        return route().POST(
                        path,
                        request ->
                                handleJson(
                                        request,
                                        payload ->
                                                DurableHttpApi.invoke(
                                                        runtime,
                                                        request,
                                                        authorizer,
                                                        payload,
                                                        request.headers()
                                                                .header("Idempotency-Key"))))
                .build();
    }

    /** Mount replayable Session SSE, with optional default preview types. */
    public RouterFunction<ServerResponse> events(
            String path,
            DurableRuntime runtime,
            Authorizer<ServerRequest> authorizer,
            EventDeltaType... defaultDeltas) {
        var deltas = defaultDeltas.clone();
        return route().GET(
                        path,
                        request ->
                                stream(
                                        wakeup ->
                                                DurableSseStream.session(
                                                        DurableHttpApi.events(
                                                                runtime,
                                                                request,
                                                                authorizer,
                                                                request.queryParams(),
                                                                request.headers()
                                                                        .firstHeader(
                                                                                "Last-Event-ID"),
                                                                deltas),
                                                        wakeup,
                                                        eventConnectionAge,
                                                        eventPollInterval)))
                .build();
    }

    /** Mount the complete SessionBackend protocol on a trusted internal endpoint. */
    public RouterFunction<ServerResponse> backend(
            String path, SessionBackend backend, InternalAuthorizer<ServerRequest> authorizer) {
        var handler = new SessionBackendHandler(backend);
        return route().POST(
                        path,
                        request ->
                                handleJson(
                                        request,
                                        envelope -> handler.invoke(request, authorizer, envelope)))
                .PUT(path, request -> upload(request, backend, authorizer))
                .GET(path, request -> download(request, backend, authorizer))
                .build();
    }

    /** Mount a remote Executor on a trusted internal endpoint. */
    public RouterFunction<ServerResponse> executor(
            String path, Executor executor, InternalAuthorizer<ServerRequest> authorizer) {
        var handler = new ExecutorHandler(executor);
        return route().POST(
                        path,
                        request ->
                                handleJson(
                                        request,
                                        envelope -> handler.invoke(request, authorizer, envelope)))
                .build();
    }

    /** Mount a signed reconciliation endpoint on a parent deployment. */
    public RouterFunction<ServerResponse> webhook(
            String path, RemoteSubagentWebhookHandler webhook) {
        return route().POST(path, request -> webhook(request, webhook)).build();
    }

    /** Mount one private route for a registered Brain executor. */
    public RouterFunction<ServerResponse> hands(
            String path, SseHandsExecutor executor, InternalAuthorizer<ServerRequest> authorizer) {
        var endpoint = executor.endpoint();
        String base = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        return route().GET(
                        base + "/commands/stream",
                        request ->
                                stream(
                                        wakeup -> {
                                            authorizer.authorize(request, "stream", null);
                                            return DurableSseStream.hands(endpoint, wakeup);
                                        }))
                .POST(
                        base + "/receipts",
                        request -> handsPost(request, "receipt", authorizer, endpoint::acknowledge))
                .POST(
                        base + "/events",
                        request -> handsPost(request, "event", authorizer, endpoint::receive))
                .build();
    }

    private Mono<ServerResponse> handsPost(
            ServerRequest request,
            String operation,
            InternalAuthorizer<ServerRequest> authorizer,
            BiFunction<JsonNode, Consumer<SessionKey>, Boolean> handler) {
        return Mono.fromRunnable(() -> authorizer.authorize(request, operation, null))
                .subscribeOn(blockingIo)
                .then(Mono.defer(() -> body(request)))
                .map(
                        payload ->
                                handler.apply(
                                        payload,
                                        session ->
                                                authorizer.authorize(request, operation, session)))
                .flatMap(DurableWebFlux::result)
                .onErrorResume(DurableWebFlux::error);
    }

    private Mono<ServerResponse> handleJson(
            ServerRequest request, Function<JsonNode, Object> operation) {
        return body(request)
                .flatMap(payload -> result(operation.apply(payload)))
                .onErrorResume(DurableWebFlux::error);
    }

    private Mono<JsonNode> body(ServerRequest request) {
        return readBody(request, DurableHttp.MAX_REQUEST_BYTES, "Request exceeds size limit")
                .map(bytes -> DurableJson.parse(new String(bytes, StandardCharsets.UTF_8)));
    }

    private Mono<byte[]> readBody(ServerRequest request, int limit, String limitMessage) {
        return DataBufferUtils.join(request.body(BodyExtractors.toDataBuffers()), limit)
                .onErrorMap(
                        DataBufferLimitException.class,
                        failure -> new IllegalArgumentException(limitMessage, failure))
                .publishOn(blockingIo)
                .map(
                        buffer -> {
                            try {
                                byte[] bytes = new byte[buffer.readableByteCount()];
                                buffer.read(bytes);
                                return bytes;
                            } finally {
                                DataBufferUtils.release(buffer);
                            }
                        })
                .defaultIfEmpty(new byte[0])
                .doOnDiscard(DataBuffer.class, DataBufferUtils::release);
    }

    private <T> Mono<T> io(Callable<T> operation) {
        return Mono.fromCallable(operation).subscribeOn(blockingIo);
    }

    private static SessionBackendHandler.ObjectRequest objectRequest(
            ServerRequest request, InternalAuthorizer<ServerRequest> authorizer, String operation) {
        return SessionBackendHandler.objectRequest(
                request,
                authorizer,
                operation,
                request.headers().firstHeader("X-Durable-Version"),
                request.headers().firstHeader("X-Durable-Object"));
    }

    private Mono<ServerResponse> webhook(ServerRequest request, RemoteSubagentWebhookHandler hook) {
        return readBody(request, RemoteSubagentWebhookHandler.MAX_BODY, "Webhook body too large")
                .flatMap(
                        bytes -> {
                            hook.receive(
                                    request.headers().firstHeader("webhook-id"),
                                    request.headers().firstHeader("webhook-timestamp"),
                                    request.headers().firstHeader("webhook-signature"),
                                    bytes);
                            return ServerResponse.noContent().build();
                        })
                .onErrorResume(DurableWebFlux::error);
    }

    private Mono<ServerResponse> upload(
            ServerRequest request,
            SessionBackend backend,
            InternalAuthorizer<ServerRequest> authorizer) {
        return io(() -> objectRequest(request, authorizer, "putObject"))
                .flatMap(
                        metadata ->
                                readBody(
                                                request,
                                                ObjectStore.MAX_BYTES,
                                                "Object exceeds size limit")
                                        .flatMap(
                                                bytes ->
                                                        result(
                                                                backend.putObject(
                                                                        metadata.session(),
                                                                        bytes))))
                .onErrorResume(DurableWebFlux::error);
    }

    private Mono<ServerResponse> download(
            ServerRequest request,
            SessionBackend backend,
            InternalAuthorizer<ServerRequest> authorizer) {
        return io(() -> {
                    var meta = objectRequest(request, authorizer, "readObject");
                    return backend.readObject(meta.session(), meta.reference());
                })
                .flatMap(
                        bytes ->
                                ServerResponse.ok()
                                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                                        .cacheControl(CacheControl.noStore())
                                        .bodyValue(bytes))
                .onErrorResume(DurableWebFlux::error);
    }

    private Mono<ServerResponse> stream(Function<Runnable, DurableSseStream> open) {
        return ServerResponse.ok()
                .build(
                        (exchange, context) -> {
                            var signal = new Signal();
                            var response = exchange.getResponse();
                            return Mono.usingWhen(
                                            io(() -> open.apply(signal::wakeup))
                                                    .doOnDiscard(
                                                            DurableSseStream.class,
                                                            DurableSseStream::close),
                                            stream -> {
                                                response.getHeaders()
                                                        .setContentType(
                                                                MediaType.TEXT_EVENT_STREAM);
                                                response.getHeaders()
                                                        .setCacheControl(CacheControl.noCache());
                                                response.getHeaders()
                                                        .set("X-Accel-Buffering", "no");
                                                return response.writeAndFlushWith(
                                                        batches(stream, signal)
                                                                .map(
                                                                        bytes ->
                                                                                Mono.fromSupplier(
                                                                                        () ->
                                                                                                response.bufferFactory()
                                                                                                        .wrap(
                                                                                                                bytes))));
                                            },
                                            stream ->
                                                    Mono.fromRunnable(stream::close)
                                                            .subscribeOn(blockingIo))
                                    .onErrorResume(
                                            failure ->
                                                    response.isCommitted()
                                                            ? Mono.error(failure)
                                                            : error(failure)
                                                                    .flatMap(
                                                                            reply ->
                                                                                    reply.writeTo(
                                                                                            exchange,
                                                                                            context)));
                        });
    }

    private Flux<byte[]> batches(DurableSseStream stream, Signal signal) {
        return Mono.defer(
                        () -> {
                            long generation = signal.generation;
                            return io(stream::poll)
                                    .flatMap(
                                            batch ->
                                                    batch.status() == PollStatus.IDLE
                                                                    && batch.bytes().length == 0
                                                            ? signal.await(
                                                                            generation,
                                                                            stream.pollInterval())
                                                                    .thenReturn(batch)
                                                            : Mono.just(batch));
                        })
                .repeat()
                .takeUntil(batch -> batch.status() == PollStatus.CLOSED)
                .map(DurableSseStream.Batch::bytes)
                .filter(bytes -> bytes.length > 0)
                .take(stream.connectionAge());
    }

    private static final class Signal {
        private final Sinks.Many<Long> changes = Sinks.many().replay().latest();
        private volatile long generation;

        synchronized void wakeup() {
            changes.tryEmitNext(++generation);
        }

        Mono<Void> await(long observed, Duration interval) {
            return Mono.firstWithSignal(
                            changes.asFlux().filter(value -> value > observed).next(),
                            Mono.delay(interval))
                    .then();
        }
    }

    private static Mono<ServerResponse> result(Object value) {
        return json(DurableHttpResponse.result(value));
    }

    private static Mono<ServerResponse> error(Throwable failure) {
        return json(DurableHttpResponse.error(failure));
    }

    private static Mono<ServerResponse> json(DurableHttpResponse reply) {
        return ServerResponse.status(reply.status())
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .bodyValue(reply.body());
    }
}
