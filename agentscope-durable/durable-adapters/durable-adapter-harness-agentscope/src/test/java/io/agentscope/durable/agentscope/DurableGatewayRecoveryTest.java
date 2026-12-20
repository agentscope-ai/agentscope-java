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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.RunStatus;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionBackend.ReceiptPhase;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.gateway.HarnessGateway;
import io.agentscope.harness.agent.gateway.channel.ChannelConfig;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class DurableGatewayRecoveryTest {
    private static DurableRuntime runtime(SessionBackend backend, Model model) {
        var adapter =
                AgentScopeAdapter.forHarness(
                        binding ->
                                HarnessAgent.builder()
                                        .name("assistant")
                                        .model(model)
                                        .workspace("/work")
                                        .abstractFilesystem(
                                                new RemoteFilesystem(
                                                        binding.workspace(), List.of("workspace"))),
                        Map.of());
        return DurableRuntime.builder()
                .backend(backend)
                .harness("assistant", "v1", adapter)
                .leaseDuration(Duration.ofSeconds(3))
                .build();
    }

    private static class EchoModel implements Model {
        final List<String> inputs = new CopyOnWriteArrayList<>();

        public String getModelName() {
            return "echo";
        }

        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            var input =
                    messages.stream()
                            .filter(m -> m.getRole() == MsgRole.USER)
                            .reduce((a, b) -> b)
                            .orElseThrow()
                            .getTextContent();
            inputs.add(input);
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("echo " + input).build()))
                            .build());
        }
    }

    // Run the first worker out of process so killing it cannot release its lease on shutdown.
    public static void main(String[] args) throws Exception {
        var blocked =
                new EchoModel() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.never();
                    }
                };
        try (var backend = LocalBackend.open(Path.of(args[0]));
                var worker = runtime(backend, blocked)) {
            worker.start();
            Thread.sleep(60000);
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timed out waiting for durable state");
            Thread.sleep(50);
        }
    }

    @Test
    void recoversExpiredHeadAndAdvancesFifoWithoutResubmission(@TempDir Path directory)
            throws Exception {
        var model = new EchoModel();
        try (var backend = LocalBackend.open(directory);
                var runtime = runtime(backend, model)) {
            var gateway = HarnessGateway.create();
            var intake = new DurableGatewayIntake(runtime);
            var chat = ChannelConfig.of("chat", "assistant");
            var first = InboundMessage.dm("chat", "alice", List.of(new UserMessage("first")));
            var second = InboundMessage.dm("chat", "alice", List.of(new UserMessage("second")));
            var head = gateway.submit(chat, first, "r1", intake).block();
            var status = intake.resolve("alice", head);
            assertEquals(ReceiptPhase.QUEUED, status.block().phase());
            var worker =
                    new ProcessBuilder(
                                    Path.of(System.getProperty("java.home"), "bin", "java")
                                            .toString(),
                                    "-cp",
                                    System.getProperty(
                                            "surefire.test.class.path",
                                            System.getProperty("java.class.path")),
                                    DurableGatewayRecoveryTest.class.getName(),
                                    directory.toString())
                            .inheritIO()
                            .start();
            var thread = runtime.getSession(head.thread().session()).mainThread();
            var turn = thread.getTurn(head.turnId());
            TurnReceipt tail;
            try {
                await(
                        () -> {
                            assertTrue(worker.isAlive(), "First worker exited");
                            return status.block().phase() == ReceiptPhase.ACTIVE;
                        });
                tail = gateway.submit(chat, second, "r2", intake).block();
                assertEquals(ReceiptPhase.QUEUED, intake.resolve("alice", tail).block().phase());
                assertTrue(
                        backend.claim(head.thread(), "contender", Duration.ofSeconds(3)).isEmpty());
            } finally {
                worker.destroyForcibly();
                assertTrue(worker.waitFor(10, TimeUnit.SECONDS));
            }
            await(() -> status.block().phase() == ReceiptPhase.EXPIRED);
            runtime.start();
            var timeout = Duration.ofSeconds(30);
            var result = turn.await(timeout).toCompletableFuture().get(35, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, result.status(), result::toString);
            var next =
                    thread.getTurn(tail.turnId())
                            .await(timeout)
                            .toCompletableFuture()
                            .get(35, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, next.status(), next::toString);
            assertEquals(ReceiptPhase.FINISHED, status.block().phase());
            assertEquals(ReceiptPhase.FINISHED, intake.resolve("alice", tail).block().phase());
            assertEquals(List.of("first", "second"), model.inputs);
            assertEquals(RunStatus.LOST, turn.listRuns(null, 10).items().get(0).status());
            assertEquals(head, gateway.submit(chat, first, "r1", intake).block());
            assertEquals(2, thread.listTurns(null, 10).items().size());
        }
    }
}
