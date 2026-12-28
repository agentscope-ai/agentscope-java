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
package io.agentscope.durable.examples.brainhands.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTurn;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.ExecutionMessages.Command;
import io.agentscope.durable.ExecutionMessages.Event;
import io.agentscope.durable.ExecutionMessages.Kind;
import io.agentscope.durable.QueuedExecutor;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.worker.TransactionalExecutionStore;
import io.agentscope.durable.worker.WorkerRuntime;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.extensions.durable.mcp.McpConnections;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;

/** Production Brain and Hands with public queue APIs, no RocketMQ or external model connection. */
@Timeout(60)
class McpRoundTripTest {
    @TempDir Path directory;
    private final McpClientWrapper peer = mock(McpClientWrapper.class);
    private static final String REPORT = "billing: scheduled maintenance";

    @BeforeEach
    void configureMcpPeer() {
        var descriptor =
                DurableJson.convert(
                        McpContract.SERVICE_STATUS.target().required("descriptor"),
                        McpSchema.Tool.class);
        when(peer.isInitialized()).thenReturn(true);
        when(peer.listTools()).thenReturn(Mono.just(List.of(descriptor)));
        var result = McpSchema.CallToolResult.builder().addTextContent(REPORT).build();
        when(peer.callTool("get_service_status", Map.of("service", "billing"), null))
                .thenReturn(Mono.just(result));
    }

    @Test
    void roundTripDuplicatesAndNextTurnKeepIndependentCallAndExecutionIdentities()
            throws Exception {
        try (var fixture = new Fixture(directory)) {
            var first = fixture.submit("request-1");
            await(() -> first.status().status().terminal(), fixture::pump);
            assertSuccess(first);
            var firstCommand = fixture.execution(first.turnId());
            assertThat(fixture.events)
                    .anyMatch(
                            event ->
                                    event.result() != null
                                            && event.result().state() == ExecutionState.SUCCEEDED
                                            && REPORT.equals(
                                                    event.result()
                                                            .result()
                                                            .at("/result/content/0/text")
                                                            .asText()));
            int commandCount = fixture.commands.size();
            var duplicate = fixture.submit("request-1");
            assertThat(duplicate.turnId()).isEqualTo(first.turnId());
            for (int i = 0; i < 3; i++) fixture.pump();
            assertSuccess(duplicate);
            assertThat(fixture.commands).hasSize(commandCount);

            var second = fixture.submit("request-2");
            await(() -> second.status().status().terminal(), fixture::pump);
            assertSuccess(second);
            var secondCommand = fixture.execution(second.turnId());
            assertThat(second.turnId()).isNotEqualTo(first.turnId());
            assertThat(secondCommand.request().call().callId())
                    .isEqualTo("status-" + second.turnId())
                    .isNotEqualTo(firstCommand.request().call().callId());
            assertThat(secondCommand.request().executionId())
                    .isNotEqualTo(firstCommand.request().executionId());
            verify(peer, times(2))
                    .callTool("get_service_status", Map.of("service", "billing"), null);
            assertThat(fixture.errors).isEmpty();
        }
    }

    @Test
    void restartBeforeResultHandoffReplaysSameExecutionOntoOriginalTurn() throws Exception {
        String turnId;
        Command original;
        try (var fixture = new Fixture(directory)) {
            var turn = fixture.submit("request-1");
            await(() -> !fixture.commands.isEmpty(), () -> fixture.pump(false));
            original = fixture.execution(turn.turnId());
            await(
                    () ->
                            fixture.hands.query(original.request()).state()
                                    == ExecutionState.SUCCEEDED,
                    () -> fixture.pump(false));
            assertThat(turn.status().status()).isEqualTo(TurnStatus.WAITING);
            assertThat(fixture.events).isEmpty();
            assertThat(fixture.hands.pendingEvents(fixture.hands.keys(null, 10).get(0), 1))
                    .isNotEmpty();
            turnId = turn.turnId();
            assertThat(fixture.errors).isEmpty();
        }
        try (var fixture = new Fixture(directory)) {
            fixture.receive(original);
            fixture.receive(original);
            var turn = fixture.submit("request-1");
            assertThat(turn.turnId()).isEqualTo(turnId);
            await(() -> turn.status().status().terminal(), fixture::pump);
            assertSuccess(turn);
            assertThat(fixture.hands.query(original.request()).handle())
                    .isEqualTo(original.request().executionId());
            verify(peer, times(1))
                    .callTool("get_service_status", Map.of("service", "billing"), null);
            assertThat(fixture.errors).isEmpty();
        }
    }

    private static void assertSuccess(DurableTurn turn) {
        var result = turn.result();
        assertThat(result.status()).isEqualTo(TurnStatus.SUCCEEDED);
        assertThat(result.output().path("content").path(0).path("text").asText()).isEqualTo(REPORT);
    }

    private static void await(BooleanSupplier condition, Runnable pump) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline)
                throw new AssertionError("Timed out driving MCP round trip");
            pump.run();
            TimeUnit.MILLISECONDS.sleep(10);
        }
    }

    private final class Fixture implements AutoCloseable {
        final SessionKey key = new SessionKey("demo", "conversation");
        final ThreadKey thread = new ThreadKey(key, "main");
        final Queue<Command> pending = new ArrayDeque<>();
        final List<Command> commands = new ArrayList<>();
        final List<Event> events = new ArrayList<>();
        final Queue<Throwable> errors = new ConcurrentLinkedQueue<>();
        final McpHandsExample example = new McpHandsExample(new McpToolProperties());
        final SessionBackend backend;
        final JdbcRecordStore records;
        final TransactionalExecutionStore hands;
        final McpConnections connections =
                new McpConnections(1, Duration.ofMinutes(1), configuration -> peer);
        final WorkerRuntime worker;
        final QueuedExecutor queue;
        final DurableRuntime runtime;

        Fixture(Path directory) {
            backend = LocalBackend.open(directory.resolve("brain"));
            records = JdbcRecordStore.sqlite(directory.resolve("hands.db"));
            hands = new TransactionalExecutionStore(records, "hands");
            worker =
                    WorkerRuntime.builder()
                            .executionStore(hands)
                            .resolver(example.resolver(connections))
                            .pollInterval(Duration.ofMillis(10))
                            .onError(errors::add)
                            .build();
            queue =
                    new QueuedExecutor(
                            "hands",
                            backend.localStorage().orElseThrow().records(),
                            backend,
                            publication ->
                                    publication
                                            .batch()
                                            .requests()
                                            .forEach(
                                                    request ->
                                                            pending.add(
                                                                    ExecutionMessages.command(
                                                                            Kind.EXECUTE,
                                                                            request))),
                            pending::add,
                            Duration.ofMillis(10),
                            Duration.ofMillis(10));
            runtime = McpBrainExample.runtime(backend, queue);
        }

        DurableTurn submit(String requestId) {
            return runtime.createSession(key, McpBrainExample.HARNESS)
                    .submit(requestId, "Check the billing service");
        }

        Command execution(String turnId) {
            return commands.stream()
                    .filter(command -> command.kind() == Kind.EXECUTE)
                    .filter(command -> command.request().turnId().equals(turnId))
                    .findFirst()
                    .orElseThrow();
        }

        void receive(Command command) {
            example.authorize(command);
            hands.receive(command);
        }

        void pump() {
            pump(true);
        }

        void pump(boolean publish) {
            runtime.tick(thread);
            queue.tick(errors::add);
            while (!pending.isEmpty()) {
                var command = pending.remove();
                commands.add(command);
                receive(command);
                receive(command);
            }
            worker.tick();
            if (publish) {
                for (var execution : hands.keys(null, 100)) {
                    var batch = hands.pendingEvents(execution, 100);
                    for (var event : batch) {
                        events.add(event);
                        queue.receive(event);
                        queue.receive(event);
                    }
                    hands.published(batch);
                }
            }
        }

        @Override
        public void close() {
            runtime.close();
            worker.close();
            connections.close();
            records.close();
            backend.close();
        }
    }
}
