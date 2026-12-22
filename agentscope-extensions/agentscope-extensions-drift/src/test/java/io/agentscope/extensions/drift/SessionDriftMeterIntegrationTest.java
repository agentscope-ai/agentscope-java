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
package io.agentscope.extensions.drift;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class SessionDriftMeterIntegrationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Test
    void callAndStreamPreserveModelInputBytesResultsAndEventSemantics() throws Exception {
        AtomicInteger embeddings = new AtomicInteger();
        CountDownLatch analyzed = new CountDownLatch(2);
        CapturingModel plainModel = new CapturingModel(false, false);
        CapturingModel observedModel = new CapturingModel(false, false);
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(
                                SessionDriftMeterTest.provider(
                                        text -> {
                                            embeddings.incrementAndGet();
                                            return Mono.error(
                                                    new IllegalStateException(
                                                            "embedding unavailable"));
                                        }))
                        .listener(snapshot -> analyzed.countDown())
                        .build()) {
            ReActAgent plain = builder(plainModel).build();
            ReActAgent observed = builder(observedModel).middleware(meter).build();
            RuntimeContext ctx =
                    RuntimeContext.builder().userId("user").sessionId("session").build();
            Msg input = new UserMessage("用户输入");
            Msg plainResult = plain.call(List.of(input), ctx).block(TIMEOUT);
            assertEquals(0, embeddings.get());
            Msg observedResult = observed.call(List.of(input), ctx).block(TIMEOUT);
            assertEquals(plainResult.getTextContent(), observedResult.getTextContent());
            assertEquals(plainModel.inputs, observedModel.inputs);
            assertEquals(List.of("用户输入"), observedModel.userTexts());
            List<AgentEvent> plainEvents =
                    plain.streamEvents(List.of(input), ctx).collectList().block(TIMEOUT);
            List<AgentEvent> observedEvents =
                    observed.streamEvents(List.of(input), ctx).collectList().block(TIMEOUT);
            assertEquals(semantics(plainEvents), semantics(observedEvents));
            assertEquals(plainModel.inputs, observedModel.inputs);
            assertTrue(analyzed.await(5, TimeUnit.SECONDS));
            assertEquals(2, embeddings.get());
            assertEquals(
                    DriftSnapshot.Label.UNAVAILABLE,
                    meter.snapshot(observed.threadKey(ctx)).orElseThrow().label());
        }
    }

    @Test
    void preservesModelErrorsInCallAndStream() {
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(SessionDriftMeterTest.provider(text -> Mono.never()))
                        .build()) {
            for (boolean observed : List.of(false, true)) {
                ReActAgent.Builder builder = builder(new CapturingModel(true, false));
                if (observed) builder.middleware(meter);
                ReActAgent agent = builder.build();
                StepVerifier.create(agent.call(new UserMessage("fail")))
                        .expectErrorMatches(error -> error.getMessage().contains("model failed"))
                        .verify(TIMEOUT);
                StepVerifier.create(agent.streamEvents(new UserMessage("fail")))
                        .thenConsumeWhile(event -> true)
                        .expectErrorMatches(error -> error.getMessage().contains("model failed"))
                        .verify(TIMEOUT);
            }
        }
    }

    @Test
    void preservesCancellationForCallAndStream() throws Exception {
        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(SessionDriftMeterTest.provider(text -> Mono.never()))
                        .build()) {
            for (boolean observed : List.of(false, true)) {
                CapturingModel model = new CapturingModel(false, true);
                ReActAgent.Builder builder = builder(model);
                if (observed) builder.middleware(meter);
                ReActAgent agent = builder.build();
                reactor.core.Disposable call = agent.call(new UserMessage("cancel")).subscribe();
                await(model.subscribed);
                call.dispose();
                await(model.cancelled);
                reactor.core.Disposable stream =
                        agent.streamEvents(new UserMessage("cancel")).subscribe();
                await(model.secondSubscribed);
                stream.dispose();
                await(model.secondCancelled);
                assertEquals(2, model.cancellations.get());
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "未收到预期的模型生命周期信号");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private static ReActAgent.Builder builder(CapturingModel model) {
        return ReActAgent.builder()
                .name("offline")
                .agentId("fixed-agent")
                .sysPrompt("fixed system")
                .model(model);
    }

    private static List<String> semantics(List<AgentEvent> events) {
        assertFalse(events.isEmpty());
        return events.stream()
                .map(
                        event -> {
                            if (event instanceof TextBlockDeltaEvent text)
                                return event.getType() + ":" + text.getDelta();
                            if (event instanceof AgentResultEvent result)
                                return event.getType() + ":" + result.getResult().getTextContent();
                            return event.getType().toString();
                        })
                .toList();
    }

    private static final class CapturingModel extends ChatModelBase {
        private final boolean fail;
        private final boolean never;
        final List<String> inputs = new CopyOnWriteArrayList<>();
        final List<List<Msg>> messages = new CopyOnWriteArrayList<>();
        final AtomicInteger cancellations = new AtomicInteger();
        final AtomicInteger subscriptions = new AtomicInteger();
        final CountDownLatch subscribed = new CountDownLatch(1);
        final CountDownLatch secondSubscribed = new CountDownLatch(1);
        final CountDownLatch cancelled = new CountDownLatch(1);
        final CountDownLatch secondCancelled = new CountDownLatch(1);

        CapturingModel(boolean fail, boolean never) {
            this.fail = fail;
            this.never = never;
        }

        @Override
        public String getModelName() {
            return "offline";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> msgs, List<ToolSchema> tools, GenerateOptions options) {
            messages.add(List.copyOf(msgs));
            // 比较模型可见内容的 UTF-8 字节；消息 ID、时间属于每次运行的信封。
            String normalized =
                    JsonUtils.getJsonCodec()
                            .toJson(
                                    msgs.stream()
                                            .map(
                                                    msg ->
                                                            List.of(
                                                                    msg.getRole().toString(),
                                                                    msg.getContent()))
                                            .toList());
            inputs.add(
                    java.util.HexFormat.of()
                            .formatHex(normalized.getBytes(StandardCharsets.UTF_8)));
            if (fail) return Flux.error(new IllegalStateException("model failed"));
            if (never)
                return Flux.<ChatResponse>never()
                        .doOnSubscribe(
                                subscription -> {
                                    if (subscriptions.incrementAndGet() == 1)
                                        subscribed.countDown();
                                    else secondSubscribed.countDown();
                                })
                        .doOnCancel(
                                () -> {
                                    if (cancellations.incrementAndGet() == 1) cancelled.countDown();
                                    else secondCancelled.countDown();
                                });
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("固定答复").build()))
                            .build());
        }

        List<String> userTexts() {
            return messages.get(0).stream()
                    .filter(msg -> msg.getRole() == io.agentscope.core.message.MsgRole.USER)
                    .map(Msg::getTextContent)
                    .toList();
        }
    }
}
