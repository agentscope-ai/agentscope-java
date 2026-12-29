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
package io.ma.managed.server.agentservice.platform;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.SessionStreamEvent.Committed;
import io.agentscope.durable.SessionStreamEvent.EventDelta;
import io.agentscope.durable.SessionStreamEvent.PreviewStarted;
import io.agentscope.durable.SessionStreamEvent.SnapshotReset;
import io.ma.managed.server.durable.ManagedStageTiming;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Thin transport. All store and provider calls run off Reactor's event loops. */
@RestController
public final class ManagedSessionController {
    private static final int STREAM_BUFFER_CAPACITY = 256;
    private static final Duration STREAM_POLICY_RECHECK = Duration.ofSeconds(15);
    private final ManagedSessions sessions;

    public ManagedSessionController(ManagedSessions sessions) {
        this.sessions = sessions;
    }

    @PostMapping(value = "/v1/sessions/inbox", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> inbox(@RequestBody String json, @RequestHeader HttpHeaders headers) {
        return Mono.fromCallable(
                        () ->
                                DurableJson.value(sessions.inbox(headers, DurableJson.parse(json)))
                                        .toString())
                .subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping(value = "/v1/sessions", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> create(@RequestBody String json, @RequestHeader HttpHeaders headers) {
        return Mono.fromCallable(
                        () ->
                                DurableJson.value(
                                                sessions.create(
                                                        DurableJson.parse(json),
                                                        headers,
                                                        requestId(headers)))
                                        .toString())
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping(value = "/v1/sessions", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> list(
            @RequestHeader HttpHeaders headers,
            @RequestParam(required = false) String after,
            @RequestParam(defaultValue = "100") int limit) {
        return Mono.fromCallable(
                        () -> DurableJson.value(sessions.list(headers, after, limit)).toString())
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping(value = "/v1/sessions/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> get(@PathVariable String id, @RequestHeader HttpHeaders headers) {
        return Mono.fromCallable(
                        () -> DurableJson.value(sessions.authorizedView(id, headers)).toString())
                .subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping(value = "/v1/sessions/{id}/requests", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> request(
            @PathVariable String id, @RequestBody String json, @RequestHeader HttpHeaders headers) {
        String identity = ManagedStageTiming.requestIdentity(headers.getFirst("Idempotency-Key"));
        var queue = ManagedStageTiming.start("service.queue", identity);
        return Mono.fromCallable(
                        () -> {
                            if (queue != null) queue.close();
                            var body = DurableJson.parse(json);
                            return DurableJson.value(
                                            sessions.request(
                                                    id,
                                                    headers,
                                                    body.required("operation").asText(),
                                                    body.path("payload"),
                                                    requestId(headers)))
                                    .toString();
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping(value = "/v1/sessions/{id}/events", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> events(
            @PathVariable String id,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "100") int limit,
            @RequestHeader HttpHeaders headers) {
        return Mono.fromCallable(
                        () -> {
                            var key = sessions.authorize(id, headers, "read");
                            return DurableJson.value(
                                            sessions.request(
                                                    key,
                                                    sessions.actor(key, headers),
                                                    "events",
                                                    DurableJson.value(page(cursor, limit)),
                                                    "read"))
                                    .toString();
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping(
            value = "/v1/sessions/{id}/events/stream",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> stream(
            @PathVariable String id,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) String deltas,
            @RequestHeader HttpHeaders headers) {
        String position = cursor == null ? headers.getFirst("Last-Event-ID") : cursor;
        var options = EventStreamOptions.builder().after(position);
        if (deltas != null && !deltas.isBlank())
            for (String delta : deltas.split(",", -1))
                options.deltas(EventDeltaType.valueOf(delta.trim()));
        return Mono.fromCallable(
                        () -> {
                            var grant = sessions.authorizeStream(id, headers);
                            grant.session().listEvents(position, 1);
                            return grant;
                        })
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(
                        grant -> {
                            var expiry =
                                    Mono.delay(
                                            Duration.ofMillis(
                                                    Math.max(
                                                            0,
                                                            grant.expiresAt()
                                                                    - System.currentTimeMillis())));
                            var revoked =
                                    Flux.interval(
                                                    grant.shared()
                                                            ? Duration.ofSeconds(3)
                                                            : STREAM_POLICY_RECHECK)
                                            .onBackpressureDrop()
                                            .concatMap(
                                                    tick ->
                                                            Mono.fromCallable(
                                                                            () -> {
                                                                                sessions.authorize(
                                                                                        id, headers,
                                                                                        "read");
                                                                                return true;
                                                                            })
                                                                    .subscribeOn(
                                                                            Schedulers
                                                                                    .boundedElastic())
                                                                    .onErrorReturn(false),
                                                    1)
                                            .filter(allowed -> !allowed)
                                            .next();
                            return Flux.<ServerSentEvent<String>>create(
                                            sink -> {
                                                var subscription =
                                                        grant.session()
                                                                .subscribeEvents(
                                                                        options.build(),
                                                                        event -> {
                                                                            if (System
                                                                                            .currentTimeMillis()
                                                                                    >= grant
                                                                                            .expiresAt()) {
                                                                                sink.complete();
                                                                                return;
                                                                            }
                                                                            sink.next(
                                                                                    streamEvent(
                                                                                            event));
                                                                            if (event
                                                                                            instanceof
                                                                                            SnapshotReset
                                                                                    || event
                                                                                                    instanceof
                                                                                                    Committed
                                                                                                            committed
                                                                                            && "session.closed"
                                                                                                    .equals(
                                                                                                            committed
                                                                                                                    .event()
                                                                                                                    .type()))
                                                                                sink.complete();
                                                                        });
                                                sink.onDispose(subscription::close);
                                            },
                                            FluxSink.OverflowStrategy.ERROR)
                                    .onBackpressureBuffer(STREAM_BUFFER_CAPACITY)
                                    .transform(
                                            events ->
                                                    grant.shared()
                                                            ? events.concatMap(
                                                                    event ->
                                                                            Mono.fromCallable(
                                                                                            () -> {
                                                                                                sessions
                                                                                                        .authorize(
                                                                                                                id,
                                                                                                                headers,
                                                                                                                "read");
                                                                                                return event;
                                                                                            })
                                                                                    .subscribeOn(
                                                                                            Schedulers
                                                                                                    .boundedElastic()),
                                                                    1)
                                                            : events)
                                    .takeUntilOther(Mono.firstWithSignal(expiry, revoked));
                        });
    }

    private static ServerSentEvent<String> streamEvent(SessionStreamEvent event) {
        var frame = ServerSentEvent.<String>builder();
        if (event instanceof SnapshotReset reset)
            return frame.event("resync")
                    .data(ManagedSessions.publicSnapshot(reset.snapshot()).toString())
                    .build();
        if (event instanceof Committed committed) {
            var wire = ManagedSessions.publicEvent(committed.event());
            return frame.id(committed.event().cursor())
                    .event(wire.path("type").asText())
                    .data(wire.toString())
                    .build();
        }
        var wire = (ObjectNode) DurableJson.value(event);
        if (event instanceof PreviewStarted started)
            return frame.event("message.started")
                    .data(wire.put("runId", started.turnId()).toString())
                    .build();
        var delta = (EventDelta) event;
        String eventName =
                switch (delta.deltaType()) {
                    case MESSAGE -> "message.delta";
                    case THINKING -> "thinking.delta";
                    case TOOL_ARGUMENTS -> "tool.arguments.delta";
                    case TOOL_OUTPUT -> "tool.output.delta";
                    case TOOL_PROGRESS -> "tool.progress.delta";
                };
        return frame.event(eventName).data(wire.put("runId", delta.turnId()).toString()).build();
    }

    private static Map<String, Object> page(String cursor, int limit) {
        var page = new LinkedHashMap<String, Object>();
        page.put("cursor", cursor);
        page.put("limit", limit);
        return page;
    }

    private static String requestId(HttpHeaders headers) {
        String id = headers.getFirst("Idempotency-Key");
        if (id == null || id.isBlank()) id = UUID.randomUUID().toString();
        if (id.length() > 256) throw new IllegalArgumentException("Idempotency-Key too long");
        return id;
    }
}
