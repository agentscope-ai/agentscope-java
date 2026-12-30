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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.agent.test.MockToolkit;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ModelCallStartEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class PreparedModelCallObserverTest {

    @Test
    void observerSeesPreparedInputIsAwaitedAndSharesTheCallId() {
        List<String> observedCallIds = new CopyOnWriteArrayList<>();
        List<ModelRequestPreparer.Purpose> observedPurposes = new CopyOnWriteArrayList<>();
        List<String> observedTexts = new CopyOnWriteArrayList<>();
        AtomicBoolean observerCompleted = new AtomicBoolean();
        CapturingModel model = new CapturingModel(() -> observerCompleted.get());
        MiddlewareBase observer =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_PREPARED_MODEL_CALL);
                    }

                    @Override
                    public Mono<Void> onPreparedModelCall(
                            Agent agent, RuntimeContext ctx, PreparedModelCall call) {
                        observedCallIds.add(call.callId());
                        observedPurposes.add(call.purpose());
                        call.input().messages().forEach(m -> observedTexts.add(m.getTextContent()));
                        return Mono.delay(Duration.ofMillis(20))
                                .doOnNext(ignored -> observerCompleted.set(true))
                                .then();
                    }
                };
        ReActAgent agent =
                ReActAgent.builder()
                        .name("observer-test")
                        .model(model)
                        .toolkit(new Toolkit())
                        .middleware(observer)
                        .modelRequestPreparer(
                                (a, ctx, input, callId, purpose) -> {
                                    List<Msg> messages = new ArrayList<>(input.messages());
                                    messages.add(
                                            Msg.builder()
                                                    .role(MsgRole.USER)
                                                    .textContent("prepared-only")
                                                    .build());
                                    return Mono.just(
                                            new ModelCallInput(
                                                    messages,
                                                    input.tools(),
                                                    input.options(),
                                                    input.model()));
                                })
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("original")
                                                .build()))
                        .collectList()
                        .block();
        assertNotNull(events);

        ModelCallStartEvent start =
                events.stream()
                        .filter(ModelCallStartEvent.class::isInstance)
                        .map(ModelCallStartEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        ModelCallEndEvent end =
                events.stream()
                        .filter(ModelCallEndEvent.class::isInstance)
                        .map(ModelCallEndEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertEquals(start.getReplyId(), end.getReplyId());
        assertEquals(List.of(start.getReplyId()), observedCallIds);
        assertEquals(List.of(ModelRequestPreparer.Purpose.REASONING), observedPurposes);
        assertTrue(observedTexts.contains("prepared-only"));
        assertTrue(model.seenObserverCompletion, "model should run after the observer completes");
    }

    @Test
    void observerFailuresAreIsolatedAndLaterObserversStillRun() {
        AtomicInteger laterObserverCalls = new AtomicInteger();
        MiddlewareBase throwing =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_PREPARED_MODEL_CALL);
                    }

                    @Override
                    public Mono<Void> onPreparedModelCall(
                            Agent agent, RuntimeContext ctx, PreparedModelCall call) {
                        throw new IllegalStateException("observer boom");
                    }
                };
        MiddlewareBase erroring =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_PREPARED_MODEL_CALL);
                    }

                    @Override
                    public Mono<Void> onPreparedModelCall(
                            Agent agent, RuntimeContext ctx, PreparedModelCall call) {
                        return Mono.error(new IllegalStateException("observer async boom"));
                    }
                };
        MiddlewareBase later =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_PREPARED_MODEL_CALL);
                    }

                    @Override
                    public Mono<Void> onPreparedModelCall(
                            Agent agent, RuntimeContext ctx, PreparedModelCall call) {
                        laterObserverCalls.incrementAndGet();
                        return Mono.empty();
                    }
                };
        ReActAgent agent =
                ReActAgent.builder()
                        .name("observer-failure-test")
                        .model(new CapturingModel(() -> true))
                        .toolkit(new Toolkit())
                        .middleware(throwing)
                        .middleware(erroring)
                        .middleware(later)
                        .build();

        Msg result =
                agent.call(List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build()))
                        .block();

        assertNotNull(result);
        assertEquals("answer", result.getTextContent());
        assertEquals(1, laterObserverCalls.get());
    }

    @Test
    void activePointInferenceFindsTheNewObserverHook() {
        MiddlewareBase observer =
                new MiddlewareBase() {
                    @Override
                    public Mono<Void> onPreparedModelCall(
                            Agent agent, RuntimeContext ctx, PreparedModelCall call) {
                        return Mono.empty();
                    }
                };

        assertTrue(
                ActivePointsResolver.resolve(observer)
                        .contains(MiddlewareBase.ExtensionPoint.ON_PREPARED_MODEL_CALL));
        assertFalse(
                ActivePointsResolver.resolve(observer)
                        .contains(MiddlewareBase.ExtensionPoint.ON_MODEL_CALL));
    }

    @Test
    void observerSeesTheFallbackPreparationAndItsFinalLogicalCallId() {
        List<String> observedModels = new CopyOnWriteArrayList<>();
        List<String> observedCallIds = new CopyOnWriteArrayList<>();
        MiddlewareBase observer =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_PREPARED_MODEL_CALL);
                    }

                    @Override
                    public Mono<Void> onPreparedModelCall(
                            Agent agent, RuntimeContext ctx, PreparedModelCall call) {
                        observedModels.add(call.input().model().getModelName());
                        observedCallIds.add(call.callId());
                        return Mono.empty();
                    }
                };
        AtomicBoolean firstPrimaryAttempt = new AtomicBoolean(true);
        Model primary =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return firstPrimaryAttempt.getAndSet(false)
                                ? Flux.error(new IllegalStateException("primary unavailable"))
                                : Flux.just(response("primary"));
                    }

                    @Override
                    public String getModelName() {
                        return "primary-model";
                    }
                };
        Model fallback =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(response("fallback"));
                    }

                    @Override
                    public String getModelName() {
                        return "fallback-model";
                    }
                };
        ReActAgent agent =
                ReActAgent.builder()
                        .name("fallback-observer-test")
                        .model(primary)
                        .fallbackModel(fallback)
                        .toolkit(new Toolkit())
                        .middleware(observer)
                        .modelRequestPreparer((a, ctx, input, callId, purpose) -> Mono.just(input))
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("hello")
                                                .build()))
                        .collectList()
                        .block();

        assertNotNull(events);
        ModelCallEndEvent finalEnd =
                events.stream()
                        .filter(ModelCallEndEvent.class::isInstance)
                        .map(ModelCallEndEvent.class::cast)
                        .reduce((first, second) -> second)
                        .orElseThrow();
        assertEquals(List.of("primary-model", "fallback-model"), observedModels);
        assertEquals(List.of(finalEnd.getReplyId(), finalEnd.getReplyId()), observedCallIds);
    }

    @Test
    void observerRunsForSummaryCallsWithADistinctPurpose() {
        List<ModelRequestPreparer.Purpose> purposes = new CopyOnWriteArrayList<>();
        MiddlewareBase observer =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_PREPARED_MODEL_CALL);
                    }

                    @Override
                    public Mono<Void> onPreparedModelCall(
                            Agent agent, RuntimeContext ctx, PreparedModelCall call) {
                        purposes.add(call.purpose());
                        return Mono.empty();
                    }
                };
        int[] call = {0};
        MockModel model =
                new MockModel(
                        messages -> {
                            if (call[0]++ == 0) {
                                return List.of(
                                        ChatResponse.builder()
                                                .content(
                                                        List.<ContentBlock>of(
                                                                ToolUseBlock.builder()
                                                                        .id("tool-call-1")
                                                                        .name("test_tool")
                                                                        .input(Map.of())
                                                                        .build()))
                                                .build());
                            }
                            return List.of(
                                    ChatResponse.builder()
                                            .content(
                                                    List.<ContentBlock>of(
                                                            TextBlock.builder()
                                                                    .text("summary")
                                                                    .build()))
                                            .build());
                        });
        ReActAgent agent =
                ReActAgent.builder()
                        .name("summary-observer-test")
                        .model(model)
                        .toolkit(new MockToolkit())
                        .maxIters(1)
                        .middleware(observer)
                        .build();

        Msg result =
                agent.call(List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build()))
                        .block();

        assertNotNull(result);
        assertTrue(
                purposes.contains(ModelRequestPreparer.Purpose.REASONING),
                "reasoning purpose expected");
        assertTrue(
                purposes.contains(ModelRequestPreparer.Purpose.SUMMARY),
                "summary purpose expected");
        assertTrue(call[0] >= 2);
    }

    private static final class CapturingModel extends ChatModelBase {

        private final Supplier<Boolean> observerDone;
        private boolean seenObserverCompletion;

        private CapturingModel(Supplier<Boolean> observerDone) {
            this.observerDone = observerDone;
        }

        @Override
        public String getModelName() {
            return "observer-test-model";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            seenObserverCompletion = observerDone.get();
            return Flux.just(
                    ChatResponse.builder()
                            .content(
                                    List.<ContentBlock>of(
                                            TextBlock.builder().text("answer").build()))
                            .build());
        }
    }

    private static ChatResponse response(String text) {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(text).build()))
                .build();
    }
}
