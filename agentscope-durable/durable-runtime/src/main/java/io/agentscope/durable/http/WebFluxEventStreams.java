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

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.Snapshot;
import io.agentscope.durable.SessionEventStream;
import io.agentscope.durable.SessionEventStream.PollStatus;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

final class WebFluxEventStreams {
    private static final Duration HEARTBEAT = Duration.ofSeconds(5);

    static Flux<ServerSentEvent<String>> session(
            SessionEventStream stream, Duration age, Duration interval, DurableWebFlux web) {
        var signal = new Signal();
        var frames = new SessionFrames();
        var poller = stream.poller(frames, signal::wakeup);
        return read(() -> frames.batch(poller.poll()), signal, interval, web).take(age);
    }

    static Flux<ServerSentEvent<String>> hands(
            SseHandsEndpoint.CommandStream stream, Duration interval, DurableWebFlux web) {
        var signal = new Signal();
        var heartbeat = new Heartbeat(SseHandsEndpoint.HEARTBEAT);
        return Flux.using(
                        () -> stream.onChange(signal::wakeup),
                        remove ->
                                read(
                                        () -> {
                                            if (stream.closed())
                                                return new Batch(PollStatus.CLOSED, List.of());
                                            var delivery = stream.poll();
                                            if (delivery != null)
                                                return new Batch(
                                                        PollStatus.MORE,
                                                        List.of(
                                                                ServerSentEvent.builder(
                                                                                DurableJson.value(
                                                                                                delivery)
                                                                                        .toString())
                                                                        .build()));
                                            return new Batch(PollStatus.IDLE, heartbeat.frames());
                                        },
                                        signal,
                                        interval,
                                        web),
                        Runnable::run)
                .take(SseHandsEndpoint.CONNECTION_AGE);
    }

    private static Flux<ServerSentEvent<String>> read(
            Callable<Batch> poll, Signal signal, Duration interval, DurableWebFlux web) {
        return Mono.defer(
                        () -> {
                            long generation = signal.generation();
                            return web.io(poll)
                                    .flatMap(
                                            batch ->
                                                    batch.status() == PollStatus.IDLE
                                                                    && batch.frames().isEmpty()
                                                            ? signal.await(generation, interval)
                                                                    .thenReturn(batch)
                                                            : Mono.just(batch));
                        })
                .repeat()
                .takeUntil(batch -> batch.status() == PollStatus.CLOSED)
                .concatMap(batch -> Flux.fromIterable(batch.frames()), 0);
    }

    private record Batch(PollStatus status, List<ServerSentEvent<String>> frames) {}

    private static final class Signal {
        private final Sinks.Many<Long> changes = Sinks.many().replay().latest();
        private volatile long generation;

        long generation() {
            return generation;
        }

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

    private static final class Heartbeat {
        private final Duration interval;
        private long last;

        Heartbeat(Duration interval) {
            this.interval = interval;
            last = System.nanoTime() - interval.toNanos();
        }

        List<ServerSentEvent<String>> frames() {
            long now = System.nanoTime();
            if (now - last < interval.toNanos()) return List.of();
            last = now;
            return List.of(ServerSentEvent.<String>builder().comment("heartbeat").build());
        }
    }

    private static final class SessionFrames implements SessionEventStream.Sink {
        private final Heartbeat heartbeat = new Heartbeat(HEARTBEAT);
        private List<ServerSentEvent<String>> frames = new ArrayList<>();
        private String acknowledged;

        @Override
        public void accept(PublicEvent event) {
            acknowledged = event.cursor();
            frames.add(
                    ServerSentEvent.builder(DurableJson.value(event).toString())
                            .id(acknowledged)
                            .event("durable")
                            .build());
        }

        @Override
        public void live(LiveEvent event) {
            frames.add(
                    ServerSentEvent.builder(DurableJson.value(event).toString())
                            .event("live")
                            .build());
        }

        @Override
        public void cursor(String cursor) {
            if (Objects.equals(acknowledged, cursor)) return;
            acknowledged = cursor;
            frames.add(ServerSentEvent.builder("{}").id(cursor).event("cursor").build());
        }

        @Override
        public void reset(Snapshot snapshot) {
            frames.add(
                    ServerSentEvent.builder("{\"code\":\"CURSOR_EXPIRED\"}")
                            .event("resync")
                            .build());
        }

        Batch batch(PollStatus status) {
            if (frames.isEmpty()) {
                return new Batch(
                        status, status == PollStatus.IDLE ? heartbeat.frames() : List.of());
            }
            var batch = new Batch(status, frames);
            frames = new ArrayList<>();
            return batch;
        }
    }

    private WebFluxEventStreams() {}
}
