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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.ThreadCheckpoints;
import io.agentscope.core.journal.ThreadHistory;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.bus.WorkspaceMessageBus;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class HarnessCompactContextTest {
    @TempDir Path workspace;

    @Test
    void registrationRequiresBothOptInAndCompaction() {
        try (HarnessAgent defaults = builder(new Script()).build();
                HarnessAgent disabled =
                        builder(new Script())
                                .compaction(
                                        CompactionConfig.builder()
                                                .enableCompactContext(0.2)
                                                .build())
                                .disableCompaction()
                                .build()) {
            assertNull(defaults.getToolkit().getTool("compact_context"));
            assertNull(disabled.getToolkit().getTool("compact_context"));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> CompactionConfig.builder().enableCompactContext(Double.NaN));
    }

    private HarnessAgent.Builder builder(Script model) {
        return HarnessAgent.builder()
                .name("compact-test")
                .model(model)
                .workspace(workspace)
                .stateStore(new InMemoryAgentStateStore())
                .disableSubagents();
    }

    @Tool(name = "probe", description = "Returns a marker")
    public ToolResultBlock probe() {
        return ToolResultBlock.text("sibling result");
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void realUserMessageEndsEligibilityEvenIfItLooksLikeANotification(
            boolean journal, boolean partialMetadata) {
        var model = new Script();
        model.response = "answer";
        var auxiliary = new Script();
        auxiliary.response = "summary";
        var store = new InMemoryAgentStateStore();
        var ctx = RuntimeContext.builder().sessionId("old").build();
        var call =
                ToolUseBlock.builder()
                        .id("old-call")
                        .name("compact_context")
                        .input(Map.of())
                        .build();
        var result =
                ToolResultBlock.success("pending: compact_context")
                        .withIdAndName("old-call", "compact_context");
        var history =
                List.of(
                        message(MsgRole.USER, "earlier ".repeat(1000)),
                        Msg.builder().role(MsgRole.ASSISTANT).content(call).build(),
                        Msg.builder().role(MsgRole.TOOL).content(result).build(),
                        !partialMetadata
                                ? message(MsgRole.USER, "continue")
                                : message(
                                                MsgRole.USER,
                                                "Automated background event from tool_output.")
                                        .withMetadata(
                                                Map.of(
                                                        "synthetic",
                                                        true,
                                                        "reminderKind",
                                                        "background_event",
                                                        "source",
                                                        "tool_output")));
        try (var agent =
                builder(model)
                        .stateStore(store)
                        .journalEnabled(journal)
                        .disableMemoryHooks()
                        .compaction(
                                CompactionConfig.builder()
                                        .triggerMessages(8)
                                        .triggerTokens(100000)
                                        .keepTokens(0)
                                        .keepMessages(1)
                                        .flushBeforeCompact(false)
                                        .model(auxiliary)
                                        .enableCompactContext(0.999)
                                        .build())
                        .build()) {
            agent.call(history, ctx).block(Duration.ofSeconds(20));
            assertTrue(auxiliary.inputs.isEmpty());
            assertEquals("pending: compact_context", output(model.inputs.get(0), "old-call"));
            var saved =
                    journal
                            ? ThreadCheckpoints.exportState(agent.threadJournal(ctx)).getContext()
                            : store.get(null, "old", "agent_state", AgentState.class)
                                    .orElseThrow()
                                    .getContext();
            assertEquals(results(history), results(saved));
        }
    }

    public record BackgroundProbe(WorkspaceMessageBus bus) {
        @Tool(name = "probe", description = "Report a background event")
        public Mono<ToolResultBlock> notifyInbox() {
            return bus.inboxPush(
                            "receipt",
                            Map.of(
                                    "id",
                                    "job-1",
                                    "source",
                                    "tool_output",
                                    "hint",
                                    "background finished"))
                    .thenReturn(ToolResultBlock.text("sibling result"));
        }
    }

    private static MiddlewareBase editRequest(String projection) {
        return new MiddlewareBase() {
            @Override
            public Set<ExtensionPoint> activePoints() {
                return Set.of(ExtensionPoint.ON_REASONING);
            }

            @Override
            public Flux<AgentEvent> onReasoning(
                    Agent agent,
                    RuntimeContext ctx,
                    ReasoningInput input,
                    Function<ReasoningInput, Flux<AgentEvent>> next) {
                if (results(input.messages()).isEmpty()) return next.apply(input);
                if (!projection.equals("metadata")) {
                    var messages = input.messages();
                    int start = messages.size();
                    while (start > 0 && messages.get(start - 1).getRole() == MsgRole.TOOL) start--;
                    if (start == messages.size()) return next.apply(input);
                    var projected = new java.util.ArrayList<>(messages.subList(0, start));
                    var batch = results(messages.subList(start, messages.size()));
                    if (projection.equals("merged")) projected.add(new ToolResultMessage(batch));
                    else {
                        // An earlier complete exchange can reuse the same call ID in a valid view.
                        var call =
                                ToolUseBlock.builder()
                                        .id("compact")
                                        .name("compact_context")
                                        .input(Map.of())
                                        .build();
                        int beforeUser = projected.size() - 2;
                        projected.add(
                                beforeUser,
                                Msg.builder().role(MsgRole.ASSISTANT).content(call).build());
                        projected.add(
                                beforeUser + 1,
                                new ToolResultMessage(
                                        "compact", "compact_context", "pending: compact_context"));
                        for (int i = batch.size() - 1; i >= 0; i--)
                            projected.add(new ToolResultMessage(batch.get(i)));
                    }
                    return next.apply(
                            new ReasoningInput(projected, input.tools(), input.options()));
                }
                var edited =
                        input.messages().stream()
                                .map(
                                        m ->
                                                m.getRole() == MsgRole.USER
                                                        ? m.withMetadata(
                                                                Map.of("request-only", true))
                                                        : m)
                                .toList();
                return next.apply(new ReasoningInput(edited, input.tools(), input.options()));
            }
        };
    }

    @ParameterizedTest
    @CsvSource({"merged,true", "merged,false", "reordered,true", "reordered,false"})
    void settlesRegroupedResultsOnlyForCurrentAssistant(String projection, boolean journal) {
        var model = new Script();
        var toolkit = new Toolkit();
        toolkit.registerTool(this);
        var store = new InMemoryAgentStateStore();
        var ctx = RuntimeContext.builder().sessionId("projected").build();
        var history = new java.util.ArrayList<Msg>();
        var user = message(MsgRole.USER, "continue");
        history.add(user);
        try (var agent =
                builder(model)
                        .toolkit(toolkit)
                        .journalEnabled(journal)
                        .stateStore(store)
                        .disableMemoryHooks()
                        .middleware(editRequest(projection))
                        .compaction(CompactionConfig.builder().enableCompactContext(0.2).build())
                        .build()) {
            agent.call(history, ctx).block(Duration.ofSeconds(20));
            var next = model.inputs.get(1);
            var saved =
                    journal
                            ? ThreadCheckpoints.exportState(agent.threadJournal(ctx)).getContext()
                            : store.get(null, "projected", "agent_state", AgentState.class)
                                    .orElseThrow()
                                    .getContext();
            if (journal) {
                var raw = ThreadHistory.transcript(agent.threadJournal(ctx)).messages();
                assertEquals("pending: compact_context", output(afterUser(raw, user), "compact"));
            }
            var current = afterUser(next, user);
            var durable = afterUser(saved, user);
            assertEquals(2, durable.stream().filter(m -> m.getRole() == MsgRole.TOOL).count());
            assertEquals(
                    projection.equals("merged") ? 1 : 2,
                    current.stream().filter(m -> m.getRole() == MsgRole.TOOL).count());
            assertEquals("failed", output(durable, "compact"));
            assertEquals("failed", output(current, "compact"));
            assertEquals("sibling result", output(current, "sibling"));
            assertEquals(result(durable, "sibling"), result(current, "sibling"));
            if (projection.equals("reordered")) {
                assertEquals("pending: compact_context", output(next, "compact"));
                assertEquals(2, results(saved).size());
            }
        }
    }

    private static List<Msg> afterUser(List<Msg> messages, Msg user) {
        return messages.stream().dropWhile(m -> !user.getId().equals(m.getId())).skip(1).toList();
    }

    @ParameterizedTest
    @CsvSource({
        "inbox,true",
        "inbox,false",
        "metadata,true",
        "metadata,false",
        "limit,true",
        "limit,false",
        "automatic,true",
        "automatic,false"
    })
    void settlesCurrentBatch(String scenario, boolean journal) {
        boolean inbox = scenario.equals("inbox");
        boolean automatic = scenario.equals("automatic");
        boolean limit = scenario.equals("limit") || automatic;
        var model = new Script();
        var auxiliary = new Script();
        auxiliary.response = "summary";
        var store = new InMemoryAgentStateStore();
        var ctx = RuntimeContext.builder().sessionId("receipt").build();
        var toolkit = new Toolkit();
        var builder =
                builder(model)
                        .stateStore(store)
                        .journalEnabled(journal)
                        .disableMemoryHooks()
                        .maxIters(limit ? 1 : 10)
                        .compaction(
                                CompactionConfig.builder()
                                        .triggerMessages(automatic ? 5 : 10)
                                        .triggerTokens(100000)
                                        .keepTokens(0)
                                        .keepMessages(1)
                                        .flushBeforeCompact(false)
                                        .model(auxiliary)
                                        .enableCompactContext(0.999)
                                        .build());
        if (inbox) {
            var bus = new WorkspaceMessageBus(new LocalFilesystem(workspace, true, 10), "/bus");
            builder.messageBus(bus);
            toolkit.registerTool(new BackgroundProbe(bus));
        } else {
            toolkit.registerTool(this);
            if (!limit) builder.middleware(editRequest("metadata"));
        }
        try (var agent = builder.toolkit(toolkit).build()) {
            var history =
                    List.of(
                            message(MsgRole.USER, "large history ".repeat(500)),
                            message(MsgRole.ASSISTANT, "previous answer"),
                            message(MsgRole.USER, "continue"));
            agent.call(history, ctx).block(Duration.ofSeconds(20));
            var next = model.inputs.get(1);
            var saved =
                    journal
                            ? ThreadCheckpoints.exportState(agent.threadJournal(ctx)).getContext()
                            : store.get(null, "receipt", "agent_state", AgentState.class)
                                    .orElseThrow()
                                    .getContext();
            if (journal)
                assertEquals(
                        "pending: compact_context",
                        output(
                                ThreadHistory.transcript(agent.threadJournal(ctx)).messages(),
                                "compact"));
            if (inbox) {
                assertEquals("job-1", next.get(next.size() - 1).getMetadata().get("hintId"));
                assertEquals(
                        1,
                        saved.stream()
                                .filter(m -> "job-1".equals(m.getMetadata().get("hintId")))
                                .count());
            } else if (limit) {
                var instruction = next.get(next.size() - 1);
                assertTrue(instruction.getTextContent().contains("maximum iterations"));
                assertTrue(saved.stream().noneMatch(m -> m.getId().equals(instruction.getId())));
            } else {
                assertTrue(
                        next.stream().anyMatch(m -> m.getMetadata().containsKey("request-only")));
                assertTrue(
                        saved.stream().noneMatch(m -> m.getMetadata().containsKey("request-only")));
            }
            String receipt = output(next, "compact");
            assertTrue(
                    inbox
                            ? receipt.startsWith("compressed before_messages=")
                            : receipt.equals("failed"),
                    receipt);
            assertEquals(results(next), results(saved));
            assertEquals("sibling result", output(next, "sibling"));
            assertEquals(
                    List.of("compact", "sibling"),
                    next.stream()
                            .flatMap(m -> m.getContentBlocks(ToolUseBlock.class).stream())
                            .map(ToolUseBlock::getId)
                            .sorted()
                            .toList());
            if (automatic) {
                assertEquals(1, auxiliary.inputs.size());
                assertTrue(
                        next.stream()
                                .anyMatch(
                                        m ->
                                                ConversationCompactor.SUMMARY_MSG_NAME.equals(
                                                        m.getName())));
                assertEquals(history.get(0).getId(), saved.get(0).getId());
                return;
            }
            assertEquals(inbox ? 1 : 0, auxiliary.inputs.size());
            agent.call(
                            List.of(message(MsgRole.USER, "another turn")),
                            RuntimeContext.builder().sessionId("receipt").build())
                    .block(Duration.ofSeconds(20));
            assertEquals(receipt, output(model.inputs.get(2), "compact"));
            assertEquals(inbox ? 1 : 0, auxiliary.inputs.size());
        }
    }

    public static class ImageProbe {
        @Tool(name = "probe", description = "Returns three inline images")
        public ToolResultBlock images() {
            return ToolResultBlock.of(
                    List.of(
                            new ImageBlock(new Base64Source("image/png", "AQ==")),
                            new ImageBlock(new Base64Source("image/png", "Ag==")),
                            new ImageBlock(new Base64Source("image/png", "Aw=="))));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void capsSiblingImagesBeforeRequestedCompaction(boolean failSecondUpload) {
        var uploads = new CopyOnWriteArrayList<String>();
        var filesystem =
                new LocalFilesystem(workspace) {
                    @Override
                    public List<FileUploadResponse> uploadFiles(
                            RuntimeContext context, List<Map.Entry<String, byte[]>> files) {
                        String path = files.get(0).getKey();
                        if (path.startsWith("large_tool_results/context-images/")) {
                            uploads.add(path);
                            if (failSecondUpload && uploads.size() == 2)
                                return List.of(FileUploadResponse.fail(path, "test failure"));
                        }
                        return super.uploadFiles(context, files);
                    }
                };
        Script model = new Script();
        Script auxiliary = new Script();
        auxiliary.response = "summary";
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new ImageProbe());
        RuntimeContext ctx = RuntimeContext.builder().sessionId("images").build();
        try (HarnessAgent agent =
                builder(model)
                        .toolkit(toolkit)
                        .abstractFilesystem(filesystem)
                        .compaction(
                                CompactionConfig.builder()
                                        .model(auxiliary)
                                        .maxImages(1)
                                        .triggerMessages(10)
                                        .triggerTokens(100000)
                                        .keepTokens(0)
                                        .keepMessages(1)
                                        .flushBeforeCompact(false)
                                        .enableCompactContext(0.999)
                                        .build())
                        .build()) {
            var history =
                    List.of(
                            message(MsgRole.USER, "large history ".repeat(500)),
                            message(MsgRole.ASSISTANT, "previous answer"),
                            message(MsgRole.USER, "continue"));
            agent.call(history, ctx).block(Duration.ofSeconds(20));
            assertEquals(2, model.inputs.size());
            assertEquals(2, uploads.size());
            var next = model.inputs.get(1);
            var log = agent.threadJournal(ctx);
            var original = ThreadHistory.transcript(log).messages();
            var saved = ThreadCheckpoints.exportState(log).getContext();
            assertEquals("pending: compact_context", output(original, "compact"));
            assertTrue(output(next, "compact").startsWith("compressed before_messages="));
            assertEquals(results(next), results(saved));
            var calls =
                    next.stream()
                            .flatMap(m -> m.getContentBlocks(ToolUseBlock.class).stream())
                            .map(ToolUseBlock::getId)
                            .sorted()
                            .toList();
            assertEquals(List.of("compact", "sibling"), calls);
            assertEquals(
                    calls, results(next).stream().map(ToolResultBlock::getId).sorted().toList());
            var raw = result(original, "sibling").getOutput();
            var retained = result(next, "sibling").getOutput();
            assertEquals(3, raw.stream().filter(ImageBlock.class::isInstance).count());
            if (failSecondUpload) {
                assertEquals(raw, retained);
            } else {
                assertEquals(3, retained.size());
                for (int i = 0; i < 2; i++) {
                    assertTrue(((TextBlock) retained.get(i)).getText().contains(uploads.get(i)));
                    assertEquals(
                            (byte) (i + 1),
                            filesystem
                                    .downloadFiles(ctx, List.of(uploads.get(i)))
                                    .get(0)
                                    .content()[0]);
                }
                assertEquals(raw.get(2), retained.get(2));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"128000, 80000", "128000, 0", "0, 0"})
    void shortConversationDoesNotUseBufferedMessageCount(int window, int trigger) {
        String receipt = requestAt(window, trigger, 42, false);
        assertTrue(receipt.startsWith("not_long_enough estimated_tokens="), receipt);
        String[] fields = receipt.split(" ");
        int used = Integer.parseInt(fields[1].split("=")[1]);
        int threshold = Integer.parseInt(fields[2].split("=")[1]);
        assertTrue(used > 11000 && used < 12000, receipt);
        if (trigger > 0) {
            assertEquals(64000, threshold);
            // Invert the 20% buffer using the actual estimate for this complete tool batch.
            int boundary = used * 5 / 4;
            assertTrue(
                    requestAt(window, boundary + 1, 42, false)
                            .endsWith("threshold_tokens=" + (used + 1)));
            requestAt(window, boundary, 42, true);
        } else if (window == 0) {
            // The 64K input fallback also has to accommodate fixed inputs.
            assertTrue(threshold > used && threshold < 51200, receipt);
        } else {
            assertTrue(threshold > 64000, receipt);
        }
    }

    @Test
    void automaticMessageThresholdStillAppliesToPendingBatch() {
        requestAt(128000, 80000, 47, false, null);
        requestAt(128000, 80000, 47, true, 50);
    }

    private String requestAt(int window, int trigger, int count, boolean compressed) {
        return requestAt(window, trigger, count, compressed, 50);
    }

    private String requestAt(
            int window, int trigger, int count, boolean compressed, Integer triggerMessages) {
        var model =
                new Script() {
                    @Override
                    public int getContextWindowSize() {
                        return window;
                    }
                };
        var auxiliary = new Script();
        auxiliary.response = "summary";
        var toolkit = new Toolkit();
        toolkit.registerTool(this);
        var history = new java.util.ArrayList<Msg>();
        for (int i = 0; i < count; i++) {
            history.add(
                    message(i % 2 == 0 ? MsgRole.ASSISTANT : MsgRole.USER, "data ".repeat(128)));
        }
        var config = CompactionConfig.builder();
        if (triggerMessages != null) config.triggerMessages(triggerMessages);
        try (var agent =
                builder(model)
                        .toolkit(toolkit)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .disableMemoryHooks()
                        .compaction(
                                config.model(auxiliary)
                                        .triggerTokens(trigger)
                                        .keepTokens(0)
                                        .keepMessages(1)
                                        .flushBeforeCompact(false)
                                        .enableCompactContext(0.2)
                                        .build())
                        .build()) {
            var ctx =
                    RuntimeContext.builder()
                            .sessionId("tokens-" + trigger + "-" + triggerMessages)
                            .build();
            agent.call(history, ctx).block(Duration.ofSeconds(20));
            assertEquals(2, model.inputs.size());
            String receipt = output(model.inputs.get(1), "compact");
            assertEquals(compressed ? 1 : 0, auxiliary.inputs.size(), receipt);
            assertEquals(compressed, receipt.startsWith("compressed"), receipt);
            return receipt;
        }
    }

    @Test
    void failedRequestAtAutomaticThresholdRetainsBatchAndReadableHistory() {
        var model = new Script();
        var auxiliary = new Script();
        auxiliary.response = "invalid";
        var toolkit = new Toolkit();
        toolkit.registerTool(this);
        var ctx = RuntimeContext.builder().sessionId("fallback").build();
        var earlier = message(MsgRole.USER, "large history ".repeat(500));
        try (var agent =
                builder(model)
                        .toolkit(toolkit)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .journalEnabled(true)
                        .memory(
                                MemoryConfig.builder()
                                        .flushTrigger(MemoryConfig.FlushTrigger.never())
                                        .build())
                        .compaction(
                                CompactionConfig.builder()
                                        .model(auxiliary)
                                        .triggerMessages(5)
                                        .triggerTokens(100000)
                                        .keepTokens(0)
                                        .keepMessages(1)
                                        .enableCompactContext(0.2)
                                        .build())
                        .build()) {
            agent.call(
                            List.of(
                                    earlier,
                                    message(MsgRole.ASSISTANT, "previous answer"),
                                    message(MsgRole.USER, "continue")),
                            ctx)
                    .block(Duration.ofSeconds(20));
            var saved = ThreadCheckpoints.exportState(agent.threadJournal(ctx)).getContext();
            assertEquals(2, auxiliary.inputs.size());
            assertTrue(saved.get(0).getTextContent().contains("thread_history("));
            assertEquals("failed", output(saved, "compact"));
            assertEquals("sibling result", output(saved, "sibling"));
            assertEquals(results(saved), results(model.inputs.get(1)));
            var raw = ThreadHistory.transcript(agent.threadJournal(ctx)).messages();
            assertTrue(raw.stream().anyMatch(m -> m.getId().equals(earlier.getId())));
            assertEquals("pending: compact_context", output(raw, "compact"));
        }
    }

    @ParameterizedTest
    @CsvSource({
        "10, summary, compressed, true",
        "0, summary, compressed, false",
        "10, summary, compressed, false",
        "100, summary, not_long_enough, false",
        "10, invalid, failed, false",
        "10, incomplete, failed, false",
        "10, content_filter, failed, true",
        "10, error, failed, false"
    })
    void completesBatchBeforeNextRequest(
            int threshold, String response, String expected, boolean journal) {
        Script model = new Script();
        Script auxiliary = new Script();
        auxiliary.response = response;
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(this);
        InMemoryAgentStateStore store = new InMemoryAgentStateStore();
        RuntimeContext ctx = RuntimeContext.builder().sessionId("test").build();
        try (HarnessAgent agent =
                builder(model)
                        .toolkit(toolkit)
                        .journalEnabled(journal)
                        .stateStore(store)
                        .memory(
                                MemoryConfig.builder()
                                        .flushPrompt("custom extraction")
                                        .flushTrigger(MemoryConfig.FlushTrigger.never())
                                        .build())
                        .compaction(
                                CompactionConfig.builder()
                                        .model(auxiliary)
                                        .triggerMessages(threshold)
                                        .triggerTokens(100000)
                                        .keepTokens(0)
                                        .keepMessages(1)
                                        .enableCompactContext(threshold == 100 ? 0.5 : 0.999)
                                        .build())
                        .build()) {
            assertNotNull(agent.getToolkit().getTool("compact_context"));
            List<Msg> history =
                    List.of(
                            message(MsgRole.USER, "large history ".repeat(500)),
                            message(MsgRole.ASSISTANT, "previous answer"),
                            message(MsgRole.USER, "continue"));
            assertEquals(
                    "done",
                    agent.call(history, ctx).block(Duration.ofSeconds(20)).getTextContent());
            assertEquals(2, model.inputs.size());
            List<Msg> next = model.inputs.get(1);
            List<Msg> saved =
                    journal
                            ? ThreadCheckpoints.exportState(agent.threadJournal(ctx)).getContext()
                            : store.get(null, "test", "agent_state", AgentState.class)
                                    .orElseThrow()
                                    .getContext();
            if (journal) {
                List<Msg> transcript =
                        ThreadHistory.transcript(agent.threadJournal(ctx)).messages();
                assertEquals("pending: compact_context", output(transcript, "compact"));
                assertTrue(
                        transcript.stream()
                                .anyMatch(m -> m.getId().equals(history.get(0).getId())));
                agent.streamEvents(
                                List.of(message(MsgRole.USER, "next turn")),
                                RuntimeContext.builder().sessionId("test").build())
                        .blockLast(Duration.ofSeconds(20));
                assertEquals(results(saved), results(model.inputs.get(2)));
            }
            assertEquals(results(saved), results(next));
            assertEquals(
                    List.of("compact", "sibling"),
                    results(next).stream().map(ToolResultBlock::getId).sorted().toList());
            assertEquals("sibling result", output(next, "sibling"));
            String receipt = output(next, "compact");
            assertTrue(receipt.startsWith(expected), receipt);
            boolean compressed = expected.equals("compressed");
            assertEquals(
                    compressed,
                    ConversationCompactor.SUMMARY_MSG_NAME.equals(saved.get(0).getName()));
            assertTrue(next.stream().anyMatch(m -> m.getId().equals(saved.get(0).getId())));
            if (compressed) {
                int batchSize =
                        (int) next.stream().filter(m -> m.getRole() == MsgRole.TOOL).count() + 1;
                assertEquals(
                        "compressed before_messages="
                                + (history.size() + batchSize)
                                + " after_messages="
                                + (saved.size() - 1),
                        receipt);
            } else assertEquals(history.get(0).getId(), saved.get(0).getId());
            assertEquals(threshold == 100 ? 0 : 2, auxiliary.inputs.size());
            if (threshold != 100)
                assertEquals("custom extraction", auxiliary.inputs.get(0).get(0).getTextContent());
        }
    }

    private static List<ToolResultBlock> results(List<Msg> messages) {
        return messages.stream()
                .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                .toList();
    }

    private static ToolResultBlock result(List<Msg> messages, String id) {
        return results(messages).stream()
                .filter(r -> id.equals(r.getId()))
                .findFirst()
                .orElseThrow();
    }

    private static String output(List<Msg> messages, String id) {
        return ((TextBlock) result(messages, id).getOutput().get(0)).getText();
    }

    private static Msg message(MsgRole role, String value) {
        return Msg.builder().role(role).content(TextBlock.builder().text(value).build()).build();
    }

    private static class Script extends ChatModelBase {
        final List<List<Msg>> inputs = new CopyOnWriteArrayList<>();
        String response;

        @Override
        public String getModelName() {
            return "script";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            inputs.add(List.copyOf(messages));
            if (response == null && inputs.size() == 1) {
                return Flux.just(
                        ChatResponse.builder()
                                .content(
                                        List.of(
                                                ToolUseBlock.builder()
                                                        .id("compact")
                                                        .name("compact_context")
                                                        .input(Map.of())
                                                        .build(),
                                                ToolUseBlock.builder()
                                                        .id("sibling")
                                                        .name("probe")
                                                        .input(Map.of())
                                                        .build()))
                                .build());
            }
            String text = "done";
            if (response != null) {
                if (inputs.size() == 1) text = "NO_REPLY";
                else if (response.equals("incomplete") || response.equals("content_filter"))
                    return Flux.just(
                            ChatResponse.builder()
                                    .finishReason(response)
                                    .content(
                                            List.of(
                                                    TextBlock.builder()
                                                            .text("partial summary")
                                                            .build()))
                                    .build());
                else if (response.equals("error"))
                    return Flux.error(new IllegalStateException("summary failed"));
                else text = response.equals("invalid") ? " " : "short summary";
            }
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text(text).build()))
                            .build());
        }
    }
}
