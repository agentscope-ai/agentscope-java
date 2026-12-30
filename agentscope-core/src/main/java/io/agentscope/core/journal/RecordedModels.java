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
import io.agentscope.core.util.ExceptionUtils;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Records the final adapter boundary, including auxiliary/fallback calls and cancellation. */
public final class RecordedModels {
    private RecordedModels() {}

    public interface ManagedModel extends Model {}

    /** Normalize provider-wrapped interrupts before recording, host callbacks, or middleware. */
    public static Flux<ChatResponse> stream(
            Model model, List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        Flux<ChatResponse> responses = Flux.defer(() -> model.stream(messages, tools, options));
        if (model instanceof ManagedModel) return responses;
        return responses.onErrorMap(
                error -> {
                    if (error instanceof InterruptedException
                            || JournalException.causedBy(error)
                            || !ExceptionUtils.containsInterruptedException(error)) return error;
                    return new InterruptedException("Model stream interrupted").initCause(error);
                });
    }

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
                                ? invoke(UUID.randomUUID().toString(), messages, tools, options)
                                : invocation.stream(
                                        delegate.getModelName(),
                                        purpose,
                                        messages,
                                        tools,
                                        options,
                                        id -> invoke(id, messages, tools, options));
                    });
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
                                                    RecordedModels.stream(
                                                            delegate,
                                                            messages,
                                                            tools,
                                                            host == null
                                                                    ? options
                                                                    : host.providerOptions(
                                                                            callId, options)));
                        }
                        var last = new AtomicReference<ChatResponse>();
                        var usage = new AtomicReference<ChatUsage>();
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
                                        requests.cancel()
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
}
