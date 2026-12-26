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
package io.agentscope.harness.agent.context;

import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.RecordedModels;
import io.agentscope.core.message.Msg;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.tracing.OtelTracingMiddleware;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import reactor.core.publisher.Flux;

/** Budget-only auxiliary call boundary: never recursively compacts or injects task state. */
public final class ContextModelCalls {
    private ContextModelCalls() {}

    public static Flux<ChatResponse> auxiliary(Model model, List<Msg> messages) {
        return Flux.deferContextual(
                subscriber ->
                        new HarnessContextBuilder(ContextPolicy.defaults(), null, null)
                                .prepare(
                                        null,
                                        RuntimeContext.empty(),
                                        new ModelCallInput(messages, List.of(), null, model),
                                        UUID.randomUUID().toString(),
                                        ModelRequestPreparer.Purpose.SUMMARY)
                                .flatMapMany(
                                        input -> {
                                            Flux<ChatResponse> stream =
                                                    RecordedModels.wrap(
                                                            input.model(),
                                                            subscriber.getOrDefault(
                                                                    AgentBase.RUNTIME_CONTEXT_KEY,
                                                                    RuntimeContext.empty()),
                                                            "SUMMARY")
                                                            .stream(
                                                                    input.messages(),
                                                                    input.tools(),
                                                                    input.options());
                                            return withObservabilitySpan(
                                                    model, input, stream, subscriber);
                                        }));
    }

    /**
     * Opens a child {@code chat} span for the auxiliary call when a trace is active. These calls
     * never cross the {@code ON_MODEL_CALL} middleware seam — they would otherwise be invisible
     * to tracing entirely (#4269). The parent OTEL context is read from the Reactor Context (set
     * by {@link OtelTracingMiddleware#onModelCall}); without an active trace this is a no-op, so
     * untraced deployments keep their previous behavior.
     */
    private static Flux<ChatResponse> withObservabilitySpan(
            Model model,
            ModelCallInput input,
            Flux<ChatResponse> stream,
            reactor.util.context.ContextView subscriber) {
        Context parent =
                subscriber.getOrDefault(OtelTracingMiddleware.OTEL_REACTOR_CONTEXT_KEY, null);
        if (parent == null) {
            // Fall back to the thread-local scope for pipelines wired with the OTEL Reactor
            // integration instead of the middleware.
            parent = Context.current();
        }
        if (!Span.fromContext(parent).getSpanContext().isValid()) {
            return stream;
        }
        String modelName = model != null ? model.getModelName() : "unknown";
        Tracer tracer = GlobalOpenTelemetry.get().getTracer("io.agentscope.harness");
        Span span =
                tracer.spanBuilder("chat " + modelName)
                        .setParent(parent)
                        .setAttribute("gen_ai.operation.name", "chat")
                        .setAttribute("gen_ai.request.model", modelName)
                        .setAttribute(
                                "gen_ai.request.messages.count", (long) input.messages().size())
                        .setAttribute("agentscope.call.purpose", "SUMMARY")
                        .startSpan();
        AtomicBoolean ended = new AtomicBoolean(false);
        return stream.doOnNext(
                        response -> {
                            var usage = response.getUsage();
                            if (usage != null) {
                                if (usage.getInputTokens() >= 0) {
                                    span.setAttribute(
                                            "gen_ai.usage.input_tokens",
                                            (long) usage.getInputTokens());
                                }
                                if (usage.getOutputTokens() >= 0) {
                                    span.setAttribute(
                                            "gen_ai.usage.output_tokens",
                                            (long) usage.getOutputTokens());
                                }
                            }
                        })
                .doOnComplete(
                        () -> {
                            if (ended.compareAndSet(false, true)) {
                                span.setStatus(StatusCode.OK);
                                span.end();
                            }
                        })
                .doOnError(
                        error -> {
                            if (ended.compareAndSet(false, true)) {
                                span.setStatus(StatusCode.ERROR, error.getMessage());
                                span.recordException(error);
                                span.end();
                            }
                        })
                .doOnCancel(
                        () -> {
                            if (ended.compareAndSet(false, true)) {
                                span.setStatus(StatusCode.ERROR, "cancelled");
                                span.end();
                            }
                        });
    }
}
