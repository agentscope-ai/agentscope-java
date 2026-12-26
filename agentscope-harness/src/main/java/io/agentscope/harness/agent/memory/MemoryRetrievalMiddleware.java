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
package io.agentscope.harness.agent.memory;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.message.HintBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.context.ContextItem;
import io.agentscope.harness.agent.middleware.HarnessRuntimeMiddleware;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

/** Owns the selector subscription for one reply, independently of background memory writes. */
public final class MemoryRetrievalMiddleware implements HarnessRuntimeMiddleware, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(MemoryRetrievalMiddleware.class);
    private final Disposable.Composite active = Disposables.composite();
    private final MemoryConfig config;
    private final MemoryRetriever retriever;

    public MemoryRetrievalMiddleware(WorkspaceManager workspace, MemoryConfig config) {
        this.config = config;
        this.retriever = new MemoryRetriever(workspace, config);
    }

    private record Reply(
            Agent agent,
            String query,
            Disposable.Swap task,
            AtomicBoolean started,
            AtomicReference<HintBlock> hint) {}

    @Override
    public Set<ExtensionPoint> activePoints() {
        return Set.of(ExtensionPoint.ON_AGENT, ExtensionPoint.ON_SYSTEM_PROMPT);
    }

    @Override
    public Flux<AgentEvent> onAgent(
            Agent agent,
            RuntimeContext rc,
            AgentInput input,
            Function<AgentInput, Flux<AgentEvent>> next) {
        String query =
                input.msgs().stream()
                        .filter(msg -> msg.getRole() == MsgRole.USER)
                        .filter(
                                msg ->
                                        !Boolean.TRUE.equals(
                                                msg.getMetadata().get(Msg.METADATA_SYNTHETIC)))
                        .map(Msg::getTextContent)
                        .collect(Collectors.joining("\n"))
                        .strip();
        return Flux.using(
                Disposables::swap,
                task -> {
                    if (query.isEmpty() || !active.add(task))
                        return next.apply(input).contextWrite(ctx -> ctx.delete(Reply.class));
                    var reply =
                            new Reply(
                                    agent,
                                    query,
                                    task,
                                    new AtomicBoolean(),
                                    new AtomicReference<>());
                    return next.apply(input).contextWrite(ctx -> ctx.put(Reply.class, reply));
                },
                task -> {
                    cancel(task);
                    active.remove(task);
                });
    }

    // At this point the turn has been admitted and its journal and model policy are available.
    // Workspace materials are now available, so the selector can skip visible memory.
    @Override
    public Mono<String> onSystemPrompt(Agent agent, RuntimeContext rc, String prompt) {
        return Mono.deferContextual(
                view -> {
                    Reply reply = current(agent, view);
                    if (reply != null && reply.started().compareAndSet(false, true)) {
                        var recorder = InvocationRecorder.from(rc);
                        // Include workspace reads that precede the recorded selector call.
                        if (recorder != null) recorder.cancelOnFinish(reply.task());
                        if (!reply.task().isDisposed()) reply.task().update(start(reply, rc, view));
                    }
                    return Mono.just(prompt);
                });
    }

    private static Reply current(Agent agent, ContextView view) {
        Reply reply = view.getOrDefault(Reply.class, null);
        return reply != null && reply.agent() == agent ? reply : null;
    }

    private Disposable start(Reply reply, RuntimeContext rc, ContextView view) {
        return Mono.defer(() -> retriever.retrieve(rc, model(reply.agent(), rc), reply.query()))
                .subscribeOn(Schedulers.boundedElastic())
                .contextWrite(
                        Context.of(view).delete(Reply.class).put(AgentBase.RUNTIME_CONTEXT_KEY, rc))
                .subscribe(
                        reply.hint()::set,
                        error ->
                                log.debug(
                                        "Memory retrieval skipped: {}",
                                        error.getClass().getSimpleName()));
    }

    Model model(Agent agent, RuntimeContext rc) {
        if (config.retrievalModel() != null) return config.retrievalModel();
        if (config.model() != null) return config.model();
        return agent instanceof ReActAgent react ? react.getModel(rc) : null;
    }

    /** Consume once as an optional, synthetic reference. USER messages render hints as text. */
    public static Optional<ContextItem> take(Agent agent, ContextView view) {
        Reply reply = current(agent, view);
        if (reply == null || reply.task().isDisposed()) return Optional.empty();
        return Optional.ofNullable(reply.hint().getAndSet(null))
                .map(hint -> new ContextItem("memory", hint.getSource(), hint.getHint()));
    }

    @Override
    public void close() {
        cancel(active);
    }

    private static void cancel(Disposable task) {
        try {
            task.dispose();
        } catch (RuntimeException failure) {
            log.warn("Failed to cancel memory retrieval", failure);
        }
    }
}
