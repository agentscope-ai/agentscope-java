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
package io.agentscope.harness.agent.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.CompactionEndEvent;
import io.agentscope.core.event.CompactionStartEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/** Verifies the COMPACTION_START / COMPACTION_END events emitted during reasoning. */
class CompactionEventsTest {

    private static final String PAD = " earlier conversation detail".repeat(40);

    @Test
    void noCompactionEmitsNoEvents() {
        CompactionMiddleware middleware =
                new CompactionMiddleware(null, new SuccessfulSummaryModel(), noTriggerConfig());
        AgentEvent sentinel = new TextBlockDeltaEvent("reply", "block", "hello");

        List<AgentEvent> events =
                middleware
                        .onReasoning(
                                agent(),
                                context(),
                                new ReasoningInput(List.of(userMessage("hi")), List.of(), null),
                                ignored -> Flux.just(sentinel))
                        .collectList()
                        .block();

        assertEquals(List.of(sentinel), events);
    }

    @Test
    void compactionEmitsStartThenEndBeforeDownstreamEvents() {
        CompactionMiddleware middleware =
                new CompactionMiddleware(null, new SuccessfulSummaryModel(), fixedConfig());
        AgentEvent sentinel = new TextBlockDeltaEvent("reply", "block", "answer");

        List<AgentEvent> events =
                middleware
                        .onReasoning(
                                agent(),
                                context(),
                                new ReasoningInput(
                                        List.of(
                                                userMessage("earlier context one" + PAD),
                                                userMessage("earlier context two" + PAD),
                                                userMessage("previous context" + PAD),
                                                userMessage("latest request")),
                                        List.of(),
                                        null),
                                ignored -> Flux.just(sentinel))
                        .collectList()
                        .block();

        assertEquals(3, events.size(), events::toString);
        CompactionStartEvent start = assertInstanceOf(CompactionStartEvent.class, events.get(0));
        CompactionEndEvent end = assertInstanceOf(CompactionEndEvent.class, events.get(1));
        assertEquals(sentinel, events.get(2));

        assertEquals(CompactionStartEvent.TriggerReason.TOKEN_THRESHOLD, start.getTriggerReason());
        assertEquals(1, start.getThresholdValue());
        assertEquals(4, start.getMessageCount());
        assertTrue(start.getEstimatedTokens() > 0);

        assertEquals(CompactionEndEvent.Outcome.COMPACTED, end.getOutcome());
        assertEquals(4, end.getOriginalMessageCount());
        assertTrue(end.getCompactedMessageCount() < end.getOriginalMessageCount());
        assertEquals(start.getEstimatedTokens(), end.getBeforeTokens());
        assertTrue(end.getAfterTokens() < end.getBeforeTokens());
    }

    @Test
    void messageCountTriggerReportsMessageThreshold() {
        CompactionConfig messageTriggered =
                CompactionConfig.builder()
                        .triggerMessages(2)
                        .keepTokens(1)
                        .flushBeforeCompact(false)
                        .prune(null)
                        .build();
        CompactionMiddleware middleware =
                new CompactionMiddleware(null, new SuccessfulSummaryModel(), messageTriggered);
        AgentEvent sentinel = new TextBlockDeltaEvent("reply", "block", "answer");

        List<AgentEvent> events =
                middleware
                        .onReasoning(
                                agent(),
                                context(),
                                input("previous context" + PAD, "latest request"),
                                ignored -> Flux.just(sentinel))
                        .collectList()
                        .block();

        assertEquals(3, events.size(), events::toString);
        CompactionStartEvent start = assertInstanceOf(CompactionStartEvent.class, events.get(0));
        assertEquals(
                CompactionStartEvent.TriggerReason.MESSAGE_THRESHOLD, start.getTriggerReason());
        assertEquals(2, start.getThresholdValue());
        assertEquals(2, start.getMessageCount());
    }

    @Test
    void failedCompactionEmitsFailedEndAndFallsBackToNext() {
        CompactionMiddleware middleware =
                new CompactionMiddleware(
                        null,
                        new FailingSummaryModel(
                                new IllegalStateException("summary provider unavailable")),
                        fixedConfig());
        AgentEvent sentinel = new TextBlockDeltaEvent("reply", "block", "fallback");
        List<Msg> forwarded = new java.util.ArrayList<>();

        List<AgentEvent> events =
                middleware
                        .onReasoning(
                                agent(),
                                context(),
                                input("previous context" + PAD, "latest request"),
                                next -> {
                                    forwarded.addAll(next.messages());
                                    return Flux.just(sentinel);
                                })
                        .collectList()
                        .block();

        assertEquals(3, events.size(), events::toString);
        CompactionStartEvent start = assertInstanceOf(CompactionStartEvent.class, events.get(0));
        CompactionEndEvent end = assertInstanceOf(CompactionEndEvent.class, events.get(1));
        assertEquals(sentinel, events.get(2));

        assertEquals(CompactionEndEvent.Outcome.FAILED, end.getOutcome());
        assertEquals(end.getOriginalMessageCount(), end.getCompactedMessageCount());
        assertEquals(end.getBeforeTokens(), end.getAfterTokens());
        assertEquals(start.getMessageCount(), end.getOriginalMessageCount());
        assertEquals(2, forwarded.size(), "failed compaction must fall back to the original input");
    }

    // ---- helpers ----

    private static CompactionConfig fixedConfig() {
        return CompactionConfig.builder()
                .triggerTokens(1)
                .keepTokens(1)
                .flushBeforeCompact(false)
                .prune(null)
                .build();
    }

    private static CompactionConfig noTriggerConfig() {
        return CompactionConfig.builder()
                .triggerMessages(0)
                .triggerTokens(Integer.MAX_VALUE)
                .keepTokens(0)
                .build();
    }

    private static ReActAgent agent() {
        ReActAgent agent = mock(ReActAgent.class);
        when(agent.getName()).thenReturn("compaction-events-agent");
        return agent;
    }

    private static RuntimeContext context() {
        return RuntimeContext.builder().userId("user").sessionId("session").build();
    }

    private static ReasoningInput input(String first, String second) {
        return new ReasoningInput(
                List.of(userMessage(first), userMessage(second)), List.of(), null);
    }

    private static Msg userMessage(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    /** Emits one successful summary chunk. */
    private static final class SuccessfulSummaryModel extends ChatModelBase {

        @Override
        public String getModelName() {
            return "successful-summary";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("summary").build()))
                            .build());
        }
    }

    /** Fails every summarization call. */
    private static final class FailingSummaryModel extends ChatModelBase {
        private final Throwable error;

        private FailingSummaryModel(Throwable error) {
            this.error = error;
        }

        @Override
        public String getModelName() {
            return "failing-summary";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.error(error);
        }
    }
}
