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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.harness.agent.context.ContextBudgetExceededException;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

/**
 * Commit gate for {@link MemoryConsolidator}: only a complete, valid consolidation result may
 * replace {@code MEMORY.md} and advance the watermark. Everything else — a length-truncated
 * partial, empty text, tool-call output, an over-budget body, a model error, a pre-commit
 * cancellation, or a rejected auxiliary call — must leave the old memory and the watermark
 * untouched so the next maintenance run retries on the same ledgers.
 */
class MemoryConsolidatorCommitGateTest {

    private static final String OLD_MEMORY = "# Old Memory\n- stale fact";

    @TempDir Path workspace;

    private static void seedDailyLedger(InMemoryStore store, List<String> ns, String content) {
        seedFile(store, ns, "memory/" + LocalDate.now() + ".md", content);
    }

    private static void seedFile(
            InMemoryStore store, List<String> ns, String path, String content) {
        store.put(
                ns,
                path,
                Map.of(
                        "content",
                        content,
                        "encoding",
                        "utf-8",
                        "modified_at",
                        Instant.now().toString()));
    }

    private static ChatResponse textChunk(String text) {
        return ChatResponse.builder()
                .id("chunk")
                .content(List.of(TextBlock.builder().text(text).build()))
                .build();
    }

    private static ChatResponse finishChunk(String finishReason) {
        return ChatResponse.builder()
                .id("chunk")
                .content(List.of())
                .finishReason(finishReason)
                .build();
    }

    /** Model replaying one scripted response stream per call and recording every input. */
    private static final class ScriptedModel implements Model {

        private final List<Flux<ChatResponse>> scripts;
        private final List<List<Msg>> inputs = new ArrayList<>();
        private final int contextWindowSize;
        private int call;

        ScriptedModel(List<Flux<ChatResponse>> scripts) {
            this(scripts, 0);
        }

        ScriptedModel(List<Flux<ChatResponse>> scripts, int contextWindowSize) {
            this.scripts = scripts;
            this.contextWindowSize = contextWindowSize;
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            inputs.add(List.copyOf(messages));
            return scripts.get(call++);
        }

        @Override
        public String getModelName() {
            return "scripted-consolidation-model";
        }

        @Override
        public int getContextWindowSize() {
            return contextWindowSize;
        }
    }

    // ======================================================================
    // Acceptance demo: length-truncated partial is refused, the later valid
    // complete result is committed and advances the watermark.
    // ======================================================================

    @Test
    void lengthPartialRejected_thenValidResultCommitted() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "- fresh fact one");

        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(
                                        textChunk("partial text that got cut mid-senten"),
                                        finishChunk("length")),
                                Flux.just(
                                        textChunk("# Curated\n- fresh fact one"),
                                        finishChunk("stop"))));

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            RuntimeContext rc = RuntimeContext.empty();

            // First run: the model hit its output limit mid-body. The old memory and the
            // watermark must survive so the next run re-merges the same ledger.
            consolidator.consolidate(rc).block();

            assertEquals(
                    OLD_MEMORY,
                    wsm.readMemoryMd(rc),
                    "truncated partial must not replace MEMORY.md");
            assertEquals(
                    Instant.EPOCH,
                    consolidator.readWatermark(rc),
                    "truncated partial must not advance the watermark");

            // Second run: a complete, valid, in-budget result commits and advances.
            consolidator.consolidate(rc).block();

            assertEquals("# Curated\n- fresh fact one", wsm.readMemoryMd(rc));
            assertTrue(
                    consolidator.readWatermark(rc).isAfter(Instant.EPOCH),
                    "successful consolidation must advance the watermark");
        }
    }

    // ======================================================================
    // Oversized inputs: an oversized MEMORY.md or ledger entry must not fail the merge,
    // which is the only step that can shrink MEMORY.md again.
    // ======================================================================

    @Test
    void oversizedMemoryAndSingleOversizedEntryAreCappedAndStillCommit() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        String filler = "x".repeat(MemoryConsolidator.INPUT_CAP_FLOOR_CHARS * 2);
        seedFile(store, ns, "MEMORY.md", "# Curated\n- old fact\n" + filler + "\n- memory tail");
        // One entry without a header: it is merged head-truncated, never left out.
        seedDailyLedger(store, ns, "- fresh fact\n" + filler + "\n- ledger tail");

        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(
                                        textChunk("# Curated\n- fresh fact"),
                                        finishChunk("stop"))));

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            RuntimeContext rc = RuntimeContext.empty();
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 4000);
            consolidator.consolidate(rc).block();

            String userPrompt = text(model.inputs.get(0).get(1));
            String ledger = ledgerSection(userPrompt);
            assertTrue(userPrompt.contains("- old fact"), "MEMORY.md keeps its head");
            assertFalse(ledger.contains("- memory tail"));
            assertTrue(ledger.contains("- fresh fact"));
            assertFalse(ledger.contains("- ledger tail"));
            assertTrue(
                    ledger.length() < MemoryConsolidator.INPUT_CAP_FLOOR_CHARS + 200,
                    "a single oversized entry is cut to the batch cap: " + ledger.length());
            assertEquals("# Curated\n- fresh fact", wsm.readMemoryMd(rc));
            assertTrue(consolidator.readWatermark(rc).isAfter(Instant.EPOCH));
        }
    }

    // ======================================================================
    // Bounded batch: the merge consumes the oldest entries first. When the cap cuts the
    // batch, the watermark must stay and the next run must resume with the skipped entries.
    // ======================================================================

    private static final String OLDER_DAY = LocalDate.now().minusDays(1).toString();

    /** One small entry on the previous day, then three entries on today's ledger. */
    private static void seedTwoDayBacklog(InMemoryStore store, List<String> ns) {
        seedFile(store, ns, "memory/" + OLDER_DAY + ".md", "- fresh fact one");
        seedDailyLedger(
                store,
                ns,
                "## Memory Save — 2026-01-01T00:00:00Z\n"
                        + "y".repeat(40_000)
                        + "\n\n## Memory Save — 2026-01-01T01:00:00Z\n"
                        + "z".repeat(40_000)
                        + "\n\n## Memory Save — 2026-01-01T02:00:00Z\n- fresh fact three\n");
    }

    private static ScriptedModel twoPassModel() {
        return new ScriptedModel(
                List.of(
                        Flux.just(textChunk("# Curated\n- merged batch one"), finishChunk("stop")),
                        Flux.just(
                                textChunk("# Curated\n- merged batch two"), finishChunk("stop"))));
    }

    private static String ledgerSection(String userPrompt) {
        return userPrompt.substring(userPrompt.indexOf("New daily ledger entries to merge"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void outputLimitRetriesOldestEntryAndResumesAtTheNextEntry(boolean customPrompt) {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("output-limit-recovery");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        String first = "## 09:00\n- 优先上海🚄\n";
        String second = "## 10:00\n- 也接受杭州";
        seedFile(store, ns, "memory/" + OLDER_DAY + ".md", first + second);
        String laterFile = "memory/" + LocalDate.now() + ".md";
        String alreadyMerged = "- previously merged from a later ledger";
        seedFile(store, ns, laterFile, alreadyMerged);
        seedFile(
                store,
                ns,
                MemoryConsolidator.STATE_REL_PATH,
                Instant.EPOCH + "\n" + laterFile + "\t" + alreadyMerged.length());
        ChatResponse limit =
                ChatResponse.builder()
                        .finishReason("incomplete")
                        .metadata(Map.of("openai.response.incomplete_reason", "max_output_tokens"))
                        .build();
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(textChunk("discard this partial"), limit),
                                Flux.just(textChunk("优先上海🚄"), finishChunk("stop")),
                                Flux.just(textChunk("优先上海🚄，也接受杭州"), finishChunk("stop"))));
        try (WorkspaceManager manager = new WorkspaceManager(workspace, fs)) {
            MemoryConsolidator consolidator =
                    customPrompt
                            ? new MemoryConsolidator(
                                    manager,
                                    model,
                                    "Return the full Markdown within %d tokens (%d chars).",
                                    10)
                            : new MemoryConsolidator(manager, model, 100);
            RuntimeContext rc = RuntimeContext.empty();
            consolidator.consolidate(rc).block();

            assertEquals(2, model.inputs.size(), "a length limit should trigger a smaller request");
            String original = ledgerSection(text(model.inputs.get(0).get(1)));
            String retry = ledgerSection(text(model.inputs.get(1).get(1)));
            assertTrue(original.contains(first.strip()));
            assertTrue(original.contains(second));
            assertTrue(retry.contains(first.strip()));
            assertFalse(retry.contains(second));
            assertEquals(text(model.inputs.get(0).get(0)), text(model.inputs.get(1).get(0)));
            assertEquals("优先上海🚄", manager.readMemoryMd(rc));
            assertEquals(Instant.EPOCH, consolidator.readWatermark(rc));

            consolidator.consolidate(rc).block();
            String remainder = ledgerSection(text(model.inputs.get(2).get(1)));
            assertTrue(remainder.contains(second));
            assertFalse(remainder.contains(first.strip()));
            assertFalse(remainder.contains(alreadyMerged));
            assertEquals("优先上海🚄，也接受杭州", manager.readMemoryMd(rc));
            assertTrue(consolidator.readWatermark(rc).isAfter(Instant.EPOCH));
        }
    }

    @Test
    void longExistingMemoryCanBeUpdatedWithoutGeneratingItsUnchangedLines() {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("long-memory-recovery");
        String prefix = "# Memory\r\n- [user] " + "保留这条已核实的偏好🚄".repeat(60) + "\r\n";
        String tail = "\r\n- [observed] uses Java 17";
        String redundant = "旧地点".repeat(1_000);
        seedFile(store, ns, "MEMORY.md", prefix + redundant + tail);
        seedDailyLedger(store, ns, "## Update\n- [user] 2026-01-02 moved to 上海");
        String replacement = "- [user] 2026-01-02 moved to 上海";
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(textChunk("incomplete rewrite"), finishChunk("length")),
                                Flux.just(
                                        textChunk("REPLACE 3 3\n" + replacement),
                                        finishChunk("stop"))));
        try (WorkspaceManager manager =
                new WorkspaceManager(workspace, new RemoteFilesystem(store, ns))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(manager, model, 300);
            RuntimeContext rc = RuntimeContext.empty();
            consolidator.consolidate(rc).block();
            assertEquals(2, model.inputs.size());
            assertTrue(text(model.inputs.get(1).get(0)).contains("REPLACE"));
            assertTrue(text(model.inputs.get(1).get(1)).contains("3: " + redundant));
            assertEquals(prefix + replacement + tail, manager.readMemoryMd(rc));
            assertTrue(consolidator.readWatermark(rc).isAfter(Instant.EPOCH));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "plain Markdown",
                "REPLACE 2 1\ntext",
                "REPLACE 1 3\ntext",
                "REPLACE 0 1\ntext",
                "REPLACE 1 1\n",
                "REPLACE 2 2\n" + OLD_MEMORY
            })
    void invalidEditsDoNotAdvanceEvenWhenProviderReportsStop(String response) {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("invalid-edit");
        String original = "a".repeat(64) + "\nold";
        seedFile(store, ns, "MEMORY.md", original);
        seedDailyLedger(store, ns, "## First\nfirst\n## Second\nsecond");
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(finishChunk("length")),
                                Flux.just(textChunk(response), finishChunk("stop"))));
        try (WorkspaceManager manager =
                new WorkspaceManager(workspace, new RemoteFilesystem(store, ns))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(manager, model, 20);
            RuntimeContext rc = RuntimeContext.empty();
            consolidator.consolidate(rc).block();
            assertEquals(2, model.inputs.size());
            assertEquals(original, manager.readMemoryMd(rc));
            assertEquals(MemoryConsolidator.ConsolidationState.INITIAL, consolidator.readState(rc));
        }
    }

    @Test
    void aSecondOutputLimitLeavesBothEntriesPending() {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("repeated-limit");
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "## First\nfirst\n## Second\nsecond");
        Flux<ChatResponse> partial = Flux.just(textChunk("partial"), finishChunk("length"));
        ScriptedModel model = new ScriptedModel(List.of(partial, partial));
        try (WorkspaceManager manager =
                new WorkspaceManager(workspace, new RemoteFilesystem(store, ns))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(manager, model, 20);
            RuntimeContext rc = RuntimeContext.empty();
            consolidator.consolidate(rc).block();
            assertEquals(2, model.inputs.size());
            assertEquals(OLD_MEMORY, manager.readMemoryMd(rc));
            assertEquals(MemoryConsolidator.ConsolidationState.INITIAL, consolidator.readState(rc));
        }
    }

    @Test
    void anOversizedFirstEntryCannotAdvanceViaAHeadOnlyRetry() {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("oversized-entry");
        String memory = "# Memory\n" + "保留".repeat(50);
        seedFile(store, ns, "MEMORY.md", memory);
        seedDailyLedger(
                store,
                ns,
                "## First\n"
                        + "中".repeat(MemoryConsolidator.INPUT_CAP_FLOOR_CHARS)
                        + "🚄未读结尾\n## Second\nsecond");
        ScriptedModel model = new ScriptedModel(List.of(Flux.just(finishChunk("length"))));
        try (WorkspaceManager manager =
                new WorkspaceManager(workspace, new RemoteFilesystem(store, ns))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(manager, model, 20);
            RuntimeContext rc = RuntimeContext.empty();
            consolidator.consolidate(rc).block();
            assertEquals(1, model.inputs.size());
            assertEquals(memory, manager.readMemoryMd(rc));
            assertEquals(MemoryConsolidator.ConsolidationState.INITIAL, consolidator.readState(rc));
        }
    }

    @Test
    void retryStopsReadingAtItsTextLimitAndLeavesTheWholeBatchPending() {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("retry-budget");
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "## First\nfirst\n## Second\nsecond");
        AtomicBoolean cancelled = new AtomicBoolean();
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(textChunk("partial"), finishChunk("length")),
                                Flux.just(textChunk("x".repeat(81)))
                                        .concatWith(Flux.never())
                                        .doOnCancel(() -> cancelled.set(true))));
        try (WorkspaceManager manager =
                new WorkspaceManager(workspace, new RemoteFilesystem(store, ns))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(manager, model, 20);
            RuntimeContext rc = RuntimeContext.empty();
            consolidator.consolidate(rc).block(Duration.ofSeconds(5));
            assertTrue(cancelled.get());
            assertEquals(2, model.inputs.size());
            assertEquals(OLD_MEMORY, manager.readMemoryMd(rc));
            assertEquals(MemoryConsolidator.ConsolidationState.INITIAL, consolidator.readState(rc));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aConcurrentMemoryOrCursorChangeDiscardsTheRetry(boolean changeMemory) {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("concurrent-retry");
        String path = "memory/" + LocalDate.now() + ".md";
        String first = "## First\nfirst\n";
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedFile(store, ns, path, first + "## Second\nsecond");
        String otherBody = "# Updated by another writer";
        String otherState = Instant.EPOCH + "\n" + path + "\t" + first.length();
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(finishChunk("length")),
                                Flux.defer(
                                        () -> {
                                            if (changeMemory) {
                                                seedFile(store, ns, "MEMORY.md", otherBody);
                                            } else {
                                                seedFile(
                                                        store,
                                                        ns,
                                                        MemoryConsolidator.STATE_REL_PATH,
                                                        otherState);
                                            }
                                            return Flux.just(
                                                    textChunk("# Stale rewrite"),
                                                    finishChunk("stop"));
                                        })));
        try (WorkspaceManager manager =
                new WorkspaceManager(workspace, new RemoteFilesystem(store, ns))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(manager, model, 20);
            RuntimeContext rc = RuntimeContext.empty();
            consolidator.consolidate(rc).block();
            assertEquals(2, model.inputs.size());
            assertEquals(changeMemory ? otherBody : OLD_MEMORY, manager.readMemoryMd(rc));
            assertEquals(
                    changeMemory ? "" : otherState,
                    manager.readMemoryFileUtf8(rc, MemoryConsolidator.STATE_REL_PATH));
        }
    }

    @Test
    void cutBatchKeepsTheWatermarkAndTheNextRunMergesTheSkippedEntries() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedTwoDayBacklog(store, ns);
        ScriptedModel model = twoPassModel();

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            RuntimeContext rc = RuntimeContext.empty();
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 4000);

            // First run: the oldest entries fill the cap; "fresh fact three" does not fit.
            consolidator.consolidate(rc).block();

            String first = ledgerSection(text(model.inputs.get(0).get(1)));
            assertTrue(first.contains("### " + OLDER_DAY + ".md"));
            assertTrue(first.contains("- fresh fact one"));
            assertTrue(first.contains("yyy"));
            assertFalse(first.contains("- fresh fact three"));
            assertTrue(first.length() <= MemoryConsolidator.INPUT_CAP_FLOOR_CHARS);
            assertEquals("# Curated\n- merged batch one", wsm.readMemoryMd(rc));
            assertEquals(
                    Instant.EPOCH,
                    consolidator.readWatermark(rc),
                    "a cut batch must not advance the watermark past the unmerged entries");
            // The state keeps the watermark and, per ledger, how far it has been read.
            String today = "memory/" + LocalDate.now() + ".md";
            assertTrue(
                    wsm.readMemoryFileUtf8(rc, MemoryConsolidator.STATE_REL_PATH)
                            .startsWith(
                                    Instant.EPOCH
                                            + "\nmemory/"
                                            + OLDER_DAY
                                            + ".md\t"
                                            + "- fresh fact one".length()
                                            + "\n"
                                            + today
                                            + "\t"));

            // Second run: only the skipped entry remains, so the watermark may advance.
            consolidator.consolidate(rc).block();

            String second = ledgerSection(text(model.inputs.get(1).get(1)));
            assertFalse(second.contains("- fresh fact one"), "consumed entries are not re-sent");
            assertFalse(second.contains("yyy"), "the cut entry itself was consumed");
            assertFalse(second.contains(OLDER_DAY), "consumed files are not re-read");
            assertTrue(second.contains("zzz"));
            assertTrue(second.contains("- fresh fact three"));
            assertEquals("# Curated\n- merged batch two", wsm.readMemoryMd(rc));
            assertTrue(consolidator.readWatermark(rc).isAfter(Instant.EPOCH));
        }
    }

    @Test
    void writesToEarlierLedgersBetweenPassesAreMergedBeforeTheWatermarkAdvances() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedTwoDayBacklog(store, ns);
        ScriptedModel model = twoPassModel();

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            RuntimeContext rc = RuntimeContext.empty();
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 4000);

            // First run: the older ledger is consumed, the batch is cut inside today's.
            consolidator.consolidate(rc).block();
            assertEquals(Instant.EPOCH, consolidator.readWatermark(rc));

            // Between the passes a writer on another local date appends to the already
            // consumed ledger and creates an even earlier one.
            seedFile(
                    store,
                    ns,
                    "memory/" + OLDER_DAY + ".md",
                    "- fresh fact one\n\n"
                            + "## Memory Save — 2026-01-01T03:00:00Z\n"
                            + "- late fact from another date\n");
            String earliest = LocalDate.now().minusDays(2).toString();
            seedFile(store, ns, "memory/" + earliest + ".md", "- fresh fact from an earlier date");

            // Second run: the batch fits, so it completes — the writes in between must be
            // merged before the watermark may move past them.
            consolidator.consolidate(rc).block();

            String second = ledgerSection(text(model.inputs.get(1).get(1)));
            assertTrue(second.contains("- late fact from another date"));
            assertTrue(second.contains("- fresh fact from an earlier date"));
            assertTrue(second.contains("- fresh fact three"));
            assertFalse(second.contains("- fresh fact one"), "consumed entries are not re-sent");
            assertFalse(second.contains("yyy"), "consumed entries are not re-sent");
            assertTrue(
                    second.indexOf("- late fact from another date") < second.indexOf("zzz"),
                    "the earlier ledger still comes first");
            assertTrue(
                    consolidator.readWatermark(rc).isAfter(Instant.EPOCH),
                    "the watermark may advance once the writes between the passes are merged");

            // Nothing is left pending: a third run reads no entry and calls no model.
            consolidator.consolidate(rc).block();
            assertEquals(2, model.inputs.size());
        }
    }

    @Test
    void cutBatchProgressIsVisibleThroughTheWatermarkStore() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedTwoDayBacklog(store, ns);
        ScriptedModel model = twoPassModel();

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            RuntimeContext rc = RuntimeContext.empty();
            // Watermark reads prefer the store, so the progress must travel with it.
            MemoryConsolidator consolidator =
                    new MemoryConsolidator(
                            wsm,
                            model,
                            MemoryConsolidator.DEFAULT_CONSOLIDATION_PROMPT,
                            4000,
                            store);

            consolidator.consolidate(rc).block();

            StoreItem item = store.get(List.of("memory", "consolidation"), "watermark");
            assertEquals(0L, ((Number) item.value().get("ts")).longValue());
            Map<String, Integer> progress =
                    MemoryConsolidator.Progress.parse((String) item.value().get("progress"))
                            .consumed();
            assertEquals(2, progress.size(), "one offset per ledger read so far");
            assertEquals(
                    "- fresh fact one".length(),
                    progress.get("memory/" + OLDER_DAY + ".md"),
                    "the fully read ledger is recorded at its end");
            int offset = progress.get("memory/" + LocalDate.now() + ".md");
            assertTrue(
                    offset > 0 && offset < 40_100,
                    "progress points at the skipped entry: " + offset);

            consolidator.consolidate(rc).block();

            assertTrue(
                    ledgerSection(text(model.inputs.get(1).get(1))).contains("- fresh fact three"));
            StoreItem advanced = store.get(List.of("memory", "consolidation"), "watermark");
            assertTrue(((Number) advanced.value().get("ts")).longValue() > 0);
            assertNull(advanced.value().get("progress"), "a fully merged run clears the progress");
        }
    }

    @Test
    void memoryWithinBodyTargetIsNotCut() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        // Above the floor, but inside a 30k-token body target (120k chars).
        String memory =
                "# Curated\n" + "x".repeat(MemoryConsolidator.INPUT_CAP_FLOOR_CHARS + 1_000);
        seedFile(store, ns, "MEMORY.md", memory);
        seedDailyLedger(store, ns, "- fresh fact");

        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(
                                        textChunk("# Curated\n- fresh fact"),
                                        finishChunk("stop"))));

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            new MemoryConsolidator(wsm, model, 30_000).consolidate(RuntimeContext.empty()).block();
        }

        assertTrue(text(model.inputs.get(0).get(1)).contains(memory));
    }

    private static String text(Msg message) {
        return ((TextBlock) message.getContent().get(0)).getText();
    }

    // ======================================================================
    // Tool-call / mixed output is not a valid MEMORY.md body: refused.
    // ======================================================================

    @Test
    void toolCallMixedOutputRejected() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "- fresh fact one");

        ChatResponse toolCallChunk =
                ChatResponse.builder()
                        .id("chunk")
                        .content(
                                List.of(
                                        TextBlock.builder()
                                                .text("# Curated\n- fresh fact one")
                                                .build(),
                                        ToolUseBlock.builder()
                                                .id("call-1")
                                                .name("save_memory")
                                                .input(Map.of("k", "v"))
                                                .build()))
                        .finishReason("tool_calls")
                        .build();
        ScriptedModel model = new ScriptedModel(List.of(Flux.just(toolCallChunk)));

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            RuntimeContext rc = RuntimeContext.empty();

            consolidator.consolidate(rc).block();

            assertEquals(
                    OLD_MEMORY,
                    wsm.readMemoryMd(rc),
                    "a response containing tool calls must not replace MEMORY.md");
            assertEquals(Instant.EPOCH, consolidator.readWatermark(rc));
        }
    }

    // ======================================================================
    // A complete but over-budget body (the same max-chars target the prompt
    // states) is refused — MEMORY.md must stay bounded.
    // ======================================================================

    @Test
    void earlierIncompleteSignalsAndToolResultsCannotBeHiddenByTheFinalStopChunk() {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("all-chunk-gate");
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "- fresh fact one");
        ChatResponse metadata =
                ChatResponse.builder()
                        .id("meta")
                        .content(List.of())
                        .metadata(Map.of("openai.response.incomplete_reason", "max_output_tokens"))
                        .build();
        ChatResponse clearedMetadata =
                ChatResponse.builder()
                        .id("meta-clear")
                        .content(List.of())
                        .metadata(Map.of("openai.response.incomplete_reason", "content_filter"))
                        .finishReason("stop")
                        .build();
        ChatResponse result =
                ChatResponse.builder()
                        .id("tool-result")
                        .content(List.of(ToolResultBlock.success("plausible memory")))
                        .build();
        List<Flux<ChatResponse>> scripts =
                List.of(
                        Flux.just(textChunk("partial"), finishChunk("length"), finishChunk("stop")),
                        Flux.just(
                                textChunk("partial"),
                                finishChunk("incomplete"),
                                metadata,
                                clearedMetadata),
                        Flux.just(
                                metadata,
                                textChunk("partial"),
                                finishChunk("incomplete"),
                                finishChunk("stop")),
                        Flux.just(textChunk("plausible memory"), result, finishChunk("stop")));
        ScriptedModel model = new ScriptedModel(scripts);
        try (WorkspaceManager manager =
                new WorkspaceManager(workspace, new RemoteFilesystem(store, ns))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(manager, model, 20);
            for (int i = 0; i < scripts.size(); i++) {
                consolidator.consolidate(RuntimeContext.empty()).block();
                assertEquals(OLD_MEMORY, manager.readMemoryMd(RuntimeContext.empty()));
                assertEquals(Instant.EPOCH, consolidator.readWatermark(RuntimeContext.empty()));
            }
        }
    }

    @Test
    void nonLimitIncompleteNeverWritesMemoryOrAdvancesEitherWatermark() {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("non-limit-incomplete");
        Instant oldWatermark = Instant.parse("2020-01-01T00:00:00Z");
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "## First\n- fresh fact one\n## Second\n- another fact");
        seedFile(store, ns, MemoryConsolidator.STATE_REL_PATH, oldWatermark.toString());
        store.put(
                List.of("memory", "consolidation"),
                "watermark",
                Map.of("ts", oldWatermark.toEpochMilli()));
        StoreItem oldStoreWatermark = store.get(List.of("memory", "consolidation"), "watermark");
        ChatResponse filtered =
                ChatResponse.builder()
                        .id("filtered")
                        .content(List.of(TextBlock.builder().text("partial").build()))
                        .finishReason("incomplete")
                        .metadata(Map.of("openai.response.incomplete_reason", "content_filter"))
                        .build();
        ChatResponse filteredStop =
                ChatResponse.builder()
                        .id("filtered-stop")
                        .content(List.of())
                        .finishReason("stop")
                        .metadata(Map.of("openai.response.incomplete_reason", "content_filter"))
                        .build();
        ChatResponse missingReason =
                ChatResponse.builder()
                        .id("missing-reason")
                        .content(List.of(TextBlock.builder().text("partial").build()))
                        .finishReason("incomplete")
                        .metadata(Map.of("provider", "fake"))
                        .build();
        List<Flux<ChatResponse>> scripts =
                List.of(
                        Flux.just(textChunk("partial"), finishChunk("incomplete")),
                        Flux.just(
                                textChunk("partial"),
                                finishChunk("INCOMPLETE"),
                                finishChunk("stop")),
                        Flux.just(filtered),
                        Flux.just(filtered, finishChunk("stop")),
                        Flux.just(textChunk("partial"), finishChunk("incomplete"), filteredStop),
                        Flux.just(missingReason, finishChunk("stop")));
        ScriptedModel model = new ScriptedModel(scripts);
        RuntimeContext rc = RuntimeContext.empty();
        try (WorkspaceManager manager =
                spy(new WorkspaceManager(workspace, new RemoteFilesystem(store, ns)))) {
            MemoryConsolidator consolidator =
                    new MemoryConsolidator(
                            manager,
                            model,
                            MemoryConsolidator.DEFAULT_CONSOLIDATION_PROMPT,
                            20,
                            store);
            for (Flux<ChatResponse> script : scripts) {
                var output =
                        script.collect(
                                        MemoryConsolidator.ConsolidationOutput::new,
                                        MemoryConsolidator.ConsolidationOutput::accept)
                                .block();
                assertNotNull(output);
                assertFalse(output.outputLimited(), "regression must not rely on the limit gate");
                assertTrue(output.incomplete(), "an incomplete chunk permanently vetoes commit");
                consolidator.consolidate(rc).block();
                assertEquals(OLD_MEMORY, manager.readMemoryMd(rc));
                assertEquals(oldWatermark, consolidator.readWatermark(rc));
                assertEquals(
                        oldWatermark.toString(),
                        manager.readMemoryFileUtf8(rc, MemoryConsolidator.STATE_REL_PATH));
                StoreItem watermark = store.get(List.of("memory", "consolidation"), "watermark");
                assertEquals(oldStoreWatermark.version(), watermark.version());
                assertEquals(oldStoreWatermark.value(), watermark.value());
            }
            verify(manager, never()).writeMemoryFileUtf8(any(), anyString(), anyString());
            verify(manager, never()).appendMemoryFileUtf8(any(), anyString(), anyString());
            assertEquals(scripts.size(), model.inputs.size());
        }
    }

    @Test
    void missingFinishReasonStillCommitsCompleteConsolidation() {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("legacy-finish-reason");
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "- fresh fact one");
        ScriptedModel model =
                new ScriptedModel(
                        List.of(Flux.just(textChunk("# Curated"), textChunk("\n- fresh fact"))));
        try (WorkspaceManager manager =
                new WorkspaceManager(workspace, new RemoteFilesystem(store, ns))) {
            MemoryConsolidator consolidator = new MemoryConsolidator(manager, model, 20);
            RuntimeContext rc = RuntimeContext.empty();
            consolidator.consolidate(rc).block();
            assertEquals("# Curated\n- fresh fact", manager.readMemoryMd(rc));
            assertTrue(consolidator.readWatermark(rc).isAfter(Instant.EPOCH));
        }
    }

    @Test
    void overBudgetOutputRejected() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "- fresh fact one");

        // consolidationMaxTokens = 20 → the prompt-level body target is ~80 chars; the
        // model returned a complete ("stop") body far beyond it.
        String overBudget = "x".repeat(200);
        ScriptedModel model =
                new ScriptedModel(List.of(Flux.just(textChunk(overBudget), finishChunk("stop"))));

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            RuntimeContext rc = RuntimeContext.empty();

            consolidator.consolidate(rc).block();

            assertEquals(
                    OLD_MEMORY,
                    wsm.readMemoryMd(rc),
                    "an over-budget body must not replace MEMORY.md");
            assertEquals(Instant.EPOCH, consolidator.readWatermark(rc));
        }
    }

    // ======================================================================
    // The consolidation call goes through the budget-only auxiliary boundary:
    // a tiny context window rejects the prepared input before the model is
    // even called — memory and watermark stay untouched.
    // ======================================================================

    @Test
    void budgetRejectedInput_keepsMemoryAndWatermark() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "- fresh fact one");

        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(
                                        textChunk("# Curated\n- fresh fact one"),
                                        finishChunk("stop"))),
                        16);

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            RuntimeContext rc = RuntimeContext.empty();

            RuntimeException error =
                    assertThrows(
                            RuntimeException.class, () -> consolidator.consolidate(rc).block());

            assertTrue(
                    error instanceof ContextBudgetExceededException
                            || error.getCause() instanceof ContextBudgetExceededException,
                    "expected the auxiliary boundary's budget rejection, got: " + error);
            assertEquals(OLD_MEMORY, wsm.readMemoryMd(rc));
            assertEquals(Instant.EPOCH, consolidator.readWatermark(rc));
            assertTrue(model.inputs.isEmpty(), "the model must not be called on a rejected input");
        }
    }

    // ======================================================================
    // The auxiliary call carries exactly the two consolidation messages —
    // no parent conversation history, tools, or task projection.
    // ======================================================================

    @Test
    void auxiliaryCall_carriesOnlyConsolidationMessages() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "- fresh fact one");

        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(
                                        textChunk("# Curated\n- fresh fact one"),
                                        finishChunk("stop"))));

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);

            consolidator.consolidate(RuntimeContext.empty()).block();

            assertEquals(1, model.inputs.size());
            List<Msg> sent = model.inputs.get(0);
            assertEquals(2, sent.size(), "only the SYSTEM prompt and USER payload may be sent");
            assertEquals(MsgRole.SYSTEM, sent.get(0).getRole());
            assertEquals(MsgRole.USER, sent.get(1).getRole());
            String userPayload = sent.get(1).getTextContent();
            assertTrue(userPayload.contains(OLD_MEMORY), "old MEMORY.md must be in the payload");
            assertTrue(
                    userPayload.contains("- fresh fact one"),
                    "ledger entries must be in the payload");
        }
    }

    // ======================================================================
    // A model error mid-stream must not overwrite anything: the commit step
    // never runs.
    // ======================================================================

    @Test
    void modelErrorMidStream_keepsMemoryAndWatermark() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "- fresh fact one");

        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(textChunk("# Curated\n- fresh fact one"))
                                        .concatWith(
                                                Flux.error(
                                                        new RuntimeException("model exploded")))));

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            RuntimeContext rc = RuntimeContext.empty();

            RuntimeException error =
                    assertThrows(
                            RuntimeException.class, () -> consolidator.consolidate(rc).block());
            assertEquals("model exploded", error.getMessage());

            assertEquals(OLD_MEMORY, wsm.readMemoryMd(rc));
            assertEquals(Instant.EPOCH, consolidator.readWatermark(rc));
        }
    }

    // ======================================================================
    // Cancelling the subscription before the stream completes (pre-commit)
    // must not overwrite anything.
    // ======================================================================

    @Test
    void cancelledBeforeCommit_keepsMemoryAndWatermark() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "- fresh fact one");

        CountDownLatch firstChunkConsumed = new CountDownLatch(1);
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(textChunk("# Curated\n- fresh fact one"))
                                        .doOnNext(c -> firstChunkConsumed.countDown())
                                        .concatWith(Flux.never())));

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            RuntimeContext rc = RuntimeContext.empty();

            Disposable subscription = consolidator.consolidate(rc).subscribe();
            assertTrue(firstChunkConsumed.await(5, TimeUnit.SECONDS), "stream must have started");
            subscription.dispose();

            assertEquals(OLD_MEMORY, wsm.readMemoryMd(rc));
            assertEquals(Instant.EPOCH, consolidator.readWatermark(rc));
        }
    }

    // ======================================================================
    // The watermark advances only after the MEMORY.md write is confirmed.
    // Here the host-side write fails silently (the target path is occupied
    // by a directory, and the local writer swallows the IO error): without
    // a read-back confirmation the watermark would advance past ledgers
    // that never landed.
    // ======================================================================

    @Test
    void unconfirmedWrite_doesNotAdvanceWatermark() throws Exception {
        Path memDir = workspace.resolve("memory");
        Files.createDirectories(memDir);
        String today = LocalDate.now().toString();
        Files.writeString(memDir.resolve(today + ".md"), "- fresh fact one\n");
        // MEMORY.md cannot be written: a directory occupies its host-side path.
        Files.createDirectory(workspace.resolve("MEMORY.md"));

        SandboxBackedFilesystem sandboxFs = new SandboxBackedFilesystem();
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(
                                        textChunk("# Curated\n- fresh fact one"),
                                        finishChunk("stop"))));

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, sandboxFs)) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            RuntimeContext rc = RuntimeContext.empty();

            consolidator.consolidate(rc).block();

            assertEquals(
                    Instant.EPOCH,
                    consolidator.readWatermark(rc),
                    "the watermark must not advance when the MEMORY.md write is unconfirmed");
            assertTrue(
                    Files.notExists(memDir.resolve(MemoryConsolidator.STATE_FILE)),
                    "no consolidation state may be recorded for an unconfirmed write");
        }
    }

    // ======================================================================
    // Empty / whitespace-only output is not a memory body: refused.
    // ======================================================================

    @Test
    void emptyOutput_keepsMemoryAndWatermark() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "- fresh fact one");

        ScriptedModel model =
                new ScriptedModel(List.of(Flux.just(textChunk("   \n"), finishChunk("stop"))));

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            RuntimeContext rc = RuntimeContext.empty();

            consolidator.consolidate(rc).block();

            assertEquals(OLD_MEMORY, wsm.readMemoryMd(rc));
            assertEquals(Instant.EPOCH, consolidator.readWatermark(rc));
        }
    }

    // ======================================================================
    // The gate keeps the current identity routing: with a namespace derived
    // from the runtime context's user, a refused result leaves that user's
    // memory and watermark untouched, a valid result lands in the same
    // namespace, and another user's memory is never crossed.
    // ======================================================================

    @Test
    void gateRunsThroughIdentityRoutedNamespace() throws Exception {
        InMemoryStore store = new InMemoryStore();
        RemoteFilesystem fs = new RemoteFilesystem(store, rc -> List.of("runtime", rc.getUserId()));
        seedFile(store, List.of("runtime", "u1"), "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, List.of("runtime", "u1"), "- fresh fact one");
        seedFile(store, List.of("runtime", "u2"), "MEMORY.md", "# Other user's memory");

        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(
                                        textChunk("partial text that got cut mid-senten"),
                                        finishChunk("length")),
                                Flux.just(
                                        textChunk("# Curated\n- fresh fact one"),
                                        finishChunk("stop"))));

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            MemoryConsolidator consolidator = new MemoryConsolidator(wsm, model, 20);
            RuntimeContext rc = RuntimeContext.builder().userId("u1").sessionId("s1").build();

            consolidator.consolidate(rc).block();

            assertEquals(OLD_MEMORY, wsm.readMemoryMd(rc));
            assertEquals(Instant.EPOCH, consolidator.readWatermark(rc));

            consolidator.consolidate(rc).block();

            assertEquals("# Curated\n- fresh fact one", wsm.readMemoryMd(rc));
            assertTrue(consolidator.readWatermark(rc).isAfter(Instant.EPOCH));

            StoreItem other = store.get(List.of("runtime", "u2"), "MEMORY.md");
            assertEquals(
                    "# Other user's memory",
                    other.value().get("content"),
                    "another identity's memory must stay untouched");
        }
    }

    // ======================================================================
    // With a BaseStore mounted, the watermark lives in the store (CAS write,
    // store-preferred read): a gate refusal leaves it absent, and only the
    // confirmed commit creates it.
    // ======================================================================

    @Test
    void storeWatermark_advancesOnlyOnCommittedResult() throws Exception {
        InMemoryStore store = new InMemoryStore();
        List<String> ns = List.of("gate-test");
        RemoteFilesystem fs = new RemoteFilesystem(store, ns);
        seedFile(store, ns, "MEMORY.md", OLD_MEMORY);
        seedDailyLedger(store, ns, "- fresh fact one");

        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                Flux.just(
                                        textChunk("partial text that got cut mid-senten"),
                                        finishChunk("length")),
                                Flux.just(
                                        textChunk("# Curated\n- fresh fact one"),
                                        finishChunk("stop"))));

        try (WorkspaceManager wsm = new WorkspaceManager(workspace, fs)) {
            MemoryConsolidator consolidator =
                    new MemoryConsolidator(
                            wsm, model, MemoryConsolidator.DEFAULT_CONSOLIDATION_PROMPT, 20, store);
            RuntimeContext rc = RuntimeContext.empty();

            consolidator.consolidate(rc).block();

            assertNull(
                    store.get(List.of("memory", "consolidation"), "watermark"),
                    "a refused result must not create the store watermark");
            assertEquals(Instant.EPOCH, consolidator.readWatermark(rc));

            consolidator.consolidate(rc).block();

            StoreItem watermark = store.get(List.of("memory", "consolidation"), "watermark");
            assertNotNull(watermark, "a committed result must write the store watermark");
            assertTrue(
                    ((Number) watermark.value().get("ts")).longValue() > 0,
                    "the store watermark must carry the run timestamp");
            assertTrue(consolidator.readWatermark(rc).isAfter(Instant.EPOCH));
        }
    }
}
