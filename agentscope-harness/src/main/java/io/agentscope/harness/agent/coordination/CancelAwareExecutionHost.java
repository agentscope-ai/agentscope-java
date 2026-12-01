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
package io.agentscope.harness.agent.coordination;

import io.agentscope.core.agent.AgentExecutionHost;
import io.agentscope.core.agent.ExecutionIdentity;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.state.AgentState;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Execution host that stops a turn when a {@link CancelIntent} applies to it.
 *
 * <p>The check runs at every {@link Boundary}, which is what makes cancellation work when the
 * request was handled by a different instance: the node that owns the run does not need to be told
 * anything — it discovers the intent where it already looks.
 *
 * <p>Boundaries only fire between phases, so a turn blocked inside a long tool call is not
 * interrupted here. Tools that own a blocking wait (the remote subagent call) must also consult the
 * store, which is what {@code AgentSpawnTool} does.
 *
 * <p>Installing this host replaces no existing behaviour: when a delegate is supplied, every other
 * method is forwarded unchanged, so a durable execution host keeps ownership of tool plans,
 * normalization and finalization.
 */
public final class CancelAwareExecutionHost implements AgentExecutionHost {

    private static final Logger log = LoggerFactory.getLogger(CancelAwareExecutionHost.class);

    /**
     * {@link RuntimeContext} key carrying the canonical gate key of the turn. The gateway records
     * it per turn; it is the same key a cancel request is filed under.
     */
    public static final String GATE_KEY_CONTEXT_KEY = "gateKey";

    private final CancelIntentStore store;
    private final AgentExecutionHost delegate;

    public CancelAwareExecutionHost(CancelIntentStore store) {
        this(store, null);
    }

    /**
     * @param store the intent source consulted at every boundary
     * @param delegate the host to forward non-cancel behaviour to, or {@code null}
     */
    public CancelAwareExecutionHost(CancelIntentStore store, AgentExecutionHost delegate) {
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.delegate = delegate;
    }

    /** The host being decorated, or {@code null}. */
    public AgentExecutionHost delegate() {
        return delegate;
    }

    @Override
    public Mono<Void> beforeBoundary(Boundary boundary, RuntimeContext context, AgentState state) {
        Mono<Void> downstream =
                delegate == null ? Mono.empty() : delegate.beforeBoundary(boundary, context, state);
        return downstream.then(Mono.defer(() -> checkCancelled(context)));
    }

    @Override
    public Mono<ToolPlan> prepareTools(
            RuntimeContext context, AgentState state, List<ToolUseBlock> granted) {
        return delegate == null
                ? Mono.just(new ToolPlan(granted, Set.of(), Set.of()))
                : delegate.prepareTools(context, state, granted);
    }

    @Override
    public Mono<ToolResultBlock> normalizeToolResult(
            RuntimeContext context, ToolUseBlock call, ToolResultBlock result) {
        return delegate == null
                ? Mono.just(result)
                : delegate.normalizeToolResult(context, call, result);
    }

    @Override
    public Msg resumeResult() {
        return delegate == null ? null : delegate.resumeResult();
    }

    @Override
    public Mono<Void> finish(
            RuntimeContext context, Msg result, Supplier<Mono<Void>> continuation) {
        return delegate == null
                ? continuation.get()
                : delegate.finish(context, result, continuation);
    }

    private Mono<Void> checkCancelled(RuntimeContext context) {
        String gateKey = gateKey(context);
        if (gateKey == null) {
            return Mono.empty();
        }
        String runId = runId(context);
        return store.find(gateKey)
                .onErrorResume(
                        error -> {
                            // A store blip must not kill a healthy turn; the next boundary retries.
                            log.warn(
                                    "Cancel intent lookup failed for {}: {}",
                                    gateKey,
                                    error.getMessage());
                            return Mono.just(Optional.empty());
                        })
                .flatMap(
                        intent -> {
                            if (intent.isEmpty() || !intent.get().matches(runId)) {
                                return Mono.empty();
                            }
                            log.info(
                                    "Stopping turn for {} at boundary (source={}, runId={})",
                                    gateKey,
                                    intent.get().source(),
                                    runId);
                            // Leave evidence before failing: the caller polls this marker to learn
                            // that the request was acted on, not merely recorded.
                            return store.markConsumed(gateKey, Instant.now())
                                    .onErrorResume(
                                            error -> {
                                                log.warn(
                                                        "Could not record cancel consumption for"
                                                                + " {}: {}",
                                                        gateKey,
                                                        error.getMessage());
                                                return Mono.empty();
                                            })
                                    .then(
                                            Mono.error(
                                                    new TurnCancelledException(
                                                            gateKey, intent.get().source())));
                        });
    }

    /**
     * Gate key of the turn: the gateway records it on the context; a direct caller falls back to the
     * session id, which is the same key single-session deployments use.
     *
     * <p>Single source of truth on purpose. The spawn tool resolves the key a cancel is filed
     * under, and this host resolves the key it reads at each boundary; if the two drifted apart,
     * every stop would be written where nothing looks, with no error to show for it.
     */
    public static String gateKey(RuntimeContext context) {
        if (context == null) {
            return null;
        }
        Object explicit = context.get(GATE_KEY_CONTEXT_KEY);
        if (explicit instanceof String key && !key.isBlank()) {
            return key;
        }
        ExecutionIdentity identity = identity(context);
        if (identity != null && !identity.sessionId().isBlank()) {
            return identity.sessionId();
        }
        String sessionId = context.getSessionId();
        return sessionId == null || sessionId.isBlank() ? null : sessionId;
    }

    /** Run id used as the intent fence; {@code null} when the caller has no identity yet. */
    static String runId(RuntimeContext context) {
        if (context == null) {
            return null;
        }
        ExecutionIdentity identity = identity(context);
        if (identity != null && !identity.runId().isBlank()) {
            return identity.runId();
        }
        return context.getRunId();
    }

    private static ExecutionIdentity identity(RuntimeContext context) {
        Object value = context.get(ExecutionIdentity.CONTEXT_KEY);
        return value instanceof ExecutionIdentity identity ? identity : null;
    }
}
