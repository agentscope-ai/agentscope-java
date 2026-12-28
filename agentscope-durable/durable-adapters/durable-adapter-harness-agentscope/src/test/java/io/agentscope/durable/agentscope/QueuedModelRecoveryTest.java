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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSettings;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolExecutionStatus;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.ModelExecutionStore;
import io.agentscope.durable.ModelExecutions;
import io.agentscope.durable.TransactionalModelExecutionStore;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.Wakeups;
import io.agentscope.durable.store.ObjectModelOutputStore;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class QueuedModelRecoveryTest {
    @Test
    void queuedRequestDecodesWithCoreCodec() {
        var tool =
                io.agentscope.core.model.ToolSchema.builder()
                        .name("lookup")
                        .description("Find order")
                        .parameters(Map.of("type", "object"))
                        .strict(true)
                        .build();
        var options =
                io.agentscope.core.model.GenerateOptions.builder()
                        .temperature(0.3)
                        .maxTokens(123)
                        .build();
        var codec = io.agentscope.core.util.JsonUtils.getJsonCodec();
        var decodedTool =
                codec.fromJson(codec.toJson(tool), io.agentscope.core.model.ToolSchema.class);
        var decodedOptions =
                codec.fromJson(
                        codec.toJson(options), io.agentscope.core.model.GenerateOptions.class);
        assertEquals(tool.getParameters(), decodedTool.getParameters());
        assertEquals(tool.getStrict(), decodedTool.getStrict());
        assertEquals(options.getTemperature(), decodedOptions.getTemperature());
        assertEquals(options.getMaxTokens(), decodedOptions.getMaxTokens());
    }

    private static final SessionKey KEY = new SessionKey("test", "queue");
    private static final ThreadKey THREAD = new ThreadKey(KEY, "main");

    @TempDir Path directory;

    public static void main(String[] args) {
        try (var fixture = effectRuntime(Path.of(args[0]), true)) {
            fixture.runtime().tick(THREAD);
            throw new AssertionError("The external effect should terminate the process");
        }
    }

    private void runCrashingChild(Path db, String mode, int exitCode) throws Exception {
        var output = directory.resolve(mode + ".log");
        var child =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                "-cp",
                                System.getProperty(
                                        "surefire.test.class.path",
                                        System.getProperty("java.class.path")),
                                QueuedModelRecoveryTest.class.getName(),
                                db.toString(),
                                mode)
                        .redirectErrorStream(true)
                        .redirectOutput(output.toFile())
                        .start();
        try {
            assertTrue(child.waitFor(20, TimeUnit.SECONDS));
            assertEquals(exitCode, child.exitValue(), Files.readString(output));
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    public static class EffectTool {
        private final Path receipt;
        private final boolean crash;

        EffectTool(Path receipt, boolean crash) {
            this.receipt = receipt;
            this.crash = crash;
        }

        @Tool(name = "effect", description = "Append an external receipt")
        public String effect() throws Exception {
            Files.writeString(
                    receipt, "effect-1\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (crash) Runtime.getRuntime().halt(23);
            return "done";
        }
    }

    private record EffectFixture(DurableRuntime runtime, TransactionalModelExecutionStore ledger)
            implements AutoCloseable {
        public void close() {
            runtime.close();
        }
    }

    private static EffectFixture effectRuntime(Path db, boolean crash) {
        var toolkit = new Toolkit();
        toolkit.registerTool(new EffectTool(db.resolveSibling("receipts"), crash));
        var records = JdbcRecordStore.sqlite(db);
        var objects = new RecordObjectStore(records);
        var ledger =
                new TransactionalModelExecutionStore(
                        records, new ObjectModelOutputStore(objects), Wakeups.none());
        var adapter =
                AgentScopeAdapter.forReAct(
                                binding ->
                                        ReActAgent.builder()
                                                .name("agent")
                                                .model(
                                                        new AgentScopeAdapterTest.ScriptedModel(
                                                                false))
                                                .toolkit(toolkit),
                                Map.of())
                        .withModelExecutions(ledger, "reasoning", Duration.ofMinutes(1));
        return new EffectFixture(
                DurableRuntime.builder()
                        .backend(new TransactionalSessionBackend(records, objects))
                        .harness("agent", "1", adapter)
                        .settings(DurableSettings.builder().maxModelCallsPerTurn(2).build())
                        .leaseDuration(Duration.ofSeconds(6))
                        .build(),
                ledger);
    }

    private static ModelExecutionStore.Lease claim(EffectFixture fixture) {
        var ledger = fixture.ledger();
        var key = ledger.ready("reasoning", 1).get(0);
        var lease = ledger.claim(key, "fixture", Duration.ofSeconds(10)).orElseThrow();
        ledger.begin(lease);
        return lease;
    }

    private static void complete(
            EffectFixture fixture, ModelExecutionStore.Lease lease, ChatResponse response) {
        fixture.ledger()
                .complete(
                        lease,
                        new ModelExecutions.Outcome(ModelExecutions.Status.SUCCEEDED, null, false),
                        DurableJson.value(response));
    }

    @Test
    @Timeout(45)
    void crashAfterExternalEffectRequiresReconciliationWithoutRepeatingTool() throws Exception {
        Path db = directory.resolve("effect.db");
        ModelExecutionStore.Lease original;
        try (var first = effectRuntime(db, false)) {
            first.runtime().createSession(KEY, "agent").submit("request", "record receipt");
            first.runtime().tick(THREAD);
            original = claim(first);
            var call = ToolUseBlock.builder().id("effect-1").name("effect").input(Map.of()).build();
            complete(first, original, ChatResponse.builder().content(List.of(call)).build());
        }
        runCrashingChild(db, "effect", 23);
        assertEquals(List.of("effect-1"), Files.readAllLines(directory.resolve("receipts")));
        try (var fixture = effectRuntime(db, false);
                var operator = new TransactionalSessionBackend(JdbcRecordStore.sqlite(db))) {
            var next = fixture.runtime();
            var turn = next.getSession(KEY).getTurn(original.request().key().turnId());
            var evidenceWait =
                    new WaitCondition(
                            WaitCondition.NATIVE_TOOL_RECONCILIATION, 0, List.of("effect-1"));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!evidenceWait.equals(turn.status().waiting()) && System.nanoTime() < until) {
                next.tick(THREAD);
                Thread.sleep(25);
            }
            assertEquals(TurnStatus.WAITING, turn.status().status());
            var waiting = turn.status().waiting();
            assertEquals(WaitCondition.NATIVE_TOOL_RECONCILIATION, waiting.key());
            assertEquals(List.of("effect-1"), waiting.targets());
            assertTrue(waiting.deadline() > 0);
            assertEquals(ToolExecutionStatus.UNKNOWN, turn.getToolCall("effect-1").status());
            assertNull(turn.status().recovery());
            assertTrue(fixture.ledger().ready("reasoning", 1).isEmpty());
            var proof =
                    ToolResultBlock.text("verified receipt")
                            .withIdAndName("effect-1", "effect")
                            .withState(ToolResultState.SUCCESS);
            new NativeToolReconciliation("verify", "audit:receipt/effect-1", List.of(proof))
                    .submit(operator, THREAD, turn.turnId());
            next.tick(THREAD);
            var continuation = claim(fixture);
            assertNotEquals(original.request().key(), continuation.request().key());
            assertEquals(ToolExecutionStatus.SUCCEEDED, turn.getToolCall("effect-1").status());
            assertTrue(turn.getToolCall("effect-1").applied());
            assertEquals(
                    1,
                    continuation
                            .request()
                            .payload()
                            .path("messages")
                            .findValuesAsText("text")
                            .stream()
                            .filter("verified receipt"::equals)
                            .count());
            complete(
                    fixture,
                    continuation,
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("done").build()))
                            .build());
            next.tick(THREAD);
            assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
            assertEquals(
                    2,
                    turn.usage().total().calls(),
                    "Collecting a reply does not start another call");
            assertEquals(List.of("effect-1"), Files.readAllLines(directory.resolve("receipts")));
        }
    }

    @Test
    @Timeout(120)
    void unconfirmedNativeToolEscalatesToUnknownAfterBoundedWaits() throws Exception {
        Path db = directory.resolve("effect-unknown.db");
        ModelExecutionStore.Lease original;
        try (var first = effectRuntime(db, false)) {
            first.runtime().createSession(KEY, "agent").submit("request", "record receipt");
            first.runtime().tick(THREAD);
            original = claim(first);
            var call = ToolUseBlock.builder().id("effect-1").name("effect").input(Map.of()).build();
            complete(first, original, ChatResponse.builder().content(List.of(call)).build());
        }
        runCrashingChild(db, "effect", 23);
        assertEquals(List.of("effect-1"), Files.readAllLines(directory.resolve("receipts")));
        try (var fixture = effectRuntime(db, false);
                var operator = new TransactionalSessionBackend(JdbcRecordStore.sqlite(db))) {
            var next = fixture.runtime();
            var turn = next.getSession(KEY).getTurn(original.request().key().turnId());
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            var waiting = turn.status().waiting();
            while ((waiting == null
                            || !WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(waiting.key()))
                    && System.nanoTime() < until) {
                next.tick(THREAD);
                Thread.sleep(25);
                waiting = turn.status().waiting();
            }
            assertEquals(TurnStatus.WAITING, turn.status().status());
            assertTrue(waiting.deadline() > 0);
            for (int i = 0; i < 30; i++) {
                var decoy =
                        ToolResultBlock.text("decoy")
                                .withIdAndName("effect-other", "effect")
                                .withState(ToolResultState.SUCCESS);
                new NativeToolReconciliation(
                                "verify-" + i, "audit:receipt/effect-1", List.of(decoy))
                        .submit(operator, THREAD, turn.turnId());
                next.tick(THREAD);
                assertNull(next.lastFailure(THREAD));
                if (turn.status().status().terminal()) break;
            }
            // The bound is observed on the next wakeup after the final park.
            next.tick(THREAD);
            assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
            assertEquals(ToolExecutionStatus.UNKNOWN, turn.getToolCall("effect-1").status());
            assertTrue(fixture.ledger().ready("reasoning", 1).isEmpty());
            var texts = new ArrayList<String>();
            var unknownCount = 0;
            for (var event : operator.events(KEY, null, 1000).events()) {
                if (!"tool.call.updated".equals(event.type())) continue;
                if (!"UNKNOWN".equals(event.data().path("status").asText())) continue;
                if (!"effect-1".equals(event.data().path("callId").asText())) continue;
                unknownCount++;
                texts.addAll(event.data().findValuesAsText("text"));
            }
            assertTrue(unknownCount >= 1);
            assertTrue(texts.stream().anyMatch(text -> text.contains("Outcome unknown")));
        }
    }
}
