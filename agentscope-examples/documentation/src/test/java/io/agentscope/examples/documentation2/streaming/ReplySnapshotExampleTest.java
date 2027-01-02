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
package io.agentscope.examples.documentation2.streaming;

import static io.agentscope.examples.documentation2.streaming.ReplySnapshotExample.snapshots;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.examples.documentation2.streaming.ReplySnapshotExample.Tool;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class ReplySnapshotExampleTest {

    @Test
    void separatesSourcesAndBlocksAndReplacesThePreviewWithTheActualResult() {
        AssistantMessage result = new AssistantMessage("Hello");
        Flux<AgentEvent> events =
                Flux.just(
                        new TextBlockDeltaEvent("r1", "text", "Hel"),
                        new TextBlockDeltaEvent("r1", "text", "child").withSource("main/child"),
                        new ThinkingBlockDeltaEvent("r1", "text", "think"),
                        new TextBlockDeltaEvent("r1", "other", "draft"),
                        new TextBlockDeltaEvent("r2", "text", "next"),
                        new TextBlockDeltaEvent("r1", "text", "lo"),
                        new AgentEndEvent("child").withSource("main/child"),
                        new AgentResultEvent(result),
                        new AgentEndEvent("root"));
        StepVerifier.create(snapshots(events))
                .assertNext(s -> assertEquals("Hel", s.text()))
                .assertNext(
                        s -> {
                            assertEquals("main/child", s.source());
                            assertEquals("child", s.text());
                        })
                .assertNext(s -> assertEquals("think", s.thinking()))
                .assertNext(s -> assertEquals("Hel\ndraft", s.text()))
                .assertNext(s -> assertEquals("Hel\ndraft\nnext", s.text()))
                .assertNext(
                        s -> {
                            assertNull(s.source());
                            assertEquals("Hello\ndraft\nnext", s.text());
                            assertEquals("think", s.thinking());
                            assertNull(s.result());
                        })
                .assertNext(
                        s -> {
                            assertSame(result, s.result());
                            assertEquals("Hello", s.text());
                        })
                .verifyComplete();
    }

    @Test
    void matchesParallelToolResultsByCallIdAcrossRepliesWithoutMutatingEarlierViews() {
        Flux<AgentEvent> events =
                Flux.just(
                        new ToolCallStartEvent("model", "a", "lookup"),
                        new ToolCallDeltaEvent("model", "a", "lookup", "{"),
                        new ToolCallStartEvent("model", "b", "lookup"),
                        new ToolCallDeltaEvent("model", "a", "lookup", "}"),
                        new ToolResultTextDeltaEvent("action", "b", "lookup", "error"),
                        new ToolResultEndEvent("action", "b", "lookup", ToolResultState.ERROR),
                        new ToolResultTextDeltaEvent("action", "a", "lookup", "o"),
                        new ToolResultTextDeltaEvent("action", "a", "lookup", "k"),
                        new ToolResultEndEvent("action", "a", "lookup", ToolResultState.SUCCESS));
        Tool partial = new Tool("a", "lookup", "{", "", ToolResultState.RUNNING);
        Tool first = new Tool("a", "lookup", "{}", "ok", ToolResultState.SUCCESS);
        Tool second = new Tool("b", "lookup", "", "error", ToolResultState.ERROR);
        StepVerifier.create(snapshots(events).collectList())
                .assertNext(
                        views -> {
                            assertEquals(List.of(partial), views.get(1).tools());
                            assertEquals(
                                    List.of(first, second), views.get(views.size() - 1).tools());
                        })
                .verifyComplete();
    }

    @Test
    void cancellationReachesUpstreamAndANewSubscriptionStartsEmpty() {
        AtomicBoolean cancelled = new AtomicBoolean();
        Flux<AgentEvent> events =
                Flux.<AgentEvent>just(new TextBlockDeltaEvent("r", "t", "a"))
                        .concatWith(Flux.never())
                        .doOnCancel(() -> cancelled.set(true));
        var views = snapshots(events);
        StepVerifier.create(views)
                .assertNext(s -> assertEquals("a", s.text()))
                .thenCancel()
                .verify();
        assertTrue(cancelled.get());
        StepVerifier.create(views)
                .assertNext(s -> assertEquals("a", s.text()))
                .thenCancel()
                .verify();
    }
}
