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
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopStepRunState;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import reactor.core.publisher.Flux;

/**
 * One executor produces a {@link Handover} and an optional verifier reviews it against
 * the step's original inputs. Each subscription makes at most one attempt. The caller
 * owns the agents and supplies a separate {@link SopStepRunState} for each run.
 */
public final class SopStep extends SopStepBase {

    private final SopAgent executor;
    private final SopAgent verifier;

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
        return Flux.defer(() -> attempt(input, state, context));
    }

    private Flux<AgentEvent> attempt(
            SopInput input, SopStepRunState state, RuntimeContext context) {
        boolean submitted = state.getSubmission() != null;
        if (input instanceof SopInput.Interrupt) {
            if (state.getPhase() != SopPhase.RUNNING) {
                throw new IllegalStateException("No active step to interrupt");
            }
            return submitted && verifier != null
                    ? verifier.streamEvents(input, Verdict.class, context)
                    : executor.streamEvents(input, Handover.class, context);
        }
        if (input instanceof SopInput.Messages messages) {
            if (state.getPhase() != SopPhase.PENDING) {
                throw new IllegalStateException("A new attempt requires a pending step");
            }
            // Retrying a failed review must not pair an old submission with a different task.
            if (submitted && !state.getGiven().equals(messages.messages())) {
                throw new IllegalStateException("The submission belongs to a different request");
            }
            state.setGiven(messages.messages());
        } else if (state.getPhase() != SopPhase.AWAITING) {
            throw new IllegalStateException("No step is waiting for a tool reply");
        }

        if (submitted) {
            return verify(state, context, input instanceof SopInput.Messages ? null : input);
        }
        SopInput task = input instanceof SopInput.Messages ? brief(state) : input;
        return invoke(
                        executor,
                        task,
                        Handover.class,
                        state,
                        context,
                        work -> state.setSubmission(List.of(text(work.handover()))))
                .concatWith(
                        Flux.defer(
                                () ->
                                        state.getPhase() == SopPhase.RUNNING
                                                ? verify(state, context, null)
                                                : Flux.empty()));
    }

    private Flux<AgentEvent> verify(SopStepRunState state, RuntimeContext context, SopInput reply) {
        if (verifier == null) {
            record(state, true, "", "");
            return Flux.empty();
        }
        return invoke(
                verifier,
                reply == null ? question(state) : reply,
                Verdict.class,
                state,
                context,
                verdict -> record(state, verdict.passed(), verdict.message(), verifier.getName()));
    }

    private <T> Flux<AgentEvent> invoke(
            SopAgent agent,
            SopInput input,
            Class<T> type,
            SopStepRunState state,
            RuntimeContext context,
            Consumer<T> accept) {
        state.setPhase(SopPhase.RUNNING);
        AtomicReference<Msg> result = new AtomicReference<>();
        Runnable restore =
                () -> {
                    if (state.getPhase() == SopPhase.RUNNING) {
                        state.setPhase(
                                input instanceof SopInput.Messages
                                        ? SopPhase.PENDING
                                        : SopPhase.AWAITING);
                    }
                };
        return Flux.defer(() -> agent.streamEvents(input, type, context))
                .<AgentEvent>handle(
                        (event, sink) -> {
                            if (event.getSource() != null && !event.getSource().isBlank()) {
                                sink.next(event);
                                return;
                            }
                            if (event instanceof AgentResultEvent response) {
                                result.set(response.getResult());
                                return;
                            }
                            // Drain the agent stream so the pending request can be saved before we
                            // return.
                            if (event instanceof RequireUserConfirmEvent
                                    || event instanceof RequireExternalExecutionEvent) {
                                state.setPhase(SopPhase.AWAITING);
                            } else if (event instanceof RequestStopEvent
                                    && state.getPhase() == SopPhase.RUNNING) {
                                state.setPhase(SopPhase.PENDING);
                            }
                            sink.next(event);
                        })
                .doOnComplete(() -> settle(state, result.get(), type, accept))
                .doOnError(error -> restore.run())
                .doOnCancel(restore);
    }

    private <T> void settle(SopStepRunState state, Msg reply, Class<T> type, Consumer<T> accept) {
        if (state.getPhase() != SopPhase.RUNNING) {
            return;
        }
        if (reply != null && reply.getGenerateReason() == GenerateReason.INTERRUPTED) {
            state.setSubmission(null);
            state.setPhase(SopPhase.PENDING);
        } else if (reply == null || !reply.hasStructuredData()) {
            String reason =
                    type == Handover.class
                            ? "The executor returned no structured handover."
                            : "The verifier reached no verdict.";
            record(state, false, reason, "sop");
        } else {
            accept.accept(reply.getStructuredData(type));
        }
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
