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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ExternalExecutionResultEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.journal.JournalProjection;
import io.agentscope.core.journal.ThreadInteractions;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.journal.ThreadJournalStore;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolSuspendException;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.MessageUtils;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class ReActAgentPartialExternalResumeTest {
    @TempDir Path directory;
    private static final Duration WAIT = Duration.ofSeconds(15);

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void unansweredSiblingKeepsItsOriginalRequest(boolean reopen, boolean batched) {
        var dispatches = new CopyOnWriteArrayList<String>();
        var toolkit = toolkit(dispatches);
        var calls = new AtomicInteger();
        Model model = model(calls, List.of(call("quote-a"), call("quote-b")));
        var store = new InMemoryThreadJournalStore();
        var context =
                RuntimeContext.builder().userId("u").sessionId("s").turnId("quote-turn").build();
        var first = agent(model, toolkit, store);
        var current = first;
        try {
            var initial = first.prepareRun(List.of(new UserMessage("compare quotes")), context);
            var initialEvents = initial.stream().collectList().block(WAIT);
            String replyId =
                    initialEvents.stream()
                            .filter(RequireExternalExecutionEvent.class::isInstance)
                            .map(RequireExternalExecutionEvent.class::cast)
                            .findFirst()
                            .orElseThrow()
                            .getReplyId();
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
            var partialEvents = partial.stream().collectList().block(WAIT);
            assertTrue(
                    partialEvents.stream()
                            .noneMatch(RequireExternalExecutionEvent.class::isInstance));
            var accepted =
                    partialEvents.stream()
                            .filter(ExternalExecutionResultEvent.class::isInstance)
                            .map(ExternalExecutionResultEvent.class::cast)
                            .toList();
            assertEquals(1, accepted.size());
            assertEquals(replyId, accepted.get(0).getReplyId());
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
                var lastEvents = last.stream().collectList().block(WAIT);
                assertEquals(
                        replyId,
                        lastEvents.stream()
                                .filter(ExternalExecutionResultEvent.class::isInstance)
                                .map(ExternalExecutionResultEvent.class::cast)
                                .findFirst()
                                .orElseThrow()
                                .getReplyId());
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reopeningAndEmptyCallsPreserveSuspensionsAndRejectStaleResults(boolean journal) {
        var dispatches = new CopyOnWriteArrayList<String>();
        var toolkit = toolkit(dispatches);
        var calls = new AtomicInteger();
        var model = model(calls, List.of(call("quote-a"), call("quote-b")));
        var logs = new InMemoryThreadJournalStore();
        var context = RuntimeContext.builder().userId("u").sessionId("s").build();
        for (int stage = 0; stage < 4; stage++) {
            try (var agent =
                    ReActAgent.builder()
                            .name("snapshot-test")
                            .agentId("snapshot-test")
                            .model(model)
                            .toolkit(toolkit)
                            .journalEnabled(journal)
                            .threadJournalStore(logs)
                            .stateStore(new JsonFileAgentStateStore(directory))
                            .build()) {
                List<Msg> input =
                        switch (stage) {
                            case 0 -> List.of(new UserMessage("compare quotes"));
                            case 1 -> List.of();
                            case 2 -> List.of(result("quote-a", "A"));
                            default -> List.of(result("quote-b", "B"));
                        };
                Msg output = agent.call(input, context).block(WAIT);
                assertNotNull(output);
                assertEquals(List.of("quote-a", "quote-b"), dispatches.stream().sorted().toList());
                assertEquals(stage == 3 ? 2 : 1, calls.get());
                if (stage == 3) {
                    assertEquals("done", output.getTextContent());
                } else {
                    assertEquals(GenerateReason.TOOL_SUSPENDED, output.getGenerateReason());
                    for (var suspended : output.getContentBlocks(ToolResultBlock.class)) {
                        assertEquals("Awaiting the quote", suspended.getSuspendReason());
                        assertEquals(suspended.getId(), suspended.getMetadata().get("ticket"));
                    }
                    assertEquals(
                            stage == 2 ? 1 : 2, output.getContentBlocks(ToolUseBlock.class).size());
                }
                if (stage == 2) {
                    IllegalStateException duplicate =
                            assertThrows(
                                    IllegalStateException.class,
                                    () ->
                                            agent.call(
                                                            List.of(result("quote-a", "duplicate")),
                                                            context)
                                                    .block(WAIT));
                    assertTrue(duplicate.getMessage().contains("quote-a"));
                }
            }
        }
    }

    @Test
    void largeNativeRequestsSurviveEmptyContinuationWithoutRedispatch() {
        String query = "a".repeat(1536 * 1024);
        var use =
                ToolUseBlock.builder()
                        .id("large")
                        .name("external_quote")
                        .input(Map.of("query", query))
                        .build();
        var calls = new AtomicInteger();
        var dispatches = new CopyOnWriteArrayList<String>();
        var model = model(calls, List.of(use));
        var toolkit = toolkit(dispatches);
        var logs = new InMemoryThreadJournalStore();
        var context = RuntimeContext.builder().userId("u").sessionId("s").build();
        for (int attempt = 0; attempt < 2; attempt++) {
            try (var agent = agent(model, toolkit, logs)) {
                Msg output =
                        agent.call(
                                        attempt == 0 ? List.of(new UserMessage("run")) : List.of(),
                                        context)
                                .block(WAIT);
                assertEquals(GenerateReason.TOOL_SUSPENDED, output.getGenerateReason());
                assertEquals(
                        query,
                        output.getContentBlocks(ToolUseBlock.class).get(0).getInput().get("query"));
                assertEquals(List.of("large"), dispatches);
                assertEquals(1, calls.get());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void externalRequestIsCommittedBeforePublication(boolean journal) {
        var dispatches = new CopyOnWriteArrayList<String>();
        var toolkit = toolkit(dispatches);
        var calls = new AtomicInteger();
        var model = model(calls, List.of(call("quote-a"), call("quote-b")));
        var logs = new InMemoryThreadJournalStore();
        var context = RuntimeContext.builder().userId("u").sessionId("s").build();
        var verified = new AtomicBoolean();
        try (var agent =
                ReActAgent.builder()
                        .name("publish-test")
                        .agentId("publish-test")
                        .model(model)
                        .toolkit(toolkit)
                        .journalEnabled(journal)
                        .threadJournalStore(logs)
                        .stateStore(new JsonFileAgentStateStore(directory))
                        .build()) {
            var events =
                    agent.streamEvents(List.of(new UserMessage("compare quotes")), context)
                            .doOnNext(
                                    event -> {
                                        if (!(event instanceof RequireExternalExecutionEvent req))
                                            return;
                                        verified.set(true);
                                        if (journal) {
                                            var log = agent.threadJournal(context);
                                            assertEquals(
                                                    Set.of("quote-a", "quote-b"),
                                                    ThreadInteractions.pending(log).keySet());
                                            var restored = JournalProjection.read(log).restore();
                                            var lastAssistant =
                                                    MessageUtils.lastAssistantMessage(
                                                            restored.getContext());
                                            assertNotNull(lastAssistant);
                                            assertEquals(
                                                    req.getReplyId(),
                                                    lastAssistant
                                                            .getMetadata()
                                                            .get(
                                                                    Msg
                                                                            .METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID));
                                        } else {
                                            try (var fresh =
                                                    ReActAgent.builder()
                                                            .name("publish-test")
                                                            .agentId("publish-test")
                                                            .model(model)
                                                            .toolkit(toolkit)
                                                            .journalEnabled(false)
                                                            .stateStore(
                                                                    new JsonFileAgentStateStore(
                                                                            directory))
                                                            .build()) {
                                                var saved = fresh.getAgentState(context);
                                                var lastAssistant =
                                                        MessageUtils.lastAssistantMessage(
                                                                saved.getContext());
                                                assertNotNull(lastAssistant);
                                                assertEquals(
                                                        req.getReplyId(),
                                                        lastAssistant
                                                                .getMetadata()
                                                                .get(
                                                                        Msg
                                                                                .METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID));
                                            }
                                        }
                                    })
                            .collectList()
                            .block(WAIT);
            assertTrue(verified.get());
            assertEquals(
                    1,
                    events.stream()
                            .filter(RequireExternalExecutionEvent.class::isInstance)
                            .count());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedRequestCommitDoesNotPublishExternalExecutionEvent(boolean journal) {
        var dispatches = new CopyOnWriteArrayList<String>();
        var toolkit = toolkit(dispatches);
        var calls = new AtomicInteger();
        var model = model(calls, List.of(call("quote-a")));
        var delegate = new InMemoryThreadJournalStore();
        ThreadJournalStore failingJournal =
                (key, metadata) -> {
                    var base = delegate.open(key, metadata);
                    return new ThreadJournal() {
                        public Head head() {
                            return base.head();
                        }

                        public Writer acquire(String owner, Duration lease) {
                            return base.acquire(owner, lease);
                        }

                        public Head sealWriter(String owner) {
                            return base.sealWriter(owner);
                        }

                        public void renew(Writer writer, Duration lease) {
                            base.renew(writer, lease);
                        }

                        public void release(Writer writer) {
                            base.release(writer);
                        }

                        public List<JournalEvent> readAfter(long after, int limit) {
                            return base.readAfter(after, limit);
                        }

                        public Head commit(
                                Writer writer,
                                String id,
                                long expected,
                                List<JournalEvent> events) {
                            if (events.stream()
                                    .anyMatch(e -> "interaction/requested".equals(e.type()))) {
                                throw new JournalException("simulated request commit failure");
                            }
                            return base.commit(writer, id, expected, events);
                        }
                    };
                };
        var failingStore =
                new InMemoryAgentStateStore() {
                    @Override
                    public void save(String userId, String sessionId, String key, State value) {
                        throw new IllegalStateException("simulated snapshot save failure");
                    }

                    @Override
                    public long saveIfVersion(
                            String userId,
                            String sessionId,
                            String key,
                            State value,
                            long expectedVersion) {
                        throw new IllegalStateException("simulated snapshot save failure");
                    }
                };
        var context = RuntimeContext.builder().userId("u").sessionId("s").build();
        var published = new AtomicBoolean();
        var observed = new AtomicBoolean();
        MiddlewareBase observer =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return Set.of(ExtensionPoint.ON_AGENT_EVENT);
                    }

                    @Override
                    public void onAgentEvent(Agent agent, RuntimeContext ctx, AgentEvent event) {
                        if (event instanceof RequireExternalExecutionEvent) {
                            observed.set(true);
                        }
                    }
                };
        ReActAgent.Builder builder =
                ReActAgent.builder()
                        .name("fail-commit")
                        .agentId("fail-commit")
                        .model(model)
                        .toolkit(toolkit)
                        .middleware(observer);
        if (journal) {
            builder.threadJournalStore(failingJournal);
        } else {
            builder.journalEnabled(false).stateStore(failingStore);
        }
        try (var agent = builder.build()) {
            RuntimeException thrown =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    agent.streamEvents(List.of(new UserMessage("run")), context)
                                            .doOnNext(
                                                    ev -> {
                                                        if (ev
                                                                instanceof
                                                                RequireExternalExecutionEvent) {
                                                            published.set(true);
                                                        }
                                                    })
                                            .collectList()
                                            .block(WAIT));
            boolean foundExpectedCause = false;
            Class<? extends Throwable> expectedType =
                    journal ? JournalException.class : IllegalStateException.class;
            String expectedMessage =
                    journal
                            ? "simulated request commit failure"
                            : "simulated snapshot save failure";
            for (Throwable cur = thrown; cur != null; cur = cur.getCause()) {
                if (expectedType.isInstance(cur)
                        && cur.getMessage() != null
                        && cur.getMessage().contains(expectedMessage)) {
                    foundExpectedCause = true;
                    break;
                }
            }
            assertTrue(
                    foundExpectedCause,
                    () -> "Expected " + expectedType.getSimpleName() + " cause, got: " + thrown);
            assertFalse(published.get());
            assertFalse(observed.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void incompleteJournalPrefixPreservesUnansweredSiblingAndResolvesAccepted(
            boolean legacyRequestWithoutReplyId) {
        var dispatches = new CopyOnWriteArrayList<String>();
        var toolkit = toolkit(dispatches);
        var calls = new AtomicInteger();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "external-resume-prefix-test";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        calls.incrementAndGet();
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(List.of(TextBlock.builder().text("done").build()))
                                        .build());
                    }
                };
        var store = new InMemoryThreadJournalStore();
        var context =
                RuntimeContext.builder().userId("u").sessionId("s").turnId("quote-turn").build();
        var callA = call("quote-a");
        var callB = call("quote-b");
        var log = store.open(new ThreadKey("u", "issue4104", "s", "main"), null);
        var state = AgentState.builder().sessionId("s").userId("u").build();
        state.contextMutable().add(new UserMessage("compare quotes"));
        state.contextMutable()
                .add(
                        AssistantMessage.builder()
                                .name("issue4104")
                                .content(List.of(callA, callB))
                                .build());
        var prior = new InvocationRecorder(log, "quote-turn", "interrupted-run", null);
        try {
            prior.start(List.of(), state).block(WAIT);
            prior.step(0);
            prior.actingStep();
            for (var c : List.of(callA, callB)) {
                var suspended =
                        ToolResultBlock.suspended(c, new ToolSuspendException("Awaiting the quote"))
                                .withMetadata(Map.of("ticket", c.getId()));
                prior.append(
                        "action/end",
                        Map.of(
                                "toolCallId",
                                c.getId(),
                                "observation",
                                Map.of("status", "SUSPENDED"),
                                "result",
                                suspended));
            }
            if (legacyRequestWithoutReplyId) {
                for (var c : List.of(callA, callB)) {
                    prior.append(
                            "interaction/requested",
                            Map.of(
                                    "requestId",
                                    c.getId(),
                                    "kind",
                                    "external_execution",
                                    "call",
                                    c));
                }
            } else {
                prior.observe(
                        new RequireExternalExecutionEvent("original-reply", List.of(callA, callB)));
            }
            // Commit only the interaction/requested prefix, without the suspension checkpoint
            // containing METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID.
            prior.flush().block(WAIT);
        } finally {
            prior.close();
        }
        String originalB = ThreadInteractions.pending(log).get("quote-b").eventId();
        assertNotNull(originalB);

        try (var resumed = agent(model, toolkit, store)) {
            var partial = resumed.prepareRun(List.of(result("quote-a", "A")), context);
            var partialEvents = partial.stream().collectList().block(WAIT);
            assertTrue(
                    partialEvents.stream()
                            .noneMatch(RequireExternalExecutionEvent.class::isInstance));
            var accepted =
                    partialEvents.stream()
                            .filter(ExternalExecutionResultEvent.class::isInstance)
                            .map(ExternalExecutionResultEvent.class::cast)
                            .toList();
            if (legacyRequestWithoutReplyId) {
                assertTrue(accepted.isEmpty());
            } else {
                assertEquals(1, accepted.size());
                assertEquals("original-reply", accepted.get(0).getReplyId());
                assertEquals(
                        List.of("quote-a"),
                        accepted.get(0).getToolResults().stream()
                                .map(ToolResultBlock::getId)
                                .toList());
            }
            assertEquals(RunOutcome.Status.SUSPENDED, partial.outcome().block(WAIT).status());
            var suspendedMsg =
                    partialEvents.stream()
                            .filter(AgentResultEvent.class::isInstance)
                            .map(AgentResultEvent.class::cast)
                            .map(AgentResultEvent::getResult)
                            .findFirst()
                            .orElseThrow();
            assertEquals(GenerateReason.TOOL_SUSPENDED, suspendedMsg.getGenerateReason());
            assertEquals(
                    List.of("quote-b"),
                    suspendedMsg.getContentBlocks(ToolUseBlock.class).stream()
                            .map(ToolUseBlock::getId)
                            .toList());
            var restoredB = suspendedMsg.getContentBlocks(ToolResultBlock.class).get(0);
            assertEquals("Awaiting the quote", restoredB.getSuspendReason());
            assertEquals("quote-b", restoredB.getMetadata().get("ticket"));
            assertTrue(dispatches.isEmpty(), "Unanswered sibling B must not be dispatched again");
            assertEquals(Set.of("quote-b"), ThreadInteractions.pending(log).keySet());
            assertEquals(originalB, ThreadInteractions.pending(log).get("quote-b").eventId());
            assertEquals(0, calls.get());

            var last = resumed.prepareRun(List.of(result("quote-b", "B")), context);
            var lastEvents = last.stream().collectList().block(WAIT);
            if (legacyRequestWithoutReplyId) {
                assertTrue(
                        lastEvents.stream()
                                .noneMatch(ExternalExecutionResultEvent.class::isInstance));
            } else {
                var finalAccepted =
                        lastEvents.stream()
                                .filter(ExternalExecutionResultEvent.class::isInstance)
                                .map(ExternalExecutionResultEvent.class::cast)
                                .toList();
                assertEquals(1, finalAccepted.size());
                assertEquals("original-reply", finalAccepted.get(0).getReplyId());
            }
            assertEquals(RunOutcome.Status.COMPLETED, last.outcome().block(WAIT).status());
            assertTrue(dispatches.isEmpty());
            assertTrue(ThreadInteractions.pending(log).isEmpty());
            assertEquals(1, calls.get());
        }
    }

    private static ToolResultMessage result(String id, String text) {
        return new ToolResultMessage(id, "external_quote", text);
    }

    private ReActAgent agent(Model model, Toolkit toolkit, InMemoryThreadJournalStore store) {
        return ReActAgent.builder()
                .name("issue4104")
                .agentId("issue4104")
                .model(model)
                .toolkit(toolkit)
                .threadJournalStore(store)
                .build();
    }

    private static ToolUseBlock call(String id) {
        return ToolUseBlock.builder().id(id).name("external_quote").input(Map.of()).build();
    }

    private static Toolkit toolkit(List<String> dispatches) {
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
                        return Mono.just(
                                ToolResultBlock.suspended(
                                                call,
                                                new ToolSuspendException("Awaiting the quote"))
                                        .withMetadata(Map.of("ticket", call.getId())));
                    }
                });
        return toolkit;
    }

    private static Model model(AtomicInteger calls, List<ToolUseBlock> batch) {
        return new Model() {
            public String getModelName() {
                return "external-resume-test";
            }

            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.just(
                        ChatResponse.builder()
                                .content(
                                        calls.getAndIncrement() == 0
                                                ? List.copyOf(batch)
                                                : List.of(TextBlock.builder().text("done").build()))
                                .build());
            }
        };
    }
}
