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
package io.agentscope.core.journal;

import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.ModelRequestObserver;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timestamp;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Records observed provider attempts separately from a logical model call and its replay. */
final class RecordedModelRequests implements ModelRequestObserver {
    private final InvocationRecorder recorder;
    private final String callId;
    private final String purpose;
    private final Function<Map<String, Object>, Mono<Void>> firstCommit;
    private final AtomicInteger attempts = new AtomicInteger();
    private volatile ChatUsage latestUsage;
    private Attempt active;
    private boolean stopped;

    RecordedModelRequests(
            InvocationRecorder recorder,
            String callId,
            String purpose,
            Function<Map<String, Object>, Mono<Void>> firstCommit) {
        this.recorder = recorder;
        this.callId = callId;
        this.purpose = purpose;
        this.firstCommit = firstCommit;
    }

    int count() {
        return attempts.get();
    }

    ChatUsage latestUsage() {
        return latestUsage;
    }

    public boolean retryAllowed(Throwable failure) {
        return !JournalException.causedBy(failure);
    }

    synchronized Mono<Void> cancel() {
        stopped = true;
        var attempt = active;
        return attempt == null
                ? Mono.empty()
                : attempt.start.then(Mono.defer(() -> attempt.end("cancelled", null)));
    }

    private synchronized Attempt createAttempt(String model, String provider) {
        if (stopped) return null;
        latestUsage = null;
        active = new Attempt(model, provider, attempts.incrementAndGet());
        return active;
    }

    public Flux<ChatResponse> observe(Flux<ChatResponse> request, String model, String provider) {
        return Flux.defer(
                () -> {
                    var attempt = createAttempt(model, provider);
                    if (attempt == null) return Flux.empty();
                    return Flux.usingWhen(
                            attempt.start.thenReturn(attempt),
                            value -> {
                                value.startedNanos = System.nanoTime();
                                ModelDispatchEvent.dispatched(
                                        recorder.turnId(), value.id, value.startedAt);
                                return request.doOnNext(value::accept)
                                        .contextWrite(
                                                context ->
                                                        context.delete(ModelRequestObserver.class));
                            },
                            value -> value.end("completed", null),
                            (value, error) ->
                                    JournalException.causedBy(error)
                                            ? Mono.empty()
                                            : value.end("failed", error),
                            value -> value.end("cancelled", null));
                });
    }

    @Name("io.agentscope.RecordedModelDispatch")
    @Enabled(false)
    @StackTrace(false)
    private static final class ModelDispatchEvent extends Event {
        private static final EventType TYPE = EventType.getEventType(ModelDispatchEvent.class);
        String turnId;
        String requestId;

        @Timestamp(Timestamp.MILLISECONDS_SINCE_EPOCH)
        long preparedAt;

        static void dispatched(String turnId, String requestId, long preparedAt) {
            if (!TYPE.isEnabled() || turnId == null) return;
            var event = new ModelDispatchEvent();
            event.turnId = turnId;
            event.requestId = requestId;
            event.preparedAt = preparedAt;
            event.commit();
        }
    }

    private final class Attempt {
        private final String id = UUID.randomUUID().toString();
        private final String model;
        private final String provider;
        private final String stepId = recorder.stepId();
        private final int iteration = recorder.executionPosition().reasoningIteration();
        private final int number;
        private final long startedAt = System.currentTimeMillis();
        private final Mono<Void> start;
        private Mono<Void> ending;
        private long startedNanos;
        private ChatUsage usage;
        private String finishReason;

        Attempt(String model, String provider, int number) {
            this.model = model;
            this.provider = provider;
            this.number = number;
            start =
                    (number == 1
                                    ? firstCommit.apply(payload())
                                    : recorder.record("model/request_started", payload()))
                            .cache();
        }

        synchronized void accept(ChatResponse response) {
            if (response.getUsage() != null) {
                usage = response.getUsage();
                latestUsage = usage;
                var data = payload();
                data.put("usage", usage);
                recorder.append("model/request_usage", data);
            }
            if (response.getFinishReason() != null) finishReason = response.getFinishReason();
        }

        Map<String, Object> payload() {
            var data = new LinkedHashMap<String, Object>();
            data.put("requestId", id);
            data.put("modelCallId", callId);
            data.put("model", model);
            data.put("provider", provider);
            data.put("purpose", purpose);
            data.put("stepId", stepId);
            data.put("iteration", iteration);
            data.put("attempt", number);
            data.put("startedAt", startedAt);
            return data;
        }

        synchronized Mono<Void> end(String status, Throwable error) {
            if (ending != null) return ending;
            var data = payload();
            data.put("status", status);
            data.put("endedAt", Math.max(startedAt, System.currentTimeMillis()));
            data.put(
                    "durationMillis",
                    startedNanos == 0
                            ? 0L
                            : Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L));
            data.put("usage", usage);
            data.put("usageComplete", "completed".equals(status) && usage != null);
            data.put("finishReason", finishReason);
            data.put("errorType", error == null ? null : error.getClass().getName());
            if ("completed".equals(status)) {
                // Let the model outcome flush the successful attempt without a separate barrier.
                recorder.append("model/request_ended", data);
                ending = Mono.empty();
            } else ending = recorder.record("model/request_ended", data).cache();
            return ending;
        }
    }
}
