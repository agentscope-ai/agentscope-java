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
package io.agentscope.core.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionDecision;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** Unit tests for {@link CheckPermissionInput} and {@link MiddlewareChain#buildMono}. */
class CheckPermissionInputAndChainTest {

    @Test
    void checkPermissionInputValidatesToolCallAndNormalizesNullMap() {
        assertThrows(
                NullPointerException.class, () -> new CheckPermissionInput(null, null, Map.of()));

        ToolUseBlock call = ToolUseBlock.builder().id("tc1").name("tool").input(Map.of()).build();
        CheckPermissionInput normalized = new CheckPermissionInput(call, null, null);
        assertSame(call, normalized.toolCall());
        assertNull(normalized.tool());
        assertTrue(normalized.toolInput().isEmpty());

        Map<String, Object> provided = new HashMap<>(Map.of("k", "v"));
        CheckPermissionInput preserved = new CheckPermissionInput(call, null, provided);
        assertSame(provided, preserved.toolInput());
    }

    @Test
    void buildMonoReturnsCoreDirectlyWhenNoMiddlewares() {
        Function<CheckPermissionInput, Mono<PermissionDecision>> core =
                input -> Mono.just(PermissionDecision.allow("core"));

        assertSame(
                core,
                MiddlewareChain.buildMono(
                        null, null, null, MiddlewareBase::onCheckPermission, core));
        assertSame(
                core,
                MiddlewareChain.buildMono(
                        List.of(), null, null, MiddlewareBase::onCheckPermission, core));
    }

    @Test
    void buildMonoWrapsInOnionOrderAndSupportsShortCircuit() {
        List<String> log = new ArrayList<>();
        MiddlewareBase outer =
                new MiddlewareBase() {
                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        log.add("outer_pre");
                        return next.apply(input).doOnNext(d -> log.add("outer_post"));
                    }
                };
        MiddlewareBase inner =
                new MiddlewareBase() {
                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        log.add("inner_pre");
                        return next.apply(input).doOnNext(d -> log.add("inner_post"));
                    }
                };

        ToolUseBlock call = ToolUseBlock.builder().id("tc1").name("tool").input(Map.of()).build();
        CheckPermissionInput input = new CheckPermissionInput(call, null, Map.of());

        PermissionDecision decision =
                MiddlewareChain.buildMono(
                                List.of(outer, inner),
                                null,
                                null,
                                MiddlewareBase::onCheckPermission,
                                ci -> {
                                    log.add("core");
                                    return Mono.just(PermissionDecision.allow("ok"));
                                })
                        .apply(input)
                        .block();

        assertEquals(PermissionBehavior.ALLOW, decision.getBehavior());
        assertEquals(List.of("outer_pre", "inner_pre", "core", "inner_post", "outer_post"), log);

        AtomicBoolean coreCalled = new AtomicBoolean();
        MiddlewareBase blocker =
                new MiddlewareBase() {
                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return Mono.just(PermissionDecision.deny("blocked"));
                    }
                };

        StepVerifier.create(
                        MiddlewareChain.buildMono(
                                        List.of(blocker),
                                        null,
                                        null,
                                        MiddlewareBase::onCheckPermission,
                                        ci -> {
                                            coreCalled.set(true);
                                            return Mono.just(PermissionDecision.allow("ok"));
                                        })
                                .apply(input))
                .expectNextMatches(
                        d ->
                                d.getBehavior() == PermissionBehavior.DENY
                                        && "blocked".equals(d.getMessage()))
                .verifyComplete();
        assertFalse(coreCalled.get());
    }
}
