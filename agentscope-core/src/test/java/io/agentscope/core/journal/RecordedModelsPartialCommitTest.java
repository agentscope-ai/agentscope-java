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
package io.agentscope.core.journal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

/** A stopped model call keeps a partial answer only when it belongs to the conversation. */
class RecordedModelsPartialCommitTest {

    @Test
    void cancelledReasoningCallKeepsItsPartialAnswer() throws Exception {
        var fixture = fixture("turn-reasoning");

        runUntilCancelled(fixture, "REASONING");

        assertTrue(
                hasPartial(fixture.journal()),
                "a stopped conversation answer stays available as a partial assistant message");
        assertTrue(
                fixture.context().getAgentState().getContext().stream()
                        .anyMatch(message -> message.getId().startsWith("partial:")),
                "the state keeps the partial answer so a crash does not lose it");
    }

    @Test
    void cancelledSummaryCallLeavesNoAssistantMessage() throws Exception {
        var fixture = fixture("turn-summary");

        runUntilCancelled(fixture, "SUMMARY");

        assertFalse(
                hasPartial(fixture.journal()),
                "a stopped auxiliary call must not record its half-written prompt output");
        assertFalse(
                fixture.context().getAgentState().getContext().stream()
                        .anyMatch(message -> message.getId().startsWith("partial:")),
                "nor may it pollute the agent state that seeds the next model input");
    }

    private record Fixture(ThreadJournal journal, RuntimeContext context) {}

    private static Fixture fixture(String turnId) {
        var journal =
                new InMemoryThreadJournalStore().open(new ThreadKey("u", "a", "s", "main"), null);
        var recorder = new InvocationRecorder(journal, turnId, "run", null);
        var context =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("s")
                        .turnId(turnId)
                        .put(InvocationRecorder.CONTEXT_KEY, recorder)
                        .build();
        context.setAgentState(AgentState.builder().build());
        return new Fixture(journal, context);
    }

    private static void runUntilCancelled(Fixture fixture, String purpose) throws Exception {
        var produced = new AtomicBoolean();
        var model = mock(Model.class);
        when(model.getModelName()).thenReturn("fixture");
        when(model.stream(anyList(), anyList(), any()))
                .thenReturn(
                        Flux.concat(
                                Flux.just(
                                                ChatResponse.builder()
                                                        .content(
                                                                List.of(
                                                                        TextBlock.builder()
                                                                                .text(
                                                                                        "## SESSION"
                                                                                            + " INTENT")
                                                                                .build()))
                                                        .build())
                                        .doOnNext(ignored -> produced.set(true)),
                                Flux.never()));
        Msg input = new UserMessage("hello");
        Disposable subscription =
                RecordedModels.wrap(model, fixture.context(), purpose).stream(
                                List.of(input), List.of(), GenerateOptions.builder().build())
                        .subscribe();
        try {
            long deadline = System.currentTimeMillis() + Duration.ofSeconds(5).toMillis();
            while (!produced.get() && System.currentTimeMillis() < deadline) Thread.sleep(10);
            assertTrue(produced.get(), "the model must stream before the cancellation");
            RecordedModels.cancelTurn(fixture.context().getTurnId());
            awaitCancelledEnd(fixture.journal());
        } finally {
            subscription.dispose();
        }
    }

    private static void awaitCancelledEnd(ThreadJournal journal) throws Exception {
        long deadline = System.currentTimeMillis() + Duration.ofSeconds(5).toMillis();
        while (System.currentTimeMillis() < deadline) {
            for (var event : journal.scan(0, journal.head().seq()))
                if ("model/end".equals(event.type())) return;
            Thread.sleep(10);
        }
        fail("the cancelled call never recorded its model/end fact");
    }

    private static boolean hasPartial(ThreadJournal journal) {
        for (var event : journal.scan(0, journal.head().seq())) {
            if (!"message/assistant".equals(event.type())) continue;
            if (!(event.data().get("message") instanceof java.util.Map<?, ?> message)) continue;
            Object id = message.get("id");
            if (id != null && String.valueOf(id).startsWith("partial:")) return true;
        }
        return false;
    }
}
