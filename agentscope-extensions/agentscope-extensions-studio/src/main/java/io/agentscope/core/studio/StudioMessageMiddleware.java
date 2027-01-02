/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.studio;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.middleware.MiddlewareBase;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Forwards each completed agent reply to a Studio run selected from the call's runtime context.
 *
 * <p>Register one instance on each participating agent. Agents can share this middleware
 * and the same registered clients. The application owns registration and shutdown of those
 * clients. A routed agent skips the single-run {@link StudioMessageHook}, including when
 * resolution or delivery fails. WebSocket input and tracing are unaffected.
 */
public final class StudioMessageMiddleware implements MiddlewareBase {
    private static final Logger logger = LoggerFactory.getLogger(StudioMessageMiddleware.class);
    private final Function<RuntimeContext, StudioClient> clientResolver;

    /**
     * Creates a middleware that resolves the Studio client for each reply.
     *
     * @param clientResolver thread-safe lookup returning a registered client or {@code null}
     *     to skip the reply
     */
    public StudioMessageMiddleware(Function<RuntimeContext, StudioClient> clientResolver) {
        this.clientResolver = Objects.requireNonNull(clientResolver, "clientResolver");
    }

    @Override
    public Set<ExtensionPoint> activePoints() {
        return Set.of(ExtensionPoint.ON_AGENT_FINISH);
    }

    /** Waits for delivery without failing the agent call if Studio is unavailable. */
    @Override
    public Mono<Void> onAgentFinish(Agent agent, RuntimeContext ctx, Msg result) {
        return Mono.fromSupplier(() -> clientResolver.apply(ctx))
                .flatMap(client -> client.pushMessage(result))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(
                        error -> {
                            logger.warn("Failed to forward agent reply to Studio", error);
                            return Mono.empty();
                        });
    }
}
