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
import io.agentscope.core.message.Msg;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelRequestObserver;
import io.agentscope.core.model.ModelSchedulers;
import io.agentscope.core.model.ToolSchema;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import org.reactivestreams.Subscription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;
import reactor.core.publisher.Sinks;
import reactor.util.context.Context;

/** Records the final adapter boundary, including auxiliary/fallback calls and cancellation. */
public final class RecordedModels {
    private static final Logger LOGGER = LoggerFactory.getLogger(RecordedModels.class);

    private RecordedModels() {}

    // usingWhen cancels the provider before invoking its journal cleanup. A broken provider
    // that throws from cancel() must not strand the invocation waiting for that cleanup.
    private static Flux<ChatResponse> guardCancellation(Flux<ChatResponse> responses) {
        return responses.transform(
                Operators.<ChatResponse, ChatResponse>lift(
                        (ignored, subscriber) -> new BackgroundSubscriber(subscriber)));
    }

    private static final class BackgroundSubscriber
            implements CoreSubscriber<ChatResponse>, Subscription {
        private final CoreSubscriber<? super ChatResponse> downstream;
        private Subscription upstream;

        BackgroundSubscriber(CoreSubscriber<? super ChatResponse> downstream) {
            this.downstream = downstream;
        }

        public Context currentContext() {
            return downstream.currentContext();
        }

        public void onSubscribe(Subscription subscription) {
            if (Operators.validate(upstream, subscription)) {
                upstream = subscription;
                downstream.onSubscribe(this);
            }
        }

        public void request(long n) {
            upstream.request(n);
        }

        public void cancel() {
            try {
                upstream.cancel();
            } catch (RuntimeException failure) {
                LOGGER.warn("Failed to cancel background provider", failure);
            }
        }

        public void onNext(ChatResponse response) {
            downstream.onNext(response);
        }

        public void onComplete() {
            downstream.onComplete();
        }

        public void onError(Throwable failure) {
            downstream.onError(failure);
        }
    }

    public interface ManagedModel extends Model {}

    public static Model wrap(Model model, RuntimeContext context, String purpose) {
        return wrap(model, context, purpose, false);
    }

    /**
     * Records background requests and usage without snapshotting live agent state.
     * For calls recorded here, finishing the invocation cancels the provider and completes the stream.
     * Callers that retry empty streams should register their entire task with
     * {@link InvocationRecorder#cancelOnFinish} so that retries stop with the invocation.
     */
    public static Model wrapBackground(Model model, RuntimeContext context, String purpose) {
        return wrap(model, context, purpose, true);
    }

    private static Model wrap(
            Model model, RuntimeContext context, String purpose, boolean background) {
        if (model instanceof ManagedModel || InvocationRecorder.from(context) == null) return model;
        return new Recorded(model, context, purpose, background);
    }

    private record Recorded(
            Model delegate, RuntimeContext context, String purpose, boolean background)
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
                        var recorder = InvocationRecorder.from(context);
                        // A reused context may no longer have a journal at subscription time.
                        if (recorder == null) return delegate.stream(messages, tools, options);
                        var host = context.get(ModelInvocation.class);
                        Function<String, Flux<ChatResponse>> next =
                                id ->
                                        Flux.defer(
                                                () ->
                                                        invoke(
                                                                recorder, id, messages, tools,
                                                                options));
                        var responses =
                                host == null
                                        ? next.apply(UUID.randomUUID().toString())
                                        : host.stream(
                                                delegate.getModelName(),
                                                purpose,
                                                messages,
                                                tools,
                                                options,
                                                next);
                        return background
                                ? responses.takeUntilOther(recorder.onFinish())
                                : responses;
                    });
        }

        private Flux<ChatResponse> invoke(
                InvocationRecorder recorder,
                String callId,
                List<Msg> messages,
                List<ToolSchema> tools,
                GenerateOptions options) {
            var state = background ? null : context.getAgentState();
            var host = context.get(ModelInvocation.class);
            var input = new ModelCallInput(messages, tools, options, delegate);
            var route =
                    host == null
                            ? new ModelInvocation.Direct()
                            : Objects.requireNonNull(
                                    host.route(new ModelInvocation.Call(callId, purpose, input)),
                                    "model invocation route");
            var pending = recorder.pendingModelCallId();
            if (route instanceof ModelInvocation.Suspend suspended) {
                if (!"REASONING".equals(purpose) || context.getTurnId() == null)
                    return Flux.error(
                            new JournalException(
                                    "A model handoff requires reasoning and a Turn ID"));
                var admission = callId.equals(pending) ? Mono.<Void>empty() : before(callId);
                return admission
                        .then(recorder.prepareModelHandoff(input, callId, purpose, state))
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
                                    "Model result must resume the pending call " + pending));
                admission = Mono.empty();
                responses = resumed.responses();
            } else {
                if (pending != null && "REASONING".equals(purpose))
                    return Flux.error(
                            new JournalException(
                                    "Cannot call the model while waiting for " + pending));
                admission = before(callId);
                responses =
                        Flux.defer(
                                () -> {
                                    var providerOptions =
                                            host == null
                                                    ? options
                                                    : host.providerOptions(callId, options);
                                    return delegate.stream(messages, tools, providerOptions);
                                });
            }
            boolean observesAttempts = !handoff && delegate.observesProviderAttempts();
            var requests =
                    new RecordedModelRequests(
                            recorder,
                            callId,
                            purpose,
                            attempt ->
                                    recorder.prepareModelAttempt(
                                            input, callId, purpose, state, attempt));
            var call = new Call(recorder, callId, requests, observesAttempts);
            Mono<Void> preparation;
            if (handoff) preparation = recorder.collectModelReply(input, callId, purpose, state);
            else if (observesAttempts) preparation = Mono.empty();
            else preparation = recorder.prepareModel(input, callId, purpose, state);

            // Acquire the background cleanup scope before the first commit so cancellation
            // can join that commit even if it wins the race with provider dispatch.
            var start = background && !observesAttempts ? preparation.cache() : Mono.<Void>empty();
            if (!background) admission = admission.then(preparation);
            return Flux.usingWhen(
                    admission.thenReturn(call),
                    scope -> scope.observe(responses, start, handoff),
                    scope -> scope.end("completed", null, Mono.empty()),
                    Call::failed,
                    scope -> scope.cancel(start));
        }

        /** One subscription owns its observed chunks and exactly one terminal journal outcome. */
        private final class Call {
            private final InvocationRecorder recorder;
            private final String id;
            private final RecordedModelRequests requests;
            private final boolean observesAttempts;
            private Sinks.Empty<Void> outcome;
            private volatile ChatResponse last;
            private volatile ChatUsage usage;

            Call(
                    InvocationRecorder recorder,
                    String id,
                    RecordedModelRequests requests,
                    boolean observesAttempts) {
                this.recorder = recorder;
                this.id = id;
                this.requests = requests;
                this.observesAttempts = observesAttempts;
            }

            Flux<ChatResponse> observe(
                    Flux<ChatResponse> responses, Mono<Void> start, boolean handoff) {
                if (background) {
                    var completion = Sinks.<Void>empty();
                    if (!recorder.trackAuxiliaryOutcome(completion.asMono())) {
                        return Flux.error(new JournalException("Invocation ending"));
                    }
                    outcome = completion;
                    // Subscribe to the cleanup scope before potentially blocking adapter setup.
                    responses = start.thenMany(guardCancellation(responses));
                }
                return responses
                        .doOnNext(chunk -> observeChunk(chunk, handoff))
                        .contextWrite(
                                ctx ->
                                        observesAttempts
                                                ? ctx.put(ModelRequestObserver.class, requests)
                                                : ctx.delete(ModelRequestObserver.class));
            }

            private void observeChunk(ChatResponse chunk, boolean handoff) {
                if (observesAttempts && requests.count() == 0) {
                    throw new JournalException(
                            "Model emitted without observing its provider attempt");
                }
                last = chunk;
                if (chunk.getUsage() != null) usage = chunk.getUsage();
                recorder.observation(
                        "model/chunk",
                        handoff
                                ? Map.of(
                                        "modelCallId",
                                        id,
                                        "purpose",
                                        purpose,
                                        "chunk",
                                        chunk,
                                        "modelHandoff",
                                        true)
                                : Map.of("modelCallId", id, "purpose", purpose, "chunk", chunk));
            }

            Mono<Void> failed(Throwable error) {
                if (JournalException.causedBy(error)
                        || error instanceof AgentExecutionHost.Paused
                        || (observesAttempts && requests.count() == 0)) {
                    return journaled(Mono.empty());
                }
                return end("failed", error, Mono.empty());
            }

            Mono<Void> cancel(Mono<Void> start) {
                // usingWhen may cancel even when registration was rejected during finalization.
                if (background && outcome == null) return Mono.empty();
                var cancelled = requests.cancel();
                if (observesAttempts && requests.count() == 0) return journaled(cancelled);
                return end("cancelled", null, start.then(cancelled));
            }

            private Mono<Void> journaled(Mono<Void> journal) {
                return outcome == null
                        ? journal
                        : journal.doFinally(signal -> outcome.tryEmitEmpty());
            }

            private Mono<Void> end(String status, Throwable error, Mono<Void> prior) {
                var response = last;
                int count = requests.count();
                var total = count == 0 ? usage : requests.latestUsage();
                var journal =
                        prior.then(
                                Mono.defer(() -> recordEnd(status, error, count, total, response)));
                return journaled(journal).then(Mono.defer(() -> after(id, status, total)));
            }

            private Mono<Void> recordEnd(
                    String status,
                    Throwable error,
                    int count,
                    ChatUsage total,
                    ChatResponse response) {
                var payload = new LinkedHashMap<String, Object>();
                payload.put("modelCallId", id);
                payload.put("status", status);
                payload.put("model", delegate.getModelName());
                payload.put("purpose", purpose);
                payload.put("requestObservation", count == 0 ? "model_call" : "provider_attempts");
                payload.put("observedRequests", count);
                payload.put("usage", total);
                if (response != null) {
                    payload.put("finishReason", response.getFinishReason());
                    if (response.getId() != null) payload.put("responseId", response.getId());
                }
                if (error != null) payload.put("errorType", error.getClass().getName());
                return recorder.record("model/end", payload);
            }
        }

        private Mono<Void> after(String id, String status, ChatUsage usage) {
            var policy = context.get(ModelCallPolicy.CONTEXT_KEY);
            if (!(policy instanceof ModelCallPolicy configured) || !configured.hasAfterCall())
                return Mono.empty();
            return Mono.<Void>fromRunnable(
                            () ->
                                    configured.afterCall(
                                            id, delegate.getModelName(), status, usage, context))
                    .subscribeOn(ModelSchedulers.requests());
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
}
