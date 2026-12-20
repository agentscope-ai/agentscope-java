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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.ThreadCheckpoints;
import io.agentscope.core.journal.ThreadHistory;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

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
                                        .enableCompactContext(0.5)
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
    @CsvSource({
        "10, summary, compressed, true",
        "0, summary, compressed, false",
        "10, summary, compressed, false",
        "100, summary, not_long_enough, false",
        "10, invalid, failed, false",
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
                                        .enableCompactContext(threshold == 0 ? 0.999 : 0.5)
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
