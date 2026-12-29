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
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ExternalExecutionResultEvent;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.UserConfirmResultEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopStepRunState;
import io.agentscope.core.sop.state.SopStepRunState.PendingReply;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import reactor.core.publisher.Flux;
import reactor.util.context.ContextView;

/**
 * One executor produces a {@link Handover} and an optional verifier reviews it against
 * the step's original inputs. Each subscription makes at most one attempt. The caller
 * owns the agents and supplies a separate {@link SopStepRunState} for each run.
 */
public final class SopStep extends SopStepBase {

    private final SopAgent executor;
    private final SopAgent verifier;
    // Direct subscriptions have no engine to route an interrupt. Keep only live
    // controls, keyed by the caller's exact state object, until termination.
    private final Map<SopStepRunState, SopEngine.Walk> direct =
            Collections.synchronizedMap(new IdentityHashMap<>());

    /** Accept the executor's structured handover without a separate review. */
    public SopStep(String subject, String description, SopAgent executor) {
        this(subject, description, executor, null);
    }

    /** Define a step with an optional verifier and the default budget of three attempts. */
    public SopStep(String subject, String description, SopAgent executor, SopAgent verifier) {
        this(subject, description, executor, verifier, 3);
    }

    /** Define a step with an explicit attempt budget. A null verifier accepts any handover. */
    public SopStep(
            String subject,
            String description,
            SopAgent executor,
            SopAgent verifier,
            int maxAttempts) {
        super(subject, description, maxAttempts);
        this.executor = Objects.requireNonNull(executor, "executor");
        this.verifier = verifier;
    }

    /**
     * Forward progress events and consume the agents' final results into the supplied state.
     * A refusal retains the feedback for the next invocation without retrying automatically.
     */
    @Override
    public Flux<AgentEvent> streamEvents(
            SopInput input, SopStepRunState state, RuntimeContext context) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(context, "context");
        return Flux.deferContextual(
                view ->
                        view.hasKey(SopEngine.Walk.class)
                                ? attempt(input, state, context)
                                : directAttempt(input, state, context));
    }

    private Flux<AgentEvent> directAttempt(
            SopInput input, SopStepRunState state, RuntimeContext context) {
        if (input instanceof SopInput.Interrupt stop && state.getPhase() == SopPhase.RUNNING) {
            var run = direct.get(state);
            if (run == null || stop.replyId() != null || !run.owns(context)) {
                throw new IllegalStateException("No active SOP step for this session");
            }
            run.interrupted = true;
            return interrupt(stop, state, context)
                    .contextWrite(ctx -> ctx.put(SopEngine.Walk.class, run));
        }
        return Flux.using(
                () -> {
                    var run = new SopEngine.Walk(context);
                    if (direct.putIfAbsent(state, run) != null) {
                        throw new IllegalStateException("This SOP step is already active");
                    }
                    return run;
                },
                run ->
                        attempt(input, state, context)
                                .contextWrite(ctx -> ctx.put(SopEngine.Walk.class, run))
                                .onErrorResume(
                                        CancellationException.class, run::finishQueuedInterrupt),
                run -> direct.remove(state, run));
    }

    private Flux<AgentEvent> attempt(
            SopInput input, SopStepRunState state, RuntimeContext context) {
        boolean submitted = state.getSubmission() != null;
        if (state.getPhase() == SopPhase.AWAITING && !(input instanceof SopInput.Messages)) {
            validateReply(state.getPendingReply(), input, context);
        }
        if (input instanceof SopInput.Interrupt stop) {
            return interrupt(stop, state, context);
        }
        SopInput continuation = input;
        if (input instanceof SopInput.Messages messages) {
            if (state.getPhase() != SopPhase.PENDING) {
                throw new IllegalStateException("A new attempt requires a pending step");
            }
            // Retrying a failed review must not pair an old submission with a different task.
            if ((submitted || state.isAgentPaused())
                    && !state.getGiven().equals(messages.messages())) {
                throw new IllegalStateException("The submission belongs to a different request");
            }
            state.setGiven(messages.messages());
            continuation = state.isAgentPaused() ? new SopInput.Messages(List.of()) : null;
        } else if (state.getPhase() != SopPhase.AWAITING) {
            throw new IllegalStateException("No step is waiting for a tool reply");
        }

        if (submitted) {
            return verify(state, context, continuation);
        }
        SopInput task = continuation == null ? brief(state) : continuation;
        return Flux.deferContextual(
                view -> {
                    var execution = new Invocation(state, task, view);
                    return execution
                            .run(executor, Handover.class, context)
                            .concatWith(
                                    Flux.defer(
                                            () ->
                                                    execution.handedOver
                                                            ? verify(state, context, null)
                                                            : Flux.empty()));
                });
    }

    private Flux<AgentEvent> interrupt(
            SopInput.Interrupt stop, SopStepRunState state, RuntimeContext context) {
        boolean reviewing = state.getSubmission() != null && verifier != null;
        SopAgent agent = reviewing ? verifier : executor;
        Class<?> type = reviewing ? Verdict.class : Handover.class;
        if (state.getPhase() == SopPhase.RUNNING && stop.replyId() == null) {
            return agent.streamEvents(stop, type, context);
        }
        if (state.getPhase() != SopPhase.AWAITING) {
            throw new IllegalStateException("No active step to interrupt");
        }
        var pending = state.getPendingReply();
        String id = pending == null ? stop.replyId() : pending.replyId();
        if (id == null || id.isBlank()) {
            throw new IllegalStateException("A paused interruption requires the original reply ID");
        }
        var abandoned = new AtomicBoolean();
        Runnable abandon =
                () -> {
                    if (!abandoned.compareAndSet(false, true)) return;
                    state.setPendingReply(null);
                    state.setSubmission(null);
                    state.setPhase(SopPhase.PENDING);
                };
        // ReAct can commit the abandonment before middleware fails. Custom agents
        // can also acknowledge it by completing the stream successfully.
        return agent.streamEvents(new SopInput.Interrupt(id), type, context)
                .contextWrite(ToolResume.onAccepted(abandon))
                .doOnComplete(abandon);
    }

    private static void validateReply(
            PendingReply pending, SopInput input, RuntimeContext context) {
        // Older snapshots rely on the agent's own persisted request validation.
        if (pending == null) return;
        if (!Objects.equals(pending.userId(), context.getUserId())
                || !Objects.equals(pending.sessionId(), context.getSessionId())
                || !Objects.equals(pending.threadId(), context.getThreadId())) {
            throw new IllegalStateException("The pending tool request belongs to another session");
        }
        if (input instanceof SopInput.Interrupt stop) {
            if (stop.replyId() == null || stop.replyId().equals(pending.replyId())) return;
        } else if (input instanceof SopInput.Confirmations answers) {
            if (pending.confirmation() && answers.replyId().equals(pending.replyId())) return;
        } else if (input instanceof SopInput.ExternalResults results) {
            if (!pending.confirmation() && results.replyId().equals(pending.replyId())) return;
        }
        throw new IllegalStateException("Reply does not match the pending tool request");
    }

    private Flux<AgentEvent> verify(SopStepRunState state, RuntimeContext context, SopInput reply) {
        if (verifier == null) {
            record(state, true, "", "");
            return Flux.empty();
        }
        var input = reply == null ? question(state) : reply;
        return Flux.deferContextual(
                view -> new Invocation(state, input, view).run(verifier, Verdict.class, context));
    }

    // Each invocation owns its cancellation guard. A late save may only acknowledge
    // the request that was pending when this invocation began.
    private final class Invocation {
        private final SopStepRunState state;
        private final SopInput input;
        private final PendingReply pending;
        private final ContextView view;
        private boolean requiresCommit;
        private boolean stopAtPrompt;
        private Msg result;
        private boolean awaitingReply;
        private boolean handedOver;
        private boolean started;
        private boolean closed;

        Invocation(SopStepRunState state, SopInput input, ContextView view) {
            this.state = state;
            this.input = input;
            this.view = view;
            this.pending = state.getPendingReply();
            this.awaitingReply = !(input instanceof SopInput.Messages);
            this.started = state.isAgentPaused();
        }

        Flux<AgentEvent> run(SopAgent agent, Class<?> type, RuntimeContext context) {
            if (SopEngine.isInterrupted(view)) {
                if (!awaitingReply) {
                    state.setSubmission(null);
                    state.setPhase(SopPhase.PENDING);
                }
                return Flux.empty();
            }
            state.setPhase(SopPhase.RUNNING);
            return Flux.defer(() -> agent.streamEvents(input, type, context))
                    .contextWrite(
                            ctx -> ctx.put(ReActSopAgent.class, (Runnable) this::requireCommit))
                    .contextWrite(
                            ToolResume.onReply(this::accepted, () -> SopEngine.isInterrupted(view)))
                    .contextWrite(ToolResume.onPrompt(event -> receivePrompt(event, context)))
                    .<AgentEvent>handle(
                            (event, sink) -> {
                                if (event.getSource() == null || event.getSource().isBlank()) {
                                    if (event instanceof AgentResultEvent response) {
                                        result = response.getResult();
                                        return;
                                    }
                                    observe(event, context);
                                }
                                sink.next(event);
                            })
                    // ReAct finishes its own lifecycle after delivering a saved prompt.
                    // A custom agent may keep its publisher open waiting for the reply.
                    .takeUntil(event -> stopAtPrompt)
                    .doOnComplete(() -> settle(type))
                    .doOnError(error -> restore())
                    .doOnCancel(this::restore);
        }

        synchronized void requireCommit() {
            requiresCommit = true;
        }

        synchronized void accepted(boolean partial) {
            // A cancelled write can finish while a retry of the same reply waits for
            // the agent's session. Both invocations share this pending request.
            synchronized (state) {
                if (!awaitingReply || state.getPendingReply() != pending) return;
                awaitingReply = false;
                state.setAgentPaused(partial);
                state.setPendingReply(null);
                // Legacy snapshots lack a request object that restorePhase can compare.
                if (closed
                        && (state.getPhase() == SopPhase.AWAITING
                                || (pending == null && state.getPhase() == SopPhase.RUNNING))) {
                    state.setPhase(SopPhase.PENDING);
                }
            }
        }

        synchronized boolean receivePrompt(AgentEvent event, RuntimeContext context) {
            if (closed) return false;
            if (event instanceof RequireUserConfirmEvent ask) {
                park(state, context, ask.getReplyId(), true);
            } else if (event instanceof RequireExternalExecutionEvent external) {
                park(state, context, external.getReplyId(), false);
            } else {
                return false;
            }
            // A direct subscriber may reply from the prompt callback. The previous
            // subscription must no longer change the resumed step during cleanup.
            closed = true;
            direct.remove(state, view.get(SopEngine.Walk.class));
            return true;
        }

        synchronized void observe(AgentEvent event, RuntimeContext context) {
            if (closed || state.getPhase() == SopPhase.AWAITING) return;
            if (event instanceof AgentStartEvent) {
                started = true;
            } else if (requiresCommit && awaitingReply) {
                // Middleware can emit events without passing the reply to the session.
                return;
            } else if (receivePrompt(event, context)) {
                stopAtPrompt = true;
            } else if (matchesReply(input, event)) {
                // Custom agents can acknowledge through their ordinary result event.
                accepted(false);
            } else if (event instanceof RequestStopEvent && state.getPhase() == SopPhase.RUNNING) {
                pause();
            }
        }

        private void pause() {
            // A middleware may end the stream before the agent sees the original reply.
            state.setAgentPaused(started && !awaitingReply);
            restorePhase();
        }

        private void restorePhase() {
            synchronized (state) {
                // Do not reopen a request that the previous subscription just committed.
                boolean stillWaiting = awaitingReply && state.getPendingReply() == pending;
                state.setPhase(stillWaiting ? SopPhase.AWAITING : SopPhase.PENDING);
            }
        }

        synchronized void restore() {
            if (closed) return;
            closed = true;
            if (state.getPhase() == SopPhase.RUNNING) {
                restorePhase();
            }
        }

        void settle(Class<?> type) {
            synchronized (this) {
                if (closed || state.getPhase() != SopPhase.RUNNING) return;
                if (requiresCommit && awaitingReply) {
                    // Even a cached structured answer cannot consume the outstanding request.
                    closed = true;
                    restorePhase();
                    return;
                }
            }
            // Conversion and agent code may take time. Never hold the guard across either.
            Msg reply = result;
            // ReAct may consume the stop event and communicate it only in the final message.
            GenerateReason finish = reply == null ? null : reply.getGenerateReason();
            boolean interrupted =
                    finish == GenerateReason.INTERRUPTED || SopEngine.isInterrupted(view);
            boolean stopped =
                    finish == GenerateReason.MIDDLEWARE_STOP_REQUESTED
                            || finish == GenerateReason.REASONING_STOP_REQUESTED
                            || finish == GenerateReason.ACTING_STOP_REQUESTED
                            || finish == GenerateReason.HOST_PAUSED
                            || finish == GenerateReason.ALL_TOOLS_DENIED;
            Object answer =
                    !interrupted && !stopped && reply != null && reply.hasStructuredData()
                            ? reply.getStructuredData(type)
                            : null;
            String name = answer instanceof Verdict ? verifier.getName() : "";
            synchronized (this) {
                if (closed || state.getPhase() != SopPhase.RUNNING) return;
                closed = true;
                if (stopped || (awaitingReply && answer == null)) {
                    pause();
                    return;
                }
                state.setAgentPaused(false);
                state.setPendingReply(null);
                if (interrupted || SopEngine.isInterrupted(view)) {
                    state.setSubmission(null);
                    state.setPhase(SopPhase.PENDING);
                } else if (answer instanceof Handover work) {
                    state.setSubmission(List.of(text(work.handover())));
                    handedOver = true;
                } else if (answer instanceof Verdict verdict) {
                    record(state, verdict.passed(), verdict.message(), name);
                } else {
                    String reason =
                            type == Handover.class
                                    ? "The executor returned no structured handover."
                                    : "The verifier reached no verdict.";
                    record(state, false, reason, "sop");
                }
            }
        }
    }

    private static void park(
            SopStepRunState state, RuntimeContext context, String replyId, boolean confirmation) {
        state.setAgentPaused(false);
        state.setPendingReply(
                new PendingReply(
                        replyId,
                        confirmation,
                        context.getUserId(),
                        context.getSessionId(),
                        context.getThreadId()));
        state.setPhase(SopPhase.AWAITING);
    }

    private static boolean matchesReply(SopInput input, AgentEvent event) {
        return (input instanceof SopInput.Confirmations answers
                        && event instanceof UserConfirmResultEvent confirmation
                        && answers.replyId().equals(confirmation.getReplyId()))
                || (input instanceof SopInput.ExternalResults results
                        && event instanceof ExternalExecutionResultEvent external
                        && results.replyId().equals(external.getReplyId()));
    }

    private SopInput.Messages brief(SopStepRunState state) {
        var history = state.getVerifications();
        String feedback =
                history.isEmpty()
                        ? ""
                        : "\nYour last attempt was declined.\n"
                                + history.get(history.size() - 1).message();
        String task = "You are running one step of the SOP.";
        String attempt =
                "%s\nThis is attempt %d of %d."
                        .formatted(feedback, history.size() + 1, maxAttempts());
        return new SopInput.Messages(instructions(task, attempt, state));
    }

    private SopInput.Messages question(SopStepRunState state) {
        var messages =
                instructions("Judge the submitted work against the step requirements.", "", state);
        List<ContentBlock> blocks = new ArrayList<>();
        blocks.add(text("<submission>"));
        blocks.addAll(state.getSubmission());
        blocks.add(text("</submission>"));
        messages.add(UserMessage.builder().name("sop").content(blocks).build());
        return new SopInput.Messages(messages);
    }

    private List<Msg> instructions(String task, String suffix, SopStepRunState state) {
        String reminder =
                "<system-reminder>%s\n\n## %s\n\n%s%s</system-reminder>"
                        .formatted(task, subject(), description(), suffix);
        List<Msg> messages = new ArrayList<>();
        messages.add(new UserMessage("sop", reminder));
        messages.addAll(state.getGiven());
        return messages;
    }

    private static TextBlock text(String value) {
        return TextBlock.builder().text(value).build();
    }
}
