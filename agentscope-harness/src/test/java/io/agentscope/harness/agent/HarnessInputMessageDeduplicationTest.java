/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agui.adapter.AguiAdapterConfig;
import io.agentscope.core.agui.adapter.AguiAgentAdapter;
import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.core.agui.middleware.InputMessageDeduplicationMiddleware;
import io.agentscope.core.agui.model.AguiMessage;
import io.agentscope.core.agui.model.AguiTool;
import io.agentscope.core.agui.model.RunAgentInput;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.InMemoryAgentStateStore;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

/**
 * {@link InputMessageDeduplicationMiddleware} registered on the {@code HarnessAgent} builder: it runs
 * for the delegate agent's call, also when a workspace makes the builder derive the runtime context,
 * and a caller's immutable input list is left untouched.
 */
class HarnessInputMessageDeduplicationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /** The front-end tool the agent asks the client to run. */
    private static final List<AguiTool> FRONT_END_TOOL =
            List.of(
                    new AguiTool(
                            "lookup",
                            "runs in the browser",
                            Map.of("type", "object", "properties", Map.of())));

    @TempDir Path workspace;

    private Model mockModel;
    private List<List<Msg>> modelInputs;

    @BeforeEach
    void setUp() {
        mockModel = mock(Model.class);
        modelInputs = new ArrayList<>();
    }

    @Test
    void fullTranscriptDedup_survivesSessionDefaultsDerivation() throws Exception {
        when(mockModel.getModelName()).thenReturn("stub");
        when(mockModel.stream(anyList(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            modelInputs.add(new ArrayList<>(invocation.getArgument(0)));
                            return Flux.just(textResponse("done"));
                        });
        // workspace(...) forces ensureSessionDefaults onto the derivation path. Memory hooks
        // stay off: their post-call flush and consolidation are fire-and-forget model calls on
        // background threads, orthogonal to dedup and timed against the assertions below.
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("harness-dedup")
                        .model(mockModel)
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .middleware(new InputMessageDeduplicationMiddleware())
                        .disableMemoryHooks()
                        .build()) {
            AguiAgentAdapter adapter =
                    new AguiAgentAdapter(agent, AguiAdapterConfig.defaultConfig());
            String threadId = "t-harness-dedup";

            adapter.run(input(threadId, "r-1", AguiMessage.userMessage("u1", "hello")))
                    .collectList()
                    .block(TIMEOUT);
            assertEquals(1, modelInputs.size());
            assertEquals(List.of("hello"), conversationTexts(modelInputs.get(0)));

            List<AguiEvent> events =
                    adapter.run(
                                    input(
                                            threadId,
                                            "r-2",
                                            AguiMessage.userMessage("u1", "hello"),
                                            AguiMessage.assistantMessage("a1", "done"),
                                            AguiMessage.userMessage("u2", "again")))
                            .collectList()
                            .block(TIMEOUT);

            assertTrue(noRunError(events), "full transcript replay must not fail the run");
            // One reasoning invocation per run. The derived delegate context still dedups: the
            // second one sees the history exactly once, not the transcript re-appended.
            assertEquals(2, modelInputs.size());
            assertEquals(List.of("hello", "done", "again"), conversationTexts(modelInputs.get(1)));
        }
    }

    @Test
    void dedupedInput_sparesTheCallerImmutableList_throughDerivation() throws Exception {
        when(mockModel.getModelName()).thenReturn("stub");
        when(mockModel.stream(anyList(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            modelInputs.add(new ArrayList<>(invocation.getArgument(0)));
                            return Flux.just(textResponse("done"));
                        });
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("harness-mutable")
                        .model(mockModel)
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .middleware(new InputMessageDeduplicationMiddleware())
                        .disableMemoryHooks()
                        .build()) {
            agent.streamEvents(List.of(userMsg("first")), rc("s-harness-mutable"))
                    .blockLast(TIMEOUT);
            // Freshly generated ids: the anchor hits through the role+content fallback.
            List<Msg> immutableFullResend =
                    List.of(userMsg("first"), assistantText("done"), userMsg("second"));

            agent.streamEvents(immutableFullResend, rc("s-harness-mutable")).blockLast(TIMEOUT);

            // The deduplication stripped a private copy: the caller's immutable list is untouched
            // and the model saw the history exactly once plus the new turn.
            assertEquals(3, immutableFullResend.size());
            assertEquals(List.of("first", "done", "second"), conversationTexts(modelInputs.get(1)));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void newMessageWhileAFrontEndToolWaits_closesTheCallOnlyWithPendingToolRecovery(
            boolean recovery) throws Exception {
        when(mockModel.getModelName()).thenReturn("stub");
        List<ChatResponse> answers = new ArrayList<>(List.of(toolCallResponse("lookup", "call_1")));
        when(mockModel.stream(anyList(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            modelInputs.add(new ArrayList<>(invocation.getArgument(0)));
                            return Flux.just(
                                    answers.isEmpty() ? textResponse("done") : answers.remove(0));
                        });
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("harness-recovery")
                        .model(mockModel)
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .middleware(new InputMessageDeduplicationMiddleware())
                        .enablePendingToolRecovery(recovery)
                        .disableMemoryHooks()
                        .build()) {
            AguiAgentAdapter adapter =
                    new AguiAgentAdapter(agent, AguiAdapterConfig.defaultConfig());
            String threadId = "t-harness-recovery";
            runWithFrontEndTool(
                    adapter, threadId, "r-1", List.of(AguiMessage.userMessage("u1", "hello")));

            // The user writes a new message instead of answering the front-end tool.
            List<AguiEvent> events =
                    runWithFrontEndTool(
                            adapter,
                            threadId,
                            "r-2",
                            List.of(
                                    AguiMessage.userMessage("u1", "hello"),
                                    AguiMessage.userMessage("u2", "forget it, just answer")));

            List<String> errors = runErrors(events);
            if (recovery) {
                // The middleware stands in for the result, so the agent answers the new message.
                assertEquals(List.of(), errors, () -> "the new message must not fail the run");
                assertEquals(2, modelInputs.size());
                assertEquals(
                        List.of("call_1"),
                        toolResults(modelInputs.get(1)).stream()
                                .map(ToolResultBlock::getId)
                                .toList(),
                        "the waiting call got its result");
                assertTrue(
                        conversationTexts(modelInputs.get(1)).contains("forget it, just answer"));
            } else {
                // The agent keeps its own rule: nothing stands in for the result, the run fails.
                assertEquals(
                        1, errors.size(), () -> "the new message must fail the run: " + events);
                assertTrue(
                        errors.get(0).contains("Pending tool calls exist without results"),
                        errors.get(0));
                assertEquals(1, modelInputs.size(), "the new message never reaches the model");
            }
        }
    }

    // ---------- helpers ----------

    private static ChatResponse textResponse(String text) {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(text).build()))
                .build();
    }

    private static RuntimeContext rc(String sessionId) {
        return RuntimeContext.builder().userId("u-harness").sessionId(sessionId).build();
    }

    private static Msg userMsg(String text) {
        return Msg.builder()
                .name("user")
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static Msg assistantText(String text) {
        return Msg.builder()
                .name("assistant")
                .role(MsgRole.ASSISTANT)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static RunAgentInput input(String threadId, String runId, AguiMessage... messages) {
        return RunAgentInput.builder()
                .threadId(threadId)
                .runId(runId)
                .messages(List.of(messages))
                .build();
    }

    private static boolean noRunError(List<AguiEvent> events) {
        return events != null && events.stream().noneMatch(e -> e instanceof AguiEvent.RunError);
    }

    /** Runs the messages of a thread with the front-end tool offered to the model. */
    private static List<AguiEvent> runWithFrontEndTool(
            AguiAgentAdapter adapter, String threadId, String runId, List<AguiMessage> messages) {
        RunAgentInput input =
                RunAgentInput.builder()
                        .threadId(threadId)
                        .runId(runId)
                        .messages(messages)
                        .tools(FRONT_END_TOOL)
                        .build();
        return adapter.run(input).collectList().block(TIMEOUT);
    }

    /** The messages of the run's errors. */
    private static List<String> runErrors(List<AguiEvent> events) {
        return events.stream()
                .filter(AguiEvent.RunError.class::isInstance)
                .map(AguiEvent.RunError.class::cast)
                .map(AguiEvent.RunError::message)
                .toList();
    }

    /** The tool results of the messages, in order. */
    private static List<ToolResultBlock> toolResults(List<Msg> msgs) {
        return msgs.stream()
                .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                .toList();
    }

    /** A reply that asks the client to run a tool. */
    private static ChatResponse toolCallResponse(String tool, String toolCallId) {
        return ChatResponse.builder()
                .content(
                        List.of(
                                ToolUseBlock.builder()
                                        .id(toolCallId)
                                        .name(tool)
                                        .input(Map.of())
                                        .build()))
                .build();
    }

    /**
     * Non-system message texts in order, as the model sees them. Synthetic harness state
     * projections (subagent catalog, session-state context items) are per-turn request-only
     * messages and are excluded: they are orthogonal to the dedup regression under test.
     */
    private static List<String> conversationTexts(List<Msg> msgs) {
        return msgs.stream()
                .filter(m -> m.getRole() != MsgRole.SYSTEM)
                .filter(m -> !Boolean.TRUE.equals(m.getMetadata().get(Msg.METADATA_SYNTHETIC)))
                .map(Msg::getTextContent)
                .toList();
    }
}
