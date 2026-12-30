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
package io.agentscope.core.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelUtils;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class PromptCacheDiagnosticsIntegrationTest {

    @Test
    void failedReActModelCallDoesNotAdvanceTheBaseline() throws Exception {
        BlockingQueue<PromptCacheDiagnostic> diagnostics = new LinkedBlockingQueue<>();
        PromptCacheDiagnostics middleware = diagnosticsMiddleware(diagnostics);
        ScriptedModel model =
                new ScriptedModel(
                        call -> Flux.just(success("first", usage(2048, 1500))),
                        call -> Flux.error(new IllegalStateException("provider failed")),
                        call -> Flux.just(success("third", usage(2048, 0))));
        RuntimeContext context = context("failure-session");

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("failure-diagnostics")
                        .model(model)
                        .toolkit(new Toolkit())
                        .middleware(middleware)
                        .build()) {
            agent.call(List.of(user("first")), context).block(Duration.ofSeconds(5));
            PromptCacheDiagnostic first = poll(diagnostics);

            assertThrows(
                    RuntimeException.class,
                    () ->
                            agent.call(List.of(user("second")), context)
                                    .block(Duration.ofSeconds(5)));
            assertNull(diagnostics.poll(300, TimeUnit.MILLISECONDS));

            agent.call(List.of(user("third")), context).block(Duration.ofSeconds(5));
            PromptCacheDiagnostic third = poll(diagnostics);
            assertEquals(first.currentInputTokens(), third.previousInputTokens());
            assertFalse(
                    third.possibleCauses()
                            .contains(PromptCacheDiagnostic.PossibleCause.NO_BASELINE));
        }
    }

    @Test
    void cancelledReActModelCallDoesNotAdvanceTheBaseline() throws Exception {
        BlockingQueue<PromptCacheDiagnostic> diagnostics = new LinkedBlockingQueue<>();
        PromptCacheDiagnostics middleware = diagnosticsMiddleware(diagnostics);
        CountDownLatch modelStarted = new CountDownLatch(1);
        CountDownLatch modelCancelled = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        Model model =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return switch (calls.getAndIncrement()) {
                            case 0 -> Flux.just(success("first", usage(2048, 1500)));
                            case 1 ->
                                    Flux.<ChatResponse>never()
                                            .doOnSubscribe(ignored -> modelStarted.countDown())
                                            .doOnCancel(modelCancelled::countDown);
                            default -> Flux.just(success("third", usage(2048, 0)));
                        };
                    }

                    @Override
                    public String getModelName() {
                        return "cancellable-model";
                    }
                };
        RuntimeContext context = context("cancel-session");

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("cancel-diagnostics")
                        .model(model)
                        .toolkit(new Toolkit())
                        .middleware(middleware)
                        .build()) {
            agent.call(List.of(user("first")), context).block(Duration.ofSeconds(5));
            PromptCacheDiagnostic first = poll(diagnostics);

            Disposable subscription =
                    agent.streamEvents(List.of(user("cancel me")), context).subscribe();
            assertTrue(modelStarted.await(5, TimeUnit.SECONDS));
            subscription.dispose();
            assertTrue(modelCancelled.await(5, TimeUnit.SECONDS));
            assertNull(diagnostics.poll(300, TimeUnit.MILLISECONDS));

            agent.call(List.of(user("third")), context).block(Duration.ofSeconds(5));
            PromptCacheDiagnostic third = poll(diagnostics);
            assertEquals(first.currentInputTokens(), third.previousInputTokens());
        }
    }

    @Test
    void activatedToolGroupAppearsAfterPreparedRequestBoundary() throws Exception {
        BlockingQueue<PromptCacheDiagnostic> diagnostics = new LinkedBlockingQueue<>();
        PromptCacheDiagnostics middleware = diagnosticsMiddleware(diagnostics);
        Toolkit toolkit = new Toolkit();
        toolkit.createToolGroup("core_tools", "Core tools", true);
        toolkit.createToolGroup("reporting_tools", "Reporting tools", false);
        toolkit.registration().tool(new CustomerTools()).group("core_tools").apply();
        toolkit.registration().tool(new ReportingTools()).group("reporting_tools").apply();
        List<Integer> toolCounts = new CopyOnWriteArrayList<>();
        ScriptedModel model =
                new ScriptedModel(
                        call -> {
                            toolCounts.add(call.tools().size());
                            return Flux.just(success("first", usage(2048, 1500)));
                        },
                        call -> {
                            toolCounts.add(call.tools().size());
                            return Flux.just(success("second", usage(2300, 0)));
                        });
        RuntimeContext context = context("tool-group-session");

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("tool-group-diagnostics")
                        .model(model)
                        .toolkit(toolkit)
                        .middleware(middleware)
                        .build()) {
            agent.call(List.of(user("first")), context).block(Duration.ofSeconds(5));
            poll(diagnostics);

            agent.updateAgentState(
                    context,
                    "enable reporting tools",
                    state ->
                            state.getToolContext()
                                    .setActivatedGroups(List.of("core_tools", "reporting_tools")));
            agent.call(List.of(user("second")), context).block(Duration.ofSeconds(5));
            PromptCacheDiagnostic second = poll(diagnostics);

            assertEquals(List.of(1, 2), toolCounts);
            assertTrue(second.firstChangedSection().startsWith("tools["));
            assertTrue(second.observedChanges().contains("1 tool schema added"));
            assertTrue(
                    second.observedChanges().contains("Active tool-group count changed: 1 -> 2"));
            assertTrue(
                    second.possibleCauses()
                            .contains(PromptCacheDiagnostic.PossibleCause.LOCAL_REQUEST_CHANGED));
        }
    }

    @Test
    void correctiveFeedbackRoundParticipatesAsANewSuccessfulCall() throws Exception {
        BlockingQueue<PromptCacheDiagnostic> diagnostics = new LinkedBlockingQueue<>();
        PromptCacheDiagnostics diagnosticsMiddleware = diagnosticsMiddleware(diagnostics);
        AtomicInteger verdicts = new AtomicInteger();
        MiddlewareBase gate =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_FINAL_ANSWER);
                    }

                    @Override
                    public Mono<FinalAnswerDecision> onFinalAnswer(
                            RuntimeContext ctx, FinalAnswerInput input) {
                        return verdicts.getAndIncrement() == 0
                                ? Mono.just(
                                        FinalAnswerDecision.retry(
                                                user("Please add a concrete source.")))
                                : Mono.empty();
                    }
                };
        ScriptedModel model =
                new ScriptedModel(
                        call -> Flux.just(success("draft", usage(2048, 1500))),
                        call -> Flux.just(success("final", usage(2300, 0))));
        RuntimeContext context = context("feedback-session");

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("feedback-diagnostics")
                        .model(model)
                        .toolkit(new Toolkit())
                        .middleware(gate)
                        .middleware(diagnosticsMiddleware)
                        .build()) {
            assertEquals(
                    "final",
                    agent.call(List.of(user("question")), context)
                            .block(Duration.ofSeconds(5))
                            .getTextContent());
            PromptCacheDiagnostic first = poll(diagnostics);
            PromptCacheDiagnostic retry = poll(diagnostics);

            assertEquals(first.currentInputTokens(), retry.previousInputTokens());
            assertTrue(
                    retry.observedChanges().stream()
                            .anyMatch(change -> change.contains("messages appended")),
                    retry.format());
            assertTrue(
                    retry.possibleCauses()
                            .contains(PromptCacheDiagnostic.PossibleCause.INDETERMINATE));
            assertFalse(
                    retry.possibleCauses()
                            .contains(PromptCacheDiagnostic.PossibleCause.LOCAL_REQUEST_CHANGED));
        }
    }

    @Test
    void throwingListenerDoesNotFailCallsAndLaterDiagnosticsStillRun() throws Exception {
        CountDownLatch delivered = new CountDownLatch(2);
        AtomicInteger deliveries = new AtomicInteger();
        PromptCacheDiagnostics middleware =
                PromptCacheDiagnostics.builder()
                        .listener(
                                diagnostic -> {
                                    delivered.countDown();
                                    if (deliveries.getAndIncrement() == 0) {
                                        throw new IllegalStateException("listener failed");
                                    }
                                })
                        .build();
        ScriptedModel model =
                new ScriptedModel(
                        call -> Flux.just(success("first", usage(2048, 1500))),
                        call -> Flux.just(success("second", usage(2048, 0))));
        RuntimeContext context = context("listener-failure-session");

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("listener-failure-diagnostics")
                        .model(model)
                        .toolkit(new Toolkit())
                        .middleware(middleware)
                        .build()) {
            assertEquals(
                    "first",
                    agent.call(List.of(user("first")), context)
                            .block(Duration.ofSeconds(5))
                            .getTextContent());
            assertEquals(
                    "second",
                    agent.call(List.of(user("second")), context)
                            .block(Duration.ofSeconds(5))
                            .getTextContent());
            assertTrue(delivered.await(5, TimeUnit.SECONDS));
            assertEquals(2, deliveries.get());
        }
    }

    @Test
    void fingerprintFailureDoesNotFailTheModelCall() {
        Map<String, Object> recursive = new HashMap<>();
        recursive.put("self", recursive);
        GenerateOptions options =
                GenerateOptions.builder().additionalBodyParam("recursive", recursive).build();
        AtomicInteger listenerCalls = new AtomicInteger();
        PromptCacheDiagnostics middleware =
                PromptCacheDiagnostics.builder()
                        .listener(diagnostic -> listenerCalls.incrementAndGet())
                        .build();
        ScriptedModel model =
                new ScriptedModel(call -> Flux.just(success("ok", usage(2048, 1500))));

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("fingerprint-failure-diagnostics")
                        .model(model)
                        .generateOptions(options)
                        .toolkit(new Toolkit())
                        .middleware(middleware)
                        .build()) {
            assertEquals(
                    "ok",
                    agent.call(List.of(user("hello")), context("fingerprint-failure-session"))
                            .block(Duration.ofSeconds(5))
                            .getTextContent());
            assertEquals(1, model.calls());
            assertEquals(0, listenerCalls.get());
        }
    }

    @Test
    void concurrentSessionsKeepIndependentBaselines() throws Exception {
        BlockingQueue<PromptCacheDiagnostic> diagnostics = new LinkedBlockingQueue<>();
        PromptCacheDiagnostics middleware = diagnosticsMiddleware(diagnostics);
        RuntimeContext contextA = context("session-A");
        RuntimeContext contextB = context("session-B");
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("concurrent-diagnostics")
                        .model(new SessionUsageModel())
                        .toolkit(new Toolkit())
                        .middleware(middleware)
                        .build()) {
            CountDownLatch start = new CountDownLatch(1);
            Callable<Void> runA =
                    () -> {
                        start.await();
                        agent.call(List.of(user("session-A first")), contextA)
                                .block(Duration.ofSeconds(5));
                        agent.call(List.of(user("session-A second")), contextA)
                                .block(Duration.ofSeconds(5));
                        return null;
                    };
            Callable<Void> runB =
                    () -> {
                        start.await();
                        agent.call(List.of(user("session-B first")), contextB)
                                .block(Duration.ofSeconds(5));
                        agent.call(List.of(user("session-B second")), contextB)
                                .block(Duration.ofSeconds(5));
                        return null;
                    };
            Future<Void> taskA = pool.submit(runA);
            Future<Void> taskB = pool.submit(runB);
            start.countDown();
            taskA.get(10, TimeUnit.SECONDS);
            taskB.get(10, TimeUnit.SECONDS);

            List<PromptCacheDiagnostic> reports = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                reports.add(poll(diagnostics));
            }
            Map<String, List<PromptCacheDiagnostic>> bySession = new HashMap<>();
            for (PromptCacheDiagnostic report : reports) {
                bySession
                        .computeIfAbsent(
                                report.sessionCorrelationId(), ignored -> new ArrayList<>())
                        .add(report);
            }

            assertEquals(2, bySession.size());
            for (List<PromptCacheDiagnostic> sessionReports : bySession.values()) {
                assertEquals(2, sessionReports.size());
                PromptCacheDiagnostic baseline =
                        sessionReports.stream()
                                .filter(
                                        report ->
                                                report.possibleCauses()
                                                        .contains(
                                                                PromptCacheDiagnostic.PossibleCause
                                                                        .NO_BASELINE))
                                .findFirst()
                                .orElseThrow();
                PromptCacheDiagnostic comparison =
                        sessionReports.stream()
                                .filter(report -> report != baseline)
                                .findFirst()
                                .orElseThrow();
                assertEquals(baseline.currentInputTokens(), comparison.previousInputTokens());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void transportRetryProducesOneDiagnosticWithoutIntermediateDiff() throws Exception {
        BlockingQueue<PromptCacheDiagnostic> diagnostics = new LinkedBlockingQueue<>();
        PromptCacheDiagnostics middleware = diagnosticsMiddleware(diagnostics);
        RetryingTransportModel model = new RetryingTransportModel();
        GenerateOptions options =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .maxAttempts(2)
                                        .initialBackoff(Duration.ofMillis(10))
                                        .maxBackoff(Duration.ofMillis(20))
                                        .build())
                        .build();
        RuntimeContext context = context("retry-session");

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("retry-diagnostics")
                        .model(model)
                        .generateOptions(options)
                        .toolkit(new Toolkit())
                        .middleware(middleware)
                        .build()) {
            agent.call(List.of(user("first")), context).block(Duration.ofSeconds(5));
            PromptCacheDiagnostic first = poll(diagnostics);
            assertNull(diagnostics.poll(300, TimeUnit.MILLISECONDS));
            assertEquals(2, model.attempts());

            agent.call(List.of(user("second")), context).block(Duration.ofSeconds(5));
            PromptCacheDiagnostic second = poll(diagnostics);
            assertEquals(first.currentInputTokens(), second.previousInputTokens());
            assertEquals(3, model.attempts());
        }
    }

    private static PromptCacheDiagnostics diagnosticsMiddleware(
            BlockingQueue<PromptCacheDiagnostic> diagnostics) {
        return PromptCacheDiagnostics.builder().listener(diagnostics::add).build();
    }

    private static RuntimeContext context(String sessionId) {
        return RuntimeContext.builder()
                .userId("demo-user")
                .sessionId(sessionId)
                .threadId("main")
                .build();
    }

    private static Msg user(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static ChatResponse success(String text, ChatUsage usage) {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(text).build()))
                .usage(usage)
                .build();
    }

    private static ChatUsage usage(int input, int cached) {
        return new ChatUsage(input, 0, cached, 0, 0, 0, 0.1);
    }

    private static PromptCacheDiagnostic poll(BlockingQueue<PromptCacheDiagnostic> diagnostics)
            throws InterruptedException {
        PromptCacheDiagnostic diagnostic = diagnostics.poll(5, TimeUnit.SECONDS);
        assertNotNull(diagnostic, "diagnostic callback did not arrive");
        return diagnostic;
    }

    private record Call(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {}

    @FunctionalInterface
    private interface CallHandler {
        Flux<ChatResponse> handle(Call call);
    }

    private static final class ScriptedModel implements Model {

        private final List<CallHandler> handlers;
        private final AtomicInteger calls = new AtomicInteger();

        private ScriptedModel(CallHandler... handlers) {
            this.handlers = List.of(handlers);
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            int index = calls.getAndIncrement();
            if (index >= handlers.size()) {
                throw new IllegalStateException("unexpected model call " + (index + 1));
            }
            return Flux.defer(
                    () ->
                            handlers.get(index)
                                    .handle(
                                            new Call(
                                                    List.copyOf(messages),
                                                    List.copyOf(tools),
                                                    options)));
        }

        @Override
        public String getModelName() {
            return "scripted-diagnostics-model";
        }

        private int calls() {
            return calls.get();
        }
    }

    private static final class RetryingTransportModel implements Model {

        private final AtomicInteger attempts = new AtomicInteger();

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            Flux<ChatResponse> source =
                    Flux.defer(
                            () -> {
                                int attempt = attempts.incrementAndGet();
                                if (attempt == 1) {
                                    return Flux.error(new IllegalStateException("retry me"));
                                }
                                return Flux.just(
                                        success(
                                                "ok",
                                                attempt == 2 ? usage(2048, 1500) : usage(2048, 0)));
                            });
            return ModelUtils.applyTimeoutAndRetry(
                    source,
                    options,
                    GenerateOptions.builder().build(),
                    "retry-diagnostics-model",
                    "test");
        }

        @Override
        public String getModelName() {
            return "retry-diagnostics-model";
        }

        private int attempts() {
            return attempts.get();
        }
    }

    private static final class SessionUsageModel implements Model {

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            String firstText = messages.stream().map(Msg::getTextContent).findFirst().orElse("");
            ChatUsage usage =
                    firstText.contains("session-A") ? usage(1000, 900) : usage(2000, 1500);
            return Flux.just(success("ok", usage));
        }

        @Override
        public String getModelName() {
            return "session-usage-model";
        }
    }

    public static final class CustomerTools {

        @Tool(name = "lookup_customer", description = "Look up a customer")
        public String lookup(@ToolParam(name = "id", description = "Customer ID") String id) {
            return id;
        }
    }

    public static final class ReportingTools {

        @Tool(name = "export_report", description = "Export a report")
        public String export(
                @ToolParam(name = "format", description = "Report format") String format) {
            return format;
        }
    }
}
