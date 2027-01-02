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
package io.agentscope.extensions.model.gemini.interactions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.genai.gaos.models.interactions.ArgumentsDelta;
import com.google.genai.gaos.models.interactions.Content;
import com.google.genai.gaos.models.interactions.ErrorEvent;
import com.google.genai.gaos.models.interactions.FunctionCallStep;
import com.google.genai.gaos.models.interactions.InteractionCompletedEvent;
import com.google.genai.gaos.models.interactions.InteractionCreatedEvent;
import com.google.genai.gaos.models.interactions.InteractionSSEEvent;
import com.google.genai.gaos.models.interactions.InteractionSSEStreamEvent;
import com.google.genai.gaos.models.interactions.InteractionSseEventInteraction;
import com.google.genai.gaos.models.interactions.InteractionSseEventInteractionStatus;
import com.google.genai.gaos.models.interactions.InteractionStatusUpdate;
import com.google.genai.gaos.models.interactions.InteractionStatusUpdateStatus;
import com.google.genai.gaos.models.interactions.ModelOutputStep;
import com.google.genai.gaos.models.interactions.ServiceTier;
import com.google.genai.gaos.models.interactions.Step;
import com.google.genai.gaos.models.interactions.StepDelta;
import com.google.genai.gaos.models.interactions.StepDeltaData;
import com.google.genai.gaos.models.interactions.StepDeltaMetadata;
import com.google.genai.gaos.models.interactions.StepStart;
import com.google.genai.gaos.models.interactions.StepStop;
import com.google.genai.gaos.models.interactions.TextContent;
import com.google.genai.gaos.models.interactions.TextDelta;
import com.google.genai.gaos.models.interactions.ThoughtSignatureDelta;
import com.google.genai.gaos.models.interactions.ThoughtStep;
import com.google.genai.gaos.models.interactions.ThoughtSummaryContent;
import com.google.genai.gaos.models.interactions.ThoughtSummaryDelta;
import com.google.genai.gaos.models.interactions.UnknownInteractionSSEEvent;
import com.google.genai.gaos.models.interactions.Usage;
import com.google.genai.gaos.utils.EventStream;
import com.google.genai.gaos.utils.JSON;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.tool.ToolValidator;
import java.io.EOFException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/**
 * Stateful per-stream SSE assembler converting an SDK {@link
 * EventStream}&lt;{@link InteractionSSEStreamEvent}&gt; into AgentScope {@link ChatResponse}
 * chunks while guaranteeing {@link EventStream#close()} cleanup on completion, error, or cancel.
 */
public final class InteractionsStreamingAssembler {

    private static final Logger log = LoggerFactory.getLogger(InteractionsStreamingAssembler.class);

    private InteractionsStreamingAssembler() {}

    /**
     * Assembles an Interactions SSE stream into incremental {@link ChatResponse} chunks.
     *
     * @param eventStream SDK event stream opened for a single streaming request
     * @param startTime request start timestamp for latency reporting
     * @param modelName model name for error context
     * @return flux of {@link ChatResponse} chunks
     */
    public static Flux<ChatResponse> assemble(
            EventStream<InteractionSSEStreamEvent> eventStream,
            Instant startTime,
            String modelName) {
        if (eventStream == null) {
            return Flux.error(
                    new GeminiInteractionsModelException(
                            "Null EventStream returned by Gemini Interactions API", modelName));
        }

        StreamingState state = new StreamingState();
        return Flux.fromIterable(eventStream)
                .concatMap(event -> handleStreamEvent(event, state, startTime, modelName))
                .concatWith(
                        Flux.defer(
                                () -> {
                                    if (!state.terminalEmitted
                                            && "failed".equalsIgnoreCase(state.status)) {
                                        return Flux.error(
                                                new GeminiInteractionsModelException(
                                                        "Gemini Interactions stream ended with"
                                                                + " status=failed",
                                                        modelName));
                                    }
                                    if (!state.terminalEmitted) {
                                        return Flux.error(
                                                new EOFException(
                                                        "Gemini Interactions stream ended before"
                                                                + " interaction.completed"));
                                    }
                                    return Flux.empty();
                                }))
                .onErrorMap(err -> InteractionsErrorTranslator.translate(err, modelName))
                .doFinally(signal -> closeQuietly(eventStream));
    }

    private static Flux<ChatResponse> handleStreamEvent(
            InteractionSSEStreamEvent wrapper,
            StreamingState state,
            Instant startTime,
            String modelName) {
        if (wrapper == null || wrapper.data().isEmpty()) {
            return Flux.empty();
        }
        InteractionSSEEvent event = wrapper.data().get();

        if (event instanceof InteractionCreatedEvent createdEvent) {
            createdEvent.interaction().ifPresent(state::mergeInteractionMeta);
            return Flux.empty();
        }
        if (event instanceof StepStart stepStart) {
            return handleStepStart(stepStart, state, modelName);
        }
        if (event instanceof StepDelta stepDelta) {
            return handleStepDelta(stepDelta, state);
        }
        if (event instanceof StepStop stepStop) {
            return handleStepStop(stepStop, state, modelName);
        }
        if (event instanceof InteractionStatusUpdate statusUpdate) {
            state.mergeStatusUpdate(statusUpdate);
            return Flux.empty();
        }
        if (event instanceof InteractionCompletedEvent completedEvent) {
            return handleCompleted(completedEvent, state, startTime, modelName);
        }
        if (event instanceof ErrorEvent errorEvent) {
            return Flux.error(InteractionsErrorTranslator.fromErrorEvent(errorEvent, modelName));
        }
        if (event instanceof UnknownInteractionSSEEvent unknownEvent) {
            return handleUnknownEvent(unknownEvent, state, startTime, modelName);
        }

        log.debug("Ignoring unknown InteractionSSEEvent type: {}", event.eventType());
        return Flux.empty();
    }

    private static Flux<ChatResponse> handleUnknownEvent(
            UnknownInteractionSSEEvent unknown,
            StreamingState state,
            Instant startTime,
            String modelName) {
        JsonNode raw = unknown.asJson();
        if (raw == null || !raw.isTextual()) {
            log.debug("Ignoring unknown InteractionSSEEvent type: {}", unknown.eventType());
            return Flux.empty();
        }

        // Utils.asType falls back to UnknownInteractionSSEEvent(TextNode) whenever SDK JSON
        // deserialization fails (e.g. store=false interaction.created omits both id and status).
        try {
            JsonNode parsed = JSON.getMapper().readTree(raw.asText());
            if (parsed.isObject()) {
                String eventType = parsed.path("event_type").asText(null);
                boolean patched = false;
                if ("interaction.created".equals(eventType)
                        || "interaction.completed".equals(eventType)) {
                    JsonNode interactionNode = parsed.get("interaction");
                    if (interactionNode instanceof ObjectNode obj) {
                        if (!obj.has("id") || obj.get("id").isNull()) {
                            obj.put("id", "");
                            patched = true;
                        }
                        if ("interaction.created".equals(eventType)
                                && (!obj.has("status") || obj.get("status").isNull())) {
                            obj.put("status", "in_progress");
                            patched = true;
                        }
                    }
                } else if ("interaction.status_update".equals(eventType)) {
                    if (parsed instanceof ObjectNode obj
                            && (!obj.has("interaction_id") || obj.get("interaction_id").isNull())) {
                        obj.put("interaction_id", "");
                        patched = true;
                    }
                }

                if (patched) {
                    InteractionSSEEvent recovered =
                            JSON.getMapper().treeToValue(parsed, InteractionSSEEvent.class);
                    return handleStreamEvent(
                            new InteractionSSEStreamEvent(recovered), state, startTime, modelName);
                }
            }
            return Flux.error(
                    new GeminiInteractionsModelException(
                            "Gemini Interactions response deserialization failed for SSE event"
                                    + " payload",
                            null,
                            modelName,
                            null,
                            null,
                            false));
        } catch (Exception e) {
            return Flux.error(InteractionsErrorTranslator.translate(e, modelName));
        }
    }

    private static Flux<ChatResponse> handleStepStart(
            StepStart stepStart, StreamingState state, String modelName) {
        Integer index = stepStart.index().orElse(0);
        Step step = stepStart.step().orElse(null);
        if (step == null) {
            return Flux.empty();
        }

        List<ContentBlock> chunks = new ArrayList<>();
        if (step instanceof ThoughtStep thoughtStep) {
            ActiveStep active = ActiveStep.thought();
            for (ThoughtSummaryContent item : thoughtStep.summary().orElse(List.of())) {
                if (item instanceof TextContent textContent) {
                    String txt = textContent.text().orElse("");
                    if (!txt.isEmpty()) {
                        active.summary.append(txt);
                        chunks.add(ThinkingBlock.builder().thinking(txt).build());
                    }
                }
            }
            thoughtStep
                    .signature()
                    .ifPresent(
                            sig -> {
                                if (!sig.isBlank()) {
                                    active.signature.append(sig);
                                }
                            });
            state.activeSteps.put(index, active);
        } else if (step instanceof ModelOutputStep outputStep) {
            state.activeSteps.put(index, ActiveStep.modelOutput());
            for (Content item : outputStep.content().orElse(List.of())) {
                if (item instanceof TextContent textContent) {
                    String txt = textContent.text().orElse("");
                    if (!txt.isEmpty()) {
                        chunks.add(TextBlock.builder().text(txt).build());
                    }
                }
            }
        } else if (step instanceof FunctionCallStep callStep) {
            String callId = callStep.id().orElse(null);
            String name = callStep.name().orElse(null);
            if (!ToolValidator.requireNonBlank(
                    GeminiInteractionsConstants.PROVIDER_ID, name, callId)) {
                return Flux.error(
                        new GeminiInteractionsModelException(
                                "Streaming FunctionCallStep missing required non-blank id or name",
                                modelName));
            }
            Map<String, Object> initialArgs = callStep.arguments().orElse(Map.of());
            state.activeSteps.put(index, ActiveStep.functionCall(callId, name, initialArgs));
        } else {
            log.debug(
                    "Ignoring unsupported streaming StepStart type in Slice 1: {}",
                    step.getClass().getSimpleName());
        }

        return emitContentBlocks(chunks, state);
    }

    private static Flux<ChatResponse> handleStepDelta(StepDelta stepDelta, StreamingState state) {
        stepDelta
                .metadata()
                .flatMap(StepDeltaMetadata::totalUsage)
                .ifPresent(usage -> state.latestUsage = usage);

        Integer index = stepDelta.index().orElse(0);
        StepDeltaData delta = stepDelta.delta().orElse(null);
        if (delta == null) {
            return Flux.empty();
        }

        List<ContentBlock> chunks = new ArrayList<>();
        if (delta instanceof TextDelta textDelta) {
            String txt = textDelta.text().orElse("");
            if (!txt.isEmpty()) {
                chunks.add(TextBlock.builder().text(txt).build());
            }
        } else if (delta instanceof ThoughtSummaryDelta summaryDelta) {
            if (summaryDelta.content().orElse(null) instanceof TextContent textContent) {
                String txt = textContent.text().orElse("");
                if (!txt.isEmpty()) {
                    ActiveStep active =
                            state.activeSteps.computeIfAbsent(index, k -> ActiveStep.thought());
                    active.summary.append(txt);
                    chunks.add(ThinkingBlock.builder().thinking(txt).build());
                }
            }
        } else if (delta instanceof ThoughtSignatureDelta signatureDelta) {
            String sig = signatureDelta.signature().orElse("");
            if (!sig.isEmpty()) {
                ActiveStep active =
                        state.activeSteps.computeIfAbsent(index, k -> ActiveStep.thought());
                active.signature.append(sig);
            }
        } else if (delta instanceof ArgumentsDelta argumentsDelta) {
            ActiveStep active = state.activeSteps.get(index);
            if (active != null && active.kind == StepKind.FUNCTION_CALL) {
                active.hasArgumentsDelta = true;
                String argChunk = argumentsDelta.arguments().orElse("");
                chunks.add(
                        ToolUseBlock.builder()
                                .id(active.callId)
                                .name(active.callName)
                                .input(Map.of())
                                .content(argChunk)
                                .build());
            }
        } else {
            log.debug("Ignoring unknown/server StepDelta type in Slice 1: {}", delta.type());
        }

        return emitContentBlocks(chunks, state);
    }

    private static Flux<ChatResponse> handleStepStop(
            StepStop stepStop, StreamingState state, String modelName) {
        if (stepStop.usage().isPresent()) {
            state.latestUsage = stepStop.usage().get();
        } else if (state.latestUsage == null && stepStop.stepUsage().isPresent()) {
            state.latestUsage = stepStop.stepUsage().get();
        }

        Integer index = stepStop.index().orElse(0);
        ActiveStep active = state.activeSteps.remove(index);
        if (active == null) {
            return Flux.empty();
        }

        List<ContentBlock> chunks = new ArrayList<>();
        if (active.kind == StepKind.FUNCTION_CALL && !active.hasArgumentsDelta) {
            Map<String, Object> args =
                    active.initialArguments != null ? active.initialArguments : Map.of();
            String jsonArgs = InteractionsResponseParser.serializeArguments(args, modelName);
            chunks.add(
                    ToolUseBlock.builder()
                            .id(active.callId)
                            .name(active.callName)
                            .input(args)
                            .content(jsonArgs)
                            .build());
        } else if (active.kind == StepKind.THOUGHT) {
            String signature = active.signature.toString();
            if (!signature.isBlank()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put(GeminiInteractionsConstants.THOUGHT_SIGNATURE_KEY, signature);
                if (active.summary.length() > 0) {
                    entry.put(
                            GeminiInteractionsConstants.THOUGHT_SUMMARY_KEY,
                            active.summary.toString());
                }
                chunks.add(
                        ThinkingBlock.builder()
                                .thinking("")
                                .metadata(
                                        Map.of(
                                                GeminiInteractionsConstants.METADATA_THOUGHTS,
                                                List.of(Collections.unmodifiableMap(entry))))
                                .build());
            }
        }

        return emitContentBlocks(chunks, state);
    }

    private static Flux<ChatResponse> handleCompleted(
            InteractionCompletedEvent completedEvent,
            StreamingState state,
            Instant startTime,
            String modelName) {
        InteractionSseEventInteraction interaction = completedEvent.interaction().orElse(null);
        if (interaction != null) {
            state.mergeInteractionMeta(interaction);
            if (interaction.usage().isPresent()) {
                state.latestUsage = interaction.usage().get();
            }
        }

        if ("failed".equalsIgnoreCase(state.status)) {
            return Flux.error(
                    new GeminiInteractionsModelException(
                            "Gemini Interactions stream completed with status=failed", modelName));
        }

        state.terminalEmitted = true;

        if (!state.anyStepContentEmitted
                && interaction != null
                && interaction.steps().isPresent()
                && !interaction.steps().get().isEmpty()) {
            return Flux.just(
                    InteractionsResponseParser.parseFromSseInteraction(
                            interaction, startTime, modelName));
        }

        String normalizedId =
                (state.interactionId != null && !state.interactionId.isBlank())
                        ? state.interactionId
                        : null;
        Map<String, Object> metadata =
                InteractionsResponseParser.buildMetadata(
                        normalizedId,
                        state.status,
                        state.created,
                        state.updated,
                        state.serviceTier,
                        state.continuationToken);

        return Flux.just(
                ChatResponse.builder()
                        .id(normalizedId)
                        .content(List.of())
                        .usage(InteractionsResponseParser.toChatUsage(state.latestUsage, startTime))
                        .metadata(metadata)
                        .finishReason(InteractionsResponseParser.mapFinishReason(state.status))
                        .build());
    }

    private static Flux<ChatResponse> emitContentBlocks(
            List<ContentBlock> blocks, StreamingState state) {
        if (blocks.isEmpty()) {
            return Flux.empty();
        }
        state.anyStepContentEmitted = true;
        String id =
                (state.interactionId != null && !state.interactionId.isBlank())
                        ? state.interactionId
                        : null;
        return Flux.just(ChatResponse.builder().id(id).content(blocks).build());
    }

    private static void closeQuietly(EventStream<InteractionSSEStreamEvent> eventStream) {
        try {
            eventStream.close();
        } catch (Exception e) {
            log.warn("Failed to close Interactions EventStream: {}", e.getMessage());
        }
    }

    private enum StepKind {
        THOUGHT,
        MODEL_OUTPUT,
        FUNCTION_CALL
    }

    private static final class ActiveStep {
        private final StepKind kind;
        private final String callId;
        private final String callName;
        private final Map<String, Object> initialArguments;
        private final StringBuilder summary = new StringBuilder();
        private final StringBuilder signature = new StringBuilder();
        private boolean hasArgumentsDelta;

        private ActiveStep(
                StepKind kind,
                String callId,
                String callName,
                Map<String, Object> initialArguments) {
            this.kind = kind;
            this.callId = callId;
            this.callName = callName;
            this.initialArguments = initialArguments;
        }

        private static ActiveStep thought() {
            return new ActiveStep(StepKind.THOUGHT, null, null, null);
        }

        private static ActiveStep modelOutput() {
            return new ActiveStep(StepKind.MODEL_OUTPUT, null, null, null);
        }

        private static ActiveStep functionCall(
                String id, String name, Map<String, Object> initialArgs) {
            return new ActiveStep(StepKind.FUNCTION_CALL, id, name, initialArgs);
        }
    }

    private static final class StreamingState {
        private final Map<Integer, ActiveStep> activeSteps = new HashMap<>();
        private boolean anyStepContentEmitted;
        private boolean terminalEmitted;
        private Usage latestUsage;
        private String interactionId;
        private String status;
        private String continuationToken;
        private String created;
        private String updated;
        private ServiceTier serviceTier;

        private void mergeInteractionMeta(InteractionSseEventInteraction interaction) {
            interaction
                    .id()
                    .ifPresent(
                            id -> {
                                if (!id.isBlank()) {
                                    this.interactionId = id;
                                }
                            });
            interaction
                    .status()
                    .map(InteractionSseEventInteractionStatus::value)
                    .ifPresent(s -> this.status = s);
            interaction.continuationToken().ifPresent(tok -> this.continuationToken = tok);
            interaction.created().ifPresent(c -> this.created = c);
            interaction.updated().ifPresent(u -> this.updated = u);
            interaction.serviceTier().ifPresent(tier -> this.serviceTier = tier);
            interaction.usage().ifPresent(u -> this.latestUsage = u);
        }

        private void mergeStatusUpdate(InteractionStatusUpdate update) {
            update.interactionId()
                    .ifPresent(
                            id -> {
                                if (!id.isBlank()) {
                                    this.interactionId = id;
                                }
                            });
            update.status()
                    .map(InteractionStatusUpdateStatus::value)
                    .ifPresent(s -> this.status = s);
            update.continuationToken().ifPresent(tok -> this.continuationToken = tok);
            update.usage().ifPresent(u -> this.latestUsage = u);
        }
    }
}
