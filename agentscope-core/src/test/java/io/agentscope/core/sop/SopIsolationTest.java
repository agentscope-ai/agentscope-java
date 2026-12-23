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
import static io.agentscope.core.sop.SopAgentResumeTest.model;
import static io.agentscope.core.sop.SopAgentResumeTest.report;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopStepRunState;
import io.agentscope.core.util.MessageUtils;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class SopIsolationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final RuntimeContext context =
            RuntimeContext.builder().userId("alice").sessionId("report").build();
    private final RuntimeContext helperContext =
            RuntimeContext.builder(context).sessionId("preflight").build();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void interruptingAQueuedRunLeavesTheActiveRunAlone(boolean direct) {
        var entered = Sinks.<Void>empty();
        var release = Sinks.<Void>empty();
        var gate =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onReasoning(
                            Agent agent,
                            RuntimeContext ctx,
                            ReasoningInput input,
                            Function<ReasoningInput, Flux<AgentEvent>> next) {
                        entered.tryEmitEmpty();
                        return release.asMono().thenMany(Flux.defer(() -> next.apply(input)));
                    }
                };
        var writer = answer("{\"handover\":\"draft\"}");
        try (var agent =
                ReActAgent.builder().name("writer").model(writer).middleware(gate).build()) {
            var sop = report(agent);
            var active = new SopEngine(sop);
            var queued = new SopEngine(sop);
            var step = sop.steps().get(0);
            var state = new SopStepRunState();
            var request = new SopInput.Messages(List.of());
            var run =
                    direct
                            ? step.streamEvents(request, state, context)
                            : queued.streamEvents(context);
            var stop = new SopInput.Interrupt();
            var first = active.streamEvents(context).then().toFuture();
            entered.asMono().block(TIMEOUT);
            var second = run.then().toFuture();
            try {
                var interrupt =
                        direct
                                ? step.streamEvents(stop, state, context)
                                : queued.streamEvents(stop, context);
                interrupt.blockLast(TIMEOUT);
                Mono.fromFuture(second).block(TIMEOUT);
            } finally {
                release.tryEmitEmpty();
            }
            Mono.fromFuture(first).block(TIMEOUT);

            assertEquals(SopPhase.COMPLETED, active.phase());
            assertEquals(SopPhase.PENDING, direct ? state.getPhase() : queued.phase());
            assertEquals(1, writer.getCallCount());
            run.blockLast(TIMEOUT);
            assertEquals(SopPhase.COMPLETED, direct ? state.getPhase() : queued.phase());
            assertEquals(2, writer.getCallCount());
        }
    }

    @Test
    void directReplyFromThePromptListenerOwnsTheRestOfTheStep() {
        try (var agent = withLookup("reader").build()) {
            var step = report(agent).steps().get(0);
            var state = new SopStepRunState();
            step.streamEvents(new SopInput.Messages(List.of()), state, context)
                    .ofType(RequireExternalExecutionEvent.class)
                    .concatMap(
                            prompt ->
                                    step.streamEvents(
                                            answerRequest(List.of(prompt), false, "record"),
                                            state,
                                            context))
                    .blockLast(TIMEOUT);

            assertEquals(SopPhase.COMPLETED, state.getPhase());
            assertEquals(1, state.getVerifications().size());
            assertEquals(
                    List.of(TextBlock.builder().text("record").build()), state.getSubmission());
        }
    }

    @Test
    void interruptAtAgentStartClosesTheEventPairWithoutConsumingTheApproval() {
        var lookups = new AtomicInteger();
        var reader = model(false);
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(reader)
                        .toolkit(localLookup(true, false, lookups))
                        .build()) {
            var engine = new SopEngine(report(agent));
            var prompt = engine.streamEvents(context).collectList().block(TIMEOUT);
            var approval = answerRequest(prompt, true, "record");
            var pending = engine.state().steps().get(0).getPendingReply();
            var stop = engine.streamEvents(new SopInput.Interrupt(), context);
            var events =
                    engine.streamEvents(approval, context)
                            .flatMapSequential(
                                    event ->
                                            event instanceof AgentStartEvent
                                                    ? stop.concatWithValues(event)
                                                    : Flux.just(event))
                            .collectList()
                            .block(TIMEOUT);

            assertEquals(4, events.size());
            var start = assertInstanceOf(AgentStartEvent.class, events.get(1));
            var end = assertInstanceOf(AgentEndEvent.class, events.get(2));
            assertEquals(start.getReplyId(), end.getReplyId());
            assertNotNull(start.getExecution());
            assertEquals(start.getExecution(), end.getExecution());
            assertEquals(SopPhase.AWAITING, engine.phase());
            assertEquals(pending, engine.state().steps().get(0).getPendingReply());
            assertEquals(0, lookups.get());
            assertEquals(1, reader.getCallCount());

            engine.streamEvents(approval, context).blockLast(TIMEOUT);
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(1, lookups.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retriesAndSuccessiveStepsHaveDistinctJournalRuns(boolean retry) {
        var host = RuntimeContext.builder(context).runId("host-run").build();
        var writer = answer("{\"handover\":\"draft\"}");
        var reviewer = answer("{\"passed\":false,\"message\":\"revise\"}");
        var journal = new InMemoryThreadJournalStore();
        try (var agent =
                        ReActAgent.builder()
                                .name("writer")
                                .model(writer)
                                .threadJournalStore(journal)
                                .build();
                var judge =
                        ReActAgent.builder()
                                .name("judge")
                                .model(reviewer)
                                .threadJournalStore(journal)
                                .build()) {
            var executor = SopAgent.from(agent);
            var draft =
                    new SopStep("Draft", "Write", executor, retry ? SopAgent.from(judge) : null, 2);
            var edit = new SopStep("Edit", "Edit", executor);
            var engine =
                    new SopEngine(new Sop("report", retry ? List.of(draft) : List.of(draft, edit)));

            engine.streamEvents(host).blockLast(TIMEOUT);

            assertEquals(retry ? SopPhase.FAILED : SopPhase.COMPLETED, engine.phase());
            assertEquals(2, writer.getCallCount());
            assertEquals(retry ? 2 : 0, reviewer.getCallCount());
            var log = agent.threadJournal(host);
            var runs = new HashSet<String>();
            for (var event : log.scanMetadata(0, log.head().seq())) {
                runs.add(event.executionRunId());
            }
            assertEquals(2, runs.size());
        }
    }

    @Test
    void aNestedToolRequestDoesNotParkTheOuterStep() {
        var draft = answer("{\"handover\":\"draft\"}");
        try (var helper = withLookup("helper").build();
                var writer =
                        ReActAgent.builder()
                                .name("writer")
                                .model(draft)
                                .middleware(preflight(helper))
                                .build()) {
            var engine = new SopEngine(report(writer));
            engine.streamEvents(context).blockLast(TIMEOUT);

            var history = helper.getAgentState(helperContext).getContext();
            assertEquals(1, MessageUtils.pendingToolUseIds(history).size());
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertNull(engine.state().steps().get(0).getPendingReply());
        }
    }

    @Test
    void middlewareReusingTheSameAgentInAnotherSessionGetsItsOwnRun() {
        var runs = new HashSet<String>();
        var preflight =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext ctx,
                            AgentInput input,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        runs.add(ctx.getRunId());
                        if (helperContext.getSessionId().equals(ctx.getSessionId()))
                            return next.apply(input);
                        return ((ReActAgent) agent)
                                .streamEvents(
                                        List.of(new UserMessage("check")),
                                        Handover.class,
                                        helperContext)
                                .thenMany(Flux.defer(() -> next.apply(input)));
                    }
                };
        try (var agent =
                ReActAgent.builder()
                        .name("writer")
                        .middleware(preflight)
                        .model(answer("{\"handover\":\"draft\"}"))
                        .build()) {
            var engine = new SopEngine(report(agent));
            engine.streamEvents(context).blockLast(TIMEOUT);
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(2, runs.size());
        }
    }

    @Test
    void anOuterToolReplyDoesNotReachTheNestedAgent() {
        var checks = answer("{\"passed\":true}");
        try (var helper = ReActAgent.builder().name("helper").model(checks).build();
                var reader = withLookup("reader").middleware(preflight(helper)).build()) {
            var engine = new SopEngine(report(reader));
            var events = engine.streamEvents(context).collectList().block(TIMEOUT);
            assertEquals(SopPhase.AWAITING, engine.phase());
            var reply = answerRequest(events, false, "record");
            engine.streamEvents(reply, context).blockLast(TIMEOUT);

            assertEquals(2, checks.getCallCount());
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(
                    List.of(TextBlock.builder().text("record").build()),
                    engine.state().steps().get(0).getSubmission());
        }
    }

    private static ReActAgent.Builder withLookup(String name) {
        return ReActAgent.builder().name(name).model(model(true)).toolkit(externalLookup());
    }

    private MiddlewareBase preflight(ReActAgent helper) {
        return new MiddlewareBase() {
            @Override
            public Flux<AgentEvent> onAgent(
                    Agent agent,
                    RuntimeContext ctx,
                    AgentInput input,
                    Function<AgentInput, Flux<AgentEvent>> next) {
                return helper.streamEvents(
                                List.of(new UserMessage("check")), Verdict.class, helperContext)
                        .thenMany(Flux.defer(() -> next.apply(input)));
            }
        };
    }

    private static MockModel answer(String json) {
        return new MockModel(json) {
            @Override
            public boolean supportsNativeStructuredOutput() {
                return true;
            }
        };
    }
}
