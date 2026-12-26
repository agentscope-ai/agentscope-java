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
package io.agentscope.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.agent.test.MockToolkit;
import io.agentscope.core.agent.test.TestConstants;
import io.agentscope.core.agent.test.TestUtils;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostSummaryEvent;
import io.agentscope.core.hook.PreSummaryEvent;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Unit tests for ReActAgent's summarizing functionality.
 *
 * <p>Tests cover:
 * - Summarizing when max iterations is reached
 * - Summary includes context from memory
 * - Summary message is added to memory
 * - Proper handling of the hint message
 */
@DisplayName("ReActAgent Summarizing Tests")
class ReActAgentSummarizingTest {

    @Test
    @DisplayName("Should generate summary when max iterations reached")
    void testSummarizingOnMaxIterations() {

        // Create model that returns plain text (not calling generate_response tool)
        // This causes the agent to continue iteration without finishing
        final int[] callCount = {0};
        MockModel mockModel =
                new MockModel(
                        messages -> {
                            int callNum = callCount[0]++;
                            if (callNum < 2) {
                                // First two calls: return plain text without calling finish tool
                                // This will not satisfy isFinished(), forcing more iterations
                                return List.of(
                                        ChatResponse.builder()
                                                .id("msg_" + callNum)
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text(
                                                                                "I'm thinking about"
                                                                                    + " your"
                                                                                    + " request...")
                                                                        .build()))
                                                .usage(new ChatUsage(10, 20, 30))
                                                .build());
                            } else {
                                // Third call (summarizing): return final text
                                return List.of(
                                        ChatResponse.builder()
                                                .id("msg_summary")
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text(
                                                                                "I attempted to"
                                                                                    + " process"
                                                                                    + " your"
                                                                                    + " request but"
                                                                                    + " reached the"
                                                                                    + " maximum"
                                                                                    + " iteration"
                                                                                    + " limit.")
                                                                        .build()))
                                                .usage(new ChatUsage(10, 20, 30))
                                                .build());
                            }
                        });

        MockToolkit mockToolkit = new MockToolkit();

        // Create agent with maxIters=2 for quick test
        ReActAgent agent =
                ReActAgent.builder()
                        .name("TestAgent")
                        .sysPrompt("You are a test assistant.")
                        .model(mockModel)
                        .toolkit(mockToolkit)
                        .maxIters(2) // Small number to reach limit quickly
                        .build();

        // Create user message
        Msg userMsg = TestUtils.createUserMessage("User", "Please help me with a task");

        // Call agent - should reach maxIters and trigger summarizing
        Msg response =
                agent.call(userMsg).block(Duration.ofMillis(TestConstants.DEFAULT_TEST_TIMEOUT_MS));

        // Verify response is not null
        assertNotNull(response, "Response should not be null");

        // Verify response is from assistant
        assertEquals(MsgRole.ASSISTANT, response.getRole(), "Response should be from assistant");

        // Verify response has content (summary)
        assertNotNull(response.getContent(), "Response should have content");
        assertNotNull(response.getFirstContentBlock(), "Response should have a content block");

        // Verify it's a text block
        assertTrue(
                response.getFirstContentBlock() instanceof TextBlock,
                "Response should contain TextBlock");

        TextBlock textBlock = (TextBlock) response.getFirstContentBlock();
        String summaryText = textBlock.getText();

        // Verify summary text is not empty and is more than just an error message
        assertNotNull(summaryText, "Summary text should not be null");
        assertTrue(summaryText.length() > 10, "Summary should be substantial");

        // Verify memory contains the summary
        List<Msg> memoryMessages = agent.getAgentState().getContext();
        assertTrue(memoryMessages.contains(response), "Memory should contain summary message");
    }

    @Test
    @DisplayName("Should include context from memory in summary")
    void testSummarizingIncludesMemoryContext() {

        // Pre-populate memory with some context
        Msg contextMsg1 =
                Msg.builder()
                        .name("User")
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("What is the weather today?").build())
                        .build();

        Msg contextMsg2 =
                Msg.builder()
                        .name("Assistant")
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("I don't have that information.").build())
                        .build();

        // Create model that captures the messages sent to it
        final List<Msg>[] capturedMessages = new List[] {null};
        final int[] callCount = {0};
        MockModel mockModel =
                new MockModel(
                        messages -> {
                            int callNum = callCount[0]++;
                            if (callNum == 0) {
                                // First call: return tool call to force maxIters
                                return List.of(
                                        ChatResponse.builder()
                                                .id("msg_0")
                                                .content(
                                                        List.of(
                                                                ToolUseBlock.builder()
                                                                        .name("test_tool")
                                                                        .id("tool_0")
                                                                        .input(Map.of())
                                                                        .build()))
                                                .usage(new ChatUsage(10, 20, 30))
                                                .build());
                            } else {
                                // Second call: summarizing - capture messages
                                capturedMessages[0] = messages;
                                return List.of(
                                        ChatResponse.builder()
                                                .id("msg_summary")
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text(
                                                                                "Based on our"
                                                                                    + " conversation,"
                                                                                    + " you asked"
                                                                                    + " about the"
                                                                                    + " weather but"
                                                                                    + " I don't"
                                                                                    + " have access"
                                                                                    + " to that"
                                                                                    + " information.")
                                                                        .build()))
                                                .usage(new ChatUsage(10, 20, 30))
                                                .build());
                            }
                        });

        MockToolkit mockToolkit = new MockToolkit();

        ReActAgent agent =
                ReActAgent.builder()
                        .name("TestAgent")
                        .sysPrompt("You are a helpful assistant.")
                        .model(mockModel)
                        .toolkit(mockToolkit)
                        .maxIters(1)
                        .build();

        // Create user message that will trigger maxIters immediately
        Msg userMsg = TestUtils.createUserMessage("User", "Can you help?");

        // Call agent
        Msg response =
                agent.call(userMsg).block(Duration.ofMillis(TestConstants.DEFAULT_TEST_TIMEOUT_MS));

        // Verify response
        assertNotNull(response, "Response should not be null");

        // Verify the model received the context messages
        assertNotNull(capturedMessages[0], "Model should have received messages");

        // The messages should include: system prompt, pre-existing context, user msg, hint msg
        // At minimum we expect: system + 2 context + user + hint = 5 messages
        assertTrue(
                capturedMessages[0].size() >= 5,
                "Model should receive system prompt, context, user msg, and hint");

        // Verify hint message is included (should be the last message)
        Msg lastMsg = capturedMessages[0].get(capturedMessages[0].size() - 1);
        assertEquals(MsgRole.USER, lastMsg.getRole(), "Hint message should be USER role");
        String hintText = ((TextBlock) lastMsg.getFirstContentBlock()).getText();
        assertTrue(
                hintText.contains("failed to generate response"),
                "Hint message should contain expected text");
        assertTrue(hintText.contains("summarizing"), "Hint message should mention summarizing");
        assertSummaryFactsHint(hintText);
    }

    @Test
    @DisplayName("Should handle summarizing with empty memory")
    void testSummarizingWithEmptyMemory() {

        final int[] callCount = {0};
        MockModel mockModel =
                new MockModel(
                        messages -> {
                            int callNum = callCount[0]++;
                            if (callNum == 0) {
                                // Force maxIters
                                return List.of(
                                        ChatResponse.builder()
                                                .id("msg_0")
                                                .content(
                                                        List.of(
                                                                ToolUseBlock.builder()
                                                                        .name("test_tool")
                                                                        .id("tool_0")
                                                                        .input(Map.of())
                                                                        .build()))
                                                .usage(new ChatUsage(10, 20, 30))
                                                .build());
                            } else {
                                // Return summary
                                return List.of(
                                        ChatResponse.builder()
                                                .id("msg_summary")
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text(
                                                                                "I was unable to"
                                                                                    + " complete"
                                                                                    + " the task"
                                                                                    + " within the"
                                                                                    + " iteration"
                                                                                    + " limit.")
                                                                        .build()))
                                                .usage(new ChatUsage(10, 20, 30))
                                                .build());
                            }
                        });

        MockToolkit mockToolkit = new MockToolkit();

        ReActAgent agent =
                ReActAgent.builder()
                        .name("TestAgent")
                        .sysPrompt("You are a test assistant.")
                        .model(mockModel)
                        .toolkit(mockToolkit)
                        .maxIters(1)
                        .build();

        Msg userMsg = TestUtils.createUserMessage("User", "Help please");

        Msg response =
                agent.call(userMsg).block(Duration.ofMillis(TestConstants.DEFAULT_TEST_TIMEOUT_MS));

        assertNotNull(response, "Response should not be null");
        assertEquals(MsgRole.ASSISTANT, response.getRole(), "Response should be from assistant");
        assertTrue(
                response.getFirstContentBlock() instanceof TextBlock,
                "Response should be TextBlock");
    }

    @Test
    @DisplayName("Should add summary message to memory")
    void testSummaryAddedToMemory() {

        final int[] callCount = {0};
        MockModel mockModel =
                new MockModel(
                        messages -> {
                            int callNum = callCount[0]++;
                            if (callNum == 0) {
                                return List.of(
                                        ChatResponse.builder()
                                                .id("msg_0")
                                                .content(
                                                        List.of(
                                                                ToolUseBlock.builder()
                                                                        .name("test_tool")
                                                                        .id("tool_0")
                                                                        .input(Map.of())
                                                                        .build()))
                                                .usage(new ChatUsage(10, 20, 30))
                                                .build());
                            } else {
                                return List.of(
                                        ChatResponse.builder()
                                                .id("msg_summary")
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text(
                                                                                "This is the"
                                                                                    + " summary of"
                                                                                    + " what"
                                                                                    + " happened.")
                                                                        .build()))
                                                .usage(new ChatUsage(10, 20, 30))
                                                .build());
                            }
                        });

        MockToolkit mockToolkit = new MockToolkit();

        ReActAgent agent =
                ReActAgent.builder()
                        .name("TestAgent")
                        .sysPrompt("You are a helpful assistant.")
                        .model(mockModel)
                        .toolkit(mockToolkit)
                        .maxIters(1)
                        .build();

        // Check initial memory size
        int initialMemorySize = agent.getAgentState().getContext().size();

        Msg userMsg = TestUtils.createUserMessage("User", "Please help");
        Msg response =
                agent.call(userMsg).block(Duration.ofMillis(TestConstants.DEFAULT_TEST_TIMEOUT_MS));

        // Verify memory has grown
        int finalMemorySize = agent.getAgentState().getContext().size();
        assertTrue(
                finalMemorySize > initialMemorySize,
                "Memory should contain additional messages after summarizing");

        // Verify the last message is the summary
        Msg lastMessage = agent.getAgentState().getContext().get(finalMemorySize - 1);
        assertEquals(response, lastMessage, "Last message in memory should be the summary");
        assertEquals(
                MsgRole.ASSISTANT, lastMessage.getRole(), "Summary message should be ASSISTANT");
    }

    @Test
    @DisplayName("Should handle second call after maxIters with pending tool calls - Issue #1005")
    void testSecondCallAfterMaxItersWithPendingToolCalls() {
        // This test reproduces the bug reported in Issue #1005:
        // 1. User has multi-round conversation with tool call
        // 2. Tool doesn't respond (or times out), leaving pending tool calls
        // 3. maxIters is reached, session auto-ends
        // 4. User sends new message -> Should NOT throw IllegalStateException
        final String toolId = "call_638e428da2cf48ceb8b05762";

        // Mock model that returns a tool call on first call, then summary
        final int[] callCount = {0};
        MockModel mockModel =
                new MockModel(
                        messages -> {
                            int callNum = callCount[0]++;
                            if (callNum == 0) {
                                // First call: return tool use block (simulating tool call)
                                return List.of(
                                        ChatResponse.builder()
                                                .id("msg_0")
                                                .content(
                                                        List.of(
                                                                ToolUseBlock.builder()
                                                                        .name("search_tool")
                                                                        .id(toolId)
                                                                        .input(
                                                                                Map.of(
                                                                                        "query",
                                                                                        "test"))
                                                                        .build()))
                                                .usage(new ChatUsage(10, 20, 30))
                                                .build());
                            } else {
                                // Second call: summarizing (because maxIters=1 reached)
                                return List.of(
                                        ChatResponse.builder()
                                                .id("msg_summary")
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text(
                                                                                "I reached the"
                                                                                    + " maximum"
                                                                                    + " iteration"
                                                                                    + " limit."
                                                                                    + " Please try"
                                                                                    + " again.")
                                                                        .build()))
                                                .usage(new ChatUsage(10, 20, 30))
                                                .build());
                            }
                        });

        MockToolkit mockToolkit = new MockToolkit();

        // Create agent with maxIters=1 to quickly trigger summarizing
        ReActAgent agent =
                ReActAgent.builder()
                        .name("TestAgent")
                        .sysPrompt("You are a helpful assistant.")
                        .model(mockModel)
                        .toolkit(mockToolkit)
                        .maxIters(1)
                        .build();

        // First user message - triggers tool call and maxIters summarizing
        Msg firstUserMsg = TestUtils.createUserMessage("User", "Please search for something");
        Msg firstResponse =
                agent.call(firstUserMsg)
                        .block(Duration.ofMillis(TestConstants.DEFAULT_TEST_TIMEOUT_MS));

        // Verify first response
        assertNotNull(firstResponse, "First response should not be null");
        assertEquals(MsgRole.ASSISTANT, firstResponse.getRole());

        // CRITICAL: Verify that the pending tool call has been resolved in memory
        // Before the fix, memory would have pending tool calls without results
        // After the fix, summarizing() should add error results for pending tools
        List<Msg> memoryMessages = agent.getAgentState().getContext();

        // Find if there's a tool result message for the pending tool
        boolean hasToolResultForPendingTool =
                memoryMessages.stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .anyMatch(tr -> tr.getId() != null && tr.getId().equals(toolId));

        assertTrue(
                hasToolResultForPendingTool,
                "Memory should contain error result for pending tool call after summarizing");

        Msg pendingToolResultMsg =
                memoryMessages.stream()
                        .filter(
                                m ->
                                        m.getContentBlocks(ToolResultBlock.class).stream()
                                                .anyMatch(
                                                        tr ->
                                                                tr.getId() != null
                                                                        && tr.getId()
                                                                                .equals(toolId)))
                        .findFirst()
                        .orElse(null);
        assertNotNull(pendingToolResultMsg, "Pending tool call should have a result message");
        assertEquals(
                MsgRole.TOOL,
                pendingToolResultMsg.getRole(),
                "Pending tool error result should be stored as TOOL message");

        // Verify the tool result indicates cancellation due to max iterations
        ToolResultBlock toolResult =
                memoryMessages.stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .filter(tr -> tr.getId() != null && tr.getId().equals(toolId))
                        .findFirst()
                        .orElse(null);

        // Tool result should be present (either from toolkit or from summarizing fix)
        assertNotNull(toolResult);

        // SECOND CALL - This is the critical test for Issue #1005
        // Before the fix, this would throw:
        // IllegalStateException: Cannot add messages without tool results when pending tool calls
        // exist

        // Reset model for second user interaction
        final int[] secondCallCount = {0};
        MockModel secondMockModel =
                new MockModel(
                        messages -> {
                            int callNum = secondCallCount[0]++;
                            if (callNum == 0) {
                                return List.of(
                                        ChatResponse.builder()
                                                .id("msg_second_0")
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text(
                                                                                "Hello! How can I"
                                                                                    + " help you"
                                                                                    + " today?")
                                                                        .build()))
                                                .usage(new ChatUsage(5, 10, 15))
                                                .build());
                            }
                            return List.of();
                        });

        ReActAgent secondAgent =
                ReActAgent.builder()
                        .name("TestAgent")
                        .sysPrompt("You are a helpful assistant.")
                        .model(secondMockModel)
                        .toolkit(mockToolkit)
                        .maxIters(2)
                        .build();

        // Second user message - this would throw IllegalStateException before the fix
        Msg secondUserMsg = TestUtils.createUserMessage("User", "Hello again");

        // This should NOT throw: "Cannot add messages without tool results when pending tool calls
        // exist"
        Msg secondResponse =
                secondAgent
                        .call(secondUserMsg)
                        .block(Duration.ofMillis(TestConstants.DEFAULT_TEST_TIMEOUT_MS));

        // Verify second response succeeded
        assertNotNull(secondResponse, "Second response should not be null");
        assertEquals(MsgRole.ASSISTANT, secondResponse.getRole());
        assertTrue(
                secondResponse.getFirstContentBlock() instanceof TextBlock,
                "Second response should contain TextBlock");

        TextBlock secondText = (TextBlock) secondResponse.getFirstContentBlock();
        assertEquals("Hello! How can I help you today?", secondText.getText());
    }

    @Test
    @DisplayName("Should add exactly one TOOL result for each pending tool during summarizing")
    void testSummarizingAddsOneToolResultPerPendingTool() {
        final String toolId1 = "call_pending_1";
        final String toolId2 = "call_pending_2";

        Msg pendingAssistantMsg =
                Msg.builder()
                        .name("TestAgent")
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .name("search_tool")
                                                .id(toolId1)
                                                .input(Map.of("query", "weather"))
                                                .build(),
                                        ToolUseBlock.builder()
                                                .name("search_tool")
                                                .id(toolId2)
                                                .input(Map.of("query", "news"))
                                                .build()))
                        .build();

        MockModel mockModel =
                new MockModel(
                        messages ->
                                List.of(
                                        ChatResponse.builder()
                                                .id("msg_summary")
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text(
                                                                                "Iteration limit"
                                                                                    + " reached.")
                                                                        .build()))
                                                .usage(new ChatUsage(10, 20, 30))
                                                .build()));

        MockToolkit mockToolkit = new MockToolkit();
        ReActAgent agent =
                ReActAgent.builder()
                        .name("TestAgent")
                        .sysPrompt("You are a helpful assistant.")
                        .model(mockModel)
                        .toolkit(mockToolkit)
                        .maxIters(1)
                        .build();
        agent.getAgentState().contextMutable().add(pendingAssistantMsg);

        Msg summaryResponse = invokeSummarizing(agent);
        assertNotNull(summaryResponse, "Summary response should not be null");

        List<Msg> memoryMessages = agent.getAgentState().getContext();

        long toolId1ToolRoleCount =
                memoryMessages.stream()
                        .filter(m -> m.getRole() == MsgRole.TOOL)
                        .filter(
                                m ->
                                        m.getContentBlocks(ToolResultBlock.class).stream()
                                                .anyMatch(
                                                        tr ->
                                                                tr.getId() != null
                                                                        && tr.getId()
                                                                                .equals(toolId1)))
                        .count();
        long toolId2ToolRoleCount =
                memoryMessages.stream()
                        .filter(m -> m.getRole() == MsgRole.TOOL)
                        .filter(
                                m ->
                                        m.getContentBlocks(ToolResultBlock.class).stream()
                                                .anyMatch(
                                                        tr ->
                                                                tr.getId() != null
                                                                        && tr.getId()
                                                                                .equals(toolId2)))
                        .count();

        assertEquals(
                1L, toolId1ToolRoleCount, "toolId1 should have exactly one TOOL result message");
        assertEquals(
                1L, toolId2ToolRoleCount, "toolId2 should have exactly one TOOL result message");

        long toolId1NonToolRoleCount =
                memoryMessages.stream()
                        .filter(m -> m.getRole() != MsgRole.TOOL)
                        .filter(
                                m ->
                                        m.getContentBlocks(ToolResultBlock.class).stream()
                                                .anyMatch(
                                                        tr ->
                                                                tr.getId() != null
                                                                        && tr.getId()
                                                                                .equals(toolId1)))
                        .count();
        long toolId2NonToolRoleCount =
                memoryMessages.stream()
                        .filter(m -> m.getRole() != MsgRole.TOOL)
                        .filter(
                                m ->
                                        m.getContentBlocks(ToolResultBlock.class).stream()
                                                .anyMatch(
                                                        tr ->
                                                                tr.getId() != null
                                                                        && tr.getId()
                                                                                .equals(toolId2)))
                        .count();

        assertEquals(
                0L, toolId1NonToolRoleCount, "toolId1 should not have non-TOOL result messages");
        assertEquals(
                0L, toolId2NonToolRoleCount, "toolId2 should not have non-TOOL result messages");
    }

    @Test
    @DisplayName("Should report fallback model name in summary hooks")
    void testSummaryHooksUseFallbackModelName() {
        List<String> seenModelNames = new CopyOnWriteArrayList<>();
        Hook captureHook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PreSummaryEvent pre) {
                            seenModelNames.add("pre:" + pre.getModelName());
                        } else if (event instanceof PostSummaryEvent post) {
                            seenModelNames.add("post:" + post.getModelName());
                        }
                        return Mono.just(event);
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("TestAgent")
                        .sysPrompt("You are a helpful assistant.")
                        .model(new ThrowingModel("Primary summary model failed"))
                        .fallbackModel(
                                new StaticModel("Fallback summary output", "FallbackSummaryModel"))
                        .toolkit(new MockToolkit())
                        .hook(captureHook)
                        .maxIters(1)
                        .build();

        Msg pendingAssistantMsg =
                Msg.builder()
                        .name("TestAgent")
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .name("search_tool")
                                                .id("call_summary_fallback")
                                                .input(Map.of("query", "weather"))
                                                .build()))
                        .build();
        agent.getAgentState().contextMutable().add(pendingAssistantMsg);

        Msg response = invokeSummarizing(agent);
        assertNotNull(response, "Summary response should not be null");
        assertEquals("Fallback summary output", TestUtils.extractTextContent(response));
        assertEquals(
                List.of("pre:primary-summary-model", "post:FallbackSummaryModel"), seenModelNames);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exhaustedSummaryKeepsExecutionFactsCancellationAndTerminalOutcome(boolean streaming) {
        AtomicInteger rounds = new AtomicInteger();
        AtomicInteger executions = new AtomicInteger();
        MockModel model =
                new MockModel(
                        messages -> {
                            int round = rounds.getAndIncrement();
                            if (round < 2) {
                                return List.of(
                                        ChatResponse.builder()
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text(
                                                                                "Plan: complete the"
                                                                                        + " task")
                                                                        .build(),
                                                                ToolUseBlock.builder()
                                                                        .id(
                                                                                round == 0
                                                                                        ? "executed"
                                                                                        : "not-executed")
                                                                        .name("fixture")
                                                                        .input(Map.of())
                                                                        .content("{}")
                                                                        .build()))
                                                .build());
                            }
                            return List.of(
                                    ChatResponse.builder()
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text(
                                                                            "Incomplete;"
                                                                                + " confirmation"
                                                                                + " needed")
                                                                    .build()))
                                            .build());
                        });
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(
                new ToolBase(
                        ToolBase.builder()
                                .name("fixture")
                                .description("Fake execution fixture")
                                .inputSchema(Map.of("type", "object"))
                                .readOnly(true)) {
                    @Override
                    public Mono<PermissionDecision> checkPermissions(
                            Map<String, Object> input, PermissionContextState context) {
                        return Mono.just(PermissionDecision.allow("fixture"));
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        executions.incrementAndGet();
                        return Mono.just(
                                ToolResultBlock.success("partial subagent progress")
                                        .withMetadata(Map.of("incomplete", true)));
                    }
                });
        MiddlewareBase leavePending =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return Set.of(ExtensionPoint.ON_ACTING);
                    }

                    @Override
                    public Flux<AgentEvent> onActing(
                            Agent agent,
                            RuntimeContext ctx,
                            ActingInput input,
                            Function<ActingInput, Flux<AgentEvent>> next) {
                        return "not-executed".equals(input.toolCalls().get(0).getId())
                                ? Flux.empty()
                                : next.apply(input);
                    }
                };
        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("summary-facts")
                        .model(model)
                        .toolkit(toolkit)
                        .middleware(leavePending)
                        .maxIters(2)
                        .build()) {
            RuntimeContext ctx = RuntimeContext.builder().sessionId("summary-facts").build();
            Msg result;
            RunOutcome outcome;
            if (streaming) {
                AgentRun<AgentEvent> run = agent.prepareRun(List.of(), ctx);
                result =
                        run.stream()
                                .ofType(AgentResultEvent.class)
                                .map(AgentResultEvent::getResult)
                                .single()
                                .block(Duration.ofSeconds(10));
                outcome = run.outcome().block(Duration.ofSeconds(10));
            } else {
                AgentRun<Msg> run = agent.prepareCall(List.of(), ctx);
                result = run.stream().single().block(Duration.ofSeconds(10));
                outcome = run.outcome().block(Duration.ofSeconds(10));
            }
            assertNotNull(result);
            assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
            assertEquals(new RunOutcome(RunOutcome.Status.FAILED, "MAX_ITERATIONS"), outcome);
            assertEquals(3, model.getCallCount(), "existing two-step budget plus one summary only");
            assertEquals(1, executions.get(), "summary must not execute or retry the pending tool");
            assertTrue(
                    model.getLastTools().isEmpty(), "summary receives no executable tool surface");
            List<Msg> summaryInput = model.getRecordedMessages().get(2);
            assertSummaryFactsHint(summaryInput.get(summaryInput.size() - 1).getTextContent());
            List<ToolResultBlock> facts =
                    summaryInput.stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();
            assertEquals(
                    List.of("executed", "not-executed"),
                    facts.stream().map(ToolResultBlock::getId).toList());
            assertEquals(ToolResultState.SUCCESS, facts.get(0).getState());
            assertEquals(Boolean.TRUE, facts.get(0).getMetadata().get("incomplete"));
            assertEquals(ToolResultState.ERROR, facts.get(1).getState());
            assertTrue(
                    ((TextBlock) facts.get(1).getOutput().get(0))
                            .getText()
                            .contains(
                                    "Tool execution cancelled because maximum iterations limit"
                                            + " (2)"));
            List<ToolResultBlock> persisted =
                    agent.getAgentState(ctx).getContext().stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();
            assertEquals(facts, persisted);
            assertTrue(
                    io.agentscope.core.util.MessageUtils.extractPendingToolCalls(
                                    agent.getAgentState(ctx).getContext(), "summary-facts")
                            .isEmpty());
        }
    }

    @ParameterizedTest
    @CsvSource({"false, true", "true, true", "false, false"})
    @DisplayName("Only suppress agent or model whitelists during summarization")
    void shouldSuppressOnlyWhitelistedSummaryChoices(boolean modelLevel, boolean withSubset) {
        AtomicInteger callCount = new AtomicInteger();
        AtomicReference<GenerateOptions> preSummaryOptions = new AtomicReference<>();
        AtomicReference<GenerateOptions> summaryCallOptions = new AtomicReference<>();
        ToolChoice allowedChoice = withSubset ? new ToolChoice.Auto(List.of("weather")) : null;
        ToolChoice expected = withSubset ? new ToolChoice.None() : null;
        GenerateOptions modelDefaults =
                modelLevel
                        ? GenerateOptions.builder().toolChoice(allowedChoice).build()
                        : GenerateOptions.builder().build();

        Model validatingModel =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        GenerateOptions effective =
                                GenerateOptions.mergeOptions(options, modelDefaults);
                        ToolChoice.validateAndFilterTools(tools, effective.getToolChoice(), true);
                        if (callCount.getAndIncrement() == 0) {
                            return Flux.just(
                                    ChatResponse.builder()
                                            .id("msg_reasoning")
                                            .content(
                                                    List.of(
                                                            ToolUseBlock.builder()
                                                                    .id("call_weather")
                                                                    .name("weather")
                                                                    .input(Map.of())
                                                                    .build()))
                                            .usage(new ChatUsage(5, 5, 10))
                                            .build());
                        }
                        summaryCallOptions.set(effective);
                        return Flux.just(
                                ChatResponse.builder()
                                        .id("msg_summary")
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("Final summary text")
                                                                .build()))
                                        .usage(new ChatUsage(5, 10, 15))
                                        .build());
                    }

                    @Override
                    public ToolChoice getDefaultToolChoice() {
                        return modelDefaults.getToolChoice();
                    }

                    @Override
                    public String getModelName() {
                        return "validating-summary-model";
                    }
                };

        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(
                new ToolBase(
                        ToolBase.builder()
                                .name("weather")
                                .description("Get weather")
                                .inputSchema(Map.of("type", "object"))
                                .readOnly(true)) {
                    @Override
                    public Mono<PermissionDecision> checkPermissions(
                            Map<String, Object> input, PermissionContextState context) {
                        return Mono.just(PermissionDecision.allow("weather"));
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        return Mono.just(ToolResultBlock.text("Sunny 22C"));
                    }
                });

        Hook captureSummaryOptionsHook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PreSummaryEvent pre) {
                            preSummaryOptions.set(pre.getEffectiveGenerateOptions());
                        }
                        return Mono.just(event);
                    }
                };

        GenerateOptions.Builder agentOptionsBuilder =
                GenerateOptions.builder().temperature(0.3).maxTokens(256);
        if (!modelLevel) {
            agentOptionsBuilder.toolChoice(allowedChoice);
        }

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("AllowedToolsSummaryAgent")
                        .sysPrompt("You are a helpful assistant.")
                        .model(validatingModel)
                        .toolkit(toolkit)
                        .generateOptions(agentOptionsBuilder.build())
                        .hook(captureSummaryOptionsHook)
                        .maxIters(1)
                        .build()) {
            Msg result =
                    agent.call(TestUtils.createUserMessage("User", "Check the weather"))
                            .block(Duration.ofMillis(TestConstants.DEFAULT_TEST_TIMEOUT_MS));

            assertNotNull(result);
            assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
            assertEquals("Final summary text", TestUtils.extractTextContent(result));
            assertNotNull(preSummaryOptions.get());
            assertEquals(expected, preSummaryOptions.get().getToolChoice());
            assertEquals(0.3, preSummaryOptions.get().getTemperature());
            assertEquals(256, preSummaryOptions.get().getMaxTokens());
            assertNotNull(summaryCallOptions.get());
            assertEquals(expected, summaryCallOptions.get().getToolChoice());
            assertEquals(0.3, summaryCallOptions.get().getTemperature());
            assertEquals(256, summaryCallOptions.get().getMaxTokens());
        }
    }

    @Test
    @DisplayName(
            "Should retain ToolChoice.None when PreSummaryEvent overrides options without"
                    + " toolChoice")
    void shouldRetainToolChoiceNoneWhenPreSummaryHookOverridesOptionsWithoutToolChoice() {
        AtomicInteger callCount = new AtomicInteger();
        AtomicReference<GenerateOptions> summaryCallOptions = new AtomicReference<>();
        GenerateOptions modelDefaults =
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Auto(List.of("weather")))
                        .build();

        Model validatingModel =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        GenerateOptions effective =
                                GenerateOptions.mergeOptions(options, modelDefaults);
                        ToolChoice.validateAndFilterTools(tools, effective.getToolChoice(), true);
                        if (callCount.getAndIncrement() == 0) {
                            return Flux.just(
                                    ChatResponse.builder()
                                            .id("msg_reasoning")
                                            .content(
                                                    List.of(
                                                            ToolUseBlock.builder()
                                                                    .id("call_weather")
                                                                    .name("weather")
                                                                    .input(Map.of())
                                                                    .build()))
                                            .usage(new ChatUsage(5, 5, 10))
                                            .build());
                        }
                        summaryCallOptions.set(effective);
                        return Flux.just(
                                ChatResponse.builder()
                                        .id("msg_summary")
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("Hook-tuned summary text")
                                                                .build()))
                                        .usage(new ChatUsage(5, 10, 15))
                                        .build());
                    }

                    @Override
                    public ToolChoice getDefaultToolChoice() {
                        return modelDefaults.getToolChoice();
                    }

                    @Override
                    public String getModelName() {
                        return "validating-hook-summary-model";
                    }
                };

        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(
                new ToolBase(
                        ToolBase.builder()
                                .name("weather")
                                .description("Get weather")
                                .inputSchema(Map.of("type", "object"))
                                .readOnly(true)) {
                    @Override
                    public Mono<PermissionDecision> checkPermissions(
                            Map<String, Object> input, PermissionContextState context) {
                        return Mono.just(PermissionDecision.allow("weather"));
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        return Mono.just(ToolResultBlock.text("Sunny 22C"));
                    }
                });

        Hook tuneSummaryHook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PreSummaryEvent pre) {
                            pre.setGenerateOptions(
                                    GenerateOptions.builder()
                                            .temperature(0.2)
                                            .maxTokens(200)
                                            .build());
                        }
                        return Mono.just(event);
                    }
                };

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("HookTunedSummaryAgent")
                        .sysPrompt("You are a helpful assistant.")
                        .model(validatingModel)
                        .toolkit(toolkit)
                        .hook(tuneSummaryHook)
                        .maxIters(1)
                        .build()) {
            Msg result =
                    agent.call(TestUtils.createUserMessage("User", "Check the weather"))
                            .block(Duration.ofMillis(TestConstants.DEFAULT_TEST_TIMEOUT_MS));

            assertNotNull(result);
            assertEquals(GenerateReason.MAX_ITERATIONS, result.getGenerateReason());
            assertEquals("Hook-tuned summary text", TestUtils.extractTextContent(result));
            assertNotNull(summaryCallOptions.get());
            assertEquals(new ToolChoice.None(), summaryCallOptions.get().getToolChoice());
            assertEquals(0.2, summaryCallOptions.get().getTemperature());
            assertEquals(200, summaryCallOptions.get().getMaxTokens());
        }
    }

    private static void assertSummaryFactsHint(String hint) {
        assertTrue(
                hint.contains("executed, not executed, incomplete, and awaiting confirmation"),
                hint);
        assertTrue(hint.contains("observed results and remaining uncertainty"), hint);
        assertTrue(hint.contains("Do not claim the goal is complete based only on a plan"), hint);
        assertTrue(hint.contains("successful tool execution"), hint);
        assertTrue(hint.contains("partial subagent response"), hint);
        assertTrue(hint.contains("Do not retry tools or perform additional side effects"), hint);
    }

    private static Msg invokeSummarizing(ReActAgent agent) {
        try {
            // Create a CallExecution for the default session via activateSlotForContext(null)
            Method activateMethod =
                    ReActAgent.class.getDeclaredMethod(
                            "activateSlotForContext", RuntimeContext.class);
            activateMethod.setAccessible(true);
            Object exec = activateMethod.invoke(agent, (Object) null);
            Method method = exec.getClass().getDeclaredMethod("summarizing");
            method.setAccessible(true);
            @SuppressWarnings("unchecked")
            reactor.core.publisher.Mono<Msg> mono =
                    (reactor.core.publisher.Mono<Msg>) method.invoke(exec);
            return mono.block(Duration.ofMillis(TestConstants.DEFAULT_TEST_TIMEOUT_MS));
        } catch (Exception e) {
            throw new RuntimeException("Failed to invoke summarizing()", e);
        }
    }

    private static final class ThrowingModel implements Model {
        private final String errorMessage;

        private ThrowingModel(String errorMessage) {
            this.errorMessage = errorMessage;
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.error(new RuntimeException(errorMessage));
        }

        @Override
        public String getModelName() {
            return "primary-summary-model";
        }
    }

    private static final class StaticModel implements Model {
        private final String responseText;
        private final String modelName;

        private StaticModel(String responseText, String modelName) {
            this.responseText = responseText;
            this.modelName = modelName;
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(
                    ChatResponse.builder()
                            .id("msg_summary")
                            .content(List.of(TextBlock.builder().text(responseText).build()))
                            .usage(new ChatUsage(10, 20, 30))
                            .build());
        }

        @Override
        public String getModelName() {
            return modelName;
        }
    }
}
