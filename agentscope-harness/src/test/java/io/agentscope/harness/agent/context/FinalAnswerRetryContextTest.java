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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.FinalAnswerDecision;
import io.agentscope.core.middleware.FinalAnswerInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.agentscope.harness.agent.middleware.CompactionMiddleware;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** A final-answer gate's pending retry transcript under the Harness request compiler. */
class FinalAnswerRetryContextTest {

    private static final String FEEDBACK = "Please cite a source.";

    @Test
    @DisplayName(
            "under the Harness compiler the transcript closes the retry request, is a request"
                    + " projection, and never enters history — a summary included")
    void transcriptIsARequestProjectionAndNeverEntersHistoryEvenWhenCompactionCommits() {
        AtomicInteger calls = new AtomicInteger();
        List<List<Msg>> requests = new ArrayList<>();
        AtomicInteger summaries = new AtomicInteger();
        List<ContextManifest> manifests = new ArrayList<>();
        CompactionConfig config =
                CompactionConfig.builder()
                        .triggerMessages(2)
                        .keepMessages(1)
                        .keepTokens(0)
                        .flushBeforeCompact(false)
                        .build();
        HarnessContextBuilder preparer =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                0, 0, 0, ContextTokenEstimator.approximate(), manifests::add),
                        new CompactionMiddleware(null, summaryModel(summaries), config),
                        null);
        ReActAgent agent =
                ReActAgent.builder()
                        .name("gated")
                        .model(scriptedModel(calls, requests, ignored -> "bad draft", "fixed"))
                        .modelRequestPreparer(preparer)
                        .middleware(rejectingOnce())
                        .build();
        RuntimeContext rc = RuntimeContext.empty();
        AgentState state = agent.getAgentState(rc);
        state.contextMutable().add(message("old request ".repeat(200)));

        Msg result = agent.call(List.of(message("hello")), rc).block();

        assertEquals("fixed", result.getTextContent());
        assertEquals(2, calls.get(), "one rejected round, one retry round");
        assertTrue(summaries.get() >= 1, "compaction ran in the meantime");

        List<Msg> retryRequest = requests.get(1);
        List<String> seen = texts(retryRequest);
        assertEquals(
                List.of("bad draft", FEEDBACK),
                seen.subList(seen.size() - 2, seen.size()),
                "the transcript closes the retry request: " + seen);
        assertEquals(
                1,
                seen.stream().filter("bad draft"::equals).count(),
                "and it is there once, not folded into the conversation part");
        assertTrue(
                seen.stream().anyMatch(text -> text.contains("Earlier work")),
                "behind a request that was already compacted: " + seen);

        List<String> history = texts(state.getContext());
        assertFalse(history.contains("bad draft"), "the rejected draft is not history");
        assertFalse(history.contains(FEEDBACK), "the feedback is not history");
        assertTrue(
                state.getContext().stream()
                        .anyMatch(
                                msg ->
                                        ConversationCompactor.SUMMARY_MSG_NAME.equals(
                                                msg.getName())),
                "history was compacted meanwhile");
        assertFalse(
                history.stream().anyMatch(text -> text.contains("old request")),
                "the compaction did commit: " + history);
        assertNull(state.getFinalAnswerRetry(), "the certified answer cleared the transcript");

        String draftId = retryRequest.get(retryRequest.size() - 2).getId();
        String feedbackId = retryRequest.get(retryRequest.size() - 1).getId();
        List<ContextManifest.Item> transcriptItems =
                manifests.stream()
                        .flatMap(manifest -> manifest.items().stream())
                        .filter(
                                item ->
                                        draftId.equals(item.sourceId())
                                                || feedbackId.equals(item.sourceId()))
                        .toList();
        assertFalse(transcriptItems.isEmpty(), "the manifest lists the transcript");
        assertTrue(
                transcriptItems.stream()
                        .allMatch(item -> "runtime_projection".equals(item.sourceType())),
                "as request projections, never as messages: " + transcriptItems);
    }

    @Test
    @DisplayName(
            "the transcript is fixed input: a retry request it pushes over budget is rejected"
                    + " before the provider is called, and the failed call leaves none behind")
    void transcriptCountsTowardTheBudgetAndOverflowsBeforeTheProvider() {
        AtomicInteger calls = new AtomicInteger();
        List<ContextManifest> manifests = new ArrayList<>();
        ContextTokenEstimator estimator =
                input ->
                        new ContextTokenEstimator.Estimate(
                                input.messages().stream()
                                        .mapToLong(msg -> msg.getTextContent().length())
                                        .sum(),
                                "test-character-cost",
                                false);
        HarnessContextBuilder preparer =
                new HarnessContextBuilder(
                        new ContextPolicy(100, 1, 1, estimator, manifests::add), null, null);
        ReActAgent agent =
                ReActAgent.builder()
                        .name("budget")
                        .model(scriptedModel(calls, new ArrayList<>(), ignored -> "draft", null))
                        .modelRequestPreparer(preparer)
                        .middleware(alwaysRejecting("Address every point. ".repeat(10)))
                        .build();

        assertThrows(
                ContextBudgetExceededException.class,
                () -> agent.call(List.of(message("hello"))).block());

        assertEquals(1, calls.get(), "the first round reaches the provider, the retry never does");
        assertEquals(
                "budget_exceeded",
                manifests.get(manifests.size() - 1).validation(),
                "the retry request's transcript counts against the budget");

        // The failed call ended the turn: the next one is not stuck behind the same transcript.
        assertThrows(ContextBudgetExceededException.class, () -> agent.call(List.of()).block());
        assertEquals(2, calls.get(), "the next call reaches the provider before its own retry");
    }

    /** A gate that hands the first answer back once, then accepts whatever comes back. */
    private static MiddlewareBase rejectingOnce() {
        return new MiddlewareBase() {
            @Override
            public Mono<FinalAnswerDecision> onFinalAnswer(
                    RuntimeContext ctx, FinalAnswerInput input) {
                return Mono.just(
                        input.retryCount() == 0
                                ? FinalAnswerDecision.retry(message(FEEDBACK))
                                : FinalAnswerDecision.accept());
            }
        };
    }

    private static MiddlewareBase alwaysRejecting(String feedback) {
        return new MiddlewareBase() {
            @Override
            public Mono<FinalAnswerDecision> onFinalAnswer(
                    RuntimeContext ctx, FinalAnswerInput input) {
                return Mono.just(FinalAnswerDecision.retry(message(feedback)));
            }
        };
    }

    private static Model summaryModel(AtomicInteger summaries) {
        return new Model() {
            public String getModelName() {
                return "summary";
            }

            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                summaries.incrementAndGet();
                return Flux.just(
                        ChatResponse.builder()
                                .content(List.of(TextBlock.builder().text("Earlier work.").build()))
                                .build());
            }
        };
    }

    /**
     * A model answering from a call counter: the rejected text first, {@code retried} on the
     * second call, and {@code rejected} again from the third on.
     */
    private static Model scriptedModel(
            AtomicInteger calls,
            List<List<Msg>> requests,
            Function<Integer, String> rejected,
            String retried) {
        return new Model() {
            public String getModelName() {
                return "scripted";
            }

            public int getContextWindowSize() {
                return 10_000;
            }

            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                requests.add(List.copyOf(messages));
                int call = calls.getAndIncrement();
                return Flux.just(
                        ChatResponse.builder()
                                .content(
                                        List.of(
                                                TextBlock.builder()
                                                        .text(
                                                                call == 1 && retried != null
                                                                        ? retried
                                                                        : rejected.apply(call))
                                                        .build()))
                                .build());
            }
        };
    }

    private static Msg message(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    /** Texts of the user and assistant messages, in order; messages without text are left out. */
    private static List<String> texts(List<Msg> messages) {
        return messages.stream()
                .filter(msg -> msg.getRole() == MsgRole.USER || msg.getRole() == MsgRole.ASSISTANT)
                .map(Msg::getTextContent)
                .filter(text -> !text.isEmpty())
                .toList();
    }
}
