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
package io.agentscope.harness.agent.journal;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RunOutcome;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.ThreadInteractions;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class HarnessPartialExternalResumeTest {
    @TempDir Path workspace;
    private static final Duration WAIT = Duration.ofSeconds(15);

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void unansweredSiblingKeepsItsOriginalRequest(boolean reopen, boolean batched) {
        var dispatches = new CopyOnWriteArrayList<String>();
        var toolkit = new Toolkit();
        toolkit.registerAgentTool(
                new ToolBase(
                        ToolBase.builder()
                                .name("external_quote")
                                .description("Submit a quote request")
                                .inputSchema(Map.of("type", "object", "properties", Map.of()))) {
                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        var call = param.getToolUseBlock();
                        dispatches.add(call.getId());
                        return Mono.just(ToolResultBlock.suspended(call));
                    }
                });
        var calls = new AtomicInteger();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "issue4104-local-model";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        if (calls.getAndIncrement() != 0) {
                            return Flux.just(
                                    ChatResponse.builder()
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("done")
                                                                    .build()))
                                            .build());
                        }
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        ToolUseBlock.builder()
                                                                .id("quote-a")
                                                                .name("external_quote")
                                                                .input(Map.of())
                                                                .build(),
                                                        ToolUseBlock.builder()
                                                                .id("quote-b")
                                                                .name("external_quote")
                                                                .input(Map.of())
                                                                .build()))
                                        .build());
                    }
                };
        var store = new InMemoryThreadJournalStore();
        var context =
                RuntimeContext.builder().userId("u").sessionId("s").turnId("quote-turn").build();
        var first = agent(model, toolkit, store);
        var current = first;
        try {
            var initial = first.prepareRun(List.of(new UserMessage("compare quotes")), context);
            initial.stream().blockLast(WAIT);
            assertEquals(RunOutcome.Status.SUSPENDED, initial.outcome().block(WAIT).status());
            var log = first.threadJournal(context);
            assertEquals(Set.of("quote-a", "quote-b"), ThreadInteractions.pending(log).keySet());
            assertEquals(List.of("quote-a", "quote-b"), dispatches.stream().sorted().toList());
            var originalB = ThreadInteractions.pending(log).get("quote-b").eventId();
            if (reopen) {
                first.close();
                current = agent(model, toolkit, store);
            }
            var answer =
                    batched
                            ? List.<Msg>of(result("quote-a", "A"), result("quote-b", "B"))
                            : List.<Msg>of(result("quote-a", "A"));
            var partial = current.prepareRun(answer, context);
            partial.stream().blockLast(WAIT);
            var partialOutcome = partial.outcome().block(WAIT).status();
            var afterAnswer = List.copyOf(dispatches);
            var pending = ThreadInteractions.pending(log);
            int callsAfterAnswer = calls.get();
            if (batched) {
                assertAll(
                        () -> assertEquals(RunOutcome.Status.COMPLETED, partialOutcome),
                        () ->
                                assertEquals(
                                        List.of("quote-a", "quote-b"),
                                        afterAnswer.stream().sorted().toList()),
                        () -> assertTrue(pending.isEmpty()),
                        () -> assertEquals(2, callsAfterAnswer));
            } else {
                assertNotNull(pending.get("quote-b"));
                String remainingB = pending.get("quote-b").eventId();
                var last = current.prepareRun(List.of(result("quote-b", "B")), context);
                last.stream().blockLast(WAIT);
                var finalOutcome = last.outcome().block(WAIT).status();
                assertAll(
                        () -> assertEquals(RunOutcome.Status.SUSPENDED, partialOutcome),
                        () -> assertEquals(1, callsAfterAnswer),
                        () -> assertEquals(Set.of("quote-b"), pending.keySet()),
                        () ->
                                assertEquals(
                                        List.of("quote-a", "quote-b"),
                                        afterAnswer.stream().sorted().toList(),
                                        "An unanswered sibling must not be dispatched again"),
                        () ->
                                assertEquals(
                                        originalB,
                                        remainingB,
                                        "The original pending event must be preserved"),
                        () -> assertEquals(RunOutcome.Status.COMPLETED, finalOutcome),
                        () -> assertTrue(ThreadInteractions.pending(log).isEmpty()),
                        () -> assertEquals(2, calls.get()));
            }
        } finally {
            current.close();
        }
    }

    private static ToolResultMessage result(String id, String text) {
        return new ToolResultMessage(id, "external_quote", text);
    }

    private HarnessAgent agent(Model model, Toolkit toolkit, InMemoryThreadJournalStore store) {
        return HarnessAgent.builder()
                .name("issue4104")
                .agentId("issue4104")
                .workspace(workspace)
                .model(model)
                .toolkit(toolkit)
                .stateStore(new InMemoryAgentStateStore())
                .threadJournalStore(store)
                .disableShellTool()
                .disableFilesystemTools()
                .disableWebTools()
                .disableSubagents()
                .disableDynamicSubagents()
                .disableDynamicSkills()
                .disableDefaultWorkspaceSkills()
                .disableMemoryTools()
                .disableMemoryHooks()
                .disableToolsConfig()
                .disableWorkspaceContext()
                .disableAtPathExpansion()
                .build();
    }
}
