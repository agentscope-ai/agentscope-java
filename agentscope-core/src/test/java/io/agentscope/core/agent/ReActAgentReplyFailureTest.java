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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.exception.ErrorType;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostActingEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ReplyFinishedReason;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ModelHttpException;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class ReActAgentReplyFailureTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private static class RateLimit extends RuntimeException implements ModelHttpException {
        @Override
        public Integer getStatusCode() {
            return 429;
        }
    }

    @Test
    void modelFailuresEndTheReplyBeforePropagating() {
        verifyModelFailure(new RateLimit(), ErrorType.RATE_LIMIT);
        verifyModelFailure(
                new RuntimeException("private", new TimeoutException()), ErrorType.CONNECTION);
        verifyModelFailure(new IllegalStateException("private"), ErrorType.UNKNOWN);
    }

    @Test
    void cyclicCausesStillEndTheReplyAndPropagateTheModelFailure() {
        var failure = new IllegalStateException("private");
        failure.initCause(new IllegalArgumentException("nested", failure));
        verifyModelFailure(failure, ErrorType.UNKNOWN);
    }

    private void verifyModelFailure(RuntimeException failure, ErrorType type) {
        try (var agent =
                ReActAgent.builder()
                        .name("test")
                        .model(
                                new MockModel(
                                        messages -> {
                                            throw failure;
                                        }))
                        .build()) {
            verifyFailure(agent, failure, type);
            StepVerifier.create(agent.call("retry"))
                    .expectErrorMatches(e -> e == failure)
                    .verify(TIMEOUT);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onAgentRetryPairsEachAttemptWithItsOwnEnd(boolean exhaustRetries) {
        var attempts = new AtomicInteger();
        var failure = new IllegalStateException("model failed");
        var retry =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext ctx,
                            AgentInput input,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        return next.apply(input).retry(1);
                    }

                    @Override
                    public void onAgentStateReady(
                            Agent agent, RuntimeContext ctx, AgentState state, List<Msg> msgs) {
                        if (attempts.incrementAndGet() == 1) {
                            throw new IllegalStateException("setup failed");
                        }
                    }
                };
        var model =
                exhaustRetries
                        ? new MockModel(
                                msgs -> {
                                    throw failure;
                                })
                        : new MockModel("ok");
        try (var agent = ReActAgent.builder().name("test").model(model).middleware(retry).build()) {
            var run = agent.prepareRun(List.of(new UserMessage("hi")), RuntimeContext.empty());
            var lifecycle = new ArrayList<AgentEvent>();
            var verifier =
                    StepVerifier.create(
                                    run.stream()
                                            .filter(
                                                    e ->
                                                            e instanceof AgentStartEvent
                                                                    || e instanceof AgentEndEvent)
                                            .doOnNext(lifecycle::add))
                            .expectNextCount(4);
            if (exhaustRetries) {
                verifier.expectErrorMatches(e -> e == failure).verify(TIMEOUT);
            } else {
                verifier.expectComplete().verify(TIMEOUT);
            }
            var first = assertInstanceOf(AgentStartEvent.class, lifecycle.get(0));
            var failed = assertInstanceOf(AgentEndEvent.class, lifecycle.get(1));
            var second = assertInstanceOf(AgentStartEvent.class, lifecycle.get(2));
            var last = assertInstanceOf(AgentEndEvent.class, lifecycle.get(3));
            assertEquals(first.getReplyId(), failed.getReplyId());
            assertEquals(second.getReplyId(), last.getReplyId());
            assertNotEquals(first.getReplyId(), second.getReplyId());
            assertTrue(
                    lifecycle.stream().allMatch(e -> run.runId().equals(e.getExecution().runId())));
            assertEquals(ReplyFinishedReason.ERROR, failed.getFinishedReason());
            assertEquals(ErrorType.SETUP, failed.getError().type());
            assertEquals(
                    exhaustRetries ? ReplyFinishedReason.ERROR : ReplyFinishedReason.COMPLETED,
                    last.getFinishedReason());
            if (exhaustRetries) assertEquals(ErrorType.UNKNOWN, last.getError().type());
            assertEquals(
                    exhaustRetries ? RunOutcome.Status.FAILED : RunOutcome.Status.COMPLETED,
                    run.outcome().block(TIMEOUT).status());
        }
    }

    @Test
    void modelResolutionFailureHasAReplyIdentity() {
        try (var agent = ReActAgent.builder().name("test").model("missing:unknown").build()) {
            verifyFailure(agent, null, ErrorType.SETUP);
        }
    }

    @Test
    void initialStateLoadIsSetup() {
        var failure = new IllegalStateException("private");
        var store =
                new InMemoryAgentStateStore() {
                    @Override
                    public <T extends State> VersionedState<T> getVersioned(
                            String userId, String sessionId, String key, Class<T> type) {
                        throw failure;
                    }
                };
        try (var agent =
                ReActAgent.builder()
                        .name("test")
                        .model(new MockModel("unused"))
                        .stateStore(store)
                        .build()) {
            verifyFailure(agent, failure, ErrorType.SETUP);
        }
    }

    @Test
    void stateReadyUsesSetupOnlyAsFallback() {
        verifyStateReady(new IllegalArgumentException("private"), ErrorType.SETUP);
        verifyStateReady(new RateLimit(), ErrorType.RATE_LIMIT);
    }

    private void verifyStateReady(RuntimeException failure, ErrorType type) {
        MiddlewareBase middleware =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return Set.of(ExtensionPoint.ON_AGENT_STATE_READY);
                    }

                    @Override
                    public void onAgentStateReady(
                            Agent agent,
                            RuntimeContext ctx,
                            AgentState state,
                            List<Msg> inputMessages) {
                        throw failure;
                    }
                };
        try (var agent =
                ReActAgent.builder()
                        .name("test")
                        .model(new MockModel("unused"))
                        .middlewares(List.of(middleware))
                        .build()) {
            verifyFailure(agent, failure, type);
        }
    }

    public static class SearchTools {
        final AtomicInteger calls = new AtomicInteger();

        @Tool(name = "search", description = "Return a local result")
        public String search() {
            calls.incrementAndGet();
            return "done";
        }

        @Tool(name = "pending", description = "Wait until cancelled")
        public Mono<String> pending() {
            return Mono.never();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reconcilesOnlyMissingResultsBeforeSavingAndAllowsRetry(boolean stream) {
        var store = new InMemoryAgentStateStore();
        var failure = new IllegalStateException("private");
        var first = ToolUseBlock.builder().id("ok").name("search").input(Map.of()).build();
        var second = ToolUseBlock.builder().id("failed").name("pending").input(Map.of()).build();
        var response = ChatResponse.builder().content(List.of(first, second)).build();
        var tools = new SearchTools();
        var toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerTool(tools);
        try (var agent =
                ReActAgent.builder()
                        .name("test")
                        .stateStore(store)
                        .toolkit(toolkit)
                        .model(new MockModel(messages -> List.of(response)))
                        .middleware(failAfterFirstTool(failure))
                        .build()) {
            if (stream) {
                verifyFailure(agent, failure, ErrorType.UNKNOWN);
            } else {
                StepVerifier.create(agent.call("hello"))
                        .expectErrorMatches(e -> e == failure)
                        .verify(TIMEOUT);
            }
            assertEquals(1, tools.calls.get());
            var persisted =
                    store.get(
                                    null,
                                    agent.getDefaultSessionId(),
                                    new ThreadKey(null, "test", "unused-bucket", "main")
                                            .stateEntry("agent_state"),
                                    AgentState.class)
                            .orElseThrow();
            var results =
                    persisted.getContext().stream()
                            .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();
            assertEquals(
                    List.of("ok", "failed"), results.stream().map(ToolResultBlock::getId).toList());
            assertEquals(ToolResultState.SUCCESS, results.get(0).getState());
            assertEquals(ToolResultState.ERROR, results.get(1).getState());
            var text =
                    assertInstanceOf(TextBlock.class, results.get(1).getOutput().get(0)).getText();
            assertTrue(text.contains("reply_failed"));
            assertFalse(text.contains("private"));
            try (var retry =
                    ReActAgent.builder()
                            .name("test")
                            .stateStore(store)
                            .model(new MockModel("resumed"))
                            .build()) {
                var context =
                        RuntimeContext.builder().sessionId(agent.getDefaultSessionId()).build();
                StepVerifier.create(retry.call("retry", context))
                        .assertNext(msg -> assertEquals("resumed", msg.getTextContent()))
                        .expectComplete()
                        .verify(TIMEOUT);
            }
        }
    }

    @Test
    void failingPostActingHookDoesNotReplayHooksOrDiscardLaterSuccesses() {
        var tools = new SearchTools();
        var toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerTool(tools);
        var failure = new IllegalStateException("private");
        var calls = new ArrayList<String>();
        Hook hook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PostActingEvent post) {
                            calls.add(post.getToolUse().getId());
                            if (calls.size() == 1) return Mono.error(failure);
                        }
                        return Mono.just(event);
                    }
                };
        var first = ToolUseBlock.builder().id("a").name("search").input(Map.of()).build();
        var second = ToolUseBlock.builder().id("b").name("search").input(Map.of()).build();
        var response = ChatResponse.builder().content(List.of(first, second)).build();
        try (var agent =
                ReActAgent.builder()
                        .name("test")
                        .toolkit(toolkit)
                        .hook(hook)
                        .model(new MockModel(messages -> List.of(response)))
                        .build()) {
            verifyFailure(agent, failure, ErrorType.UNKNOWN);
            assertEquals(2, tools.calls.get());
            assertEquals(List.of("a", "b"), calls);
            var results =
                    agent.getAgentState().getContext().stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();
            assertEquals(List.of("a", "b"), results.stream().map(ToolResultBlock::getId).toList());
            assertEquals(
                    List.of(ToolResultState.SUCCESS, ToolResultState.SUCCESS),
                    results.stream().map(ToolResultBlock::getState).toList());
            assertFalse(results.get(0).getOutput().toString().contains("done"));
            assertTrue(results.get(1).getOutput().toString().contains("done"));
        }
    }

    private static MiddlewareBase failAfterFirstTool(Throwable failure) {
        return new MiddlewareBase() {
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
                return next.apply(input)
                        .takeUntil(ToolResultEndEvent.class::isInstance)
                        .concatWith(Flux.error(failure));
            }
        };
    }

    private static RuntimeContext failingNormalizer(Throwable failure, AtomicInteger calls) {
        var host =
                new AgentExecutionHost() {
                    @Override
                    public Mono<ToolResultBlock> normalizeToolResult(
                            RuntimeContext context, ToolUseBlock call, ToolResultBlock result) {
                        calls.incrementAndGet();
                        return Mono.error(failure);
                    }

                    @Override
                    public Mono<Void> finish(
                            RuntimeContext context, Msg result, Supplier<Mono<Void>> next) {
                        return next.get();
                    }
                };
        return RuntimeContext.builder()
                .sessionId("normalize")
                .put(AgentExecutionHost.class, host)
                .build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void compensationFailurePreservesOriginalErrorAndPendingTools(boolean stream) {
        var failure = new RateLimit();
        var cleanup = new JournalException("normalization write failed");
        var calls = new AtomicInteger();
        var context = failingNormalizer(cleanup, calls);
        var tools = new SearchTools();
        var toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerTool(tools);
        var first = ToolUseBlock.builder().id("first").name("search").input(Map.of()).build();
        var second = ToolUseBlock.builder().id("second").name("pending").input(Map.of()).build();
        var response = ChatResponse.builder().content(List.of(first, second)).build();
        try (var agent =
                ReActAgent.builder()
                        .name("test")
                        .toolkit(toolkit)
                        .model(new MockModel(messages -> List.of(response)))
                        .middleware(failAfterFirstTool(failure))
                        .build()) {
            if (stream) {
                verifyFailure(agent.streamEvents("hello", context), failure, ErrorType.RATE_LIMIT);
            } else {
                StepVerifier.create(agent.call("hello", context))
                        .expectErrorMatches(e -> e == failure)
                        .verify(TIMEOUT);
            }
            assertEquals(1, calls.get());
            assertEquals(1, tools.calls.get());
            assertTrue(List.of(failure.getSuppressed()).contains(cleanup));
            var history = agent.getAgentState(context).getContext();
            assertEquals(
                    2,
                    history.stream()
                            .flatMap(m -> m.getContentBlocks(ToolUseBlock.class).stream())
                            .count());
            assertTrue(history.stream().noneMatch(m -> m.hasContentBlocks(ToolResultBlock.class)));
        }
    }

    @Test
    void failedNormalizationDoesNotExposeRawOutputOrRunTwice() {
        var tools = new SearchTools();
        var toolkit = new Toolkit();
        toolkit.registerTool(tools);
        var failure = new IllegalStateException("normalizer failed");
        var calls = new AtomicInteger();
        var context = failingNormalizer(failure, calls);
        try (var agent =
                ReActAgent.builder()
                        .name("test")
                        .toolkit(toolkit)
                        .model(MockModel.withToolCall("search", "a", Map.of()))
                        .build()) {
            StepVerifier.create(agent.call("start", context))
                    .expectErrorMatches(e -> e == failure)
                    .verify(TIMEOUT);
            assertEquals(1, calls.get());
            assertEquals(1, tools.calls.get());
            var results =
                    agent.getAgentState(context).getContext().stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();
            assertEquals(1, results.size());
            assertEquals(ToolResultState.SUCCESS, results.get(0).getState());
            assertFalse(results.get(0).getOutput().toString().contains("done"));
        }
    }

    private static void registerLookup(Toolkit toolkit) {
        toolkit.registerSchema(
                ToolSchema.builder()
                        .name("lookup")
                        .description("Lookup")
                        .parameters(Map.of("type", "object", "properties", Map.of()))
                        .build());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failureBeforeBatchCompletionKeepsSuspendedToolOpen(boolean journal) {
        var toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        registerLookup(toolkit);
        var tools = new SearchTools();
        toolkit.registerTool(tools);
        var external = ToolUseBlock.builder().id("a").name("lookup").input(Map.of()).build();
        var local = ToolUseBlock.builder().id("b").name("search").input(Map.of()).build();
        var response = ChatResponse.builder().content(List.of(external, local)).build();
        var failure = new IllegalStateException("acting failed");
        var builder =
                ReActAgent.builder()
                        .name("test")
                        .toolkit(toolkit)
                        .middleware(failAfterFirstTool(failure))
                        .model(new MockModel(messages -> List.of(response)));
        if (journal) builder.threadJournalStore(new InMemoryThreadJournalStore());
        else builder.stateStore(new InMemoryAgentStateStore());
        var context = RuntimeContext.builder().sessionId("mixed").build();
        try (var agent = builder.build()) {
            verifyFailure(agent.streamEvents("start", context), failure, ErrorType.UNKNOWN);
        }
        var resumed = RuntimeContext.builder().sessionId("mixed").build();
        try (var agent = builder.model(new MockModel("done")).build()) {
            var reply =
                    agent.call(List.of(new ToolResultMessage("a", "lookup", "external")), resumed)
                            .block(TIMEOUT);
            assertEquals("done", reply.getTextContent());
            var results =
                    agent.getAgentState(resumed).getContext().stream()
                            .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();
            assertEquals(List.of("b", "a"), results.stream().map(ToolResultBlock::getId).toList());
            assertEquals(ToolResultState.SUCCESS, results.get(0).getState());
            assertEquals(1, tools.calls.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failureDuringPartialExternalResumeLeavesRemainingCallOpen(boolean journal) {
        var toolkit = new Toolkit();
        registerLookup(toolkit);
        var first = ToolUseBlock.builder().id("a").name("lookup").input(Map.of()).build();
        var second = ToolUseBlock.builder().id("b").name("lookup").input(Map.of()).build();
        var response = ChatResponse.builder().content(List.of(first, second)).build();
        var failure = new IllegalStateException("resume failed");
        var attempts = new AtomicInteger();
        var middleware =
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
                        return attempts.incrementAndGet() == 2
                                ? Flux.error(failure)
                                : next.apply(input);
                    }
                };
        var builder =
                ReActAgent.builder()
                        .name("test")
                        .toolkit(toolkit)
                        .middleware(middleware)
                        .model(new MockModel(messages -> List.of(response)));
        if (journal) {
            builder.threadJournalStore(new InMemoryThreadJournalStore());
        } else {
            builder.stateStore(new InMemoryAgentStateStore());
        }
        var context = RuntimeContext.builder().sessionId("external").build();
        try (var agent = builder.build()) {
            assertEquals(
                    GenerateReason.TOOL_SUSPENDED,
                    agent.call("start", context).block(TIMEOUT).getGenerateReason());
            StepVerifier.create(
                            agent.call(
                                    List.of(new ToolResultMessage("a", "lookup", "first")),
                                    context))
                    .expectErrorMatches(e -> e == failure)
                    .verify(TIMEOUT);
        }
        var resumed = RuntimeContext.builder().sessionId("external").build();
        try (var agent = builder.model(new MockModel("done")).build()) {
            var reply =
                    agent.call(List.of(new ToolResultMessage("b", "lookup", "second")), resumed)
                            .block(TIMEOUT);
            assertEquals("done", reply.getTextContent());
            var results =
                    agent.getAgentState(resumed).getContext().stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();
            assertEquals(List.of("a", "b"), results.stream().map(ToolResultBlock::getId).toList());
            assertEquals(
                    "second",
                    assertInstanceOf(TextBlock.class, results.get(1).getOutput().get(0)).getText());
        }
    }

    @Test
    void failureLeavesParkedToolsOpen() {
        var failure = new IllegalStateException("private");
        var tool = ToolUseBlock.builder().id("a").name("search").input(Map.of()).build();
        var response = ChatResponse.builder().content(List.of(tool)).build();
        var middleware =
                failActing(
                        failure,
                        state -> {
                            var messages = state.contextMutable();
                            int last = messages.size() - 1;
                            messages.set(
                                    last,
                                    messages.get(last)
                                            .withContent(
                                                    List.of(
                                                            tool.withState(ToolCallState.ASKING),
                                                            ToolUseBlock.builder()
                                                                    .id("b")
                                                                    .name("external")
                                                                    .input(Map.of())
                                                                    .state(ToolCallState.SUBMITTED)
                                                                    .build())));
                        });
        try (var agent =
                ReActAgent.builder()
                        .name("test")
                        .model(new MockModel(messages -> List.of(response)))
                        .middlewares(List.of(middleware))
                        .build()) {
            verifyFailure(agent, failure, ErrorType.UNKNOWN);
            var history = agent.getAgentState().getContext();
            assertTrue(
                    history.stream().noneMatch(msg -> msg.hasContentBlocks(ToolResultBlock.class)));
            assertEquals(
                    List.of(ToolCallState.ASKING, ToolCallState.SUBMITTED),
                    history.get(history.size() - 1).getContentBlocks(ToolUseBlock.class).stream()
                            .map(ToolUseBlock::getState)
                            .toList());
        }
    }

    private static MiddlewareBase failActing(
            RuntimeException failure, Consumer<AgentState> beforeFailure) {
        return new MiddlewareBase() {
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
                beforeFailure.accept(ctx.getAgentState());
                return Flux.error(failure);
            }
        };
    }

    private void verifyFailure(ReActAgent agent, Throwable failure, ErrorType type) {
        verifyFailure(agent.streamEvents("hello"), failure, type);
    }

    private void verifyFailure(Flux<AgentEvent> stream, Throwable failure, ErrorType type) {
        List<AgentEvent> events = new ArrayList<>();
        StepVerifier.create(stream.doOnNext(events::add))
                .thenConsumeWhile(event -> true)
                .expectErrorMatches(
                        error ->
                                failure == null
                                        ? error instanceof IllegalArgumentException
                                        : error == failure)
                .verify(TIMEOUT);
        assertEquals(1, events.stream().filter(AgentEndEvent.class::isInstance).count());
        assertFalse(events.stream().anyMatch(AgentResultEvent.class::isInstance));
        var start = assertInstanceOf(AgentStartEvent.class, events.get(0));
        var end = assertInstanceOf(AgentEndEvent.class, events.get(events.size() - 1));
        assertEquals(start.getReplyId(), end.getReplyId());
        assertNotNull(end.getExecution());
        assertEquals(start.getExecution(), end.getExecution());
        assertEquals(ReplyFinishedReason.ERROR, end.getFinishedReason());
        assertEquals(type, end.getError().type());
        assertFalse(end.getError().message().contains("private"));
    }
}
