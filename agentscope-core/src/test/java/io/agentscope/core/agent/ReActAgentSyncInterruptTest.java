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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.FinishedReason;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

/** Covers in-flight interruption and normal completion at the model-event boundary. */
class ReActAgentSyncInterruptTest {

    @Test
    void chunksReachTheConsumerInOrderWhenNothingInterrupts() {
        List<AgentEvent> events =
                run(new MultiChunkModel(List.of("one", "two", "three")), List.of());

        assertEquals(
                "onetwothree",
                deltas(events),
                "removing the per-chunk Mono must not reorder, drop or duplicate chunks");
    }

    @Test
    void interruptBetweenChunksStopsTheStreamAtTheChunkInFlight() {
        List<AgentEvent> events =
                run(
                        new MultiChunkModel(List.of("alpha", "beta", "gamma")),
                        List.of(new InterruptOnFirstChunk()));

        assertEquals(
                "alpha",
                deltas(events),
                "an interrupt must land before the next chunk, not after the whole response");
        assertTrue(
                events.stream()
                        .filter(AgentResultEvent.class::isInstance)
                        .map(AgentResultEvent.class::cast)
                        .anyMatch(
                                e ->
                                        e.getResult() != null
                                                && e.getResult().getGenerateReason()
                                                        == GenerateReason.INTERRUPTED),
                "the interrupted run must report INTERRUPTED");
        assertEquals(
                FinishedReason.INTERRUPTED,
                modelCallEnd(events).getFinishedReason(),
                "an interrupted model call must still close with an INTERRUPTED terminal event");
    }

    @Test
    void interruptReportsInterruptedOnModelCallEndAndPartialMessageForBothEntryPoints() {
        List<AgentEvent> events =
                run(
                        new MultiChunkModel(List.of("alpha", "beta", "gamma")),
                        List.of(new InterruptOnFirstChunk()));
        assertEquals(FinishedReason.INTERRUPTED, modelCallEnd(events).getFinishedReason());

        ReActAgent agent =
                buildAgent(
                        new MultiChunkModel(List.of("alpha", "beta", "gamma")),
                        List.of(new InterruptOnFirstChunk()));
        Msg result = agent.call(List.of(userMsg("go"))).block(Duration.ofSeconds(10));

        assertNotNull(result);
        assertEquals(GenerateReason.INTERRUPTED, result.getGenerateReason());
        Msg partial =
                agent.getAgentState().getContext().stream()
                        .filter(
                                m ->
                                        m.getRole() == MsgRole.ASSISTANT
                                                && "alpha".equals(m.getTextContent()))
                        .findFirst()
                        .orElseThrow();
        assertEquals("interrupted", partial.getMetadata().get(MessageMetadataKeys.FINISHED_REASON));
    }

    @Test
    void interruptCancelsIdleModelAndClosesModelCall() {
        AtomicBoolean cancelled = new AtomicBoolean();
        ChatModelBase model =
                new MultiChunkModel(List.of("partial")) {
                    @Override
                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return super.doStream(messages, tools, options)
                                .concatWith(Flux.never())
                                .doOnCancel(() -> cancelled.set(true));
                    }
                };
        try (ReActAgent agent = buildAgent(model, List.of(new InterruptOnFirstChunk()))) {
            List<AgentEvent> events =
                    agent.streamEvents(userMsg("go")).collectList().block(Duration.ofSeconds(2));

            assertTrue(cancelled.get(), "the upstream model must be cancelled");
            assertEquals("partial", deltas(events));
            assertEquals(FinishedReason.INTERRUPTED, modelCallEnd(events).getFinishedReason());
        }
    }

    @Test
    void interruptCancelsModelBeforeFirstChunk() throws Exception {
        var subscribed = new CountDownLatch(1);
        var cancelled = new AtomicBoolean();
        ChatModelBase model =
                new MultiChunkModel(List.of()) {
                    @Override
                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.<ChatResponse>never()
                                .doOnSubscribe(ignored -> subscribed.countDown())
                                .doOnCancel(() -> cancelled.set(true));
                    }
                };
        var context = RuntimeContext.builder().sessionId("before-first-chunk").build();
        try (ReActAgent agent = buildAgent(model, List.of())) {
            var result = agent.streamEvents(userMsg("go"), context).collectList().toFuture();
            try {
                assertTrue(subscribed.await(5, TimeUnit.SECONDS));
                agent.interrupt(context);
                List<AgentEvent> events = result.get(5, TimeUnit.SECONDS);
                assertTrue(cancelled.get());
                assertEquals("", deltas(events));
                assertEquals(FinishedReason.INTERRUPTED, modelCallEnd(events).getFinishedReason());
            } finally {
                result.cancel(true);
            }
        }
    }

    @Test
    void completedProviderKeepsItsFinishReasonWhenCleanupInterrupts() {
        var agentRef = new AtomicReference<ReActAgent>();
        var context = RuntimeContext.builder().sessionId("completed-provider").build();
        var model =
                new MultiChunkModel(List.of("done"), "stop") {
                    @Override
                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return super.doStream(messages, tools, options)
                                .doFinally(
                                        signal -> {
                                            if (signal == SignalType.ON_COMPLETE)
                                                agentRef.get().interrupt(context);
                                        });
                    }
                };
        try (ReActAgent agent = buildAgent(model, List.of())) {
            agentRef.set(agent);
            List<AgentEvent> events =
                    agent.streamEvents(userMsg("go"), context)
                            .collectList()
                            .block(Duration.ofSeconds(5));
            assertEquals(FinishedReason.COMPLETED, modelCallEnd(events).getFinishedReason());
        }
    }

    @Test
    void cancellingModelFromMiddlewareMarksPartialReply() {
        MiddlewareBase stopAfterText =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onModelCall(
                            Agent agent,
                            RuntimeContext ctx,
                            ModelCallInput input,
                            Function<ModelCallInput, Flux<AgentEvent>> next) {
                        return next.apply(input).takeUntil(TextBlockDeltaEvent.class::isInstance);
                    }
                };
        try (ReActAgent agent =
                buildAgent(
                        new MultiChunkModel(List.of("partial", "unused")),
                        List.of(stopAfterText))) {
            Msg result = agent.call(List.of(userMsg("go"))).block(Duration.ofSeconds(5));
            assertEquals("partial", result.getTextContent());
            assertEquals(
                    "interrupted", result.getMetadata().get(MessageMetadataKeys.FINISHED_REASON));
        }
    }

    @Test
    void interruptCallerReturnsWhileEndEventObserverIsBusy() throws Exception {
        var subscribed = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var model =
                new MultiChunkModel(List.of()) {
                    @Override
                    protected Flux<ChatResponse> doStream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.<ChatResponse>never()
                                .doOnSubscribe(ignored -> subscribed.countDown());
                    }
                };
        var context = RuntimeContext.builder().sessionId("busy-observer").build();
        try (ReActAgent agent = buildAgent(model, List.of())) {
            var result =
                    agent.streamEvents(userMsg("go"), context)
                            .doOnNext(
                                    event -> {
                                        if (event instanceof ModelCallEndEvent) {
                                            entered.countDown();
                                            try {
                                                if (!release.await(10, TimeUnit.SECONDS))
                                                    throw new AssertionError(
                                                            "Observer not released");
                                            } catch (InterruptedException e) {
                                                Thread.currentThread().interrupt();
                                                throw new AssertionError(e);
                                            }
                                        }
                                    })
                            .collectList()
                            .toFuture();
            try {
                assertTrue(subscribed.await(5, TimeUnit.SECONDS));
                var interrupt = CompletableFuture.runAsync(() -> agent.interrupt(context));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                interrupt.get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertEquals(
                    FinishedReason.INTERRUPTED,
                    modelCallEnd(result.get(5, TimeUnit.SECONDS)).getFinishedReason());
        }
    }

    @Test
    void normalCompletionReportsNormalizedFinishedReason() {
        ReActAgent agent =
                buildAgent(new MultiChunkModel(List.of("done"), "MAX_TOKENS"), List.of());

        List<AgentEvent> events =
                agent.streamEvents(userMsg("go")).collectList().block(Duration.ofSeconds(10));

        ModelCallEndEvent end = modelCallEnd(events);
        assertEquals(FinishedReason.LENGTH, end.getFinishedReason());
        assertEquals(
                "MAX_TOKENS", new ObjectMapper().valueToTree(end).path("finishReason").asText());
        AgentResultEvent resultEvent =
                events.stream()
                        .filter(AgentResultEvent.class::isInstance)
                        .map(AgentResultEvent.class::cast)
                        .reduce((first, second) -> second)
                        .orElseThrow();
        assertEquals(
                "length",
                resultEvent.getResult().getMetadata().get(MessageMetadataKeys.FINISHED_REASON));
    }

    private static ModelCallEndEvent modelCallEnd(List<AgentEvent> events) {
        List<ModelCallEndEvent> ends =
                events.stream()
                        .filter(ModelCallEndEvent.class::isInstance)
                        .map(ModelCallEndEvent.class::cast)
                        .toList();
        assertEquals(1, ends.size(), "expected exactly one MODEL_CALL_END event");
        return ends.get(0);
    }

    @Test
    void interruptingAfterTheModelCallEndsDoesNotRewriteItsReason() {
        List<AgentEvent> events =
                run(
                        new MultiChunkModel(List.of("only")),
                        List.of(
                                new MiddlewareBase() {
                                    @Override
                                    public Flux<AgentEvent> onModelCall(
                                            Agent agent,
                                            RuntimeContext ctx,
                                            ModelCallInput input,
                                            Function<ModelCallInput, Flux<AgentEvent>> next) {
                                        return next.apply(input)
                                                .doOnNext(
                                                        event -> {
                                                            if (event instanceof ModelCallEndEvent
                                                                    && agent
                                                                            instanceof
                                                                            ReActAgent react) {
                                                                react.interrupt(ctx);
                                                            }
                                                        });
                                    }
                                }));

        assertEquals(
                "only",
                deltas(events),
                "an interrupt after delivery must not change what was already delivered");
        assertEquals(
                FinishedReason.COMPLETED,
                modelCallEnd(events).getFinishedReason(),
                "an interrupt after the model call finished must not rewrite its finished reason");
    }

    @Test
    void modelFailureDoesNotReportInterrupted() {
        ReActAgent agent = buildAgent(new FailingModel(), List.of());
        List<AgentEvent> events = new CopyOnWriteArrayList<>();

        assertThrows(
                IllegalStateException.class,
                () ->
                        agent.streamEvents(userMsg("go"))
                                .doOnNext(events::add)
                                .collectList()
                                .block(Duration.ofSeconds(10)));

        assertTrue(
                events.stream().noneMatch(ModelCallEndEvent.class::isInstance),
                "a non-interrupt model failure must not emit a terminal model-call event");
    }

    private static List<AgentEvent> run(ChatModelBase model, List<MiddlewareBase> middlewares) {
        ReActAgent agent = buildAgent(model, middlewares);
        return agent.streamEvents(userMsg("go")).collectList().block(Duration.ofSeconds(10));
    }

    private static String deltas(List<AgentEvent> events) {
        StringBuilder text = new StringBuilder();
        for (AgentEvent event : events) {
            if (event instanceof TextBlockDeltaEvent delta) {
                text.append(delta.getDelta());
            }
        }
        return text.toString();
    }

    private static ReActAgent buildAgent(ChatModelBase model, List<MiddlewareBase> middlewares) {
        return ReActAgent.builder()
                .name("asst")
                .model(model)
                .toolkit(new Toolkit())
                .middlewares(middlewares)
                .build();
    }

    private static Msg userMsg(String text) {
        return Msg.builder()
                .name("user")
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    /** Streams one {@link ChatResponse} per element, the way a model streams deltas. */
    private static class MultiChunkModel extends ChatModelBase {
        private final List<String> chunks;
        private final String finishReason;

        MultiChunkModel(List<String> chunks) {
            this(chunks, null);
        }

        MultiChunkModel(List<String> chunks, String finishReason) {
            this.chunks = chunks;
            this.finishReason = finishReason;
        }

        @Override
        public String getModelName() {
            return "multi-chunk";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.range(0, chunks.size())
                    .map(
                            index ->
                                    ChatResponse.builder()
                                            .content(
                                                    List.<ContentBlock>of(
                                                            TextBlock.builder()
                                                                    .text(chunks.get(index))
                                                                    .build()))
                                            .finishReason(
                                                    index == chunks.size() - 1
                                                            ? finishReason
                                                            : null)
                                            .build());
        }
    }

    /** Fails the model stream with a non-interrupt error. */
    private static final class FailingModel extends ChatModelBase {
        @Override
        public String getModelName() {
            return "failing";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.error(new IllegalStateException("boom"));
        }
    }

    /** Interrupts the running call as soon as the first text delta reaches the consumer. */
    private static final class InterruptOnFirstChunk implements MiddlewareBase {
        private final AtomicBoolean fired = new AtomicBoolean();

        @Override
        public Flux<AgentEvent> onModelCall(
                Agent agent,
                RuntimeContext ctx,
                ModelCallInput input,
                Function<ModelCallInput, Flux<AgentEvent>> next) {
            return next.apply(input)
                    .map(
                            event -> {
                                if (event instanceof TextBlockDeltaEvent
                                        && fired.compareAndSet(false, true)) {
                                    if (agent instanceof ReActAgent react) {
                                        react.interrupt(ctx);
                                    }
                                }
                                return event;
                            });
        }
    }
}
