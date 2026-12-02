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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.BatchDispatchExecutor;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.ExecutionMessages.Kind;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.worker.QueuedExecutor;
import io.agentscope.durable.worker.TransactionalExecutionStore;
import io.agentscope.durable.worker.WorkerRuntime;
import io.agentscope.extensions.durable.jdbc.FileObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class HarnessBackgroundToolProcessRecoveryTest {
    private static final SessionKey SESSION = new SessionKey("owner", "detached-tool");
    private static final ThreadKey THREAD = new ThreadKey(SESSION, "main");
    private static final String TOOL = "remote_work";
    private static final Duration LEASE = Duration.ofSeconds(2);

    @TempDir Path directory;

    @Test
    void recoversAfterAdmissionInAnotherBrainAndExecutesOnceInHands() throws Exception {
        runProcess("stage-and-stop");
        assertTrue(Files.exists(directory.resolve("admitted")));
        runProcess("recover-brain");
        runProcess("execute-hands");
        runProcess("deliver-brain");
    }

    @Test
    void externalToolDenialReceivesBusinessArgumentsAndPreventsAdmission() throws Exception {
        main(new String[] {directory.toString(), "deny"});
    }

    private void runProcess(String phase) throws Exception {
        String executable =
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executable);
        Path output = directory.resolve(phase + ".log");
        Process process =
                new ProcessBuilder(
                                java.toString(),
                                "-cp",
                                System.getProperty(
                                        "surefire.test.class.path",
                                        System.getProperty("java.class.path")),
                                getClass().getName(),
                                directory.toString(),
                                phase)
                        .redirectErrorStream(true)
                        .redirectOutput(output.toFile())
                        .start();
        try {
            assertTrue(process.waitFor(35, TimeUnit.SECONDS), phase + " timed out");
            assertEquals(
                    0,
                    process.exitValue(),
                    () -> {
                        try {
                            return phase + "\n" + Files.readString(output);
                        } catch (Exception error) {
                            return error.toString();
                        }
                    });
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        String phase = args[1];
        boolean deny = phase.equals("deny");
        var calls = new AtomicInteger();
        var checked = new AtomicInteger();
        var nativeTool =
                new ToolBase(
                        ToolBase.builder()
                                .name(TOOL)
                                .description("Do remote work")
                                .readOnly(true)
                                .externalTool(deny)
                                .inputSchema(
                                        Map.of(
                                                "type",
                                                "object",
                                                "additionalProperties",
                                                false,
                                                "properties",
                                                Map.of("value", Map.of("type", "string"))))) {
                    @Override
                    public Mono<PermissionDecision> checkPermissions(
                            Map<String, Object> input, PermissionContextState context) {
                        if (!deny) return super.checkPermissions(input, context);
                        checked.incrementAndGet();
                        assertEquals(Map.of("value", "payload"), input);
                        return Mono.just(
                                PermissionDecision.deny("business policy denied this call"));
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam call) {
                        calls.incrementAndGet();
                        assertEquals(Map.of("value", "payload"), call.getInput());
                        return Mono.just(ToolResultBlock.success("finished across JVMs"));
                    }
                };
        var toolkit = new Toolkit();
        toolkit.registerAgentTool(nativeTool);
        var binding =
                AgentScopeToolExecutor.binding(
                        nativeTool, "v1", "hands", DurableJson.value(Map.of()));
        var records = JdbcRecordStore.sqlite(root.resolve("brain.db"));
        try (var backend =
                        new TransactionalSessionBackend(
                                records, new FileObjectStore(root.resolve("objects")));
                var handsRecords = JdbcRecordStore.sqlite(root.resolve("hands.db"))) {
            var hands = new TransactionalExecutionStore(handsRecords);
            var queue =
                    new QueuedExecutor(
                            "hands",
                            records,
                            backend,
                            batch -> {
                                for (var request : batch.requests()) {
                                    var command = ExecutionMessages.command(Kind.EXECUTE, request);
                                    hands.receive(command);
                                    hands.receive(command);
                                }
                            },
                            hands::receive,
                            Duration.ofMillis(10),
                            Duration.ofSeconds(1),
                            LiveEvents.none());
            boolean stage = phase.equals("stage-and-stop");
            var executor =
                    new BatchDispatchExecutor() {
                        public Capabilities capabilities() {
                            return queue.capabilities();
                        }

                        public boolean supportsBackgroundExecution() {
                            return true;
                        }

                        public void dispatchBatch(Lease lease, List<ExecutionRequest> requests) {
                            if (deny) fail("Permission-denied tool was dispatched");
                            queue.stageBatch(lease, requests);
                            if (stage) {
                                try {
                                    Files.writeString(
                                            root.resolve("admitted"),
                                            requests.get(0).executionId());
                                } catch (java.io.IOException error) {
                                    throw new java.io.UncheckedIOException(error);
                                }
                                Runtime.getRuntime().halt(0);
                            }
                        }

                        public ExecutionResult startExecution(ExecutionRequest request) {
                            throw new AssertionError("Requires atomic batch admission");
                        }

                        public ExecutionResult query(ExecutionRequest request, String handle) {
                            return queue.query(request, handle);
                        }

                        public ExecutionResult cancel(ExecutionRequest request, String handle) {
                            return queue.cancel(request, handle);
                        }
                    };
            var model = new FixtureModel(phase);
            var adapter =
                    AgentScopeAdapter.forHarness(
                            b ->
                                    HarnessAgent.builder()
                                            .name("detached-tool")
                                            .model(model)
                                            .toolkit(deny ? toolkit : new Toolkit())
                                            .permissionContext(
                                                    PermissionContextState.builder().build())
                                            .workspace(root.resolve("workspace"))
                                            .disableFilesystemTools()
                                            .disableShellTool()
                                            .disableCompaction()
                                            .disableToolResultEviction(),
                            List.of(binding),
                            Set.of(TOOL),
                            true);
            try (var runtime =
                    DurableRuntime.builder()
                            .backend(backend)
                            .harness("agent", "v1", adapter)
                            .executor("hands", executor)
                            .leaseDuration(LEASE)
                            .pollInterval(Duration.ofMillis(5))
                            .build()) {
                if (deny) {
                    var turn = runtime.createSession(SESSION, "agent").submit("first", "run");
                    await(
                            () -> {
                                runtime.tick(THREAD);
                                return turn.status().status() == TurnStatus.SUCCEEDED;
                            });
                    assertEquals(1, checked.get());
                    assertEquals(0, calls.get());
                    assertTrue(model.contents.contains("Permission denied by rules"));
                    return;
                }
                if (stage) {
                    var turn = runtime.createSession(SESSION, "agent").submit("first", "run");
                    Files.writeString(root.resolve("turn-id"), turn.turnId());
                    runtime.tick(THREAD);
                    runtime.tick(THREAD);
                    fail("Brain should stop after staging");
                }
                String id = Files.readString(root.resolve("admitted"));
                String turnId = Files.readString(root.resolve("turn-id"));
                var persisted = backend.execution(THREAD, id);
                assertNotNull(persisted);
                assertEquals(
                        Map.of("value", "payload"),
                        DurableJson.convert(persisted.request().call().arguments(), Map.class));
                if (phase.equals("recover-brain")) {
                    await(
                            () -> {
                                runtime.tick(THREAD);
                                return backend.turn(THREAD, turnId).status()
                                        == TurnStatus.SUCCEEDED;
                            });
                    assertEquals(1, model.requests.get());
                    assertTrue(model.contents.contains(id));
                    assertEquals(
                            ExecutionState.PENDING, backend.execution(THREAD, id).result().state());
                    assertTrue(hands.keys(null, 10).isEmpty());
                } else if (phase.equals("execute-hands")) {
                    var nativeExecutor =
                            new AgentScopeToolExecutor(
                                    toolkit, List.of(binding), Duration.ofSeconds(5));
                    try (var worker =
                            WorkerRuntime.builder()
                                    .executionStore(hands)
                                    .executor("hands", nativeExecutor)
                                    .build()) {
                        queue.tick(error -> fail(error));
                        assertEquals(1, hands.keys(null, 10).size());
                        await(
                                () -> {
                                    worker.tick();
                                    return hands.query(persisted.request()).state().terminal();
                                });
                        assertEquals(
                                ExecutionState.SUCCEEDED, hands.query(persisted.request()).state());
                        assertEquals(1, calls.get());
                    }
                } else if (phase.equals("deliver-brain")) {
                    var events = hands.pendingEvents(hands.keys(null, 10).get(0), 20);
                    assertFalse(events.isEmpty());
                    events.forEach(queue::receive);
                    events.forEach(queue::receive);
                    assertEquals(
                            ExecutionState.SUCCEEDED,
                            backend.execution(THREAD, id).result().state());
                    assertEquals(2, backend.turns(THREAD, null, 10).items().size());
                    var waiter =
                            backend.turns(THREAD, null, 10).items().stream()
                                    .filter(turn -> !turn.turnId().equals(turnId))
                                    .findFirst()
                                    .orElseThrow();
                    await(
                            () -> {
                                runtime.tick(THREAD);
                                return backend.turn(THREAD, waiter.turnId()).status()
                                        == TurnStatus.SUCCEEDED;
                            });
                    assertEquals(1, model.requests.get());
                    assertTrue(model.contents.contains("finished across JVMs"));
                    events.forEach(queue::receive);
                    runtime.tick(THREAD);
                    assertEquals(1, model.requests.get());
                    assertEquals(2, backend.turns(THREAD, null, 10).items().size());
                } else fail("Unknown phase " + phase);
            }
        }
    }

    private static void await(BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
        while (!done.getAsBoolean()) {
            if (System.nanoTime() >= deadline) fail("Operation did not finish");
            TimeUnit.MILLISECONDS.sleep(10);
        }
    }

    private static final class FixtureModel implements Model {
        final AtomicInteger requests = new AtomicInteger();
        final String phase;
        String contents = "";

        FixtureModel(String phase) {
            this.phase = phase;
        }

        public String getModelName() {
            return "detached-tool-fixture";
        }

        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            requests.incrementAndGet();
            contents = DurableJson.value(messages).toString();
            if (phase.equals("stage-and-stop") || phase.equals("deny") && requests.get() == 1) {
                var schema =
                        tools.stream()
                                .filter(tool -> TOOL.equals(tool.getName()))
                                .findFirst()
                                .orElseThrow();
                assertTrue(
                        ((Map<?, ?>) schema.getParameters().get("properties"))
                                .containsKey("background"));
                return Flux.just(
                        ChatResponse.builder()
                                .content(
                                        List.of(
                                                ToolUseBlock.builder()
                                                        .id("detached-call")
                                                        .name(TOOL)
                                                        .input(
                                                                Map.of(
                                                                        "value",
                                                                        "payload",
                                                                        "background",
                                                                        true,
                                                                        "wake_on_completion",
                                                                        true))
                                                        .build()))
                                .build());
            }
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("done").build()))
                            .build());
        }
    }
}
