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

import io.agentscope.core.agent.AgentExecutionHost;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelRequestObserver;
import io.agentscope.core.model.ModelSchedulers;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.reactivestreams.Subscription;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Records the final adapter boundary, including auxiliary/fallback calls and cancellation. */
public final class RecordedModels {
    private RecordedModels() {}

    /**
     * In-flight model subscriptions by turn. The stop path calls {@link #cancelTurn(String)} to
     * dispose every tracked subscription of the turn synchronously, so a leaked subscription
     * cannot keep streaming after the gateway acknowledged a stop.
     */
    private static final ConcurrentHashMap<String, Turn> IN_FLIGHT = new ConcurrentHashMap<>();

    private record InFlight(Subscription subscription, Runnable commit) {}

    /** Per-turn registry state; every field is guarded by {@code synchronized (this)}. */
    private static final class Turn {
        java.util.Set<InFlight> subscriptions =
                java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
        boolean cancelled;
        long cancelledAtNanos;
        boolean cleanupScheduled;
    }

    /** How long a cancelled turn id is remembered so late-registering subscriptions are caught. */
    private static final long CANCEL_MEMORY_NANOS = TimeUnit.SECONDS.toNanos(2);

    /** Commit partial output and dispose every tracked model subscription of the turn. */
    public static void cancelTurn(String turnId) {
        if (turnId == null || turnId.isBlank()) return;
        Turn turn = IN_FLIGHT.computeIfAbsent(turnId, key -> new Turn());
        List<InFlight> snapshot;
        boolean scheduleCleanup;
        synchronized (turn) {
            turn.cancelled = true;
            turn.cancelledAtNanos = System.nanoTime();
            snapshot = new ArrayList<>(turn.subscriptions);
            scheduleCleanup = !turn.cleanupScheduled;
            turn.cleanupScheduled = true;
        }
        for (InFlight entry : snapshot) dispose(entry);
        if (scheduleCleanup) scheduleTombstoneCleanup(turnId, turn);
    }

    private static void scheduleTombstoneCleanup(String turnId, Turn turn) {
        try {
            JournalSchedulers.timer()
                    .schedule(
                            () -> {
                                synchronized (turn) {
                                    if (turn.cancelled
                                            && System.nanoTime() - turn.cancelledAtNanos
                                                    >= CANCEL_MEMORY_NANOS)
                                        IN_FLIGHT.remove(turnId, turn);
                                }
                            },
                            CANCEL_MEMORY_NANOS,
                            TimeUnit.NANOSECONDS);
        } catch (RuntimeException ignored) {
            // Shutting down: no further registrations to protect.
        }
    }

    private static void dispose(InFlight entry) {
        try {
            entry.commit().run();
        } catch (RuntimeException ignored) {
            // Best effort: one bad commit must not spare the other subscriptions.
        }
        try {
            entry.subscription().cancel();
        } catch (RuntimeException ignored) {
            // Best effort: one bad subscription must not spare the rest.
        }
    }

    private static void track(Set<String> turnIds, InFlight entry) {
        if (turnIds == null || turnIds.isEmpty() || entry == null) return;
        long now = System.nanoTime();
        for (String turnId : turnIds) {
            Turn turn = IN_FLIGHT.computeIfAbsent(turnId, key -> new Turn());
            boolean disposeNow;
            synchronized (turn) {
                disposeNow = turn.cancelled && now - turn.cancelledAtNanos < CANCEL_MEMORY_NANOS;
                if (!disposeNow) turn.subscriptions.add(entry);
            }
            if (disposeNow) dispose(entry);
        }
    }

    private static void untrack(Set<String> turnIds, InFlight entry) {
        if (turnIds == null || turnIds.isEmpty() || entry == null) return;
        for (String turnId : turnIds) {
            Turn turn = IN_FLIGHT.get(turnId);
            if (turn == null) continue;
            synchronized (turn) {
                turn.subscriptions.remove(entry);
                if (turn.subscriptions.isEmpty()
                        && turn.cancelled
                        && System.nanoTime() - turn.cancelledAtNanos >= CANCEL_MEMORY_NANOS)
                    IN_FLIGHT.remove(turnId, turn);
            }
        }
    }

    public interface ManagedModel extends Model {}

    public static Model wrap(Model model, RuntimeContext context, String purpose) {
        if (model instanceof ManagedModel || InvocationRecorder.from(context) == null) return model;
        return new Recorded(model, context, purpose);
    }

    private record Recorded(Model delegate, RuntimeContext context, String purpose)
            implements ManagedModel {
        public String getModelName() {
            return delegate.getModelName();
        }

        public boolean supportsNativeStructuredOutput() {
            return delegate.supportsNativeStructuredOutput();
        }

        public boolean supportsNativeStructuredOutputWithTools() {
            return delegate.supportsNativeStructuredOutputWithTools();
        }

        public int getContextWindowSize() {
            return delegate.getContextWindowSize();
        }

        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.defer(
                            () -> {
                                var invocation = context.get(ModelInvocation.class);
                                return invocation == null
                                        ? invoke(
                                                UUID.randomUUID().toString(),
                                                messages,
                                                tools,
                                                options)
                                        : invocation.stream(
                                                delegate.getModelName(),
                                                purpose,
                                                messages,
                                                tools,
                                                options,
                                                id -> invoke(id, messages, tools, options));
                            })
                    .transform(source -> trackStream(source, context.getTurnId()));
        }

        private static Flux<ChatResponse> trackStream(Flux<ChatResponse> source, String turnId) {
            if (turnId == null) return source;
            Set<String> ids = Set.of(turnId);
            var ref = new AtomicReference<InFlight>();
            return source.doOnSubscribe(
                            subscription -> {
                                var entry = new InFlight(subscription, () -> {});
                                ref.set(entry);
                                track(ids, entry);
                            })
                    .doFinally(signal -> untrack(ids, ref.getAndSet(null)));
        }

        private Flux<ChatResponse> invoke(
                String callId,
                List<Msg> messages,
                List<ToolSchema> tools,
                GenerateOptions options) {
            return Flux.defer(
                    () -> {
                        var recorder = InvocationRecorder.from(context);
                        var host = context.get(ModelInvocation.class);
                        var input = new ModelCallInput(messages, tools, options, delegate);
                        var route =
                                host == null
                                        ? new ModelInvocation.Direct()
                                        : Objects.requireNonNull(
                                                host.route(
                                                        new ModelInvocation.Call(
                                                                callId, purpose, input)),
                                                "model invocation route");
                        var pending = recorder.pendingModelCallId();
                        if (route instanceof ModelInvocation.Suspend suspended) {
                            if (!"REASONING".equals(purpose) || context.getTurnId() == null)
                                return Flux.error(
                                        new JournalException(
                                                "A model handoff requires reasoning and a Turn"
                                                        + " ID"));
                            var admission =
                                    callId.equals(pending) ? Mono.<Void>empty() : before(callId);
                            return admission
                                    .then(
                                            recorder.prepareModelHandoff(
                                                    input,
                                                    callId,
                                                    purpose,
                                                    context.getAgentState()))
                                    .then(suspended.handoff())
                                    .thenMany(Flux.error(new AgentExecutionHost.Paused()));
                        }
                        Mono<Void> admission;
                        Flux<ChatResponse> responses;
                        boolean handoff = route instanceof ModelInvocation.Resume;
                        if (route instanceof ModelInvocation.Resume resumed) {
                            if (!callId.equals(pending))
                                return Flux.error(
                                        new JournalException(
                                                "Model result must resume the pending call "
                                                        + pending));
                            admission = Mono.empty();
                            responses = resumed.responses();
                        } else {
                            if (pending != null && "REASONING".equals(purpose))
                                return Flux.error(
                                        new JournalException(
                                                "Cannot call the model while waiting for "
                                                        + pending));
                            admission = before(callId);
                            responses =
                                    Flux.defer(
                                            () ->
                                                    delegate.stream(
                                                            messages,
                                                            tools,
                                                            host == null
                                                                    ? options
                                                                    : host.providerOptions(
                                                                            callId, options)));
                        }
                        var last = new AtomicReference<ChatResponse>();
                        var usage = new AtomicReference<ChatUsage>();
                        // StringBuffer: onNext (model thread) appends while cancelTurn (gateway
                        // thread) snapshots; a plain StringBuilder can yield a torn snapshot.
                        var partialText = new StringBuffer();
                        final boolean[] partialCommitted = {false};
                        final Object partialLock = new Object();
                        Runnable partialCommit =
                                () -> {
                                    synchronized (partialLock) {
                                        if (partialCommitted[0]) return;
                                        // Only the conversation's own answer is worth keeping
                                        // when it is stopped mid-stream. An auxiliary call (a
                                        // compaction summary, a memory flush) writes text the
                                        // model never addressed to the user, so a cancelled one
                                        // must not surface as a half-finished assistant turn.
                                        boolean ok =
                                                !"REASONING".equals(purpose)
                                                        || commitPartial(
                                                                recorder,
                                                                callId,
                                                                partialText.toString(),
                                                                context);
                                        partialCommitted[0] = ok;
                                    }
                                };
                        boolean observesAttempts = !handoff && delegate.observesProviderAttempts();
                        var requests =
                                new RecordedModelRequests(
                                        recorder,
                                        callId,
                                        purpose,
                                        attempt ->
                                                recorder.prepareModelAttempt(
                                                        input,
                                                        callId,
                                                        purpose,
                                                        context.getAgentState(),
                                                        attempt));
                        return Flux.usingWhen(
                                admission
                                        .then(
                                                handoff
                                                        ? recorder.collectModelReply(
                                                                input,
                                                                callId,
                                                                purpose,
                                                                context.getAgentState())
                                                        : observesAttempts
                                                                ? Mono.empty()
                                                                : recorder.prepareModel(
                                                                        input,
                                                                        callId,
                                                                        purpose,
                                                                        context.getAgentState()))
                                        .thenReturn(callId),
                                id ->
                                        responses
                                                .doOnNext(
                                                        chunk -> {
                                                            if (observesAttempts
                                                                    && requests.count() == 0)
                                                                throw new JournalException(
                                                                        "Model emitted without"
                                                                            + " observing its"
                                                                            + " provider attempt");
                                                            last.set(chunk);
                                                            for (ContentBlock block :
                                                                    chunk.getContent())
                                                                if (block instanceof TextBlock text)
                                                                    partialText.append(
                                                                            text.getText());
                                                            if (chunk.getUsage() != null)
                                                                usage.set(chunk.getUsage());
                                                            Map<String, Object> payload =
                                                                    Map.of(
                                                                            "modelCallId",
                                                                            id,
                                                                            "purpose",
                                                                            purpose,
                                                                            "chunk",
                                                                            chunk);
                                                            if (handoff) {
                                                                var resumedPayload =
                                                                        new LinkedHashMap<>(
                                                                                payload);
                                                                resumedPayload.put(
                                                                        "modelHandoff", true);
                                                                payload = resumedPayload;
                                                            }
                                                            recorder.observation(
                                                                    "model/chunk", payload);
                                                        })
                                                .contextWrite(
                                                        context ->
                                                                observesAttempts
                                                                        ? context.put(
                                                                                ModelRequestObserver
                                                                                        .class,
                                                                                requests)
                                                                        : context.delete(
                                                                                ModelRequestObserver
                                                                                        .class)),
                                id ->
                                        end(
                                                recorder,
                                                id,
                                                "completed",
                                                last.get(),
                                                requests.count() == 0
                                                        ? usage.get()
                                                        : requests.latestUsage(),
                                                requests.count(),
                                                null),
                                (id, error) ->
                                        JournalException.causedBy(error)
                                                        || error
                                                                instanceof AgentExecutionHost.Paused
                                                        || (observesAttempts
                                                                && requests.count() == 0)
                                                ? Mono.empty()
                                                : end(
                                                        recorder,
                                                        id,
                                                        "failed",
                                                        last.get(),
                                                        requests.count() == 0
                                                                ? usage.get()
                                                                : requests.latestUsage(),
                                                        requests.count(),
                                                        error),
                                id ->
                                        Mono.fromRunnable(partialCommit)
                                                .then(requests.cancel())
                                                .then(
                                                        Mono.defer(
                                                                () ->
                                                                        observesAttempts
                                                                                        && requests
                                                                                                        .count()
                                                                                                == 0
                                                                                ? Mono.empty()
                                                                                : end(
                                                                                        recorder,
                                                                                        id,
                                                                                        "cancelled",
                                                                                        last.get(),
                                                                                        requests
                                                                                                                .count()
                                                                                                        == 0
                                                                                                ? usage
                                                                                                        .get()
                                                                                                : requests
                                                                                                        .latestUsage(),
                                                                                        requests
                                                                                                .count(),
                                                                                        null))));
                    });
        }

        private Mono<Void> end(
                InvocationRecorder recorder,
                String id,
                String status,
                ChatResponse last,
                ChatUsage usage,
                int observedRequests,
                Throwable error) {
            var payload = new LinkedHashMap<String, Object>();
            payload.put("modelCallId", id);
            payload.put("status", status);
            payload.put("model", delegate.getModelName());
            payload.put("purpose", purpose);
            payload.put(
                    "requestObservation",
                    observedRequests == 0 ? "model_call" : "provider_attempts");
            payload.put("observedRequests", observedRequests);
            payload.put("usage", usage);
            if (last != null) {
                payload.put("finishReason", last.getFinishReason());
                if (last.getId() != null) payload.put("responseId", last.getId());
            }
            if (error != null) payload.put("errorType", error.getClass().getName());
            var policy = context.get(ModelCallPolicy.CONTEXT_KEY);
            Mono<Void> after =
                    policy instanceof ModelCallPolicy configured && configured.hasAfterCall()
                            ? Mono.<Void>fromRunnable(
                                            () ->
                                                    configured.afterCall(
                                                            id,
                                                            delegate.getModelName(),
                                                            status,
                                                            usage,
                                                            context))
                                    .subscribeOn(ModelSchedulers.requests())
                            : Mono.empty();
            return recorder.record("model/end", payload).then(after);
        }

        private Mono<Void> before(String callId) {
            var policy = context.get(ModelCallPolicy.CONTEXT_KEY);
            if (!(policy instanceof ModelCallPolicy configured) || !configured.hasBeforeCall())
                return Mono.empty();
            return Mono.<Void>fromRunnable(
                            () -> configured.beforeCall(callId, delegate.getModelName(), context))
                    .subscribeOn(ModelSchedulers.requests());
        }
    }

    /** Persist a stopped model call's accumulated text as one assistant fact. */
    private static boolean commitPartial(
            InvocationRecorder recorder, String id, String text, RuntimeContext context) {
        if (text == null || text.isBlank()) return true;
        try {
            Msg partial =
                    Msg.builder()
                            .id("partial:" + id)
                            .role(MsgRole.ASSISTANT)
                            .content(TextBlock.builder().text(text).build())
                            .build();
            recorder.append(
                    "message/assistant",
                    Map.of("message", partial, "modelCallId", id, "partial", true));
            // The checkpoint state is the recovery source for AgentState. Add the partial there
            // too, otherwise a crash right after cancellation loses it from the native context.
            AgentState state = context.getAgentState();
            if (state != null) {
                if (state.getContext().stream().noneMatch(m -> partial.getId().equals(m.getId()))) {
                    state.contextMutable().add(partial);
                }
                Map<String, Object> checkpoint = new java.util.LinkedHashMap<>();
                checkpoint.put("stateJson", state.toJson());
                checkpoint.put("projectorVersion", 1);
                checkpoint.put("reason", "partial-on-cancel");
                recorder.append("state/checkpoint", checkpoint);
            }
            // message/assistant is not a flush boundary; without this the partial never reaches
            // the projection export.
            recorder.flushNow();
            return true;
        } catch (RuntimeException failed) {
            // Leave the latch clear so the other cancellation path can retry.
            return false;
        }
    }
}
