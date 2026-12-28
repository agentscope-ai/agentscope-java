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
package io.agentscope.harness.agent.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.bus.MessageBus;
import io.agentscope.harness.agent.bus.WorkspaceMessageBus;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.gateway.channel.OutboundAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

class HarnessGatewayEventPublicationTest {

    /**
     * The agent runs on an ephemeral {@link InMemoryThreadJournalStore}: the test asserts gateway
     * wakeup semantics, not journal persistence, and the default workspace journal is SQLite on
     * Windows, where this test took 0.99-8.67s when green against 0.15-0.32s on ubuntu, and #2871
     * (2026-12-01, windows-latest) crossed {@code turn.get(5s)}.
     */
    @Test
    void completionsDuringTheFinalModelCallWakeOnceAfterTheTurn(@TempDir java.nio.file.Path dir)
            throws Exception {
        var firstStarted = new CountDownLatch(1);
        var firstReply = Sinks.<ChatResponse>one();
        var secondInput = Sinks.<List<Msg>>one();
        var calls = new AtomicInteger();
        var response =
                ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("done").build()))
                        .build();
        var model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "test";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        if (calls.getAndIncrement() == 0) {
                            firstStarted.countDown();
                            return firstReply.asMono().flux();
                        }
                        secondInput.tryEmitValue(messages);
                        return Flux.just(response);
                    }
                };
        var bus =
                new WorkspaceMessageBus(
                        new LocalFilesystem(dir, true, 10), "/bus", Duration.ofMillis(20));
        var gateway = HarnessGateway.create(new ChannelManager(), bus);
        var store = new InMemoryStore();
        store.put(
                List.of("gateway", "routes"),
                "session",
                OutboundAddress.direct("chat", "user").toMap());
        gateway.setBaseStore(store);
        gateway.registerExternalSession("session", "gate");
        try (var agent =
                        HarnessAgent.builder()
                                .name("main")
                                .model(model)
                                .workspace(dir.resolve("agent"))
                                .threadJournalStore(new InMemoryThreadJournalStore())
                                .messageBus(bus)
                                .disableSubagents()
                                .build();
                var dispatcher = new WakeupDispatcher(bus, gateway)) {
            gateway.bindMainAgent(agent);
            dispatcher.start();
            var turn = gateway.runWakeup("user", "session").toFuture();
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            for (String id : List.of("first", "second")) {
                bus.backgroundCompletion(
                                "user",
                                "session",
                                "main",
                                id,
                                Map.of(
                                        "id",
                                        id,
                                        "hint",
                                        "completed " + id,
                                        "source",
                                        "tool_output"),
                                true)
                        .block();
            }
            assertTrue(gateway.isSessionRunning("session"));
            assertEquals(1, calls.get());
            firstReply.tryEmitValue(response).orThrow();
            assertEquals("done", turn.get(5, TimeUnit.SECONDS).getTextContent());
            var messages = secondInput.asMono().block(Duration.ofSeconds(5));
            for (String id : List.of("first", "second")) {
                assertTrue(
                        messages.stream()
                                .anyMatch(msg -> msg.getTextContent().contains("completed " + id)));
            }
            Mono.delay(Duration.ofMillis(20))
                    .repeat()
                    .concatMap(ignored -> bus.hasBackgroundWakeup("user", "session"))
                    .filter(pending -> !pending && !gateway.isSessionRunning("session"))
                    .next()
                    .block(Duration.ofSeconds(5));
            assertNull(
                    gateway.runBackgroundWakeup("user", "session", bus)
                            .block(Duration.ofSeconds(5)));
            assertEquals(2, calls.get());
        }
    }

    @Test
    void wakeupFinishesBeforePublicationAndHandlesItsLateFailure() {
        var publication = Sinks.<String>one();
        var bus = mock(MessageBus.class);
        when(bus.sessionPublishEvent(eq("session-42"), anyMap())).thenReturn(publication.asMono());
        var reply = Msg.builder().role(MsgRole.ASSISTANT).textContent("private reply").build();
        var event = new AgentResultEvent("event-17", "2026-01-01T00:00:00Z", reply);
        var agent = mock(HarnessAgent.class);
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenReturn(Flux.just(event));
        var gateway = HarnessGateway.create(new ChannelManager(), bus);
        var store = new InMemoryStore();
        store.put(
                List.of("gateway", "routes"),
                "session-42",
                OutboundAddress.direct("chat", "user").toMap());
        gateway.setBaseStore(store);
        gateway.bindMainAgent(agent);
        gateway.registerExternalSession("session-42", "gate");

        assertSame(reply, gateway.runWakeup("user", "session-42").block(Duration.ofSeconds(5)));
        assertEquals(1, publication.currentSubscriberCount());
        var failure = new IllegalStateException("backend rejected private reply");
        StepVerifier.create(
                        Mono.fromRunnable(
                                () ->
                                        publication.emitError(
                                                failure, Sinks.EmitFailureHandler.FAIL_FAST)))
                .expectComplete()
                .verifyThenAssertThat()
                .hasNotDroppedErrors();
    }
}
