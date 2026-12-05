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
package io.agentscope.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.test.TestUtils;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ModelCallStartEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/**
 * Tests for the opt-in reasoning-layer truncated-stream recovery: when enabled, a model
 * call that fails with an EOF-cause error <em>after</em> partial content reached downstream
 * (the model-layer emission guard refuses to retry such failures to avoid duplicating
 * delivered chunks) is retried once with reset accumulators. The retried attempt replaces
 * — rather than concatenates with — the aborted attempt's partial content, and its events
 * carry {@code attempt > 1} so downstream consumers can drop the aborted attempt's content.
 * Recovery is disabled by default: truncation errors surface to the caller untouched.
 */
class ReActAgentTruncatedStreamRetryTest {

    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(10);

    /**
     * Provider-agnostic stand-in for a truncation error: an {@link java.io.EOFException}
     * in the cause chain is the convention the OpenAI completion contract uses.
     */
    private static final class MarkedTruncationError extends RuntimeException {
        MarkedTruncationError() {
            super(
                    "stream ended before the declared terminator",
                    new java.io.EOFException("Incomplete model SSE stream"));
        }
    }

    private Model mockModel;
    private Toolkit toolkit;

    @BeforeEach
    void setUp() {
        mockModel = mock(Model.class);
        when(mockModel.getModelName()).thenReturn("test-model");
        toolkit = new Toolkit();
    }

    @Test
    @DisplayName("Partial-content truncation retries once and the retry replaces the partial text")
    void partialTruncationRetriesWithReset() {
        when(mockModel.stream(anyList(), anyList(), any()))
                .thenReturn(partialThenTruncated("partial ans"))
                .thenReturn(fullResponse("complete answer"));

        ReActAgent agent = buildAgent();
        Msg result = agent.call(TestUtils.createUserMessage("user", "hello")).block(TEST_TIMEOUT);

        assertNotNull(result);
        String text =
                result.getContentBlocks(TextBlock.class).stream()
                        .map(TextBlock::getText)
                        .collect(Collectors.joining());
        assertEquals(
                "complete answer",
                text,
                "The retried attempt must replace, not concatenate with, the aborted attempt");
        verify(mockModel, times(2)).stream(anyList(), anyList(), any());
    }

    @Test
    @DisplayName("Two consecutive truncations surface the error (bounded retry)")
    void retryIsBounded() {
        when(mockModel.stream(anyList(), anyList(), any()))
                .thenReturn(partialThenTruncated("a"))
                .thenReturn(partialThenTruncated("b"));

        ReActAgent agent = buildAgent();
        try {
            agent.call(TestUtils.createUserMessage("user", "hello")).block(TEST_TIMEOUT);
            org.junit.jupiter.api.Assertions.fail("Expected the second truncation to surface");
        } catch (RuntimeException expected) {
            // The truncation-class error (or its mapped form) must surface after the single retry
        }
        verify(mockModel, times(2)).stream(anyList(), anyList(), any());
    }

    @Test
    @DisplayName("Events expose attempt 1→2 and the retried end carries the provider finish reason")
    void eventsExposeAttemptAndFinishReason() {
        when(mockModel.stream(anyList(), anyList(), any()))
                .thenReturn(partialThenTruncated("partial "))
                .thenReturn(fullResponse("complete answer"));

        ReActAgent agent = buildAgent();
        List<AgentEvent> events =
                agent.streamEvents(TestUtils.createUserMessage("user", "hello"))
                        .collectList()
                        .block(TEST_TIMEOUT);

        assertNotNull(events);
        List<ModelCallStartEvent> starts =
                events.stream()
                        .filter(ModelCallStartEvent.class::isInstance)
                        .map(ModelCallStartEvent.class::cast)
                        .collect(Collectors.toList());
        assertEquals(
                List.of(1, 2),
                starts.stream().map(ModelCallStartEvent::getAttempt).collect(Collectors.toList()),
                "Two attempts with fresh reply ids; the retry carries attempt > 1");
        assertEquals(
                2,
                starts.stream().map(ModelCallStartEvent::getReplyId).distinct().count(),
                "Each attempt gets its own replyId so consumers can drop the aborted one");

        List<ModelCallEndEvent> ends =
                events.stream()
                        .filter(ModelCallEndEvent.class::isInstance)
                        .map(ModelCallEndEvent.class::cast)
                        .collect(Collectors.toList());
        assertEquals(1, ends.size(), "Only the completed attempt emits a terminal event");
        assertEquals("stop", ends.get(0).getFinishReason());
    }

    @Test
    @DisplayName("Recovery is off by default: truncation surfaces without a retry")
    void recoveryDisabledByDefault() {
        when(mockModel.stream(anyList(), anyList(), any()))
                .thenReturn(partialThenTruncated("partial"));

        ReActAgent agent = buildAgentWithoutRecovery();
        try {
            agent.call(TestUtils.createUserMessage("user", "hello")).block(TEST_TIMEOUT);
            org.junit.jupiter.api.Assertions.fail("Expected the truncation error to surface");
        } catch (RuntimeException expected) {
            // No recovery by default: the truncation error surfaces on the first attempt
        }
        verify(mockModel, times(1)).stream(anyList(), anyList(), any());
    }

    private ReActAgent buildAgent() {
        return ReActAgent.builder()
                .name("test-agent")
                .model(mockModel)
                .toolkit(toolkit)
                .checkRunning(false)
                .maxIters(10)
                .truncatedStreamRecovery()
                .build();
    }

    private ReActAgent buildAgentWithoutRecovery() {
        return ReActAgent.builder()
                .name("test-agent")
                .model(mockModel)
                .toolkit(toolkit)
                .checkRunning(false)
                .maxIters(10)
                .build();
    }

    /** First attempt: one partial text chunk, then a truncation-class failure. */
    private Flux<ChatResponse> partialThenTruncated(String partialText) {
        ChatResponse partial =
                new ChatResponse(
                        "t1",
                        List.of(TextBlock.builder().text(partialText).build()),
                        null,
                        Map.of(),
                        null);
        return Flux.concat(Flux.just(partial), Flux.error(new MarkedTruncationError()));
    }

    /** Second attempt: full text with the provider's completion signal. */
    private Flux<ChatResponse> fullResponse(String text) {
        ChatResponse complete =
                new ChatResponse(
                        "t2",
                        List.of(TextBlock.builder().text(text).build()),
                        null,
                        Map.of(),
                        "stop");
        return Flux.just(complete);
    }
}
