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
package io.agentscope.core.agent;

import io.agentscope.core.interruption.InterruptControl;
import io.agentscope.core.interruption.InterruptSource;
import io.agentscope.core.message.Msg;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

/** Runtime-only control for one execution; never stored in conversation state. */
public final class RunControl {
    static final Object CONTEXT_KEY = new Object();
    private final String agentId;
    private final String runId;
    private final InterruptControl interruption = new InterruptControl();
    private final Sinks.Empty<Void> cancellation = Sinks.empty();
    private final Sinks.One<AgentRun.Status> termination = Sinks.one();
    private final Sinks.One<RunOutcome> outcome = Sinks.one();
    private RunOutcome result;
    private volatile AgentRun.Status status = AgentRun.Status.CREATED;

    public RunControl(String agentId) {
        this(agentId, null);
    }

    public RunControl(String agentId, String runId) {
        this.agentId = agentId;
        this.runId = runId == null || runId.isBlank() ? RuntimeContext.generateRunId() : runId;
    }

    /** Same identifier used by AgentRun and the native SessionEvent executionRunId. */
    public String runId() {
        return runId;
    }

    /** Runtime propagation; nested calls without this control allocate their own run. */
    public static RunControl current(ContextView context, String agentId) {
        RunControl control = context.getOrDefault(CONTEXT_KEY, null);
        return control != null && control.belongsTo(agentId) ? control : null;
    }

    public Context attach(Context context) {
        return context.put(CONTEXT_KEY, this);
    }

    boolean belongsTo(String id) {
        return agentId.equals(id);
    }

    public AgentRun.Status status() {
        return status;
    }

    public InterruptControl interruption() {
        return interruption;
    }

    synchronized boolean queue() {
        if (status != AgentRun.Status.CREATED) {
            return false;
        }
        status = AgentRun.Status.QUEUED;
        return true;
    }

    synchronized boolean start() {
        if (status.isTerminal()) {
            return false;
        }
        status = AgentRun.Status.RUNNING;
        return true;
    }

    /** Cancel this execution immediately, including before subscription or while queued. */
    public boolean cancel() {
        synchronized (this) {
            if (status.isTerminal()) {
                return false;
            }
            status = AgentRun.Status.CANCELLED;
        }
        cancellation.tryEmitEmpty();
        outcome.tryEmitValue(new RunOutcome(RunOutcome.Status.CANCELLED, "cancelled"));
        termination.tryEmitValue(AgentRun.Status.CANCELLED);
        return true;
    }

    /** Running calls interrupt cooperatively; calls not yet admitted are cancelled. */
    public boolean interrupt(InterruptSource source, Msg message) {
        synchronized (this) {
            if (status.isTerminal()) {
                return false;
            }
            if (status == AgentRun.Status.RUNNING) {
                interruption.trigger(source, message);
                return true;
            }
        }
        return cancel();
    }

    synchronized void result(RunOutcome value) {
        if (!status.isTerminal()) result = value;
    }

    /** A cooperative user cancellation arrives as an error after recovery has settled. */
    public void finishError(Throwable error) {
        finish(isUserCancellation(error) ? AgentRun.Status.CANCELLED : AgentRun.Status.FAILED);
    }

    boolean isUserCancellation(Throwable error) {
        return userCancellation(error) != null;
    }

    // Tracers may bridge a completion stage. Other wrappers can represent a new failure.
    AgentBase.UserCancellation userCancellation(Throwable error) {
        while (error instanceof CompletionException) {
            error = error.getCause();
        }
        return error instanceof AgentBase.UserCancellation signal && signal.owner == interruption
                ? signal
                : null;
    }

    public void finish(AgentRun.Status terminal) {
        if (!terminal.isTerminal()) throw new IllegalArgumentException("Expected terminal status");
        RunOutcome completed;
        synchronized (this) {
            if (status.isTerminal()) {
                return;
            }
            status = terminal;
            completed =
                    terminal == AgentRun.Status.COMPLETED
                            ? result == null
                                    ? new RunOutcome(RunOutcome.Status.COMPLETED, null)
                                    : result
                            : new RunOutcome(
                                    terminal == AgentRun.Status.CANCELLED
                                            ? RunOutcome.Status.CANCELLED
                                            : RunOutcome.Status.FAILED,
                                    terminal == AgentRun.Status.CANCELLED
                                            ? "cancelled"
                                            : "execution_failed");
        }
        outcome.tryEmitValue(completed);
        termination.tryEmitValue(terminal);
    }

    /** Cancel upstream first, then report cancellation instead of a successful empty completion. */
    <T> Flux<T> guard(Publisher<T> source) {
        return Flux.from(source)
                .takeUntilOther(cancellation.asMono())
                .concatWith(
                        Mono.defer(
                                () ->
                                        status == AgentRun.Status.CANCELLED
                                                ? Mono.error(
                                                        new CancellationException(
                                                                "Agent run cancelled"))
                                                : Mono.empty()));
    }

    public Mono<AgentRun.Status> termination() {
        return termination.asMono();
    }

    public Mono<RunOutcome> outcome() {
        return outcome.asMono();
    }
}
