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
package io.agentscope.harness.agent.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer.Purpose;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.middleware.CompactionMiddleware;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

class CompactionWarningTest {
    private static final String WARNING_ID = "harness:compaction_warning";
    private static final int INPUT_LIMIT = 5_000;

    /** One token per character, so thresholds in these tests are exact. */
    private static final ContextTokenEstimator CHARS =
            request ->
                    new ContextTokenEstimator.Estimate(
                            request.messages().stream()
                                    .mapToLong(msg -> msg.getTextContent().length())
                                    .sum(),
                            "chars",
                            true);

    private final Agent agent = mock(Agent.class);
    private final Model primary = mock(Model.class);
    private final AgentState state = AgentState.builder().build();
    private final RuntimeContext rc = RuntimeContext.builder().agentState(state).build();
    private final List<ContextManifest> manifests = new ArrayList<>();
    @TempDir Path workspace;

    @BeforeEach
    void setUp() {
        when(primary.getModelName()).thenReturn("primary");
        when(primary.getContextWindowSize()).thenReturn(100_000);
        when(agent.getName()).thenReturn("test");
    }

    @Test
    void isOffByDefault() {
        assertEquals(0, CompactionConfig.builder().build().getWarningBufferRatio());

        ModelCallInput prepared =
                prepare(config().triggerTokens(1_000), List.of(user("x".repeat(999))));

        assertTrue(warnings(prepared).isEmpty());
    }

    @Test
    void disabledWarningNeverMeasuresTheConversation() {
        CompactionMiddleware middleware =
                new CompactionMiddleware(null, new Summarizer(), config().build());

        assertTrue(
                middleware
                        .warning(
                                List.of(user("hello")),
                                () -> {
                                    throw new AssertionError("must not measure");
                                },
                                1,
                                1_000)
                        .isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"799, false", "800, true", "999, true"})
    void warnsOnlyInsideTheTokenBuffer(int tokens, boolean expected) {
        ModelCallInput prepared =
                prepare(
                        config().triggerTokens(1_000).warningBufferRatio(0.2),
                        List.of(user("x".repeat(tokens))));

        List<Msg> warnings = warnings(prepared);
        assertEquals(expected ? 1 : 0, warnings.size());
        if (expected) {
            String text = warnings.get(0).getTextContent();
            assertTrue(text.contains("about " + tokens + " tokens in 1 messages"), text);
            assertTrue(text.contains("at 1000 tokens and"), text);
        }
    }

    @ParameterizedTest
    @CsvSource({"7, false", "8, true", "9, true"})
    void warnsOnlyInsideTheMessageBuffer(int count, boolean expected) {
        List<Msg> history = new ArrayList<>();
        for (int i = 0; i < count; i++) history.add(user("m"));

        ModelCallInput prepared =
                prepare(
                        config().triggerMessages(10).triggerTokens(1_000).warningBufferRatio(0.2),
                        history);

        List<Msg> warnings = warnings(prepared);
        assertEquals(expected ? 1 : 0, warnings.size());
        if (expected) {
            assertTrue(
                    warnings.get(0).getTextContent().contains("at 1000 tokens or 10 messages"),
                    warnings.get(0).getTextContent());
        }
    }

    @Test
    void dynamicTriggerUsesTheConversationAllowanceOfTheRequest() {
        String system = "s".repeat(1_000);
        List<Msg> history = List.of(user("x".repeat(3_300)));
        state.contextMutable().addAll(history);
        List<Msg> messages = new ArrayList<>();
        messages.add(Msg.builder().role(MsgRole.SYSTEM).textContent(system).build());
        messages.addAll(history);

        ModelCallInput prepared =
                builder(config().warningBufferRatio(0.2))
                        .prepare(
                                agent,
                                rc,
                                new ModelCallInput(messages, List.of(), null, primary),
                                "call",
                                Purpose.REASONING)
                        .block();

        // The system message is a fixed input: 5000 - 1000 leaves 4000 for the conversation.
        assertTrue(warnings(prepared).get(0).getTextContent().contains("at 4000 tokens"));
    }

    @Test
    void stateIsNeverChangedAndTheConversationPrefixStaysCacheable() {
        List<Msg> history = List.of(user("x".repeat(900)));

        ModelCallInput prepared =
                prepare(config().triggerTokens(1_000).warningBufferRatio(0.2), history);

        assertEquals(history, state.contextMutable());
        assertEquals(history.get(0), prepared.messages().get(0));
        Msg warning = prepared.messages().get(prepared.messages().size() - 1);
        assertEquals(WARNING_ID, warning.getId());
        assertEquals(MsgRole.USER, warning.getRole());
        assertEquals(true, warning.getMetadata().get(Msg.METADATA_SYNTHETIC));
        assertEquals(false, warning.getMetadata().get(MessageMetadataKeys.CACHE_CONTROL));
        assertTrue(
                manifests.get(0).items().stream()
                        .anyMatch(
                                item ->
                                        item.sourceType().equals("runtime_projection")
                                                && item.sourceId().equals(WARNING_ID)));
    }

    @Test
    void preparingAnAlreadyPreparedRequestKeepsOneWarning() {
        CompactionConfig.Builder config = config().triggerTokens(1_000).warningBufferRatio(0.2);
        ModelCallInput first = prepare(config, List.of(user("x".repeat(900))));

        ModelCallInput second =
                builder(config).prepare(agent, rc, first, "again", Purpose.REASONING).block();

        assertEquals(1, warnings(first).size());
        assertEquals(
                first.messages().stream().map(Msg::getId).toList(),
                second.messages().stream().map(Msg::getId).toList());
        assertEquals(
                warnings(first).get(0).getTextContent(), warnings(second).get(0).getTextContent());
    }

    @Test
    void laterIterationsOfTheSameReplyAreNotWarned() {
        List<Msg> history =
                List.of(user("x".repeat(900)), toolCall("1"), toolResult("1"), notice("synthetic"));

        ModelCallInput prepared =
                prepare(config().triggerTokens(1_000).warningBufferRatio(0.2), history);

        assertTrue(warnings(prepared).isEmpty());
    }

    @Test
    void pendingFinalAnswerRetryIsNotAReplyStart() {
        state.setFinalAnswerRetry(List.of(notice(Msg.METADATA_SYNTHETIC)));

        ModelCallInput prepared =
                prepare(
                        config().triggerTokens(1_000).warningBufferRatio(0.2),
                        List.of(user("x".repeat(900))));

        assertTrue(warnings(prepared).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"synthetic", Msg.METADATA_SYNTHETIC})
    void frameworkNoticesAfterTheUserInputDoNotHideTheReplyStart(String marker) {
        ModelCallInput prepared =
                prepare(
                        config().triggerTokens(1_000).warningBufferRatio(0.2),
                        List.of(user("x".repeat(900)), notice(marker)));

        assertEquals(1, warnings(prepared).size());
    }

    @Test
    void summaryRequestsAreNotWarned() {
        List<Msg> history = List.of(user("x".repeat(900)));
        state.contextMutable().addAll(history);

        ModelCallInput prepared =
                builder(config().triggerTokens(1_000).warningBufferRatio(0.2))
                        .prepare(
                                agent,
                                rc,
                                new ModelCallInput(history, List.of(), null, primary),
                                "call",
                                Purpose.SUMMARY)
                        .block();

        assertTrue(warnings(prepared).isEmpty());
    }

    @Test
    void warningIsDroppedRatherThanOverrunningTheRequestBudget() {
        ModelCallInput prepared =
                prepare(
                        config().warningBufferRatio(0.2),
                        List.of(user("x".repeat(INPUT_LIMIT - 1))));

        assertTrue(warnings(prepared).isEmpty());
        assertEquals("passed", manifests.get(0).validation());
    }

    @Test
    void historyCompactedInThisRequestIsNotWarnedAbout() {
        List<Msg> history = new ArrayList<>();
        for (int i = 0; i < 12; i++) history.add(user("x".repeat(100)));

        ModelCallInput prepared =
                prepare(
                        config().triggerTokens(1_000).keepMessages(1).warningBufferRatio(0.2),
                        history);

        assertTrue(manifests.get(0).transforms().contains("history_compaction"));
        assertTrue(warnings(prepared).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(doubles = {-0.1, 1, Double.NaN, Double.POSITIVE_INFINITY})
    void rejectsRatiosOutsideTheUnitInterval(double ratio) {
        assertThrows(
                IllegalArgumentException.class,
                () -> CompactionConfig.builder().warningBufferRatio(ratio));
    }

    @Test
    void derivedConfigurationsKeepTheRatio() {
        CompactionConfig config = CompactionConfig.builder().warningBufferRatio(0.3).build();

        assertEquals(0.3, config.withEffective(10, 5).getWarningBufferRatio());
    }

    @Test
    void agentWarnsOncePerReplyAndNeverPersistsTheWarning() {
        ToolThenAnswer model = new ToolThenAnswer();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(this);
        RuntimeContext ctx = RuntimeContext.builder().sessionId("warning").build();
        try (HarnessAgent harness =
                HarnessAgent.builder()
                        .name("warning-test")
                        .model(model)
                        .workspace(workspace)
                        .toolkit(toolkit)
                        .stateStore(new InMemoryAgentStateStore())
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .memory(
                                MemoryConfig.builder()
                                        .flushTrigger(MemoryConfig.FlushTrigger.never())
                                        .build())
                        .compaction(
                                CompactionConfig.builder()
                                        .triggerMessages(10)
                                        .warningBufferRatio(0.5)
                                        .build())
                        .disableSubagents()
                        .build()) {
            for (String text : List.of("one", "two")) {
                harness.call(List.of(user(text)), ctx).block(Duration.ofSeconds(30));
            }

            // Reply one starts at 1 message, reply two at 5: only the latter is in the buffer,
            // and its second reasoning step (after the tool result) is not warned again.
            assertEquals(
                    List.of(0L, 0L, 1L, 0L),
                    model.requests.stream()
                            .map(request -> request.stream().filter(this::isWarning).count())
                            .toList());
            assertFalse(
                    harness.getDelegate().getAgentState(ctx).getContext().stream()
                            .anyMatch(this::isWarning));
        }
    }

    @Tool(name = "probe", description = "Returns a marker")
    public String probe() {
        return "ok";
    }

    private CompactionConfig.Builder config() {
        return CompactionConfig.builder()
                .triggerMessages(0)
                .keepTokens(0)
                .flushBeforeCompact(false)
                .prune(null);
    }

    private HarnessContextBuilder builder(CompactionConfig.Builder config) {
        return new HarnessContextBuilder(
                new ContextPolicy(INPUT_LIMIT, 1, 1, CHARS, manifests::add),
                new CompactionMiddleware(null, new Summarizer(), config.build()),
                null);
    }

    private ModelCallInput prepare(CompactionConfig.Builder config, List<Msg> history) {
        state.contextMutable().addAll(history);
        return builder(config)
                .prepare(
                        agent,
                        rc,
                        new ModelCallInput(history, List.of(), null, primary),
                        "call",
                        Purpose.REASONING)
                .block();
    }

    private List<Msg> warnings(ModelCallInput input) {
        return input.messages().stream().filter(this::isWarning).toList();
    }

    private boolean isWarning(Msg msg) {
        return WARNING_ID.equals(msg.getId());
    }

    private static Msg user(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static Msg notice(String marker) {
        return Msg.builder()
                .role(MsgRole.USER)
                .textContent("notice")
                .metadata(Map.of(marker, true))
                .build();
    }

    private static Msg toolCall(String id) {
        return Msg.builder()
                .role(MsgRole.ASSISTANT)
                .content(ToolUseBlock.builder().id(id).name("probe").input(Map.of()).build())
                .build();
    }

    private static Msg toolResult(String id) {
        return Msg.builder()
                .role(MsgRole.TOOL)
                .content(
                        ToolResultBlock.of(id, "probe", TextBlock.builder().text("result").build()))
                .build();
    }

    private static ChatResponse response(ContentBlock block) {
        return ChatResponse.builder().content(List.of(block)).build();
    }

    private static final class Summarizer extends ChatModelBase {
        @Override
        public String getModelName() {
            return "summary";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(response(TextBlock.builder().text("Earlier work.").build()));
        }
    }

    /** Calls the probe tool once per user input, then answers. */
    private static final class ToolThenAnswer extends ChatModelBase {
        private final List<List<Msg>> requests = new CopyOnWriteArrayList<>();

        @Override
        public String getModelName() {
            return "tool-then-answer";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            requests.add(messages);
            ContentBlock block =
                    requests.size() % 2 == 1
                            ? ToolUseBlock.builder()
                                    .id("call-" + requests.size())
                                    .name("probe")
                                    .input(Map.of())
                                    .content("{}")
                                    .build()
                            : TextBlock.builder().text("done").build();
            return Flux.just(response(block));
        }
    }
}
