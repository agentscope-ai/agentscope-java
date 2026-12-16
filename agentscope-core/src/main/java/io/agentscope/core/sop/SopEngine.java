/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.sop;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopRunState;
import io.agentscope.core.sop.state.SopStepRunState;
import io.agentscope.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.publisher.Flux;

/**
 * One run of an ordered {@link Sop}. Only a completed step can pass work to its
 * successor. Create a separate engine for each run, even when sharing the definition.
 */
public final class SopEngine {
    private final Sop sop;
    private final AtomicReference<RuntimeContext> active = new AtomicReference<>();
    private volatile SopRunState state;

    /** Start with fresh state for every step. */
    public SopEngine(Sop sop) {
        this(sop, null);
    }

    /**
     * Rebuild a run from its recorded progress. The caller restores each agent's own
     * conversation separately. Stored steps correspond to the definition by position.
     *
     * @throws IllegalArgumentException if the stored step count differs from the procedure
     */
    public SopEngine(Sop sop, SopRunState restored) {
        this.sop = Objects.requireNonNull(sop, "sop");
        int count = sop.steps().size();
        if (restored != null && restored.steps().size() != count) {
            throw new IllegalArgumentException(
                    "State has %d steps, but this SOP has %d."
                            .formatted(restored.steps().size(), count));
        }
        var codec = JsonUtils.getJsonCodec();
        List<SopStepRunState> steps = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            var type = sop.steps().get(i).stateType();
            Object stored = restored == null ? Map.of() : restored.steps().get(i);
            steps.add(codec.convertValue(stored, type));
        }
        state =
                restored == null
                        ? new SopRunState(List.of(), steps)
                        : new SopRunState(
                                restored.id(), restored.inputs(), steps, restored.createdAt());
    }

    /** Current run progress, including the original inputs and each step's submission. */
    public SopRunState state() {
        return state;
    }

    /** Overall progress derived from the individual steps. */
    public SopPhase phase() {
        return state.phase();
    }

    /** Continue with the saved inputs. A step waiting for a reply stays parked. */
    public Flux<AgentEvent> streamEvents(RuntimeContext context) {
        return advance(null, context);
    }

    /**
     * Start with messages or supply a reply to the waiting step. A subscription forwards
     * the steps' events in order and stops at the first step that does not complete.
     */
    public Flux<AgentEvent> streamEvents(SopInput input, RuntimeContext context) {
        Objects.requireNonNull(input, "input");
        return advance(input, context);
    }

    private Flux<AgentEvent> advance(SopInput input, RuntimeContext context) {
        Objects.requireNonNull(context, "context");
        if (input instanceof SopInput.Interrupt) {
            return Flux.defer(() -> interrupt(input, context));
        }
        return Flux.using(
                () -> {
                    if (!active.compareAndSet(null, context)) {
                        throw new IllegalStateException("This SOP run is already active");
                    }
                    return context;
                },
                ctx -> walk(input, ctx),
                ignored -> active.set(null));
    }

    private Flux<AgentEvent> walk(SopInput input, RuntimeContext context) {
        int first = firstIncomplete();
        int count = sop.steps().size();
        var current = first < count ? state.steps().get(first) : null;
        boolean reply =
                input instanceof SopInput.Confirmations
                        || input instanceof SopInput.ExternalResults;
        if (reply && (current == null || current.getPhase() != SopPhase.AWAITING)) {
            throw new IllegalStateException("No step is waiting for a tool reply");
        }
        if (current == null || current.getPhase() == SopPhase.FAILED) {
            return Flux.empty();
        }
        if (input instanceof SopInput.Messages messages
                && !state.inputs().equals(messages.messages())) {
            if (first != 0
                    || !state.inputs().isEmpty()
                    || current.getPhase() != SopPhase.PENDING
                    || current.getSubmission() != null
                    || !current.getVerifications().isEmpty()) {
                throw new IllegalStateException("Cannot replace the inputs of a run in progress");
            }
            state =
                    new SopRunState(
                            state.id(), messages.messages(), state.steps(), state.createdAt());
        }

        // Zero prefetch makes the predecessor check run only after its stream has completed.
        return Flux.range(first, count - first)
                .takeWhile(
                        i ->
                                i == first
                                        || state.steps().get(i - 1).getPhase()
                                                == SopPhase.COMPLETED)
                .concatMap(i -> runStep(i, i == first ? input : null, context), 0);
    }

    private int firstIncomplete() {
        int index = 0;
        while (index < state.steps().size()
                && state.steps().get(index).getPhase() == SopPhase.COMPLETED) {
            index++;
        }
        return index;
    }

    private Flux<AgentEvent> runStep(int index, SopInput input, RuntimeContext context) {
        var step = sop.steps().get(index);
        var progress = state.steps().get(index);
        SopInput request;
        if (progress.getPhase() == SopPhase.AWAITING) {
            if (input == null) return Flux.empty();
            if (input instanceof SopInput.Messages) {
                throw new IllegalStateException("A waiting step requires a tool reply");
            }
            request = input;
        } else if (progress.getPhase() == SopPhase.PENDING) {
            // After a review error the submission still belongs to the original message IDs.
            if (progress.getSubmission() == null) {
                progress.setGiven(index == 0 ? state.inputs() : handover(index - 1));
            }
            request = new SopInput.Messages(progress.getGiven());
        } else {
            return Flux.empty();
        }
        // A custom step may leave its phase RUNNING on cancellation or error.
        return Flux.using(
                progress::getPhase,
                previous -> step.streamEvents(request, progress, context),
                previous -> {
                    if (progress.getPhase() == SopPhase.RUNNING) {
                        progress.setPhase(previous);
                    }
                });
    }

    private List<Msg> handover(int previous) {
        String subject =
                sop.steps()
                        .get(previous)
                        .subject()
                        .replace("&", "&amp;")
                        .replace("\"", "&quot;")
                        .replace("<", "&lt;")
                        .replace(">", "&gt;");
        var submission = state.steps().get(previous).getSubmission();
        List<ContentBlock> blocks = new ArrayList<>();
        blocks.add(TextBlock.builder().text("<handover from=\"" + subject + "\">").build());
        if (submission != null) blocks.addAll(submission);
        blocks.add(TextBlock.builder().text("</handover>").build());
        return List.of(UserMessage.builder().name("sop").content(blocks).build());
    }

    private Flux<AgentEvent> interrupt(SopInput input, RuntimeContext context) {
        RuntimeContext current = active.get();
        int index = firstIncomplete();
        if (current == null
                || index == sop.steps().size()
                || state.steps().get(index).getPhase() != SopPhase.RUNNING
                || !Objects.equals(current.getUserId(), context.getUserId())
                || !Objects.equals(current.getSessionId(), context.getSessionId())
                || !Objects.equals(current.getThreadId(), context.getThreadId())) {
            throw new IllegalStateException("No active SOP step for this session");
        }
        return sop.steps().get(index).streamEvents(input, state.steps().get(index), context);
    }
}
