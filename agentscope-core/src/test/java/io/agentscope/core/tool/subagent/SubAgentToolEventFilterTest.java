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
package io.agentscope.core.tool.subagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.EventType;
import io.agentscope.core.agent.StreamOptions;
import io.agentscope.core.interruption.InterruptContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.ToolCallParam;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class SubAgentToolEventFilterTest {

    @Test
    void actualChildReturnsFinalAnswerEvenWhenNoEventMatchesForwardingFilter() {
        AtomicInteger calls = new AtomicInteger();
        AgentBase child =
                new AgentBase("child") {
                    @Override
                    protected Mono<Msg> doCall(List<Msg> messages) {
                        calls.incrementAndGet();
                        return Mono.just(reply("final answer"));
                    }

                    @Override
                    protected Mono<Void> doObserve(Msg message) {
                        return Mono.empty();
                    }

                    @Override
                    protected Mono<Msg> handleInterrupt(InterruptContext context, Msg... messages) {
                        return Mono.empty();
                    }
                };
        StreamOptions options = StreamOptions.builder().eventTypes(EventType.REASONING).build();
        List<ToolResultBlock> forwarded = new ArrayList<>();

        ToolResultBlock result =
                tool(child, options).callAsync(param(forwarded)).block(Duration.ofSeconds(10));

        assertEquals(ToolResultState.SUCCESS, result.completedState());
        assertTrue(text(result).endsWith("final answer"));
        assertEquals(1, calls.get());
        assertTrue(forwarded.isEmpty());
        assertFalse(options.shouldStream(EventType.AGENT_RESULT));
    }

    @Test
    void filteredStreamReturnsAgentResultRatherThanLastIntermediateMessage() {
        StreamOptions options =
                StreamOptions.builder()
                        .eventTypes(EventType.REASONING)
                        .incremental(false)
                        .includeReasoningChunk(false)
                        .includeReasoningResult(true)
                        .includeActingChunk(false)
                        .includeSummaryChunk(false)
                        .includeSummaryResult(false)
                        .build();
        Agent child = mock(Agent.class);
        when(child.getName()).thenReturn("child");
        when(child.stream(anyList(), any(StreamOptions.class)))
                .thenAnswer(
                        invocation -> {
                            StreamOptions actual = invocation.getArgument(1);
                            assertFalse(actual.isIncremental());
                            assertFalse(actual.isIncludeReasoningChunk());
                            assertTrue(actual.isIncludeReasoningResult());
                            assertFalse(actual.isIncludeActingChunk());
                            assertFalse(actual.isIncludeSummaryChunk());
                            assertFalse(actual.isIncludeSummaryResult());
                            return events().filter(event -> actual.shouldStream(event.getType()));
                        });
        List<ToolResultBlock> forwarded = new ArrayList<>();

        ToolResultBlock result =
                tool(child, options).callAsync(param(forwarded)).block(Duration.ofSeconds(10));

        assertEquals(ToolResultState.SUCCESS, result.completedState());
        assertTrue(text(result).endsWith("final answer"));
        assertEquals(List.of(EventType.REASONING), types(forwarded));
        assertFalse(options.shouldStream(EventType.AGENT_RESULT));
        verify(child).stream(anyList(), any(StreamOptions.class));
        verify(child, never()).call(anyList());
    }

    @Test
    void defaultForwardingStillIncludesTheFinalResult() {
        Agent child = mock(Agent.class);
        when(child.getName()).thenReturn("child");
        when(child.stream(anyList(), any(StreamOptions.class)))
                .thenAnswer(
                        invocation -> {
                            StreamOptions actual = invocation.getArgument(1);
                            return events().filter(event -> actual.shouldStream(event.getType()));
                        });
        List<ToolResultBlock> forwarded = new ArrayList<>();

        ToolResultBlock result =
                tool(child, null).callAsync(param(forwarded)).block(Duration.ofSeconds(10));

        assertEquals(ToolResultState.SUCCESS, result.completedState());
        assertTrue(text(result).endsWith("final answer"));
        assertEquals(List.of(EventType.REASONING, EventType.AGENT_RESULT), types(forwarded));
        verify(child).stream(anyList(), any(StreamOptions.class));
        verify(child, never()).call(anyList());
    }

    @Test
    void incompleteStreamDoesNotTreatIntermediateMessageAsFinalAnswer() {
        Agent child = mock(Agent.class);
        when(child.getName()).thenReturn("child");
        when(child.stream(anyList(), any(StreamOptions.class)))
                .thenReturn(Flux.just(new Event(EventType.REASONING, reply("draft"), true)));

        ToolResultBlock result =
                tool(child, StreamOptions.defaults())
                        .callAsync(param(new ArrayList<>()))
                        .block(Duration.ofSeconds(10));

        assertEquals(ToolResultState.ERROR, result.completedState());
        verify(child).stream(anyList(), any(StreamOptions.class));
        verify(child, never()).call(anyList());
    }

    @Test
    void childErrorStillProducesToolErrorWithoutSecondCall() {
        Agent child = mock(Agent.class);
        when(child.getName()).thenReturn("child");
        when(child.stream(anyList(), any(StreamOptions.class)))
                .thenReturn(Flux.error(new IllegalStateException("child failed")));

        ToolResultBlock result =
                tool(child, StreamOptions.builder().eventTypes(EventType.REASONING).build())
                        .callAsync(param(new ArrayList<>()))
                        .block(Duration.ofSeconds(10));

        assertEquals(ToolResultState.ERROR, result.completedState());
        assertTrue(text(result).contains("child failed"));
        verify(child).stream(anyList(), any(StreamOptions.class));
        verify(child, never()).call(anyList());
    }

    @Test
    void cancellationStillCancelsTheSingleChildStream() {
        Agent child = mock(Agent.class);
        when(child.getName()).thenReturn("child");
        AtomicInteger subscriptions = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean();
        when(child.stream(anyList(), any(StreamOptions.class)))
                .thenReturn(
                        Flux.defer(
                                () -> {
                                    subscriptions.incrementAndGet();
                                    return Flux.<Event>never()
                                            .doOnCancel(() -> cancelled.set(true));
                                }));

        StepVerifier.create(
                        tool(child, StreamOptions.builder().eventTypes(EventType.REASONING).build())
                                .callAsync(param(new ArrayList<>())))
                .thenCancel()
                .verify(Duration.ofSeconds(10));

        assertEquals(1, subscriptions.get());
        assertTrue(cancelled.get());
        verify(child).stream(anyList(), any(StreamOptions.class));
        verify(child, never()).call(anyList());
    }

    private static Flux<Event> events() {
        return Flux.just(
                new Event(EventType.REASONING, reply("draft"), true),
                new Event(EventType.AGENT_RESULT, reply("final answer"), true));
    }

    private static Msg reply(String text) {
        return Msg.builder().role(MsgRole.ASSISTANT).name("child").textContent(text).build();
    }

    private static SubAgentTool tool(Agent child, StreamOptions options) {
        return new SubAgentTool(
                () -> child,
                SubAgentConfig.builder().toolName("call_child").streamOptions(options).build());
    }

    private static ToolCallParam param(List<ToolResultBlock> forwarded) {
        return ToolCallParam.builder()
                .input(Map.of("message", "hello"))
                .emitter(forwarded::add)
                .build();
    }

    private static String text(ToolResultBlock result) {
        return ((TextBlock) result.getOutput().get(0)).getText();
    }

    private static List<EventType> types(List<ToolResultBlock> forwarded) {
        return forwarded.stream()
                .map(block -> (Event) block.getMetadata().get("subagent_event"))
                .map(Event::getType)
                .toList();
    }
}
