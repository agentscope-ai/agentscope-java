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
package io.agentscope.core.shutdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import reactor.core.scheduler.Schedulers;

class BoundNotAppliedTest {
    record Answer(String message) {}

    @Test
    void sameIdIsNotDuplicateWhenBoundButNeverApplied() throws Exception {
        var manager = GracefulShutdownManager.getInstance();
        manager.resetForTesting();
        manager.setConfig(
                new GracefulShutdownConfig(Duration.ofMillis(100), PartialReasoningPolicy.SAVE));
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var saved = new CompletableFuture<String>();
        var model =
                new MockModel("unused") {
                    @Override
                    public boolean supportsNativeStructuredOutput() {
                        reached.countDown();
                        try {
                            if (!release.await(8, TimeUnit.SECONDS))
                                throw new IllegalStateException("test gate timed out");
                        } catch (InterruptedException err) {
                            Thread.currentThread().interrupt();
                        }
                        return true;
                    }
                };
        var rc = RuntimeContext.builder().userId("race-owner").sessionId("race-slot").build();
        var msg =
                Msg.builder()
                        .id("exact-retry")
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("UNAPPLIED").build())
                        .build();
        try (var first = ReActAgent.builder().name("race").model(model).build()) {
            manager.bindStateSaver(first, state -> saved.complete(state.toJson()));
            var original =
                    first.call(List.of(msg), Answer.class, rc)
                            .subscribeOn(Schedulers.boundedElastic())
                            .subscribe(v -> {}, err -> {});
            try {
                assertTrue(reached.await(5, TimeUnit.SECONDS));
                assertTrue(manager.performGracefulShutdown());
                var snap = AgentState.fromJsonString(saved.get(5, TimeUnit.SECONDS));
                assertTrue(snap.isShutdownInterrupted());
                assertTrue(snap.getContext().stream().noneMatch(m -> m.getRole() == MsgRole.USER));
                assertEquals(List.of(msg.getId()), snap.getShutdownInputMessageIds());
                original.dispose();
                release.countDown();
                manager.resetForTesting();
                var store = new InMemoryAgentStateStore();
                store.save("race-owner", "race-slot", "agent_state", snap);
                var receivingModel = new MockModel("OK");
                var nextRc =
                        RuntimeContext.builder()
                                .userId("race-owner")
                                .sessionId("race-slot")
                                .build();
                try (var resumed =
                        ReActAgent.builder()
                                .name("race")
                                .model(receivingModel)
                                .stateStore(store)
                                .build()) {
                    assertNotNull(resumed.call(List.of(msg), nextRc).block(Duration.ofSeconds(5)));
                    assertEquals(
                            List.of("UNAPPLIED"),
                            receivingModel.getLastMessages().stream()
                                    .filter(m -> m.getRole() == MsgRole.USER)
                                    .map(Msg::getTextContent)
                                    .toList());
                }
            } finally {
                release.countDown();
                original.dispose();
            }
        } finally {
            manager.resetForTesting();
        }
    }
}
