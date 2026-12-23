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
package io.agentscope.harness.agent.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

class MemoryConsolidatorRecoveryTest {

    private static final RuntimeContext RC = RuntimeContext.empty();
    private static final List<String> NS = List.of("recovery-test");
    private static final String LEDGER = "memory/2026-11-01.md";
    private static final String OLD = "# Old\n[user] stable fact";
    private static final String CURATED = "# Curated\n[user] merged";
    private static final int DEFAULT_RECOVERY_TEXT_CAP =
            MemoryConfig.ConsolidationRecovery.defaults().maxOutputTokens() * 4;
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(10);

    @TempDir Path workspace;

    private static RuntimeContext atInstant(Instant now) {
        return RuntimeContext.builder().put(Clock.class, Clock.fixed(now, ZoneOffset.UTC)).build();
    }

    private static MemoryConsolidator consolidatorAt(
            WorkspaceManager wsm, Model model, Instant now) {
        return new MemoryConsolidator(
                wsm,
                model,
                null,
                20,
                MemoryConfig.ConsolidationRecovery.defaults(),
                Clock.fixed(now, ZoneOffset.UTC));
    }

    private static Flux<ChatResponse> output(String text, String reason) {
        return Flux.just(
                ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text(text).build()))
                        .finishReason(reason)
                        .build());
    }

    private static final class ScriptedModel implements Model {
        final List<Flux<ChatResponse>> scripts;
        final List<List<Msg>> inputs = new ArrayList<>();
        final List<GenerateOptions> options = new ArrayList<>();
        private final int contextWindow;

        @SafeVarargs
        ScriptedModel(Flux<ChatResponse>... scripts) {
            this(0, scripts);
        }

        @SafeVarargs
        ScriptedModel(int contextWindow, Flux<ChatResponse>... scripts) {
            this.scripts = List.of(scripts);
            this.contextWindow = contextWindow;
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            assertTrue(tools.isEmpty(), "auxiliary recovery must not inherit tools");
            inputs.add(List.copyOf(messages));
            this.options.add(options);
            return scripts.get(inputs.size() - 1);
        }

        @Override
        public String getModelName() {
            return "scripted-memory-recovery";
        }

        @Override
        public int getContextWindowSize() {
            return contextWindow;
        }

        String userInput(int call) {
            return inputs.get(call).get(1).getTextContent();
        }
    }

    private static void seed(InMemoryStore store, String path, String content) {
        seed(store, path, content, Instant.now());
    }

    private static void seed(InMemoryStore store, String path, String content, Instant modifiedAt) {
        store.put(
                NS,
                path,
                Map.of(
                        "content",
                        content,
                        "encoding",
                        "utf-8",
                        "modified_at",
                        modifiedAt.toString()));
    }

    private WorkspaceManager memory(InMemoryStore store, String old, String daily)
            throws Exception {
        seed(store, "MEMORY.md", old);
        seed(store, LEDGER, daily);
        return new WorkspaceManager(workspace, new RemoteFilesystem(store, NS));
    }

    @Test
    void outputLimitRecoversInTheSameRunAndOnlyConsumesTheSmallerBatch() throws Exception {
        InMemoryStore store = new InMemoryStore();
        String daily = "x".repeat(80_000) + "\n[user] tail sentinel";
        ScriptedModel model =
                new ScriptedModel(
                        output("partial must never be replayed", "length"),
                        output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, daily)) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block();
            assertEquals(2, model.inputs.size());
            assertEquals(CURATED, wsm.readMemoryMd(RC));
            assertEquals(Instant.EPOCH, consolidator.readWatermark(RC));
            int consumed = consolidator.readState(RC).progress().consumed().get(LEDGER);
            assertTrue(consumed > 0 && consumed < 30_000);
            assertTrue(model.userInput(1).length() < model.userInput(0).length());
            assertFalse(model.userInput(1).contains("partial must never be replayed"));
            GenerateOptions recovery = model.options.get(1);
            assertNotNull(recovery);
            assertEquals(8192, recovery.getMaxTokens());
            assertEquals(1, recovery.getExecutionConfig().getMaxAttempts());
        }
    }

    @Test
    void oversizedOldMemoryIsCompressedToATemporaryDraftBeforeMerging() throws Exception {
        InMemoryStore store = new InMemoryStore();
        String old = OLD + "\n" + "x".repeat(500);
        ScriptedModel model =
                new ScriptedModel(
                        output("failed partial", "length"),
                        output(OLD, "stop"),
                        output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, old, "[user] new fact")) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block();
            assertEquals(3, model.inputs.size());
            assertTrue(model.userInput(1).contains(old));
            assertFalse(model.userInput(1).contains("[user] new fact"));
            assertTrue(model.userInput(2).contains(OLD));
            assertFalse(model.userInput(2).contains("x".repeat(500)));
            assertTrue(model.userInput(2).contains("[user] new fact"));
            assertEquals(CURATED, wsm.readMemoryMd(RC));
            assertTrue(consolidator.readWatermark(RC).isAfter(Instant.EPOCH));
        }
    }

    @Test
    void exhaustedRecoveryKeepsBothMemoryAndPersistedProgress() throws Exception {
        InMemoryStore store = new InMemoryStore();
        ScriptedModel model =
                new ScriptedModel(
                        output("a", "length"),
                        output("b", "length"),
                        output("c", "length"),
                        output("d", "length"));
        try (WorkspaceManager wsm = memory(store, OLD, "x".repeat(100_000))) {
            String state = Instant.EPOCH + "\n" + LEDGER + "\t17";
            wsm.writeMemoryFileUtf8(RC, MemoryConsolidator.STATE_REL_PATH, state);
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block();
            assertEquals(4, model.inputs.size(), "three additional requests at most");
            assertEquals(OLD, wsm.readMemoryMd(RC));
            assertEquals(state, wsm.readMemoryFileUtf8(RC, MemoryConsolidator.STATE_REL_PATH));
            for (int i = 1; i < model.inputs.size(); i++) {
                assertTrue(model.userInput(i).length() < model.userInput(i - 1).length());
            }
        }
    }

    @Test
    void longUnicodeEntryResumesThroughItsTailAcrossNewInstances() throws Exception {
        InMemoryStore store = new InMemoryStore();
        String daily = "中😀𠀀".repeat(24_000) + "\r\n[user] tail sentinel";
        ScriptedModel model =
                new ScriptedModel(
                        output(CURATED, "stop"), output(CURATED, "stop"), output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, daily)) {
            int previous = 0;
            for (int call = 0; call < 3; call++) {
                MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
                consolidator.consolidate(RC).block();
                MemoryConsolidator.ConsolidationState state = consolidator.readState(RC);
                int end =
                        state.progress().hasOffsets()
                                ? state.progress().consumed().get(LEDGER)
                                : daily.length();
                assertTrue(end > previous);
                assertTrue(model.userInput(call).contains(daily.substring(previous, end)));
                assertTrue(end == daily.length() || !Character.isLowSurrogate(daily.charAt(end)));
                if (call < 2) {
                    assertEquals(Instant.EPOCH, state.watermark());
                } else {
                    assertTrue(state.watermark().isAfter(Instant.EPOCH));
                    assertTrue(model.userInput(call).contains("[user] tail sentinel"));
                }
                previous = end;
            }
            assertEquals(daily.length(), previous);
        }
    }

    @Test
    void bodyChangedDuringGenerationDiscardsTheCandidate() throws Exception {
        InMemoryStore store = new InMemoryStore();
        ScriptedModel model =
                new ScriptedModel(
                        Flux.defer(
                                () -> {
                                    seed(store, "MEMORY.md", "# Concurrent writer");
                                    return output(CURATED, "stop");
                                }));
        try (WorkspaceManager wsm = memory(store, OLD, "[user] new fact")) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block();
            assertEquals("# Concurrent writer", wsm.readMemoryMd(RC));
            assertEquals(Instant.EPOCH, consolidator.readWatermark(RC));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stateFileChangedDuringGenerationDiscardsTheCandidate(boolean useStore) throws Exception {
        InMemoryStore store = new InMemoryStore();
        if (useStore) {
            store.put(List.of("memory", "consolidation"), "watermark", Map.of("ts", 0L));
        }
        Instant concurrent = Instant.parse("2026-11-01T00:00:00Z");
        ScriptedModel model =
                new ScriptedModel(
                        Flux.defer(
                                () -> {
                                    seed(
                                            store,
                                            MemoryConsolidator.STATE_REL_PATH,
                                            concurrent.toString());
                                    return output(CURATED, "stop");
                                }));
        try (WorkspaceManager wsm = memory(store, OLD, "[user] new fact")) {
            MemoryConsolidator consolidator =
                    new MemoryConsolidator(wsm, model, null, 20, useStore ? store : null);
            consolidator.consolidate(RC).block();
            assertEquals(OLD, wsm.readMemoryMd(RC));
            assertEquals(
                    concurrent.toString(),
                    wsm.readMemoryFileUtf8(RC, MemoryConsolidator.STATE_REL_PATH));
            assertEquals(concurrent, consolidator.readWatermark(RC));
        }
    }

    @Test
    void completeOverBudgetBodyCanRecover() throws Exception {
        InMemoryStore store = new InMemoryStore();
        ScriptedModel model =
                new ScriptedModel(output("x".repeat(200), "stop"), output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, "x".repeat(80_000))) {
            new MemoryConsolidator(wsm, model, 20).consolidate(RC).block();
            assertEquals(2, model.inputs.size());
            assertEquals(CURATED, wsm.readMemoryMd(RC));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void responsesApiOutputLimitMetadataTriggersRecovery(boolean metadataOnly) throws Exception {
        InMemoryStore store = new InMemoryStore();
        Flux<ChatResponse> incomplete =
                Flux.just(
                        ChatResponse.builder()
                                .finishReason(metadataOnly ? null : "incomplete")
                                .metadata(
                                        Map.of(
                                                "openai.response.status",
                                                "incomplete",
                                                "openai.response.incomplete_reason",
                                                "max_output_tokens"))
                                .content(List.of(TextBlock.builder().text("partial").build()))
                                .build());
        ScriptedModel model = new ScriptedModel(incomplete, output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, "x".repeat(80_000))) {
            new MemoryConsolidator(wsm, model, 20).consolidate(RC).block();
            assertEquals(2, model.inputs.size());
            assertEquals(CURATED, wsm.readMemoryMd(RC));
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"stop", "completed"})
    void successfulLegacyAndCompletedResponsesStillCommit(String status) throws Exception {
        ScriptedModel model =
                new ScriptedModel(
                        Flux.just(
                                ChatResponse.builder()
                                        .content(List.of(TextBlock.builder().text(CURATED).build()))
                                        .finishReason(status)
                                        .metadata(
                                                "completed".equals(status)
                                                        ? Map.of("openai.response.status", status)
                                                        : Map.of())
                                        .build()));
        try (WorkspaceManager wsm =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            wsm.writeMemoryFileUtf8(RC, "MEMORY.md", OLD);
            wsm.writeMemoryFileUtf8(RC, LEDGER, "[user] new fact");
            new MemoryConsolidator(wsm, model, 20).consolidate(RC).block(TEST_TIMEOUT);
        }
        assertEquals(1, model.inputs.size());
        assertEquals(CURATED, Files.readString(workspace.resolve("MEMORY.md")));
        try (WorkspaceManager reopened =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            assertTrue(
                    new MemoryConsolidator(reopened, model, 20)
                            .readWatermark(RC)
                            .isAfter(Instant.EPOCH));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"stop", "length"})
    void indivisibleLedgerGetsOneAttemptWithRecoveryOptions(String finish) throws Exception {
        InMemoryStore store = new InMemoryStore();
        ScriptedModel model =
                new ScriptedModel(output("partial", "length"), output(CURATED, finish));
        try (WorkspaceManager wsm = memory(store, OLD, "😀")) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(2, model.inputs.size());
            assertEquals(model.userInput(0), model.userInput(1));
            assertEquals(null, model.options.get(0));
            assertEquals(8192, model.options.get(1).getMaxTokens());
            assertEquals("stop".equals(finish) ? CURATED : OLD, wsm.readMemoryMd(RC));
            assertEquals(
                    "stop".equals(finish), consolidator.readWatermark(RC).isAfter(Instant.EPOCH));
        }
    }

    @Test
    void disabledRecoveryUsesOnlyTheNormalModelDefaults() throws Exception {
        InMemoryStore store = new InMemoryStore();
        ScriptedModel model = new ScriptedModel(output("partial", "length"));
        try (WorkspaceManager wsm = memory(store, OLD, "x".repeat(80_000))) {
            new MemoryConsolidator(
                            wsm,
                            model,
                            null,
                            20,
                            null,
                            MemoryConfig.ConsolidationRecovery.disabled())
                    .consolidate(RC)
                    .block();
            assertEquals(1, model.inputs.size());
            assertEquals(null, model.options.get(0));
            assertEquals(OLD, wsm.readMemoryMd(RC));
        }
    }

    @Test
    void validCompressionDraftIsNotCommittedWhenTheMergeFails() throws Exception {
        InMemoryStore store = new InMemoryStore();
        String old = OLD + "x".repeat(500);
        ScriptedModel model =
                new ScriptedModel(
                        output("partial", "length"), output(OLD, "stop"), output("", "stop"));
        try (WorkspaceManager wsm = memory(store, old, "[user] new fact")) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block();
            assertEquals(3, model.inputs.size());
            assertEquals(old, wsm.readMemoryMd(RC));
            assertEquals(Instant.EPOCH, consolidator.readWatermark(RC));
        }
    }

    @Test
    void invalidCompressionStopsWithoutMergingAnyLedger() throws Exception {
        InMemoryStore store = new InMemoryStore();
        String old = OLD + "x".repeat(500);
        ScriptedModel model =
                new ScriptedModel(output("partial", "length"), output("draft cut off", "length"));
        try (WorkspaceManager wsm = memory(store, old, "x".repeat(80_000))) {
            new MemoryConsolidator(wsm, model, 20).consolidate(RC).block();
            assertEquals(2, model.inputs.size());
            assertEquals(old, wsm.readMemoryMd(RC));
        }
    }

    static Stream<Flux<ChatResponse>> providerFailures() {
        return Stream.of(
                output("partial provider output", "failed"),
                output("Error: provider failed", "error"),
                output("Error: provider failed", "ERROR"),
                output("partial provider output", "cancelled"),
                Flux.concat(output("Error: provider failed", "error"), output("", "length")),
                Flux.just(
                        ChatResponse.builder()
                                .content(
                                        List.of(
                                                TextBlock.builder()
                                                        .text("partial provider output")
                                                        .build()))
                                .metadata(Map.of("openai.response.status", "cancelled"))
                                .build()),
                Flux.just(
                        ChatResponse.builder()
                                .content(
                                        List.of(
                                                TextBlock.builder()
                                                        .text("partial provider output")
                                                        .build()))
                                .metadata(Map.of("openai.response.status", "in_progress"))
                                .build()),
                Flux.just(
                        ChatResponse.builder()
                                .content(
                                        List.of(
                                                TextBlock.builder()
                                                        .text("partial provider output")
                                                        .build()))
                                .metadata(Map.of("openai.response.status", "queued"))
                                .build()),
                Flux.just(
                        ChatResponse.builder()
                                .metadata(Map.of("gemini.promptFeedback.blockReason", "OTHER"))
                                .finishReason("OTHER")
                                .build()));
    }

    static Stream<Flux<ChatResponse>> invalidRecoveryResponses() {
        return Stream.concat(
                providerFailures(),
                Stream.of(
                        output("partial despite provider failure", "failed"),
                        output("", "stop"),
                        output("filtered", "incomplete"),
                        Flux.concat(
                                output("partial text must not be committed", null),
                                Flux.just(
                                        ChatResponse.builder()
                                                .finishReason("content_filter")
                                                .build())),
                        output("partial text must not be committed", "SAFETY"),
                        output("partial text must not be committed", "refusal"),
                        Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("I cannot help.")
                                                                .build()))
                                        .finishReason("stop")
                                        .metadata(Map.of("openai.refusal", true))
                                        .build()),
                        Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        io.agentscope.core.message.ToolUseBlock
                                                                .builder()
                                                                .id("tool")
                                                                .name("save")
                                                                .input(Map.of())
                                                                .build()))
                                        .finishReason("length")
                                        .build())));
    }

    @ParameterizedTest
    @MethodSource("providerFailures")
    void failedResponsesBodyCannotReplaceMemoryOnNormalCompletion(Flux<ChatResponse> failure)
            throws Exception {
        ScriptedModel model = new ScriptedModel(failure, output(CURATED, "stop"));
        try (WorkspaceManager wsm =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            wsm.writeMemoryFileUtf8(RC, "MEMORY.md", OLD);
            wsm.writeMemoryFileUtf8(RC, LEDGER, "[user] pending");
            new MemoryConsolidator(wsm, model, 20).consolidate(RC).block(TEST_TIMEOUT);
        }
        assertEquals(1, model.inputs.size());
        assertEquals(OLD, Files.readString(workspace.resolve("MEMORY.md")));
        assertFalse(Files.exists(workspace.resolve(MemoryConsolidator.STATE_REL_PATH)));
    }

    @ParameterizedTest
    @MethodSource("providerFailures")
    void failedCompressionNeverCommitsOrStartsTheMerge(Flux<ChatResponse> failure)
            throws Exception {
        String old = OLD + "x".repeat(500);
        String state = Instant.EPOCH + "\n" + LEDGER + "\t17";
        ScriptedModel model =
                new ScriptedModel(output("partial", "length"), failure, output(CURATED, "stop"));
        try (WorkspaceManager wsm =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            wsm.writeMemoryFileUtf8(RC, "MEMORY.md", old);
            wsm.writeMemoryFileUtf8(RC, LEDGER, "x".repeat(80_000));
            wsm.writeMemoryFileUtf8(RC, MemoryConsolidator.STATE_REL_PATH, state);
            new MemoryConsolidator(wsm, model, 20).consolidate(RC).block(TEST_TIMEOUT);
        }
        assertEquals(2, model.inputs.size());
        assertEquals(old, Files.readString(workspace.resolve("MEMORY.md")));
        assertEquals(state, Files.readString(workspace.resolve(MemoryConsolidator.STATE_REL_PATH)));
    }

    @ParameterizedTest
    @MethodSource("invalidRecoveryResponses")
    void invalidRecoveryNeverCommitsOrMakesAnotherAttempt(Flux<ChatResponse> invalid)
            throws Exception {
        String daily = "x".repeat(17) + "[user] pending ledger" + "y".repeat(80_000);
        String state = Instant.EPOCH + "\n" + LEDGER + "\t17";
        ScriptedModel model =
                new ScriptedModel(output("partial", "length"), invalid, output(CURATED, "stop"));
        try (WorkspaceManager wsm =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            wsm.writeMemoryFileUtf8(RC, "MEMORY.md", OLD);
            wsm.writeMemoryFileUtf8(RC, LEDGER, daily);
            wsm.writeMemoryFileUtf8(RC, MemoryConsolidator.STATE_REL_PATH, state);
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(2, model.inputs.size());
        }
        assertEquals(OLD, Files.readString(workspace.resolve("MEMORY.md")));
        assertEquals(state, Files.readString(workspace.resolve(MemoryConsolidator.STATE_REL_PATH)));
        try (WorkspaceManager reopened =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            ScriptedModel next = new ScriptedModel(output(CURATED, "stop"));
            new MemoryConsolidator(reopened, next, 20).consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(model.userInput(0), next.userInput(0));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveryErrorPropagatesWithoutCommitting(boolean afterCap) throws Exception {
        InMemoryStore store = new InMemoryStore();
        Flux<ChatResponse> error = Flux.error(new IllegalStateException("provider unavailable"));
        Flux<ChatResponse> response =
                afterCap
                        ? Flux.concat(
                                output("x".repeat(DEFAULT_RECOVERY_TEXT_CAP + 1), null), error)
                        : error;
        ScriptedModel model =
                new ScriptedModel(output("partial", "length"), response, output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, "x".repeat(80_000))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            StepVerifier.create(consolidator.consolidate(RC))
                    .expectErrorMessage("provider unavailable")
                    .verify(TEST_TIMEOUT);
            assertEquals(2, model.inputs.size());
            assertEquals(OLD, wsm.readMemoryMd(RC));
            assertEquals(MemoryConsolidator.ConsolidationState.INITIAL, consolidator.readState(RC));
        }
    }

    @Test
    void recoveryDeadlineCoversAStreamThatKeepsEmittingPastTheCap() throws Exception {
        InMemoryStore store = new InMemoryStore();
        AtomicBoolean cancelled = new AtomicBoolean();
        int maxOutputTokens = 1234;
        Duration deadline = Duration.ofSeconds(10);
        Flux<ChatResponse> ticking =
                Flux.defer(
                        () ->
                                Flux.interval(Duration.ofSeconds(1))
                                        .concatMap(tick -> output("x", null)));
        Flux<ChatResponse> response =
                Flux.concat(output("x".repeat(maxOutputTokens * 4 + 1), null), ticking)
                        .doOnCancel(() -> cancelled.set(true));
        ScriptedModel model =
                new ScriptedModel(output("partial", "length"), response, output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, "x".repeat(80_000))) {
            MemoryConsolidator consolidator =
                    new MemoryConsolidator(
                            wsm,
                            model,
                            null,
                            20,
                            null,
                            MemoryConfig.ConsolidationRecovery.bounded(maxOutputTokens, deadline));
            StepVerifier.withVirtualTime(() -> consolidator.consolidate(RC))
                    .expectSubscription()
                    .expectNoEvent(Duration.ofSeconds(9))
                    .thenAwait(Duration.ofSeconds(1))
                    .expectComplete()
                    .verify(TEST_TIMEOUT);
            assertTrue(cancelled.get(), "the recovery deadline must cancel the upstream");
            assertEquals(2, model.inputs.size());
            assertEquals(maxOutputTokens, model.options.get(1).getMaxTokens());
            assertEquals(deadline, model.options.get(1).getExecutionConfig().getTimeout());
            assertEquals(OLD, wsm.readMemoryMd(RC));
            assertEquals(Instant.EPOCH, consolidator.readWatermark(RC));
        }
    }

    @Test
    void compressionAndMergeShareOneRecoveryDeadline() throws Exception {
        InMemoryStore store = new InMemoryStore();
        ScriptedModel model =
                new ScriptedModel(
                        output("partial", "length"),
                        Flux.defer(() -> output(OLD, "stop").delayElements(Duration.ofSeconds(6))),
                        Flux.defer(
                                () ->
                                        output(CURATED, "stop")
                                                .delayElements(Duration.ofSeconds(6))));
        String oversized = OLD + "\n" + "x".repeat(500);
        try (WorkspaceManager wsm = memory(store, oversized, "x".repeat(80_000))) {
            MemoryConsolidator consolidator =
                    new MemoryConsolidator(
                            wsm,
                            model,
                            null,
                            20,
                            null,
                            MemoryConfig.ConsolidationRecovery.bounded(
                                    8192, Duration.ofSeconds(10)));
            StepVerifier.withVirtualTime(() -> consolidator.consolidate(RC))
                    .expectSubscription()
                    .expectNoEvent(Duration.ofSeconds(9))
                    .thenAwait(Duration.ofSeconds(1))
                    .verifyComplete();
            assertEquals(3, model.inputs.size());
            assertEquals(oversized, wsm.readMemoryMd(RC));
            assertEquals(Instant.EPOCH, consolidator.readWatermark(RC));
        }
    }

    @Test
    void cancellationDuringRecoveryStillReachesUpstreamAfterTheCap() throws Exception {
        InMemoryStore store = new InMemoryStore();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        ScriptedModel model =
                new ScriptedModel(
                        output("partial", "length"),
                        Flux.concat(
                                        output("x".repeat(DEFAULT_RECOVERY_TEXT_CAP + 1), null),
                                        Flux.<ChatResponse>never()
                                                .doOnSubscribe(ignored -> started.countDown()))
                                .doOnCancel(cancelled::countDown));
        try (WorkspaceManager wsm = memory(store, OLD, "x".repeat(80_000))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            Disposable subscription = consolidator.consolidate(RC).subscribe();
            try {
                assertTrue(
                        started.await(5, TimeUnit.SECONDS),
                        "the provider must still be subscribed after the cap");
                assertEquals(2, model.inputs.size());
            } finally {
                subscription.dispose();
            }
            // The upstream subscription may still be handing off when dispose() returns.
            assertTrue(
                    cancelled.await(5, TimeUnit.SECONDS),
                    "cancellation must reach the recovery model");
            assertEquals(OLD, wsm.readMemoryMd(RC));
            assertEquals(MemoryConsolidator.ConsolidationState.INITIAL, consolidator.readState(RC));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"stop", "length"})
    void oversizedRecoveryWaitsForCompletionWithoutSavingACroppedBody(String finishReason)
            throws Exception {
        InMemoryStore store = new InMemoryStore();
        AtomicBoolean cancelled = new AtomicBoolean();
        Flux<ChatResponse> huge =
                Flux.concat(
                                output("# Plausible but partial", null),
                                output(" ".repeat(DEFAULT_RECOVERY_TEXT_CAP), null),
                                output("", finishReason))
                        .doOnCancel(() -> cancelled.set(true));
        ScriptedModel model =
                new ScriptedModel(output("partial", "length"), huge, output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, "x".repeat(80_000))) {
            new MemoryConsolidator(wsm, model, 20).consolidate(RC).block(TEST_TIMEOUT);
            assertFalse(cancelled.get(), "a local overflow must not cancel the provider");
            assertEquals(3, model.inputs.size());
            assertEquals(CURATED, wsm.readMemoryMd(RC));
            assertFalse(model.userInput(2).contains("# Plausible but partial"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"refusal", "content_filter", "incomplete"})
    void failureAfterTheRecoveryCollectionCapVetoesRetryAndCommit(String finishReason)
            throws Exception {
        InMemoryStore store = new InMemoryStore();
        String prefix = "x".repeat(17);
        String state = Instant.EPOCH + "\n" + LEDGER + "\t" + prefix.length();
        Flux<ChatResponse> oversized =
                Flux.concat(
                        output("x".repeat(DEFAULT_RECOVERY_TEXT_CAP + 1), null),
                        output("", finishReason));
        ScriptedModel model =
                new ScriptedModel(output("partial", "length"), oversized, output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, prefix + "y".repeat(80_000))) {
            wsm.writeMemoryFileUtf8(RC, MemoryConsolidator.STATE_REL_PATH, state);
            new MemoryConsolidator(wsm, model, 20).consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(2, model.inputs.size(), "a provider failure must veto the smaller retry");
            assertEquals(OLD, wsm.readMemoryMd(RC));
            assertEquals(state, wsm.readMemoryFileUtf8(RC, MemoryConsolidator.STATE_REL_PATH));
        }
    }

    @Test
    void whitespaceOnlyRecoveryDoesNotRetryEvenAfterLocalOverflow() throws Exception {
        InMemoryStore store = new InMemoryStore();
        ScriptedModel model =
                new ScriptedModel(
                        output("partial", "length"),
                        output(" ".repeat(DEFAULT_RECOVERY_TEXT_CAP + 1), "stop"),
                        output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, "x".repeat(80_000))) {
            var consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(2, model.inputs.size());
            assertEquals(OLD, wsm.readMemoryMd(RC));
            assertEquals(MemoryConsolidator.ConsolidationState.INITIAL, consolidator.readState(RC));
        }
    }

    @Test
    void shrinkingBatchPreservesProgressInFilesNotYetVisited() throws Exception {
        InMemoryStore store = new InMemoryStore();
        String later = "memory/2026-11-02.md";
        ScriptedModel model =
                new ScriptedModel(output("partial", "length"), output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, "x".repeat(80_000))) {
            seed(store, later, "[user] consumed\n[user] pending");
            wsm.writeMemoryFileUtf8(
                    RC, MemoryConsolidator.STATE_REL_PATH, Instant.EPOCH + "\n" + later + "\t16");
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block();
            assertEquals(2, model.inputs.size());
            assertEquals(16, consolidator.readState(RC).progress().consumed().get(later));
        }
    }

    @Test
    void appendWithoutANewHeadingResumesAtThePreviousEof() throws Exception {
        InMemoryStore store = new InMemoryStore();
        String previous = "## Entry\n[user] old fact\n";
        ScriptedModel model = new ScriptedModel(output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, previous + "[user] appended tail")) {
            wsm.writeMemoryFileUtf8(
                    RC,
                    MemoryConsolidator.STATE_REL_PATH,
                    Instant.EPOCH + "\n" + LEDGER + "\t" + previous.length());
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block();
            assertFalse(model.userInput(0).contains("[user] old fact"));
            assertTrue(model.userInput(0).contains("[user] appended tail"));
            assertTrue(consolidator.readWatermark(RC).isAfter(Instant.EPOCH));
        }
    }

    @Test
    void shortenedLedgerIsReadAgainFromTheStart() throws Exception {
        InMemoryStore store = new InMemoryStore();
        ScriptedModel model = new ScriptedModel(output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, "[user] rewritten")) {
            wsm.writeMemoryFileUtf8(
                    RC,
                    MemoryConsolidator.STATE_REL_PATH,
                    Instant.EPOCH + "\n" + LEDGER + "\t1000");
            new MemoryConsolidator(wsm, model, 20).consolidate(RC).block();
            assertTrue(model.userInput(0).contains("[user] rewritten"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void upgradeUsesOnlyTheCheckpointBesideTheLedger(boolean scopedCheckpoint) throws Exception {
        InMemoryStore store = new InMemoryStore();
        var legacy = Map.<String, Object>of("ts", Long.MAX_VALUE, "progress", LEDGER + "\t20");
        var global = List.of("memory", "consolidation");
        store.put(global, "watermark", legacy);
        String prefix = "old prefix\n";
        try (WorkspaceManager wsm = memory(store, OLD, prefix + "pending tail")) {
            if (scopedCheckpoint) {
                wsm.writeMemoryFileUtf8(
                        RC,
                        MemoryConsolidator.STATE_REL_PATH,
                        Instant.EPOCH + "\n" + LEDGER + "\t" + prefix.length());
            }
            ScriptedModel model = new ScriptedModel(output(CURATED, "stop"));
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, null, 20, store);
            consolidator.consolidate(RC).block();
            assertEquals(!scopedCheckpoint, model.userInput(0).contains(prefix));
            assertTrue(model.userInput(0).contains("pending tail"));
            assertEquals(legacy, store.get(global, "watermark").value());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFreshMemoryBackendDoesNotInheritTheHostCheckpoint(boolean templateOverlay)
            throws Exception {
        String pending = "[user] new backend fact";
        Path hostState = workspace.resolve(MemoryConsolidator.STATE_REL_PATH);
        Files.createDirectories(hostState.getParent());
        String stale = Instant.EPOCH + "\n" + LEDGER + "\t" + pending.length();
        Files.writeString(hostState, stale);
        var store = new InMemoryStore();
        var fs =
                templateOverlay
                        ? new RemoteFilesystemSpec(store).toFilesystem(workspace, "agent", rc -> NS)
                        : new RemoteFilesystem(store, NS);
        var model = new ScriptedModel(output(CURATED, "stop"));
        try (var manager = new WorkspaceManager(workspace, fs)) {
            manager.writeMemoryFileUtf8(RC, LEDGER, pending);
            new MemoryConsolidator(manager, model, 20).consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(1, model.inputs.size(), "the new ledger starts at offset zero");
            assertTrue(model.userInput(0).contains(pending));
        }
        try (var reopened = new WorkspaceManager(workspace, fs)) {
            new MemoryConsolidator(reopened, model, 20).consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(1, model.inputs.size());
            assertEquals(CURATED, reopened.readMemoryMd(RC));
        }
        assertEquals(stale, Files.readString(hostState));
    }

    @Test
    void localFilesystemRecoveryPersistsTheUnsentTailAcrossInstances() throws Exception {
        ScriptedModel model =
                new ScriptedModel(
                        output("partial", "length"),
                        output(CURATED, "stop"),
                        output(CURATED, "stop"));
        try (WorkspaceManager wsm =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            wsm.writeMemoryFileUtf8(RC, "MEMORY.md", OLD);
            wsm.writeMemoryFileUtf8(RC, LEDGER, "x".repeat(60_000) + "\n[user] local tail");
            MemoryConsolidator first = new MemoryConsolidator(wsm, model, 20);
            first.consolidate(RC).block();
            assertEquals(Instant.EPOCH, first.readWatermark(RC));
            assertTrue(first.readState(RC).progress().hasOffsets());
            new MemoryConsolidator(wsm, model, 20).consolidate(RC).block();
            assertTrue(model.userInput(2).contains("[user] local tail"));
            assertTrue(first.readWatermark(RC).isAfter(Instant.EPOCH));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void runtimeClockAheadOfFilesystemDoesNotHideLaterAppends(boolean recover) throws Exception {
        Instant now = Instant.now();
        RuntimeContext ahead = atInstant(now.plusSeconds(3600));
        String firstEntry = "## Before\n[user] first fact";
        String laterEntry = "\n## After\n[user] later fact";
        ScriptedModel model =
                recover
                        ? new ScriptedModel(
                                output("partial", "length"),
                                output(OLD, "stop"),
                                output(CURATED, "stop"))
                        : new ScriptedModel(output(CURATED, "stop"));
        try (WorkspaceManager wsm =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            wsm.writeMemoryFileUtf8(ahead, "MEMORY.md", recover ? OLD + "x".repeat(500) : OLD);
            wsm.writeMemoryFileUtf8(ahead, LEDGER, firstEntry);
            new MemoryConsolidator(wsm, model, 20).consolidate(ahead).block(TEST_TIMEOUT);
            assertEquals(CURATED, wsm.readMemoryMd(ahead));

            Path ledger = workspace.resolve(LEDGER);
            Files.writeString(ledger, laterEntry, StandardOpenOption.APPEND);
            Files.setLastModifiedTime(ledger, FileTime.from(Instant.now().plusSeconds(1)));
        }

        ScriptedModel next = new ScriptedModel(output(CURATED, "stop"));
        try (WorkspaceManager reopened =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            new MemoryConsolidator(reopened, next, 20).consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(1, next.inputs.size(), "the later ledger append must stay eligible");
            assertTrue(next.userInput(0).contains(laterEntry.strip()));
            assertFalse(next.userInput(0).contains(firstEntry));
        }
    }

    @Test
    void ordinaryCommitResumesFromEofAfterSameMillisecondAppendAndReopen() throws Exception {
        Instant tick = Instant.parse("2026-11-01T12:00:00Z");
        String original = "## First\n[user] original";
        try (WorkspaceManager wsm =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            wsm.writeMemoryFileUtf8(RC, LEDGER, original);
            Files.setLastModifiedTime(workspace.resolve(LEDGER), FileTime.from(tick));
            consolidatorAt(wsm, new ScriptedModel(output(CURATED, "stop")), tick.plusNanos(500_000))
                    .consolidate(RC)
                    .block(TEST_TIMEOUT);
        }
        Files.writeString(
                workspace.resolve(LEDGER), "\n[user] appended", StandardOpenOption.APPEND);
        Files.setLastModifiedTime(workspace.resolve(LEDGER), FileTime.from(tick));
        ScriptedModel next = new ScriptedModel(output(CURATED, "stop"));
        try (WorkspaceManager reopened =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            MemoryConsolidator consolidator = consolidatorAt(reopened, next, tick.plusMillis(2));
            consolidator.consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(1, next.inputs.size());
            assertTrue(next.userInput(0).contains("[user] appended"));
            assertFalse(next.userInput(0).contains(original));
            consolidator.consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(1, next.inputs.size(), "no changes after the second commit");
        }
    }

    @Test
    void olderLedgerRetainsItsEofAcrossAnUnrelatedCompleteBatch() throws Exception {
        InMemoryStore store = new InMemoryStore();
        Instant tick = Instant.parse("2026-11-01T12:00:00Z");
        String original = "[user] original";
        String later = "memory/2026-11-02.md";
        ScriptedModel model =
                new ScriptedModel(
                        output(CURATED, "stop"), output(CURATED, "stop"), output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, original)) {
            seed(store, LEDGER, original, tick.minusSeconds(1));
            consolidatorAt(wsm, model, tick).consolidate(RC).block(TEST_TIMEOUT);
            seed(store, later, "[user] other day", tick.plusSeconds(1));
            consolidatorAt(wsm, model, tick.plusSeconds(2)).consolidate(RC).block(TEST_TIMEOUT);
            seed(store, LEDGER, original + "\n[user] tail", tick.plusSeconds(3));
            consolidatorAt(wsm, model, tick.plusSeconds(4)).consolidate(RC).block(TEST_TIMEOUT);
            assertFalse(model.userInput(2).contains(original));
            assertTrue(model.userInput(2).contains("[user] tail"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sharedStoreCannotApplyAnotherMemorySpacesOffset(boolean differentUser) throws Exception {
        InMemoryStore store = new InMemoryStore();
        RuntimeContext a = RuntimeContext.builder().userId("a").build();
        RuntimeContext b = RuntimeContext.builder().userId(differentUser ? "b" : "a").build();
        RemoteFilesystem first =
                new RemoteFilesystem(store, rc -> List.of("first", rc.getUserId()));
        RemoteFilesystem second =
                differentUser
                        ? first
                        : new RemoteFilesystem(store, rc -> List.of("second", rc.getUserId()));
        try (WorkspaceManager firstSpace = new WorkspaceManager(workspace, first, null);
                WorkspaceManager secondSpace = new WorkspaceManager(workspace, second, null)) {
            firstSpace.writeMemoryFileUtf8(a, LEDGER, "a".repeat(80_000));
            String fresh = "[user] second space starts here";
            secondSpace.writeMemoryFileUtf8(b, LEDGER, fresh + "b".repeat(80_000));
            ScriptedModel firstModel = new ScriptedModel(output(CURATED, "stop"));
            new MemoryConsolidator(firstSpace, firstModel, null, 20, store)
                    .consolidate(a)
                    .block(TEST_TIMEOUT);
            String state = firstSpace.readMemoryFileUtf8(a, MemoryConsolidator.STATE_REL_PATH);
            assertTrue(state.contains(LEDGER + "\t"));
            ScriptedModel secondModel = new ScriptedModel(output(CURATED, "stop"));
            new MemoryConsolidator(secondSpace, secondModel, null, 20, store)
                    .consolidate(b)
                    .block(TEST_TIMEOUT);
            assertTrue(secondModel.userInput(0).contains(fresh));
            assertEquals(
                    state, firstSpace.readMemoryFileUtf8(a, MemoryConsolidator.STATE_REL_PATH));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \t"})
    void fullRecoveryDoesNotSkipTheFirstAppendToABlankLocalLedger(String blank) throws Exception {
        Instant tick = Instant.parse("2026-11-01T12:00:00Z");
        String later = "memory/2026-11-02.md";
        ScriptedModel model =
                new ScriptedModel(
                        output("partial", "length"), output(OLD, "stop"), output(CURATED, "stop"));
        try (WorkspaceManager wsm =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            wsm.writeMemoryFileUtf8(RC, "MEMORY.md", OLD + "x".repeat(500));
            wsm.writeMemoryFileUtf8(RC, LEDGER, "[user] first ledger");
            wsm.writeMemoryFileUtf8(RC, later, blank);
            Path file = workspace.resolve(later);
            Files.setLastModifiedTime(
                    workspace.resolve(LEDGER), FileTime.from(tick.minusSeconds(1)));
            Files.setLastModifiedTime(file, FileTime.from(tick.minusSeconds(1)));
            MemoryConsolidator first = consolidatorAt(wsm, model, tick);
            first.consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(3, model.inputs.size());
            assertEquals(CURATED, wsm.readMemoryMd(RC));
            assertTrue(first.readWatermark(RC).isAfter(Instant.EPOCH));

            String opening = "[user] first append";
            Files.writeString(file, opening + "x".repeat(100), StandardOpenOption.APPEND);
            Files.setLastModifiedTime(file, FileTime.from(tick.plusMillis(1)));
            ScriptedModel next = new ScriptedModel(output(CURATED, "stop"));
            consolidatorAt(wsm, next, tick).consolidate(RC).block(TEST_TIMEOUT);
            assertTrue(next.userInput(0).contains(opening));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \t"})
    void authoritativeBlankLedgerDoesNotFallBackToAStaleHostCopy(String blank) throws Exception {
        Path primary = Files.createDirectory(workspace.resolve("primary"));
        Files.createDirectories(workspace.resolve("memory"));
        Files.writeString(workspace.resolve(LEDGER), "[user] stale host copy");
        LocalFilesystem backend =
                new LocalFilesystem(primary) {
                    @Override
                    public List<FileDownloadResponse> downloadFiles(
                            RuntimeContext rc, List<String> paths) {
                        return paths.stream()
                                .map(
                                        path ->
                                                FileDownloadResponse.fail(
                                                        path, "Download unavailable"))
                                .toList();
                    }
                };
        try (WorkspaceManager wsm = new WorkspaceManager(workspace, backend)) {
            wsm.writeMemoryFileUtf8(RC, LEDGER, blank);
            assertEquals(blank, wsm.readMemoryFileUtf8(RC, LEDGER));
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void danglingLinkDoesNotBlockReadableLocalLedgers() throws Exception {
        ScriptedModel model = new ScriptedModel(output(CURATED, "stop"));
        try (WorkspaceManager wsm =
                new WorkspaceManager(workspace, new LocalFilesystem(workspace))) {
            wsm.writeMemoryFileUtf8(RC, "MEMORY.md", OLD);
            String readable = "[user] readable ledger";
            wsm.writeMemoryFileUtf8(RC, "memory/2026-11-02.md", readable);
            Files.createSymbolicLink(workspace.resolve(LEDGER), Path.of("missing.md"));
            String alias = "memory/2026-11-03.md";
            Files.createSymbolicLink(workspace.resolve(alias), Path.of("2026-11-02.md"));
            assertEquals(
                    readable.length(),
                    wsm.listMemoryFileInfos(RC).stream()
                            .filter(info -> info.path().endsWith(alias))
                            .findFirst()
                            .orElseThrow()
                            .size());
            new MemoryConsolidator(wsm, model, 20).consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(CURATED, wsm.readMemoryMd(RC));
            assertTrue(model.userInput(0).contains("[user] readable ledger"));
        }
    }

    @Test
    void repeatedLineBoundarySelectionKeepsShrinkingWithoutSpendingARequest() throws Exception {
        InMemoryStore store = new InMemoryStore();
        ScriptedModel model =
                new ScriptedModel(output("partial", "length"), output(CURATED, "stop"));
        try (WorkspaceManager wsm =
                memory(store, OLD, "x".repeat(20_000) + "\n" + "y".repeat(80_000))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block();
            assertEquals(2, model.inputs.size());
            int consumed = consolidator.readState(RC).progress().consumed().get(LEDGER);
            assertTrue(consumed > 0 && consumed < 15_000);
            assertEquals(CURATED, wsm.readMemoryMd(RC));
        }
    }

    @Test
    void appendsDuringGenerationCannotTurnRecoveryIntoALargerInputRange() throws Exception {
        InMemoryStore store = new InMemoryStore();
        ScriptedModel model =
                new ScriptedModel(
                        Flux.defer(
                                () -> {
                                    seed(store, LEDGER, "x".repeat(10_000) + "y".repeat(1_000));
                                    return output("partial", "length");
                                }),
                        output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, "x".repeat(10_000))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block();
            assertEquals(2, model.inputs.size());
            assertFalse(model.userInput(1).contains("y".repeat(1_000)));
            assertTrue(consolidator.readState(RC).progress().consumed().get(LEDGER) < 10_000);
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, 1L})
    void fullRecoveryLeavesOnlyTheConcurrentAppendForTheNextRun(long appendMillis)
            throws Exception {
        InMemoryStore store = new InMemoryStore();
        Instant tick = Instant.parse("2026-11-01T12:00:00Z");
        String original = "## Original\n" + "x".repeat(20_000);
        String appended = "\n## Append\n" + "y".repeat(20_000);
        ScriptedModel model =
                new ScriptedModel(
                        Flux.defer(
                                () -> {
                                    seed(
                                            store,
                                            LEDGER,
                                            original + appended,
                                            tick.plusMillis(appendMillis));
                                    return output("partial", "length");
                                }),
                        output(OLD, "stop"),
                        output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD + "x".repeat(500), original)) {
            seed(store, LEDGER, original, tick.minusSeconds(1));
            MemoryConsolidator first = consolidatorAt(wsm, model, tick.plusNanos(123_000));
            first.consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(3, model.inputs.size());
            assertTrue(model.userInput(2).contains(original));
            assertFalse(model.userInput(2).contains("## Append"));
            assertTrue(first.readWatermark(RC).isAfter(Instant.EPOCH));

            ScriptedModel next = new ScriptedModel(output(CURATED, "stop"));
            consolidatorAt(wsm, next, tick).consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(1, next.inputs.size(), "a rounded mtime must not hide the append");
            assertFalse(next.userInput(0).contains("## Original"));
            assertTrue(next.userInput(0).contains("## Append"));
        }
    }

    @Test
    void unreadNonemptyLedgerDoesNotLetTheWatermarkSkipIt() throws Exception {
        InMemoryStore store = new InMemoryStore();
        String later = "memory/2026-11-02.md";
        String oldMemory = OLD + "x".repeat(500);
        seed(store, "MEMORY.md", oldMemory);
        seed(store, LEDGER, "[user] oldest fact");
        seed(store, later, "[user] newer fact");
        AtomicBoolean failFirstRead = new AtomicBoolean(true);
        ScriptedModel model =
                new ScriptedModel(
                        output("partial", "length"), output(OLD, "stop"), output(CURATED, "stop"));
        try (WorkspaceManager wsm =
                new WorkspaceManager(workspace, new RemoteFilesystem(store, NS)) {
                    @Override
                    public String readMemoryFileUtf8(RuntimeContext rc, String path) {
                        return LEDGER.equals(path) && failFirstRead.getAndSet(false)
                                ? ""
                                : super.readMemoryFileUtf8(rc, path);
                    }
                }) {
            MemoryConsolidator first = new MemoryConsolidator(wsm, model, 20);
            first.consolidate(RC).block();
            assertEquals(Instant.EPOCH, first.readWatermark(RC));
            assertEquals(oldMemory, wsm.readMemoryMd(RC));
            assertTrue(model.inputs.isEmpty());

            ScriptedModel next = new ScriptedModel(output(CURATED, "stop"));
            new MemoryConsolidator(wsm, next, 20).consolidate(RC).block();
            assertTrue(next.userInput(0).contains("[user] oldest fact"));
            assertTrue(next.userInput(0).contains("[user] newer fact"));
        }
    }

    @Test
    void pathOnlyListingReadMissCannotReverseTheOrderOfRecovery() throws Exception {
        InMemoryStore store = new InMemoryStore();
        String later = "memory/2026-11-02.md";
        String oldMemory = OLD + "x".repeat(500);
        seed(store, "MEMORY.md", oldMemory);
        seed(store, LEDGER, "[user] oldest fact");
        seed(store, later, "[user] newer fact");
        AtomicBoolean temporarilyUnavailable = new AtomicBoolean(true);
        RemoteFilesystem fs =
                new RemoteFilesystem(store, NS) {
                    @Override
                    public ReadResult read(RuntimeContext rc, String path, int offset, int limit) {
                        return LEDGER.equals(path) && temporarilyUnavailable.get()
                                ? ReadResult.fail("Temporary read failure")
                                : super.read(rc, path, offset, limit);
                    }
                };
        ScriptedModel model =
                new ScriptedModel(
                        Flux.defer(
                                () -> {
                                    temporarilyUnavailable.set(false);
                                    return output("partial", "length");
                                }),
                        output(OLD, "stop"),
                        output(CURATED, "stop"));
        try (WorkspaceManager wsm =
                new WorkspaceManager(workspace, fs) {
                    @Override
                    public List<FileInfo> listMemoryFileInfos(RuntimeContext rc) {
                        // A path-only index can also contain a stale or out-of-scope entry.
                        return List.of(
                                FileInfo.ofFile("memory/2026-10-31.md", 0, ""),
                                FileInfo.ofFile(LEDGER, 0, ""),
                                FileInfo.ofFile(later, 0, ""));
                    }
                }) {
            MemoryConsolidator first = new MemoryConsolidator(wsm, model, 20);
            first.consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(3, model.inputs.size());
            assertFalse(model.userInput(0).contains("[user] oldest fact"));
            assertEquals(oldMemory, wsm.readMemoryMd(RC));
            assertEquals(Instant.EPOCH, first.readWatermark(RC));

            ScriptedModel next = new ScriptedModel(output(CURATED, "stop"));
            new MemoryConsolidator(wsm, next, 20).consolidate(RC).block(TEST_TIMEOUT);
            String prompt = next.userInput(0);
            assertTrue(prompt.contains("[user] oldest fact"));
            assertTrue(prompt.contains("[user] newer fact"));
            assertTrue(prompt.indexOf("oldest fact") < prompt.indexOf("newer fact"));
        }
    }

    @Test
    void earlierRecoveryPrefixCanCommitWhenALaterEmptyLedgerGrows() throws Exception {
        InMemoryStore store = new InMemoryStore();
        String later = "memory/2026-11-02.md";
        seed(store, later, "");
        ScriptedModel model =
                new ScriptedModel(
                        Flux.defer(
                                () -> {
                                    seed(store, later, "[user] later append");
                                    return output("partial", "length");
                                }),
                        output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, "x".repeat(40_000))) {
            MemoryConsolidator first = new MemoryConsolidator(wsm, model, 20);
            first.consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(CURATED, wsm.readMemoryMd(RC));
            assertEquals(Instant.EPOCH, first.readWatermark(RC));
            assertTrue(first.readState(RC).progress().consumed().get(LEDGER) < 40_000);

            ScriptedModel next = new ScriptedModel(output(CURATED, "stop"));
            new MemoryConsolidator(wsm, next, 20).consolidate(RC).block(TEST_TIMEOUT);
            assertTrue(next.userInput(0).contains("[user] later append"));
        }
    }

    @Test
    void retriesUseTheOriginalLedgerReadEvenAfterAnAsyncModelResponse() throws Exception {
        InMemoryStore store = new InMemoryStore();
        String later = "memory/2026-11-02.md";
        AtomicInteger listings = new AtomicInteger();
        AtomicInteger oldestReads = new AtomicInteger();
        AtomicBoolean writeOnNonBlockingThread = new AtomicBoolean();
        ScriptedModel model =
                new ScriptedModel(
                        output("partial", "length"),
                        output("still partial", "length").publishOn(Schedulers.parallel()),
                        output(CURATED, "stop").publishOn(Schedulers.parallel()));
        seed(store, "MEMORY.md", OLD);
        seed(store, LEDGER, "x".repeat(12_000));
        seed(store, later, "y".repeat(12_000));
        try (WorkspaceManager wsm =
                new WorkspaceManager(workspace, new RemoteFilesystem(store, NS)) {
                    @Override
                    public List<FileInfo> listMemoryFileInfos(RuntimeContext rc) {
                        listings.incrementAndGet();
                        return super.listMemoryFileInfos(rc);
                    }

                    @Override
                    public String readMemoryFileUtf8(RuntimeContext rc, String path) {
                        if (LEDGER.equals(path)) {
                            oldestReads.incrementAndGet();
                        }
                        return super.readMemoryFileUtf8(rc, path);
                    }

                    @Override
                    public void writeMemoryFileUtf8(RuntimeContext rc, String path, String value) {
                        if (Schedulers.isInNonBlockingThread()) {
                            writeOnNonBlockingThread.set(true);
                        }
                        super.writeMemoryFileUtf8(rc, path, value);
                    }
                }) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block(TEST_TIMEOUT);
            assertEquals(3, model.inputs.size());
            assertEquals(Instant.EPOCH, consolidator.readWatermark(RC));
            assertEquals(CURATED, wsm.readMemoryMd(RC));
            assertTrue(model.userInput(2).contains("x".repeat(1_000)));
            assertFalse(model.userInput(2).contains("y".repeat(1_000)));
            assertEquals(1, listings.get());
            assertEquals(1, oldestReads.get());
            assertFalse(writeOnNonBlockingThread.get());
        }
    }

    @Test
    void longFirstPayloadLineIsNotReducedToJustItsHeading() throws Exception {
        InMemoryStore store = new InMemoryStore();
        String daily = "\r\n## Memory Flush — 2026-11-01T09:00:00Z\r\n[user] " + "x".repeat(70_000);
        ScriptedModel model = new ScriptedModel(output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, daily)) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block();
            assertTrue(model.userInput(0).contains("[user] xxx"));
            assertTrue(consolidator.readState(RC).progress().consumed().get(LEDGER) > 50_000);
        }
    }

    @Test
    void recoveryShrinksAgainWhenOutputReservationRejectsTheInputLocally() throws Exception {
        InMemoryStore store = new InMemoryStore();
        ScriptedModel model =
                new ScriptedModel(10_000, output("partial", "length"), output(CURATED, "stop"));
        try (WorkspaceManager wsm = memory(store, OLD, "word ".repeat(3_500))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            consolidator.consolidate(RC).block();
            assertEquals(2, model.inputs.size(), "locally rejected input is not sent to the model");
            assertEquals(CURATED, wsm.readMemoryMd(RC));
            assertTrue(consolidator.readState(RC).progress().consumed().get(LEDGER) < 7_500);
        }
    }
}
