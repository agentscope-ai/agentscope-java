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
package io.agentscope.durable.springai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSettings;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.Executor;
import io.agentscope.durable.HarnessAdapter.RecoveryBoundary;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.springai.SpringAIAdapter.Mode;
import io.agentscope.durable.springai.SpringAIAdapter.Tool;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;

class SpringAIAdapterTest {
    @TempDir Path directory;
    final SessionKey key = new SessionKey("shop", "order-42");
    final Bank bank = new Bank();
    final AtomicInteger calls = new AtomicInteger();
    final ToolDefinition definition =
            ToolDefinition.builder()
                    .name("refund")
                    .description("Refund the order")
                    .inputSchema("{\"type\":\"object\"}")
                    .build();

    private static class Bank implements Executor {
        final AtomicInteger starts = new AtomicInteger();
        final Map<String, String> ledger = new ConcurrentHashMap<>();
        volatile boolean loseResponse;
        volatile String execution;

        public Capabilities capabilities() {
            return new Capabilities(false, true, false);
        }

        public ExecutionResult startExecution(ExecutionRequest request) {
            starts.incrementAndGet();
            execution = request.executionId();
            String order = request.call().arguments().required("order").asText();
            ledger.putIfAbsent(order, execution);
            return query(request, null);
        }

        public ExecutionResult query(ExecutionRequest request, String handle) {
            assertEquals(execution, request.executionId());
            if (loseResponse) return ExecutionResult.unknown("bank unavailable");
            return new ExecutionResult(
                    ExecutionState.SUCCEEDED, null, DurableJson.value("paid"), null);
        }

        public ExecutionResult cancel(ExecutionRequest request, String handle) {
            return query(request, handle);
        }
    }

    ChatModel model(boolean denied) {
        return new ChatModel() {
            public ToolCallingChatOptions getOptions() {
                return ToolCallingChatOptions.builder().build();
            }

            public ChatResponse call(Prompt prompt) {
                int step = calls.incrementAndGet();
                if (step == 1) {
                    var call =
                            new AssistantMessage.ToolCall(
                                    "refund-42", "function", "refund", "{\"order\":\"42\"}");
                    return new ChatResponse(
                            List.of(
                                    new Generation(
                                            AssistantMessage.builder()
                                                    .content("")
                                                    .toolCalls(List.of(call))
                                                    .build())));
                }
                assertEquals(3, prompt.getInstructions().size());
                var message = (ToolResponseMessage) prompt.getInstructions().get(2);
                assertEquals(1, message.getResponses().size());
                var response = message.getResponses().get(0);
                assertEquals("refund-42", response.id());
                if (!denied) assertEquals("paid", response.responseData());
                return new ChatResponse(
                        List.of(new Generation(new AssistantMessage(denied ? "denied" : "done"))));
            }

            public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.just(call(prompt));
            }
        };
    }

    TransactionalSessionBackend store() {
        return new TransactionalSessionBackend(
                JdbcRecordStore.sqlite(directory.resolve("orders.db")));
    }

    DurableRuntime runtime(
            TransactionalSessionBackend backend,
            Mode mode,
            boolean confirmation,
            boolean direct,
            boolean denied) {
        var adapter =
                SpringAIAdapter.forTools(
                        model(denied),
                        mode,
                        List.of(new Tool(definition, "bank", confirmation, direct)));
        assertEquals(RecoveryBoundary.TOOL_BOUNDARY, adapter.capabilities().recoveryBoundary());
        return DurableRuntime.builder()
                .backend(backend)
                .executor("bank", bank)
                .releaseDelay(Duration.ZERO)
                .onError((session, error) -> error.printStackTrace())
                .harness("spring", "v1", adapter)
                .build();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void unmeteredAdapterRejectsLimitsBeforeCallingTheProvider(Mode mode) {
        var adapter =
                SpringAIAdapter.forTools(
                        model(false), mode, List.of(new Tool(definition, "bank", false, false)));
        assertFalse(adapter.capabilities().features().modelAccounting());
        try (var host =
                DurableRuntime.builder()
                        .backend(store())
                        .harness("chat", "1", adapter)
                        .settings(DurableSettings.builder().maxModelCallsPerTurn(1).build())
                        .build()) {
            var turn = host.createSession(key, "chat").submit("r", "refund");
            host.tick(turn.threadKey());
            assertEquals(TurnStatus.FAILED, turn.status().status());
            assertTrue(turn.status().error().contains("model accounting"));
            assertEquals(0, calls.get());
            assertEquals(0, bank.starts.get());
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void unsupportedInputsLeaveTheApprovalAndQueueIntact(Mode mode) {
        String id;
        try (var host = runtime(store(), mode, true, false, false)) {
            var turn = host.createSession(key, "spring").submit("r", "refund");
            host.tick(turn.threadKey());
            id = turn.turnId();
        }
        // A separate public API host has no local adapter or model.
        try (var api = DurableRuntime.builder().backend(store()).build()) {
            var thread = api.getSession(key).mainThread();
            var turn = thread.getTurn(id);
            var queued = thread.submit("later", "another");
            var original = turn.status();
            var before = queued.status();
            assertEquals(
                    DurableException.Code.INVALID,
                    assertThrows(DurableException.class, () -> turn.steer("focus", "change"))
                            .code());
            assertEquals(
                    DurableException.Code.INVALID,
                    assertThrows(
                                    DurableException.class,
                                    () -> turn.inject("notes", DurableMessages.Input.text("more")))
                            .code());
            assertEquals(
                    DurableException.Code.INVALID,
                    assertThrows(
                                    DurableException.class,
                                    () ->
                                            thread.convertQueuedToSteer(
                                                    "convert", queued.turnId(), id, 0))
                            .code());
            assertEquals(original, turn.status());
            assertEquals(before, queued.status());
            turn.respond("focus", turn.pendingInteractions().get(0).id(), true);
        }
        try (var host = runtime(store(), mode, true, false, false)) {
            var turn = host.getSession(key).getTurn(id);
            for (int i = 0; i < 5 && !turn.status().status().terminal(); i++)
                host.tick(turn.threadKey());
            assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
            assertFalse(turn.usage().total().complete());
            assertEquals(1, turn.usage().tools().get("refund").calls());
            assertFalse(host.getSession(key).mainThread().usage().total().complete());
            assertFalse(host.getSession(key).usage().total().complete());
            assertEquals(2, calls.get());
            assertEquals(1, bank.starts.get());
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void confirmedOutcomeSurvivesLossOfReceiptAndAnotherRestartBeforeApplication(Mode mode) {
        String turnId;
        bank.loseResponse = true;
        try (var runtime = runtime(store(), mode, true, false, false)) {
            var turn = runtime.createSession(key, "spring").submit("apply", "refund");
            turnId = turn.turnId();
            runtime.tick(turn.threadKey());
            assertEquals(TurnStatus.WAITING, turn.status().status(), turn.status().toString());
            var approval = turn.pendingInteractions().get(0);
            assertEquals(0, bank.starts.get());
            turn.respond("allow", approval.id(), true);
            runtime.tick(turn.threadKey());
            runtime.tick(turn.threadKey());
            assertEquals(1, bank.starts.get());
            assertTrue(
                    turn.progress().blockers().stream()
                            .anyMatch(b -> b.kind().name().equals("TOOL_OUTCOME_UNCONFIRMED")));
        }
        var backend = store();
        try (var runtime = runtime(backend, mode, true, false, false)) {
            var turn = runtime.getSession(key).mainThread().getTurn(turnId);
            var tool = turn.taskGraph().tools().get(0);
            assertEquals(bank.ledger.get("42"), tool.executionId());
            bank.loseResponse = false;
            backend.acceptResult(
                    turn.threadKey(),
                    tool.executionId(),
                    bank.query(
                            backend.execution(turn.threadKey(), tool.executionId()).request(),
                            null));
            assertFalse(turn.taskGraph().tools().get(0).applied());
        }
        try (var runtime = runtime(store(), mode, true, false, false)) {
            var turn = runtime.getSession(key).mainThread().getTurn(turnId);
            runtime.tick(turn.threadKey());
            assertEquals(TurnStatus.SUCCEEDED, turn.status().status(), turn.status().toString());
            assertEquals("done", turn.status().output().asText());
            assertTrue(turn.taskGraph().tools().get(0).applied());
            assertEquals(2, calls.get());
            assertEquals(1, bank.starts.get());
            assertEquals(1, bank.ledger.size());
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void returnDirectDoesNotRepeatInference(Mode mode) {
        try (var runtime = runtime(store(), mode, false, true, false)) {
            var turn = runtime.createSession(key, "spring").submit("direct", "refund");
            runtime.tick(turn.threadKey());
            runtime.tick(turn.threadKey());
            assertEquals("paid", turn.status().output().asText(), turn.status().toString());
            assertEquals(1, calls.get());
            assertEquals(1, bank.starts.get());
        }
    }

    @Test
    void deniedCallNeverDispatches() {
        try (var runtime = runtime(store(), Mode.CALL, true, false, true)) {
            var turn = runtime.createSession(key, "spring").submit("deny", "refund");
            runtime.tick(turn.threadKey());
            turn.respond("decision-deny", turn.pendingInteractions().get(0).id(), false);
            runtime.tick(turn.threadKey());
            assertEquals("denied", turn.status().output().asText());
            assertEquals(0, bank.starts.get());
        }
    }

    @Test
    void rejectsAmbiguousConfiguration() {
        var tool = new Tool(definition, "bank", false, false);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        SpringAIAdapter.forTools(
                                model(false),
                                Mode.CALL,
                                List.of(tool),
                                ToolCallingAdvisor.builder().build()));
        assertThrows(
                IllegalArgumentException.class,
                () -> SpringAIAdapter.forTools(prompt -> null, Mode.CALL, List.of(tool)));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void opaqueClientDeclaresWholeInvocationOnly(Mode mode) {
        var plain =
                new ChatModel() {
                    public ChatResponse call(Prompt prompt) {
                        return new ChatResponse(
                                List.of(new Generation(new AssistantMessage("ok"))));
                    }

                    public Flux<ChatResponse> stream(Prompt prompt) {
                        return Flux.just(call(prompt));
                    }
                };
        var adapter = SpringAIAdapter.forChatClient(ChatClient.create(plain), mode);
        assertEquals(RecoveryBoundary.NONE, adapter.capabilities().recoveryBoundary());
        try (var runtime =
                DurableRuntime.builder().backend(store()).harness("chat", "v1", adapter).build()) {
            var turn = runtime.createSession(key, "chat").submit("r", "hello");
            runtime.tick(turn.threadKey());
            assertEquals("ok", turn.status().output().asText());
            assertFalse(turn.usage().total().complete());
        }
    }
}
