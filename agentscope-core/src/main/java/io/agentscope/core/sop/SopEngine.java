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

import io.agentscope.core.ReActAgent.ToolResume;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopRunState;
import io.agentscope.core.sop.state.SopRunState.Owner;
import io.agentscope.core.sop.state.SopStepRunState;
import io.agentscope.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

/**
 * One run of an ordered {@link Sop}. Only a completed step can pass work to its
 * successor. Create a separate engine for each run, even when sharing the definition.
 * Continue a run with the same user, session and thread that started it.
 */
public final class SopEngine {
    private final Sop sop;
    private final AtomicReference<Walk> active = new AtomicReference<>();
    private volatile SopRunState state;

    // One subscription may span several agents, including gaps with no active agent.
    static final class Walk {
        final RuntimeContext context;
        volatile boolean interrupted;
        volatile AgentRun<AgentEvent> call;
        private volatile SopStepRunState starting;
        private AgentStartEvent open;

        Walk(RuntimeContext context) {
            this.context = context;
        }

        synchronized boolean interruptBeforeStart(SopStepRunState progress) {
            if (starting != progress) return false;
            interrupted = true;
            return true;
        }

        synchronized boolean begin() {
            starting = null;
            return !interrupted;
        }

        boolean owns(RuntimeContext caller) {
            return ownerOf(context).equals(ownerOf(caller));
        }

        // Each attempt owns its journal ID and interrupt, even while queued behind
        // another engine's call to the same session.
        Flux<AgentEvent> invoke(String agentId, Flux<AgentEvent> events) {
            var invocation = AgentRun.create(agentId, () -> events);
            open = null;
            call = invocation;
            if (interrupted) invocation.cancel();
            return invocation.stream()
                    .contextWrite(ctx -> ctx.delete(Walk.class))
                    .doOnNext(
                            event -> {
                                if (event.getSource() != null && !event.getSource().isBlank())
                                    return;
                                if (event instanceof AgentStartEvent start) open = start;
                                if (event instanceof AgentEndEvent) open = null;
                            });
        }

        Flux<AgentEvent> finishQueuedInterrupt(CancellationException error) {
            if (!interrupted || call == null || call.status() != AgentRun.Status.CANCELLED) {
                return Flux.error(error);
            }
            // Cancelling a queued call also cancels its lifecycle's end event.
            return open == null
                    ? Flux.empty()
                    : Flux.just(
                            new AgentEndEvent(open.getReplyId())
                                    .withExecution(open.getExecution()));
        }
    }

    static boolean isInterrupted(ContextView context) {
        Walk walk = context.getOrDefault(Walk.class, null);
        return walk != null && walk.interrupted;
    }

    /** Start with fresh state for every step. */
    public SopEngine(Sop sop) {
        this(sop, null);
    }

    /**
     * Rebuild a run from its recorded progress. The caller restores each agent's own
     * conversation separately. Stored steps correspond to the definition by position.
     *
     * @throws IllegalArgumentException if the step count differs or a step is still running
     */
    public SopEngine(Sop sop, SopRunState restored) {
        this.sop = Objects.requireNonNull(sop, "sop");
        int count = sop.steps().size();
        if (restored != null && restored.steps().size() != count) {
            throw new IllegalArgumentException(
                    "State has %d steps, but this SOP has %d."
                            .formatted(restored.steps().size(), count));
        }
        if (restored != null
                && restored.steps().stream()
                        .anyMatch(step -> step.getPhase() == SopPhase.RUNNING)) {
            throw new IllegalArgumentException(
                    "Cannot restore an in-flight step. Save the run when the step has stopped.");
        }
        var steps = copySteps(restored);
        state =
                restored == null
                        ? new SopRunState(List.of(), steps)
                        : new SopRunState(
                                restored.id(),
                                restored.inputs(),
                                steps,
                                restored.createdAt(),
                                restored.owner());
    }

    private List<SopStepRunState> copySteps(SopRunState source) {
        var codec = JsonUtils.getJsonCodec();
        List<SopStepRunState> steps = new ArrayList<>(sop.steps().size());
        for (int i = 0; i < sop.steps().size(); i++) {
            var type = sop.steps().get(i).stateType();
            Object stored = source == null ? Map.of() : source.steps().get(i);
            steps.add(codec.convertValue(stored, type));
        }
        return steps;
    }

    /**
     * Current progress. Read it again after starting a run. References obtained before a
     * session owns the run are detached when it starts.
     */
    public SopRunState state() {
        var current = state;
        if (current.owner() != null || active.get() == null) return current;
        // A legacy reply may still be awaiting validation when a listener checkpoints
        // the start event. That checkpoint cannot follow the attempt into another session.
        return new SopRunState(
                current.id(), current.inputs(), copySteps(current), current.createdAt());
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
     * Start with messages, supply a reply or interrupt the current step. Each attempt
     * emits {@code SOP_STEP_STARTED} and, on normal termination, {@code SOP_STEP_ENDED}.
     * Refusals retry the current step until its budget is exhausted.
     */
    public Flux<AgentEvent> streamEvents(SopInput input, RuntimeContext context) {
        Objects.requireNonNull(input, "input");
        return advance(input, context);
    }

    private Flux<AgentEvent> advance(SopInput input, RuntimeContext context) {
        Objects.requireNonNull(context, "context");
        return Flux.defer(
                () -> {
                    Walk current = active.get();
                    if (input instanceof SopInput.Interrupt stop && current != null) {
                        return interrupt(current, stop, context);
                    }
                    return drive(input, context);
                });
    }

    private Flux<AgentEvent> drive(SopInput input, RuntimeContext context) {
        return Flux.using(
                () -> {
                    var walk = new Walk(context);
                    if (!active.compareAndSet(null, walk)) {
                        throw new IllegalStateException("This SOP run is already active");
                    }
                    return walk;
                },
                run -> walk(input, run).contextWrite(view -> view.put(Walk.class, run)),
                run -> active.compareAndSet(run, null));
    }

    private Flux<AgentEvent> walk(SopInput input, Walk run) {
        var owner = ownerOf(run.context);
        if (state.owner() != null && !state.owner().equals(owner)) {
            throw new IllegalStateException("This SOP run belongs to another session");
        }
        int first = firstIncomplete();
        int count = sop.steps().size();
        var current = first < count ? state.steps().get(first) : null;
        if (input != null
                && !(input instanceof SopInput.Messages)
                && (current == null || current.getPhase() != SopPhase.AWAITING)) {
            throw new IllegalStateException("No step is waiting for a reply or interruption");
        }
        if (current == null || current.getPhase() == SopPhase.FAILED) {
            return Flux.empty();
        }
        if (input instanceof SopInput.Messages messages
                && !state.inputs().equals(messages.messages())) {
            if (first != 0
                    || !state.inputs().isEmpty()
                    || current.getPhase() != SopPhase.PENDING
                    || current.isAgentPaused()
                    || current.getSubmission() != null
                    || !current.getVerifications().isEmpty()) {
                throw new IllegalStateException("Cannot replace the inputs of a run in progress");
            }
            bind(owner, messages.messages(), copySteps(state));
        } else if (state.owner() == null
                && (current.getPhase() == SopPhase.PENDING || input != null)) {
            // Old waiting snapshots must also detach, but only the agent can validate a
            // legacy reply. Wait until it succeeds before claiming the run.
            bind(
                    current.getPhase() == SopPhase.AWAITING ? null : owner,
                    state.inputs(),
                    copySteps(state));
        }

        if (input instanceof SopInput.Interrupt) {
            return runStep(first, input, run);
        }
        // Zero prefetch makes the predecessor check run only after its stream has completed.
        return Flux.range(first, count - first)
                .takeWhile(
                        i ->
                                !run.interrupted
                                        && (i == first
                                                || state.steps().get(i - 1).getPhase()
                                                        == SopPhase.COMPLETED))
                .concatMap(i -> runStep(i, i == first ? input : null, run), 0);
    }

    private int firstIncomplete() {
        int index = 0;
        while (index < state.steps().size()
                && state.steps().get(index).getPhase() == SopPhase.COMPLETED) {
            index++;
        }
        return index;
    }

    private Flux<AgentEvent> runStep(int index, SopInput input, Walk run) {
        var step = sop.steps().get(index);
        var progress = state.steps().get(index);
        int settled = progress.getVerifications().size();
        if (progress.getPhase() == SopPhase.AWAITING) {
            if (input == null) return Flux.empty();
            if (input instanceof SopInput.Messages) {
                throw new IllegalStateException("A waiting step requires a tool reply");
            }
        } else if (progress.getPhase() == SopPhase.PENDING) {
            if (settled >= step.maxAttempts()) {
                progress.setPhase(SopPhase.FAILED);
                return Flux.empty();
            }
            // After a review error the submission still belongs to the original message IDs.
            if (progress.getSubmission() == null && !progress.isAgentPaused()) {
                progress.setGiven(index == 0 ? state.inputs() : handover(index - 1));
            }
        } else {
            return Flux.empty();
        }

        // Only a new refusal earns another attempt. A pause, a stop or an interruption
        // leaves the verdict count unchanged, even if the step returns to PENDING.
        if (input instanceof SopInput.Interrupt) {
            return attempt(step, progress, input, run, settled + 1);
        }
        return Flux.range(settled, Math.max(1, step.maxAttempts() - settled))
                .takeWhile(
                        n ->
                                !run.interrupted
                                        && (n == settled
                                                || (progress.getPhase() == SopPhase.PENDING
                                                        && progress.getVerifications().size()
                                                                == n)))
                .concatMap(
                        n -> {
                            SopInput request =
                                    progress.getPhase() == SopPhase.AWAITING
                                            ? input
                                            : new SopInput.Messages(progress.getGiven());
                            return attempt(step, progress, request, run, n + 1);
                        },
                        0);
    }

    private Flux<AgentEvent> attempt(
            SopStepBase step, SopStepRunState progress, SopInput request, Walk run, int number) {
        var context = run.context;
        var started =
                new CustomEvent(
                        "SOP_STEP_STARTED", Map.of("step", step.subject(), "attempt", number));
        // A custom step may leave its phase RUNNING on cancellation or error.
        Flux<AgentEvent> events =
                Flux.using(
                        progress::getPhase,
                        previous ->
                                run.begin()
                                        ? step.streamEvents(request, progress, context)
                                        : Flux.empty(),
                        previous -> {
                            if (progress.getPhase() == SopPhase.RUNNING) {
                                progress.setPhase(previous);
                            }
                            // An old waiting snapshot may rely on the agent to validate the
                            // reply. A rejected reply must not claim the run.
                            if (state.owner() == null && progress.getPhase() != SopPhase.AWAITING) {
                                bind(ownerOf(context), state.inputs(), state.steps());
                            }
                        });
        var legacy = state;
        if (legacy.owner() == null && progress.getPhase() == SopPhase.AWAITING) {
            // Keep a queued retry on the same step while the validated reply is saving.
            // An invalid reply must never bind a legacy run to the caller's session.
            events =
                    events.contextWrite(
                            ToolResume.onValidated(
                                    () -> {
                                        if (state == legacy)
                                            bind(ownerOf(context), legacy.inputs(), legacy.steps());
                                    }));
        }
        return Flux.<AgentEvent>just(started)
                .doOnNext(ignored -> run.starting = progress)
                // Restore the step first. A queued call never consumed its input.
                .concatWith(
                        events.onErrorResume(
                                CancellationException.class, run::finishQueuedInterrupt))
                .concatWith(Mono.fromSupplier(() -> endStep(step, progress)));
    }

    private static CustomEvent endStep(SopStepBase step, SopStepRunState progress) {
        // A listener can checkpoint the run as soon as it sees the end event.
        if (progress.getPhase() == SopPhase.PENDING
                && progress.getVerifications().size() >= step.maxAttempts()) {
            progress.setPhase(SopPhase.FAILED);
        }
        String phase = progress.getPhase().name().toLowerCase(Locale.ROOT);
        return new CustomEvent("SOP_STEP_ENDED", Map.of("step", step.subject(), "phase", phase));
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

    private void bind(Owner owner, List<Msg> inputs, List<SopStepRunState> steps) {
        state = new SopRunState(state.id(), inputs, steps, state.createdAt(), owner);
    }

    private static Owner ownerOf(RuntimeContext context) {
        return new Owner(context.getUserId(), context.getSessionId(), context.getThreadId());
    }

    private Flux<AgentEvent> interrupt(Walk run, SopInput.Interrupt input, RuntimeContext context) {
        int index = firstIncomplete();
        if (input.replyId() != null
                || index == sop.steps().size()
                || !run.owns(context)
                || active.get() != run) {
            throw new IllegalStateException("No active SOP step for this session");
        }
        var progress = state.steps().get(index);
        // A synchronous start listener can stop before even a custom step is subscribed.
        if (run.interruptBeforeStart(progress)) return Flux.empty();
        if (progress.getPhase() != SopPhase.RUNNING) {
            throw new IllegalStateException("No active SOP step for this session");
        }
        run.interrupted = true;
        return sop.steps()
                .get(index)
                .streamEvents(input, progress, context)
                .contextWrite(view -> view.put(Walk.class, run));
    }
}
