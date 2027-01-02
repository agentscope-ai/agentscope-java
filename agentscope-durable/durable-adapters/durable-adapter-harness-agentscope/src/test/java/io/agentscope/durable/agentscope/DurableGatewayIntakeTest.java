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

package io.agentscope.durable.agentscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionBackend.ReceiptPhase;
import io.agentscope.durable.TurnScheduler;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.gateway.HarnessGateway;
import io.agentscope.harness.agent.gateway.SessionTurnGate;
import io.agentscope.harness.agent.gateway.channel.ChannelConfig;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;

class DurableGatewayIntakeTest {
    private static final ChannelConfig CHAT = ChannelConfig.of("chat", "assistant");

    @TempDir Path directory;

    private static DurableRuntime runtime(SessionBackend backend) {
        return DurableRuntime.builder()
                .backend(backend)
                .definition("assistant", "v1", "s1")
                .build();
    }

    private static InboundMessage dm(String user, String text) {
        return InboundMessage.dm("chat", user, List.of(new UserMessage(text)));
    }

    @Test
    void admissionSurvivesRestartAndLostReplyWithoutLocalExecution() {
        TurnReceipt receipt;
        var gateway = HarnessGateway.create();
        try (var backend = LocalBackend.open(directory);
                var runtime = runtime(backend)) {
            var intake = new DurableGatewayIntake(runtime);
            var pending = gateway.submit(CHAT, dm("alice", "first"), "r1", intake);
            assertTrue(runtime.listSessions("alice", null, 10).items().isEmpty());
            receipt = pending.block();
            assertEquals("alice", receipt.thread().session().namespace());
            assertEquals("r1", receipt.requestId());
            assertEquals("assistant", backend.thread(receipt.thread()).definition().harness());
            assertEquals(receipt, backend.admission(receipt.thread(), "r1").orElseThrow());
            assertEquals(
                    TurnStatus.QUEUED, backend.turn(receipt.thread(), receipt.turnId()).status());
        }

        try (var backend = LocalBackend.open(directory);
                var runtime = runtime(backend)) {
            var restarted = HarnessGateway.create();
            var intake = new DurableGatewayIntake(runtime);
            assertEquals(receipt, backend.admission(receipt.thread(), "r1").orElseThrow());
            assertEquals(
                    receipt, restarted.submit(CHAT, dm("alice", "first"), "r1", intake).block());
            assertEquals(
                    1,
                    runtime.getSession(receipt.thread().session())
                            .listTurns(null, 10)
                            .items()
                            .size());
            var lease =
                    backend.claim(receipt.thread(), "worker", Duration.ofSeconds(30)).orElseThrow();
            assertEquals(receipt.turnId(), lease.turnId());
            assertEquals(DurableJson.value(Input.text("first")), backend.frame(lease).input());
        }
    }

    @Test
    void publishesOnlyTheNewHeadToTheConfiguredScheduler() {
        var scheduler = mock(TurnScheduler.class);
        try (var backend = LocalBackend.open(directory).withWakeups(scheduler);
                var runtime = runtime(backend)) {
            var gateway = HarnessGateway.create();
            var intake = new DurableGatewayIntake(runtime);
            var first = gateway.submit(CHAT, dm("alice", "first"), "r1", intake);
            var head = first.block();
            assertEquals(head, first.block());
            gateway.submit(CHAT, dm("alice", "next"), "r2", intake).block();
            verify(scheduler)
                    .submitted(
                            any(),
                            eq(head.thread()),
                            argThat(
                                    schedule ->
                                            head.turnId().equals(schedule.dispatch().turnId())));
        }
    }

    @Test
    void resolvesOnlyTheAdmittedTurnAndDistinguishesReleaseFromExpiry() {
        try (var backend = LocalBackend.open(directory);
                var runtime = runtime(backend)) {
            var gateway = HarnessGateway.create();
            var gate = mock(SessionTurnGate.class);
            gateway.setSessionTurnGate(gate);
            var intake = new DurableGatewayIntake(runtime);
            var receipt = gateway.submit(CHAT, dm("alice", "first"), "r1", intake).block();
            var status = intake.resolve("alice", receipt);
            assertEquals(ReceiptPhase.QUEUED, status.block().phase());
            var lease =
                    backend.claim(receipt.thread(), "worker", Duration.ofSeconds(30)).orElseThrow();
            assertEquals(ReceiptPhase.CLAIMED, status.block().phase());
            var next = gateway.submit(CHAT, dm("alice", "second"), "r2", intake).block();
            var forged = new TurnReceipt(receipt.thread(), "r1", next.turnId());
            var failure =
                    assertThrows(
                            DurableException.class, () -> intake.resolve("alice", forged).block());
            assertEquals(DurableException.Code.NOT_FOUND, failure.code());
            assertThrows(
                    IllegalArgumentException.class, () -> intake.resolve("bob", receipt).block());
            backend.release(lease, Duration.ZERO);
            assertEquals(ReceiptPhase.WAITING, status.block().phase());
            assertEquals(ReceiptPhase.QUEUED, intake.resolve("alice", next).block().phase());
            verifyNoInteractions(gate);
        }
    }

    @Test
    void concurrentRetriesAdmitOnlyOneTurn() {
        try (var backend = LocalBackend.open(directory);
                var runtime = runtime(backend)) {
            var gateway = HarnessGateway.create();
            var intake = new DurableGatewayIntake(runtime);
            var request = gateway.submit(CHAT, dm("alice", "hello"), "r1", intake);
            var receipts = Mono.zip(request, request).block(Duration.ofSeconds(10));
            assertEquals(receipts.getT1(), receipts.getT2());
            var session = runtime.getSession(receipts.getT1().thread().session());
            assertEquals(1, session.listTurns(null, 10).items().size());
        }
    }

    @Test
    void scopesRequestIdentityToTheRoutedThreadAndSurfacesConflicts() {
        try (var backend = LocalBackend.open(directory);
                var runtime = runtime(backend)) {
            var gateway = HarnessGateway.create();
            var intake = new DurableGatewayIntake(runtime);
            var first = gateway.submit(CHAT, dm("alice", "same"), "r1", intake).block();
            var second = gateway.submit(CHAT, dm("alice", "same"), "r2", intake).block();
            assertEquals(first.thread(), second.thread());
            assertNotEquals(first.turnId(), second.turnId());
            var other = gateway.submit(CHAT, dm("bob", "same"), "r1", intake).block();
            assertNotEquals(first.thread(), other.thread());
            var conflict =
                    assertThrows(
                            DurableException.class,
                            () ->
                                    gateway.submit(CHAT, dm("alice", "changed"), "r1", intake)
                                            .block());
            assertEquals(DurableException.Code.CONFLICT, conflict.code());
            assertEquals(first, backend.admission(first.thread(), "r1").orElseThrow());
        }
    }

    @Test
    void rejectsUnsupportedInputBeforeCreatingSession() {
        try (var backend = LocalBackend.open(directory);
                var runtime = runtime(backend)) {
            var gateway = HarnessGateway.create();
            var intake = new DurableGatewayIntake(runtime);
            var direct = dm("alice", "first");
            var multiple =
                    InboundMessage.dm(
                            "chat", "alice", List.of(new UserMessage("a"), new UserMessage("b")));
            var room = InboundMessage.channel("chat", "room", "alice", "guild", direct.messages());
            var mixed =
                    InboundMessage.dm(
                            "chat",
                            "alice",
                            List.of(
                                    new UserMessage(
                                            TextBlock.builder().text("a").build(),
                                            TextBlock.builder().text("b").build())));
            for (var invalid :
                    List.of(
                            multiple,
                            room,
                            mixed,
                            dm("alice", " "),
                            InboundMessage.dm("other", "alice", direct.messages()))) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> gateway.submit(CHAT, invalid, "r1", intake).block());
            }
            assertThrows(
                    IllegalArgumentException.class,
                    () -> gateway.submit(CHAT, direct, " ", intake).block());
            assertTrue(runtime.listSessions("alice", null, 10).items().isEmpty());
        }
    }

    @Test
    void unavailableRoutedDefinitionDoesNotFallBackToTheDefaultAgent() {
        try (var backend = LocalBackend.open(directory);
                var runtime = runtime(backend)) {
            var gateway = HarnessGateway.create();
            var intake = new DurableGatewayIntake(runtime);
            var directed =
                    InboundMessage.dmFor(
                            "chat", "alice", "missing", dm("alice", "hello").messages());
            var failure =
                    assertThrows(
                            DurableException.class,
                            () -> gateway.submit(CHAT, directed, "r1", intake).block());
            assertEquals(DurableException.Code.INCOMPATIBLE, failure.code());
            assertTrue(runtime.listSessions("alice", null, 10).items().isEmpty());
        }
    }
}
