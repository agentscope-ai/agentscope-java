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
package io.agentscope.extensions.model.dashscope;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.model.transport.WebSocketTransport;
import io.agentscope.core.model.transport.websocket.WebSocketConnection;
import io.agentscope.core.model.transport.websocket.WebSocketRequest;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/** One active connection per adapter. The caller owns the shared transport. */
final class SpeechSession<R> {
    interface Protocol<R> {
        Object start();

        Object finish();

        boolean ready(JsonNode event);

        boolean last(JsonNode event);

        R decode(JsonNode event);
    }

    private final WebSocketTransport transport;
    private final WebSocketRequest request;
    private final AtomicReference<Exchange> current = new AtomicReference<>();

    SpeechSession(WebSocketTransport transport, String url, String key) {
        this.transport = transport;
        request = WebSocketRequest.builder(url).header("Authorization", "Bearer " + key).build();
    }

    private final class Exchange {
        final Protocol<R> protocol;
        final Sinks.Empty<Void> stopped = Sinks.empty();
        final AtomicBoolean finishing = new AtomicBoolean();
        final Sinks.Empty<Void> ready = Sinks.empty();
        final Sinks.Many<R> results =
                Sinks.many().unicast().onBackpressureBuffer(new ArrayBlockingQueue<>(256));
        volatile WebSocketConnection<String> socket;
        volatile Disposable reader;
        final Mono<Void> release =
                Mono.defer(
                                () -> {
                                    stopped.tryEmitEmpty();
                                    if (reader != null) reader.dispose();
                                    ready.tryEmitError(
                                            new IllegalStateException("Speech session closed"));
                                    results.tryEmitComplete();
                                    return socket == null ? Mono.<Void>empty() : socket.close();
                                })
                        .doOnTerminate(() -> current.compareAndSet(this, null))
                        .cache();

        Exchange(Protocol<R> protocol) {
            this.protocol = protocol;
        }

        Mono<Void> send(Object frame) {
            return frame instanceof byte[] bytes
                    ? socket.sendBinary(bytes)
                    : socket.send(JsonUtils.getJsonCodec().toJson(frame));
        }

        Mono<Void> open(WebSocketConnection<String> connection) {
            if (current.get() != this)
                return connection
                        .close()
                        .then(
                                Mono.error(
                                        new IllegalStateException(
                                                "Session closed during connect")));
            socket = connection;
            reader =
                    connection
                            .receive()
                            .map(raw -> JsonUtils.getJsonCodec().fromJson(raw, JsonNode.class))
                            .takeUntil(protocol::last)
                            .doOnNext(
                                    event -> {
                                        if (event.hasNonNull("error")
                                                || "error".equals(event.path("type").asText())
                                                || "task-failed"
                                                        .equals(event.at("/header/event").asText()))
                                            throw new IllegalStateException(
                                                    "DashScope speech request failed");
                                        if (protocol.ready(event)) ready.tryEmitEmpty();
                                        R result = protocol.decode(event);
                                        if (result != null
                                                && results.tryEmitNext(result).isFailure())
                                            throw new IllegalStateException(
                                                    "Speech consumer fell behind");
                                        if (protocol.last(event)) results.tryEmitComplete();
                                    })
                            .subscribe(
                                    ignored -> {},
                                    this::fail,
                                    () -> {
                                        if (results.tryEmitError(
                                                        new IllegalStateException(
                                                                "Incomplete speech stream"))
                                                .isSuccess())
                                            fail(
                                                    new IllegalStateException(
                                                            "Session ended before startup"));
                                    });
            return send(protocol.start()).then(ready.asMono());
        }

        void fail(Throwable error) {
            results.tryEmitError(error);
            ready.tryEmitError(error);
            release.subscribe(null, ignored -> {});
        }
    }

    Mono<Void> connect(Protocol<R> protocol) {
        return Mono.defer(
                () -> {
                    Exchange e = new Exchange(protocol);
                    if (!current.compareAndSet(null, e))
                        return Mono.error(new IllegalStateException("Speech session already open"));
                    return Mono.defer(() -> transport.connect(request, String.class))
                            .flatMap(e::open)
                            .timeout(Duration.ofSeconds(20))
                            .doOnCancel(() -> e.release.subscribe(null, ignored -> {}))
                            .onErrorResume(error -> e.release.then(Mono.error(error)));
                });
    }

    private Exchange active() {
        Exchange e = current.get();
        if (e == null || e.socket == null)
            throw new IllegalStateException("Connect the speech session first");
        return e;
    }

    Mono<Void> push(Object frame) {
        return Mono.defer(
                () -> {
                    Exchange e = active();
                    return Mono.defer(() -> e.send(frame))
                            .doOnCancel(() -> e.release.subscribe(null, ignored -> {}))
                            .onErrorResume(error -> e.release.then(Mono.error(error)));
                });
    }

    Flux<R> finish(Flux<?> input) {
        return Flux.usingWhen(
                Mono.fromSupplier(
                        () -> {
                            Exchange e = active();
                            if (!e.finishing.compareAndSet(false, true))
                                throw new IllegalStateException(
                                        "Speech session already has a consumer");
                            return e;
                        }),
                e -> {
                    Mono<Void> upload =
                            input.concatMap(e::send)
                                    .then(Mono.defer(() -> e.send(e.protocol.finish())));
                    return Flux.merge(
                                    e.results.asFlux(),
                                    upload.thenMany(Flux.<R>empty())
                                            .takeUntilOther(e.stopped.asMono()))
                            .timeout(Duration.ofSeconds(60));
                },
                e -> e.release);
    }

    Mono<Void> close() {
        return Mono.defer(
                () -> {
                    Exchange e = current.get();
                    return e == null ? Mono.empty() : e.release;
                });
    }
}
