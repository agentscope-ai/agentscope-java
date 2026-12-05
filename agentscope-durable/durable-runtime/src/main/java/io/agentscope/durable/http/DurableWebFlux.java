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

package io.agentscope.durable.http;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableProtocol.Endpoint;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.EventFilter;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.Executor;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionEventStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/** Durable's WebFlux routes for Brain and API hosts. */
public final class DurableWebFlux {
    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE_TYPE =
            new ParameterizedTypeReference<>() {};
    private static final Set<String> EVENT_QUERY =
            Set.of("namespace", "sessionId", "cursor", "threadId", "turnId", "runId", "deltas");

    @FunctionalInterface
    public interface Authorizer {
        void authorize(
                ServerRequest request, String operation, String namespace, SessionKey session);
    }

    @FunctionalInterface
    public interface InternalAuthorizer {
        /** A null Session identifies a host-level operation such as an initial Hands connection. */
        void authorize(ServerRequest request, String operation, SessionKey session);
    }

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
        this.eventConnectionAge = SseHandsExecutor.positive(eventConnectionAge);
        this.eventPollInterval = SseHandsExecutor.positive(eventPollInterval);
    }

    /** Mount public Runtime operations and events together. */
    public RouterFunction<ServerResponse> publicApi(
            String apiPath,
            String eventsPath,
            DurableRuntime runtime,
            Authorizer authorizer,
            EventDeltaType... defaultDeltas) {
        return operations(apiPath, runtime, authorizer)
                .and(events(eventsPath, runtime, authorizer, defaultDeltas));
    }

    /** Mount versioned public Runtime operations. */
    public RouterFunction<ServerResponse> operations(
            String path, DurableRuntime runtime, Authorizer authorizer) {
        return route().POST(path, request -> invoke(request, runtime, authorizer)).build();
    }

    /** Mount replayable Session SSE, with optional default preview types. */
    public RouterFunction<ServerResponse> events(
            String path,
            DurableRuntime runtime,
            Authorizer authorizer,
            EventDeltaType... defaultDeltas) {
        var deltas = defaultDeltas.clone();
        return route().GET(
                        path,
                        request ->
                                stream(
                                        () -> openSession(request, runtime, authorizer, deltas),
                                        session ->
                                                WebFluxEventStreams.session(
                                                        session,
                                                        eventConnectionAge,
                                                        eventPollInterval,
                                                        this)))
                .build();
    }

    /** Mount the complete SessionBackend protocol on a trusted internal endpoint. */
    public RouterFunction<ServerResponse> backend(
            String path, SessionBackend backend, InternalAuthorizer authorizer) {
        return new SessionBackendHandler(backend, authorizer, this).routes(path);
    }

    /** Mount a remote Executor on a trusted internal endpoint. */
    public RouterFunction<ServerResponse> executor(
            String path, Executor executor, InternalAuthorizer authorizer) {
        return new ExecutorHandler(executor, authorizer, this).routes(path);
    }

    /** Mount a signed reconciliation endpoint on a parent deployment. */
    public RouterFunction<ServerResponse> webhook(
            String path, RemoteSubagentWebhookHandler webhook) {
        return route().POST(path, request -> webhook.receive(request, this)).build();
    }

    /** Mount one private route for a registered Brain executor. */
    public RouterFunction<ServerResponse> hands(
            String path, SseHandsExecutor executor, InternalAuthorizer authorizer) {
        var endpoint = executor.endpoint();
        String base = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        return route().GET(
                        base + "/commands/stream",
                        request ->
                                stream(
                                        () -> {
                                            authorizer.authorize(request, "stream", null);
                                            return endpoint.open();
                                        },
                                        stream ->
                                                WebFluxEventStreams.hands(
                                                        stream, endpoint.pollInterval(), this)))
                .POST(
                        base + "/receipts",
                        request -> handsPost(request, "receipt", authorizer, endpoint::acknowledge))
                .POST(
                        base + "/events",
                        request -> handsPost(request, "event", authorizer, endpoint::receive))
                .build();
    }

    private Mono<ServerResponse> invoke(
            ServerRequest request, DurableRuntime runtime, Authorizer authorizer) {
        return handleJson(
                request,
                Endpoint.USER,
                payload -> {
                    var operation = DurableJson.convert(payload, DurableProtocol.Request.class);
                    PublicHttpRequest.authorize(
                            operation,
                            (name, namespace, session) ->
                                    authorizer.authorize(request, name, namespace, session));
                    return runtime.invoke(operation);
                });
    }

    private static SessionEventStream openSession(
            ServerRequest request,
            DurableRuntime runtime,
            Authorizer authorizer,
            EventDeltaType[] defaults) {
        var query = request.queryParams();
        for (var entry : query.entrySet()) {
            if (!EVENT_QUERY.contains(entry.getKey()) || entry.getValue().size() != 1)
                throw new DurableException(DurableException.Code.INVALID, "Invalid SSE query");
        }
        var session = new SessionKey(query.getFirst("namespace"), query.getFirst("sessionId"));
        authorizer.authorize(request, "events", session.namespace(), session);
        var filter =
                new EventFilter(
                        query.getFirst("threadId"),
                        query.getFirst("turnId"),
                        query.getFirst("runId"));
        String cursor = request.headers().firstHeader("Last-Event-ID");
        if (cursor == null || cursor.isBlank()) cursor = query.getFirst("cursor");
        var options = EventStreamOptions.builder().after(cursor);
        var requestedDeltas = query.getFirst("deltas");
        if (requestedDeltas == null) options.deltas(defaults);
        else
            for (var delta : requestedDeltas.split(",", -1))
                options.deltas(EventDeltaType.valueOf(delta));
        return runtime.getSession(session).streamEvents(filter, options.build());
    }

    private Mono<ServerResponse> handsPost(
            ServerRequest request,
            String operation,
            InternalAuthorizer authorizer,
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

    Mono<ServerResponse> handleJson(
            ServerRequest request, Endpoint endpoint, Function<JsonNode, Object> operation) {
        return body(request)
                .flatMap(
                        payload -> {
                            DurableProtocol.validateRequest(endpoint, payload);
                            return result(operation.apply(payload));
                        })
                .onErrorResume(DurableWebFlux::error);
    }

    private Mono<JsonNode> body(ServerRequest request) {
        return readBody(request, DurableHttp.MAX_REQUEST_BYTES, "Request exceeds size limit")
                .map(bytes -> DurableJson.parse(new String(bytes, StandardCharsets.UTF_8)));
    }

    Mono<byte[]> readBody(ServerRequest request, int limit, String limitMessage) {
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

    <T> Mono<T> io(Callable<T> operation) {
        return Mono.fromCallable(operation).subscribeOn(blockingIo);
    }

    private <T extends AutoCloseable> Mono<ServerResponse> stream(
            Callable<T> open, Function<T, Flux<ServerSentEvent<String>>> events) {
        return ServerResponse.ok()
                .build(
                        (exchange, context) ->
                                Mono.usingWhen(
                                                io(open).doOnDiscard(
                                                                AutoCloseable.class,
                                                                DurableWebFlux::closeDiscarded),
                                                resource ->
                                                        ServerResponse.ok()
                                                                .contentType(
                                                                        MediaType.TEXT_EVENT_STREAM)
                                                                .cacheControl(
                                                                        CacheControl.noCache())
                                                                .header("X-Accel-Buffering", "no")
                                                                .body(
                                                                        events.apply(resource),
                                                                        SSE_TYPE)
                                                                .flatMap(
                                                                        response ->
                                                                                response.writeTo(
                                                                                        exchange,
                                                                                        context)),
                                                resource ->
                                                        io(() -> {
                                                                    resource.close();
                                                                    return true;
                                                                })
                                                                .then())
                                        .onErrorResume(
                                                error ->
                                                        exchange.getResponse().isCommitted()
                                                                ? Mono.error(error)
                                                                : error(error)
                                                                        .flatMap(
                                                                                response ->
                                                                                        response
                                                                                                .writeTo(
                                                                                                        exchange,
                                                                                                        context))));
    }

    static Mono<ServerResponse> result(Object value) {
        return json(
                200, Map.of("version", DurableHttp.VERSION, "result", DurableJson.value(value)));
    }

    private static void closeDiscarded(AutoCloseable resource) {
        try {
            resource.close();
        } catch (Exception error) {
            System.getLogger(DurableWebFlux.class.getName())
                    .log(
                            System.Logger.Level.WARNING,
                            "Could not close cancelled Durable stream",
                            error);
        }
    }

    static Mono<ServerResponse> error(Throwable error) {
        var code =
                error instanceof DurableException durable
                        ? durable.code()
                        : error instanceof IllegalArgumentException
                                        || error instanceof SecurityException
                                ? DurableException.Code.INVALID
                                : DurableException.Code.UNAVAILABLE;
        int status =
                error instanceof SecurityException
                        ? 403
                        : switch (code) {
                            case NOT_FOUND -> 404;
                            case CONFLICT, FENCED -> 409;
                            case CURSOR_EXPIRED -> 410;
                            case UNAVAILABLE -> 503;
                            default -> 400;
                        };
        String message =
                error instanceof DurableException
                        ? error.getMessage()
                        : error instanceof SecurityException
                                ? "Access denied"
                                : code == DurableException.Code.UNAVAILABLE
                                        ? "Durable operation outcome is unconfirmed"
                                        : "Invalid request";
        return json(
                status,
                Map.of("version", DurableHttp.VERSION, "code", code.name(), "message", message));
    }

    private static Mono<ServerResponse> json(int status, Object body) {
        return ServerResponse.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .bodyValue(DurableJson.value(body).toString().getBytes(StandardCharsets.UTF_8));
    }
}
