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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase.ExtensionPoint;
import io.agentscope.core.permission.PermissionDecision;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Unit tests for both dimensions of {@link ActivePointsResolver}: middleware → points
 * ({@code resolve}/{@code infer}) and points → middleware ({@code middlewaresAt}/{@code
 * groupByPoint}).
 */
class ActivePointsResolverTest {

    /** Implements exactly the reasoning hook; undeclared. */
    private static final class ReasoningOnly implements MiddlewareBase {
        @Override
        public Flux<AgentEvent> onReasoning(
                Agent agent,
                RuntimeContext ctx,
                ReasoningInput input,
                Function<ReasoningInput, Flux<AgentEvent>> next) {
            return next.apply(input);
        }
    }

    /** Implements the reasoning hook but declares only ON_AGENT — the declaration wins. */
    private static final class DeclaredElsewhere implements MiddlewareBase {
        @Override
        public Set<ExtensionPoint> activePoints() {
            return EnumSet.of(ExtensionPoint.ON_AGENT);
        }

        @Override
        public Flux<AgentEvent> onReasoning(
                Agent agent,
                RuntimeContext ctx,
                ReasoningInput input,
                Function<ReasoningInput, Flux<AgentEvent>> next) {
            return next.apply(input);
        }
    }

    @Test
    void inferReturnsExactlyImplementedHooks() {
        assertEquals(
                EnumSet.of(ExtensionPoint.ON_REASONING),
                ActivePointsResolver.infer(ReasoningOnly.class));
        assertTrue(
                ActivePointsResolver.infer(new MiddlewareBase() {}.getClass()).isEmpty(),
                "a middleware implementing no hooks infers an empty set");
    }

    @Test
    void resolveExplicitDeclarationBeatsInference() {
        assertEquals(
                EnumSet.of(ExtensionPoint.ON_REASONING),
                ActivePointsResolver.infer(DeclaredElsewhere.class));
        assertEquals(
                EnumSet.of(ExtensionPoint.ON_AGENT),
                ActivePointsResolver.resolve(new DeclaredElsewhere()));
    }

    @Test
    void middlewaresAtFiltersByPointPreservingSuppliedOrder() {
        ReasoningOnly reasoning = new ReasoningOnly();
        DeclaredElsewhere declared = new DeclaredElsewhere();
        MiddlewareBase bare = new MiddlewareBase() {};
        List<MiddlewareBase> candidates = List.of(declared, reasoning, bare);

        assertEquals(
                List.of(reasoning),
                ActivePointsResolver.middlewaresAt(ExtensionPoint.ON_REASONING, () -> candidates));
        assertEquals(
                List.of(declared),
                ActivePointsResolver.middlewaresAt(ExtensionPoint.ON_AGENT, () -> candidates));
        assertTrue(
                ActivePointsResolver.middlewaresAt(
                                ExtensionPoint.ON_SYSTEM_PROMPT, () -> candidates)
                        .isEmpty());

        assertThrows(
                UnsupportedOperationException.class,
                () ->
                        ActivePointsResolver.middlewaresAt(
                                        ExtensionPoint.ON_REASONING, () -> candidates)
                                .add(reasoning),
                "the filtered result must be unmodifiable");
    }

    @Test
    void groupByPointProducesUnmodifiableGrouping() {
        ReasoningOnly reasoning = new ReasoningOnly();
        DeclaredElsewhere declared = new DeclaredElsewhere();
        Map<ExtensionPoint, List<MiddlewareBase>> grouped =
                ActivePointsResolver.groupByPoint(List.of(declared, reasoning));

        assertEquals(List.of(reasoning), grouped.get(ExtensionPoint.ON_REASONING));
        assertEquals(List.of(declared), grouped.get(ExtensionPoint.ON_AGENT));
        assertNull(grouped.get(ExtensionPoint.ON_SYSTEM_PROMPT), "empty points are absent");
        assertThrows(
                UnsupportedOperationException.class,
                () -> grouped.put(ExtensionPoint.ON_ACTING, List.of()),
                "the grouping must be unmodifiable");
        assertThrows(
                UnsupportedOperationException.class,
                () -> grouped.get(ExtensionPoint.ON_REASONING).add(reasoning),
                "participant lists must be unmodifiable");
    }

    @Test
    void eventNotificationIsInferredAndExplicitOptOutWins() {
        MiddlewareBase observer =
                new MiddlewareBase() {
                    @Override
                    public void onAgentEvent(Agent agent, RuntimeContext ctx, AgentEvent event) {}
                };
        MiddlewareBase optedOut =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return Set.of();
                    }

                    @Override
                    public void onAgentEvent(Agent agent, RuntimeContext ctx, AgentEvent event) {}
                };
        assertEquals(Set.of(ExtensionPoint.ON_AGENT_EVENT), ActivePointsResolver.resolve(observer));
        assertEquals(
                Set.of(ExtensionPoint.ON_AGENT_EVENT),
                ActivePointsResolver.infer(optedOut.getClass()));
        assertTrue(ActivePointsResolver.resolve(optedOut).isEmpty());
        assertEquals(
                List.of(observer),
                ActivePointsResolver.groupByPoint(List.of(optedOut, observer))
                        .get(ExtensionPoint.ON_AGENT_EVENT));
    }

    @Test
    void checkPermissionHookIsInferredAndExplicitOptOutWins() {
        MiddlewareBase inferred =
                new MiddlewareBase() {
                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return next.apply(input);
                    }
                };
        MiddlewareBase optedOut =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.noneOf(ExtensionPoint.class);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return next.apply(input);
                    }
                };

        assertEquals(
                Set.of(ExtensionPoint.ON_CHECK_PERMISSION), ActivePointsResolver.resolve(inferred));
        assertEquals(
                Set.of(ExtensionPoint.ON_CHECK_PERMISSION),
                ActivePointsResolver.infer(optedOut.getClass()));
        assertTrue(ActivePointsResolver.resolve(optedOut).isEmpty());
        assertEquals(
                List.of(inferred),
                ActivePointsResolver.groupByPoint(List.of(optedOut, inferred))
                        .get(ExtensionPoint.ON_CHECK_PERMISSION));
    }

    @Test
    void finalAnswerPointNeedsTheImplementedHookBesidesTheDeclaration() {
        // Declares every point, as written before ON_FINAL_ANSWER existed, but is no gate.
        MiddlewareBase blanket =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.allOf(ExtensionPoint.class);
                    }
                };
        // Declares the point alone, with no gate logic behind it.
        MiddlewareBase declaredOnly =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_AGENT, ExtensionPoint.ON_FINAL_ANSWER);
                    }
                };
        // A real gate: the hook is implemented and the point is declared.
        MiddlewareBase gate =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_FINAL_ANSWER);
                    }

                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        return Mono.just(FinalAnswerDecision.accept());
                    }
                };
        // Implements the hook but opts the point out: the declaration still wins.
        MiddlewareBase optedOut =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_AGENT);
                    }

                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        return Mono.just(FinalAnswerDecision.accept());
                    }
                };

        assertFalse(
                ActivePointsResolver.resolve(blanket).contains(ExtensionPoint.ON_FINAL_ANSWER),
                "a blanket declaration written before this point existed never reaches it");
        assertEquals(
                EnumSet.of(ExtensionPoint.ON_AGENT), ActivePointsResolver.resolve(declaredOnly));
        assertEquals(
                EnumSet.of(ExtensionPoint.ON_FINAL_ANSWER), ActivePointsResolver.resolve(gate));
        assertEquals(EnumSet.of(ExtensionPoint.ON_AGENT), ActivePointsResolver.resolve(optedOut));

        List<MiddlewareBase> candidates = List.of(blanket, declaredOnly, gate, optedOut);
        assertEquals(
                List.of(gate),
                ActivePointsResolver.middlewaresAt(
                        ExtensionPoint.ON_FINAL_ANSWER, () -> candidates),
                "the gate chain holds implemented gates only");
        assertEquals(
                List.of(blanket, declaredOnly, optedOut),
                ActivePointsResolver.groupByPoint(candidates).get(ExtensionPoint.ON_AGENT),
                "every other point keeps resolving as declared");
    }

    @Test
    void nullArgumentsFailFast() {
        assertThrows(NullPointerException.class, () -> ActivePointsResolver.resolve(null));
        assertThrows(
                NullPointerException.class,
                () -> ActivePointsResolver.middlewaresAt(ExtensionPoint.ON_REASONING, null));
        assertThrows(
                NullPointerException.class,
                () -> ActivePointsResolver.middlewaresAt(null, List::of));
        assertThrows(
                NullPointerException.class,
                () -> ActivePointsResolver.middlewaresAt(ExtensionPoint.ON_REASONING, () -> null));
        assertThrows(NullPointerException.class, () -> ActivePointsResolver.groupByPoint(null));
    }
}
