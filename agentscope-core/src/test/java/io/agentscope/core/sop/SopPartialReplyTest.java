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

import static io.agentscope.core.sop.SopAgentResumeTest.answerRequest;
import static io.agentscope.core.sop.SopAgentResumeTest.externalLookup;
import static io.agentscope.core.sop.SopAgentResumeTest.localLookup;
import static io.agentscope.core.sop.SopAgentResumeTest.report;
import static io.agentscope.core.sop.SopAgentResumeTest.twoToolModel;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.ThreadCheckpoints;
import io.agentscope.core.journal.ThreadInteractions;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopRunState;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class SopPartialReplyTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final RuntimeContext context =
            RuntimeContext.builder().userId("alice").sessionId("report").build();
    private final SopInput request =
            new SopInput.Messages(List.of(new UserMessage("Read two records")));
    private final AtomicInteger lookups = new AtomicInteger();

    @ParameterizedTest
    @CsvSource({"true,false", "false,false", "true,true", "false,true"})
    void failedFollowUpPromptCanBeReissuedWithoutReplayingTheFirstReply(
            boolean local, boolean interrupt) {
        var key = new ThreadKey("alice", "reader", "report", "main");
        var log = spy(new InMemoryThreadJournalStore().open(key, context));
        try (var agent = reader(local).threadJournalStore((ignored, ctx) -> log).build()) {
            var sop = report(agent);
            var engine = new SopEngine(sop);
            var prompts = engine.streamEvents(request, context).collectList().block(TIMEOUT);
            var first = answerRequest(prompts, local, "first");
            var originalId = engine.state().steps().get(0).getPendingReply().replyId();

            // The first decision commits. Fail only the next request for the remaining tool.
            var failure = new IllegalStateException("Cannot save the second prompt");
            doThrow(failure)
                    .doCallRealMethod()
                    .when(log)
                    .commit(
                            any(),
                            anyString(),
                            anyLong(),
                            argThat(
                                    batch ->
                                            batch.stream()
                                                    .anyMatch(
                                                            e ->
                                                                    e.type()
                                                                            .equals(
                                                                                    "interaction/requested"))));
            StepVerifier.create(engine.streamEvents(first, context).then())
                    .expectErrorSatisfies(
                            error -> {
                                while (error.getCause() != null) error = error.getCause();
                                assertSame(failure, error);
                            })
                    .verify(TIMEOUT);
            assertEquals(Set.of("call-2"), ThreadInteractions.pending(log).keySet());
            assertEquals(SopPhase.PENDING, engine.phase());
            agent.clearStateCache();
            var codec = JsonUtils.getJsonCodec();
            var saved = codec.fromJson(codec.toJson(engine.state()), SopRunState.class);
            var restored = new SopEngine(sop, saved);
            if (interrupt) {
                restored.streamEvents(context)
                        .doOnNext(
                                event -> {
                                    if (event instanceof AgentStartEvent) {
                                        StepVerifier.create(
                                                        restored.streamEvents(
                                                                new SopInput.Interrupt(), context))
                                                .verifyComplete();
                                    }
                                })
                        .blockLast(TIMEOUT);
                assertEquals(SopPhase.PENDING, restored.phase());
                assertTrue(restored.state().steps().get(0).isAgentPaused());
                assertEquals(Set.of("call-2"), ThreadInteractions.pending(log).keySet());
            }
            var events = restored.streamEvents(context).collectList().block(TIMEOUT);
            assertEquals(SopPhase.AWAITING, restored.phase());
            var step = restored.state().steps().get(0);
            assertTrue(step.getVerifications().isEmpty());
            assertNotEquals(originalId, step.getPendingReply().replyId());
            assertEquals(Set.of("call-2"), ThreadInteractions.pending(log).keySet());
            assertEquals(0, lookups.get());
            StepVerifier.create(restored.streamEvents(first, context).then())
                    .verifyError(IllegalStateException.class);
            var second = answerRequest(events, local, "second");
            StepVerifier.create(restored.streamEvents(second, context).then()).verifyComplete();
            assertEquals(SopPhase.COMPLETED, restored.phase());
            assertEquals(local ? 2 : 0, lookups.get());
            var results =
                    agent.getAgentState(context).getContext().stream()
                            .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                            .filter(r -> "lookup".equals(r.getName()))
                            .toList();
            assertEquals(
                    List.of("call-1", "call-2"),
                    results.stream().map(ToolResultBlock::getId).sorted().toList());
            assertTrue(results.stream().allMatch(r -> r.getState() == ToolResultState.SUCCESS));
            assertTrue(ThreadInteractions.pending(log).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void interruptingAResumedPartialBatchClosesTheOutstandingInteraction(boolean local) {
        var guard =
                new MiddlewareBase() {
                    private int calls;

                    @Override
                    public Flux<AgentEvent> onActing(
                            Agent agent,
                            RuntimeContext ctx,
                            ActingInput input,
                            Function<ActingInput, Flux<AgentEvent>> next) {
                        // Pause after the first reply, then interrupt before the next prompt.
                        if (++calls == 2) return Flux.just(new RequestStopEvent("pause"));
                        if (calls == 3) ((ReActAgent) agent).interrupt(ctx);
                        return next.apply(input);
                    }
                };
        try (var agent =
                reader(local)
                        .middleware(guard)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var sop = report(agent);
            var engine = new SopEngine(sop);
            var prompts = engine.streamEvents(request, context).collectList().block(TIMEOUT);
            var first = answerRequest(prompts, local, "first");
            StepVerifier.create(engine.streamEvents(first, context).then()).verifyComplete();
            var log = agent.threadJournal(context);
            assertEquals(Set.of("call-2"), ThreadInteractions.pending(log).keySet());
            long before = log.head().seq();
            agent.clearStateCache();
            var restored = new SopEngine(sop, engine.state());
            StepVerifier.create(restored.streamEvents(context).then()).verifyComplete();
            assertEquals(SopPhase.PENDING, restored.phase());
            assertTrue(restored.state().steps().get(0).getVerifications().isEmpty());
            assertEquals(0, lookups.get());
            assertTrue(ThreadInteractions.pending(log).isEmpty());
            // The first call may still await execution, but its approval was already recorded.
            var closed = new ArrayList<>();
            for (var event : log.scanMetadata(before, log.head().seq())) {
                if (event.type().equals("interaction/resolved")) {
                    closed.add(event.data().get("requestId"));
                    assertEquals(
                            local ? "confirmation" : "external_execution",
                            event.data().get("kind"));
                }
            }
            assertEquals(List.of("call-2"), closed);
            assertNotNull(ThreadCheckpoints.exportSnapshot(log).state());
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = PermissionBehavior.class,
            names = {"ALLOW", "DENY"})
    void aRememberedRuleResolvesTheOtherConfirmationInTheJournal(PermissionBehavior rule) {
        var permissions =
                PermissionContextState.builder()
                        .addDenyRule(
                                "other",
                                new PermissionRule(
                                        "other", null, PermissionBehavior.DENY, "userSettings"))
                        .build();
        try (var agent =
                reader(true)
                        .permissionContext(permissions)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .build()) {
            var engine = new SopEngine(report(agent));
            var prompt =
                    engine.streamEvents(request, context)
                            .ofType(RequireUserConfirmEvent.class)
                            .blockLast(TIMEOUT);
            assertEquals(2, prompt.getToolCalls().size());
            var decision =
                    new ConfirmResult(
                            true,
                            prompt.getToolCalls().get(0),
                            List.of(new PermissionRule("lookup", null, rule, "userSettings")));
            var reply = new SopInput.Confirmations(prompt.getReplyId(), List.of(decision));
            StepVerifier.create(engine.streamEvents(reply, context).then()).verifyComplete();
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(rule == PermissionBehavior.ALLOW ? 2 : 1, lookups.get());
            var log = agent.threadJournal(context);
            assertTrue(ThreadInteractions.pending(log).isEmpty());
            assertNotNull(ThreadCheckpoints.exportSnapshot(log).state());
        }
    }

    private ReActAgent.Builder reader(boolean local) {
        return ReActAgent.builder()
                .name("reader")
                .model(twoToolModel("lookup"))
                .toolkit(local ? localLookup(true, false, lookups) : externalLookup());
    }
}
