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
package io.agentscope.core.tracing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.StreamOptions;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.instrumentation.reactor.v3_1.ContextPropagationOperator;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

class OtelTracingMiddlewareTest {

    private InMemorySpanExporter spanExporter;
    private OpenTelemetrySdk openTelemetrySdk;
    private OtelTracingMiddleware middleware;

    @BeforeEach
    void setUp() {
        GlobalOpenTelemetry.resetForTest();
        spanExporter = InMemorySpanExporter.create();
        openTelemetrySdk = registerGlobalSdk(spanExporter);
        middleware = new OtelTracingMiddleware();
    }

    @AfterEach
    void tearDown() {
        if (openTelemetrySdk != null) {
            openTelemetrySdk.close();
            openTelemetrySdk = null;
        }
        GlobalOpenTelemetry.resetForTest();
    }

    @Test
    void onAgent_createsInvokeAgentSpan() {
        Agent agent = stubAgent("test-agent", "agent-001");
        AgentInput input = new AgentInput(List.of());

        AgentStartEvent rse = new AgentStartEvent("sess-1", "reply-42", "test-agent");
        Flux<AgentEvent> result = middleware.onAgent(agent, null, input, in -> Flux.just(rse));
        result.collectList().block();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());

        SpanData span = spans.get(0);
        assertEquals("invoke_agent test-agent", span.getName());
        assertEquals(StatusCode.OK, span.getStatus().getStatusCode());
        assertEquals(
                "invoke_agent",
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.operation.name")));
        assertEquals(
                "test-agent",
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.agent.name")));
        assertEquals(
                "agent-001",
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.agent.id")));
        assertEquals(
                "reply-42",
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "agentscope.agent.reply_id")));
    }

    @Test
    void onAgent_recordsErrorOnFailure() {
        Agent agent = stubAgent("err-agent", "agent-002");
        AgentInput input = new AgentInput(List.of());

        Flux<AgentEvent> result =
                middleware.onAgent(
                        agent, null, input, in -> Flux.error(new RuntimeException("boom")));
        try {
            result.collectList().block();
        } catch (Exception ignored) {
        }

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());
        assertEquals(StatusCode.ERROR, spans.get(0).getStatus().getStatusCode());
        assertTrue(spans.get(0).getStatus().getDescription().contains("boom"));
    }

    @Test
    void onAgent_keepsTopLevelReplyIdWhenSubagentStarts() {
        Agent agent = stubAgent("parent", "agent-parent");
        AgentStartEvent parentStart = new AgentStartEvent("sess-1", "parent-reply", "parent");
        AgentStartEvent childStart = new AgentStartEvent("sess-1", "child-reply", "child");
        childStart.withSource("parent/child");

        middleware
                .onAgent(
                        agent,
                        null,
                        new AgentInput(List.of()),
                        in -> Flux.just(parentStart, childStart))
                .collectList()
                .block();

        SpanData span = spanExporter.getFinishedSpanItems().get(0);
        assertEquals(
                "parent-reply",
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "agentscope.agent.reply_id")));
    }

    @Test
    void onModelCall_createsChatSpanWithUsage() {
        Agent agent = stubAgent("model-agent", "agent-003");
        ChatUsage usage =
                ChatUsage.builder()
                        .inputTokens(100)
                        .outputTokens(50)
                        .cachedTokens(30)
                        .cacheCreationTokens(10)
                        .reasoningTokens(20)
                        .toolUsePromptTokens(15)
                        .time(1.5)
                        .build();
        ModelCallEndEvent mce = new ModelCallEndEvent("reply-1", usage);

        ModelCallInput input = new ModelCallInput(List.of(), null, null, new StubModel("gpt-4o"));
        Flux<AgentEvent> result = middleware.onModelCall(agent, null, input, in -> Flux.just(mce));
        result.collectList().block();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());

        SpanData span = spans.get(0);
        assertEquals("chat gpt-4o", span.getName());
        assertEquals(StatusCode.OK, span.getStatus().getStatusCode());
        assertEquals(
                "chat",
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.operation.name")));
        assertEquals(
                "gpt-4o",
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.request.model")));
        assertEquals(
                100L,
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.longKey(
                                        "gen_ai.usage.input_tokens")));
        assertEquals(
                50L,
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.longKey(
                                        "gen_ai.usage.output_tokens")));
        assertEquals(
                30L,
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.longKey(
                                        "gen_ai.usage.cache_read.input_tokens")));
        assertEquals(
                10L,
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.longKey(
                                        "gen_ai.usage.cache_creation.input_tokens")));
        assertEquals(
                20L,
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.longKey(
                                        "gen_ai.usage.reasoning.output_tokens")));
        assertEquals(
                15L,
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.longKey(
                                        "agentscope.usage.tool_use_prompt_tokens")));
    }

    @Test
    void onModelCall_ignoresNullUsage() {
        Agent agent = stubAgent("model-agent-no-usage", "agent-no-usage");
        ModelCallEndEvent mce = new ModelCallEndEvent("reply-no-usage", null);

        ModelCallInput input = new ModelCallInput(List.of(), null, null, new StubModel("gpt-4o"));
        middleware.onModelCall(agent, null, input, in -> Flux.just(mce)).collectList().block();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());
        assertEquals(
                null,
                spans.get(0)
                        .getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.longKey(
                                        "gen_ai.usage.input_tokens")));
    }

    @Test
    void onActing_createsExecuteToolSpan() {
        Agent agent = stubAgent("tool-agent", "agent-004");
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-1")
                        .name("search")
                        .input(Map.of("q", "hello"))
                        .build();

        ToolResultEndEvent tre =
                new ToolResultEndEvent("reply-1", "call-1", "testTool", ToolResultState.SUCCESS);
        ActingInput input = new ActingInput(List.of(toolCall));
        Flux<AgentEvent> result = middleware.onActing(agent, null, input, in -> Flux.just(tre));
        result.collectList().block();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());

        SpanData span = spans.get(0);
        assertEquals("execute_tool search", span.getName());
        assertEquals(StatusCode.OK, span.getStatus().getStatusCode());
        assertEquals(
                "execute_tool",
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.operation.name")));
        assertEquals(
                "search",
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.tool.name")));
        assertEquals(
                "call-1",
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.tool.call.id")));
    }

    @Test
    void nestedSpans_linkedAsParentAndChild() {
        Agent agent = stubAgent("nest-agent", "agent-100");
        AgentInput agentIn = new AgentInput(List.of());
        ModelCallInput modelIn = new ModelCallInput(List.of(), null, null, new StubModel("gpt-4o"));
        ToolUseBlock toolCall =
                ToolUseBlock.builder().id("call-x").name("search").input(Map.of()).build();
        ActingInput actingIn = new ActingInput(List.of(toolCall));

        Flux<AgentEvent> result =
                middleware.onAgent(
                        agent,
                        null,
                        agentIn,
                        in ->
                                middleware
                                        .onModelCall(
                                                agent,
                                                null,
                                                modelIn,
                                                m ->
                                                        Flux.just(
                                                                new ModelCallEndEvent(
                                                                        "reply-1",
                                                                        new ChatUsage(1, 1, 0.1))))
                                        .thenMany(
                                                middleware.onActing(
                                                        agent,
                                                        null,
                                                        actingIn,
                                                        a ->
                                                                Flux.just(
                                                                        new ToolResultEndEvent(
                                                                                "reply-1",
                                                                                "call-x",
                                                                                "search",
                                                                                ToolResultState
                                                                                        .SUCCESS)))));
        result.collectList().block();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(3, spans.size());

        SpanData invoke =
                spans.stream()
                        .filter(s -> s.getName().startsWith("invoke_agent"))
                        .findFirst()
                        .orElseThrow();
        SpanData chat =
                spans.stream()
                        .filter(s -> s.getName().startsWith("chat"))
                        .findFirst()
                        .orElseThrow();
        SpanData exec =
                spans.stream()
                        .filter(s -> s.getName().startsWith("execute_tool"))
                        .findFirst()
                        .orElseThrow();

        // Same trace
        assertEquals(invoke.getTraceId(), chat.getTraceId());
        assertEquals(invoke.getTraceId(), exec.getTraceId());
        // Children point at invoke_agent as parent
        assertEquals(invoke.getSpanId(), chat.getParentSpanId());
        assertEquals(invoke.getSpanId(), exec.getParentSpanId());
    }

    @Test
    void nestedSpans_preservedAcrossThreadHop() {
        Agent agent = stubAgent("async-agent", "agent-101");
        AgentInput agentIn = new AgentInput(List.of());
        ModelCallInput modelIn = new ModelCallInput(List.of(), null, null, new StubModel("gpt-4o"));

        // publishOn() between the two middlewares forces a thread hop — the
        // OTel ThreadLocal-only approach would lose the parent here.
        Flux<AgentEvent> result =
                middleware.onAgent(
                        agent,
                        null,
                        agentIn,
                        in ->
                                Flux.just(new AgentStartEvent("s", "r", "async-agent"))
                                        .publishOn(Schedulers.parallel())
                                        .thenMany(
                                                middleware.onModelCall(
                                                        agent,
                                                        null,
                                                        modelIn,
                                                        m ->
                                                                Flux.just(
                                                                                (AgentEvent)
                                                                                        new ModelCallEndEvent(
                                                                                                "r",
                                                                                                new ChatUsage(
                                                                                                        1,
                                                                                                        1,
                                                                                                        0.1)))
                                                                        .publishOn(
                                                                                Schedulers
                                                                                        .parallel()))));
        result.collectList().block(Duration.ofSeconds(5));

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(2, spans.size());

        SpanData invoke =
                spans.stream()
                        .filter(s -> s.getName().startsWith("invoke_agent"))
                        .findFirst()
                        .orElseThrow();
        SpanData chat =
                spans.stream()
                        .filter(s -> s.getName().startsWith("chat"))
                        .findFirst()
                        .orElseThrow();

        assertEquals(invoke.getTraceId(), chat.getTraceId());
        assertEquals(
                invoke.getSpanId(),
                chat.getParentSpanId(),
                "chat span must remain a child of invoke_agent across publishOn");
    }

    @Test
    void onAgent_endsSpanOnCancel() throws InterruptedException {
        Agent agent = stubAgent("cancel-agent", "agent-102");
        AgentInput input = new AgentInput(List.of());

        CountDownLatch subscribed = new CountDownLatch(1);
        Flux<AgentEvent> upstream =
                Flux.<AgentEvent>never().doOnSubscribe(s -> subscribed.countDown());

        AtomicReference<reactor.core.Disposable> disposableRef = new AtomicReference<>();
        disposableRef.set(middleware.onAgent(agent, null, input, in -> upstream).subscribe());

        assertTrue(subscribed.await(2, TimeUnit.SECONDS), "subscription should occur");
        disposableRef.get().dispose();

        // Span ends synchronously inside doOnCancel, but allow a brief moment.
        Thread.sleep(50);

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size(), "cancelled stream must still end the span");
        assertEquals(StatusCode.ERROR, spans.get(0).getStatus().getStatusCode());
        assertEquals("cancelled", spans.get(0).getStatus().getDescription());
    }

    @Test
    void onActing_aggregatesAllToolCallIds() {
        Agent agent = stubAgent("multi-tool-agent", "agent-103");
        ToolUseBlock t1 =
                ToolUseBlock.builder().id("call-a").name("search").input(Map.of()).build();
        ToolUseBlock t2 = ToolUseBlock.builder().id("call-b").name("calc").input(Map.of()).build();
        ActingInput input = new ActingInput(List.of(t1, t2));

        ToolResultEndEvent r1 =
                new ToolResultEndEvent("reply-1", "call-a", "search", ToolResultState.SUCCESS);
        ToolResultEndEvent r2 =
                new ToolResultEndEvent("reply-1", "call-b", "calc", ToolResultState.SUCCESS);

        middleware.onActing(agent, null, input, in -> Flux.just(r1, r2)).collectList().block();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());

        String callIds =
                spans.get(0)
                        .getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.tool.call.id"));
        assertNotNull(callIds);
        assertTrue(callIds.contains("call-a"));
        assertTrue(callIds.contains("call-b"));
    }

    @Test
    void onActing_multiTool_spanNameTruncatedButAttributeContainsAll() {
        Agent agent = stubAgent("multi-tool-agent2", "agent-104");
        ToolUseBlock t1 = ToolUseBlock.builder().id("c1").name("search").input(Map.of()).build();
        ToolUseBlock t2 = ToolUseBlock.builder().id("c2").name("calc").input(Map.of()).build();
        ToolUseBlock t3 = ToolUseBlock.builder().id("c3").name("fetchUrl").input(Map.of()).build();
        ActingInput input = new ActingInput(List.of(t1, t2, t3));

        ToolResultEndEvent r1 =
                new ToolResultEndEvent("reply-1", "c1", "search", ToolResultState.SUCCESS);
        ToolResultEndEvent r2 =
                new ToolResultEndEvent("reply-1", "c2", "calc", ToolResultState.SUCCESS);
        ToolResultEndEvent r3 =
                new ToolResultEndEvent("reply-1", "c3", "fetchUrl", ToolResultState.SUCCESS);

        middleware.onActing(agent, null, input, in -> Flux.just(r1, r2, r3)).collectList().block();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());

        SpanData span = spans.get(0);
        // span name uses first tool + count suffix to cap cardinality
        assertEquals("execute_tool search (+2 more)", span.getName());
        // gen_ai.tool.name attribute still has all names
        String toolNames =
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.tool.name"));
        assertNotNull(toolNames);
        assertTrue(toolNames.contains("search"));
        assertTrue(toolNames.contains("calc"));
        assertTrue(toolNames.contains("fetchUrl"));
    }

    @Test
    void onActing_singleTool_spanNameIsToolName() {
        Agent agent = stubAgent("single-tool-agent", "agent-105");
        ToolUseBlock t1 = ToolUseBlock.builder().id("c1").name("myTool").input(Map.of()).build();
        ActingInput input = new ActingInput(List.of(t1));

        ToolResultEndEvent r1 =
                new ToolResultEndEvent("reply-1", "c1", "myTool", ToolResultState.SUCCESS);

        middleware.onActing(agent, null, input, in -> Flux.just(r1)).collectList().block();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());
        assertEquals("execute_tool myTool", spans.get(0).getName());
    }

    @Test
    void injectedSdk_recordsHooksOnSdkBAndLeavesGlobalSdkAUntouched() {
        InMemorySpanExporter exporterB = InMemorySpanExporter.create();
        OpenTelemetrySdk sdkB = buildSdk(exporterB, false);
        try {
            OtelTracingMiddleware injected = new OtelTracingMiddleware(sdkB);
            Agent agent = stubAgent("injected-agent", "agent-b");
            AgentStartEvent start = new AgentStartEvent("sess-b", "reply-b", "injected-agent");
            ModelCallEndEvent modelEnd = new ModelCallEndEvent("reply-b", new ChatUsage(1, 1, 0.1));
            ToolUseBlock toolCall =
                    ToolUseBlock.builder().id("call-b").name("search").input(Map.of()).build();
            ToolResultEndEvent toolEnd =
                    new ToolResultEndEvent("reply-b", "call-b", "search", ToolResultState.SUCCESS);

            injected.onAgent(agent, null, new AgentInput(List.of()), in -> Flux.just(start))
                    .collectList()
                    .block();
            injected.onModelCall(
                            agent,
                            null,
                            new ModelCallInput(List.of(), null, null, new StubModel("gpt-4o")),
                            in -> Flux.just(modelEnd))
                    .collectList()
                    .block();
            injected.onActing(
                            agent,
                            null,
                            new ActingInput(List.of(toolCall)),
                            in -> Flux.just(toolEnd))
                    .collectList()
                    .block();

            List<SpanData> spansB = exporterB.getFinishedSpanItems();
            assertEquals(3, spansB.size());
            assertNotNull(spanNamed(spansB, "invoke_agent"));
            assertNotNull(spanNamed(spansB, "chat"));
            assertNotNull(spanNamed(spansB, "execute_tool"));
            for (SpanData span : spansB) {
                assertEquals("io.agentscope", span.getInstrumentationScopeInfo().getName());
                assertTrue(span.hasEnded());
            }
            assertEquals(0, spanExporter.getFinishedSpanItems().size());
            assertGlobalStillExports(openTelemetrySdk, spanExporter, exporterB);
        } finally {
            sdkB.close();
        }
    }

    @Test
    void injectedSdk_preservesNestedParentsAcrossSchedulerHopsAndUpstreamContext() {
        InMemorySpanExporter exporterB = InMemorySpanExporter.create();
        OpenTelemetrySdk sdkB = buildSdk(exporterB, false);
        Span upstream = sdkB.getTracer("io.agentscope").spanBuilder("upstream").startSpan();
        Context upstreamContext = Context.root().with(upstream);
        try {
            OtelTracingMiddleware injected = new OtelTracingMiddleware(sdkB);
            Agent agent = stubAgent("hop-agent", "agent-hop");
            ModelCallInput modelIn =
                    new ModelCallInput(List.of(), null, null, new StubModel("gpt-4o"));
            ToolUseBlock toolCall =
                    ToolUseBlock.builder().id("call-hop").name("search").input(Map.of()).build();
            ActingInput actingIn = new ActingInput(List.of(toolCall));

            injected.onAgent(
                            agent,
                            null,
                            new AgentInput(List.of()),
                            in ->
                                    injected.onModelCall(
                                                    agent,
                                                    null,
                                                    modelIn,
                                                    m ->
                                                            Flux.just(
                                                                    new ModelCallEndEvent(
                                                                            "reply-hop",
                                                                            new ChatUsage(
                                                                                    1, 1, 0.1))))
                                            .subscribeOn(Schedulers.boundedElastic())
                                            .publishOn(Schedulers.parallel())
                                            .thenMany(
                                                    injected.onActing(
                                                                    agent,
                                                                    null,
                                                                    actingIn,
                                                                    a ->
                                                                            Flux.just(
                                                                                    new ToolResultEndEvent(
                                                                                            "reply-hop",
                                                                                            "call-hop",
                                                                                            "search",
                                                                                            ToolResultState
                                                                                                    .SUCCESS)))
                                                            .subscribeOn(
                                                                    Schedulers.boundedElastic())
                                                            .publishOn(Schedulers.parallel())))
                    .contextWrite(
                            reactorCtx ->
                                    ContextPropagationOperator.storeOpenTelemetryContext(
                                            reactorCtx, upstreamContext))
                    .collectList()
                    .block(Duration.ofSeconds(5));

            List<SpanData> spans = exporterB.getFinishedSpanItems();
            assertEquals(3, spans.size());
            SpanData invoke = spanNamed(spans, "invoke_agent");
            SpanData chat = spanNamed(spans, "chat");
            SpanData exec = spanNamed(spans, "execute_tool");

            assertEquals(upstream.getSpanContext().getTraceId(), invoke.getTraceId());
            assertEquals(upstream.getSpanContext().getSpanId(), invoke.getParentSpanId());
            assertEquals(invoke.getTraceId(), chat.getTraceId());
            assertEquals(invoke.getTraceId(), exec.getTraceId());
            assertEquals(invoke.getSpanId(), chat.getParentSpanId());
            assertEquals(invoke.getSpanId(), exec.getParentSpanId());
            assertEquals(0, spanExporter.getFinishedSpanItems().size());
            assertGlobalStillExports(openTelemetrySdk, spanExporter, exporterB);
        } finally {
            upstream.end();
            sdkB.close();
        }
    }

    @Test
    void defaultConstructor_resolvesGlobalSdkRegisteredAfterConstruction() {
        openTelemetrySdk.close();
        openTelemetrySdk = null;
        GlobalOpenTelemetry.resetForTest();

        OtelTracingMiddleware early = new OtelTracingMiddleware();
        InMemorySpanExporter lateExporter = InMemorySpanExporter.create();
        OpenTelemetrySdk lateSdk = registerGlobalSdk(lateExporter);
        try {
            early.onAgent(
                            stubAgent("late-agent", "agent-late"),
                            null,
                            new AgentInput(List.of()),
                            in ->
                                    Flux.just(
                                            new AgentStartEvent(
                                                    "sess", "reply-late", "late-agent")))
                    .collectList()
                    .block();

            List<SpanData> spans = lateExporter.getFinishedSpanItems();
            assertEquals(1, spans.size());
            assertEquals("invoke_agent late-agent", spans.get(0).getName());
            assertEquals("io.agentscope", spans.get(0).getInstrumentationScopeInfo().getName());
            assertEquals(StatusCode.OK, spans.get(0).getStatus().getStatusCode());
            assertGlobalStillExports(lateSdk, lateExporter, null);
        } finally {
            lateSdk.close();
        }
    }

    @Test
    void injectedSdk_rejectsNullAndNoopRunsDownstreamWithoutSpans() {
        NullPointerException rejected =
                assertThrows(NullPointerException.class, () -> new OtelTracingMiddleware(null));
        assertEquals("openTelemetry must not be null", rejected.getMessage());

        OtelTracingMiddleware noopMiddleware = new OtelTracingMiddleware(OpenTelemetry.noop());
        Agent agent = stubAgent("noop-agent", "agent-noop");
        AgentStartEvent start = new AgentStartEvent("sess-n", "reply-n", "noop-agent");
        ModelCallEndEvent modelEnd = new ModelCallEndEvent("reply-n", new ChatUsage(2, 3, 0.2));
        ToolUseBlock toolCall =
                ToolUseBlock.builder().id("call-n").name("search").input(Map.of()).build();
        ToolResultEndEvent toolEnd =
                new ToolResultEndEvent("reply-n", "call-n", "search", ToolResultState.SUCCESS);

        List<AgentEvent> agentEvents =
                noopMiddleware
                        .onAgent(agent, null, new AgentInput(List.of()), in -> Flux.just(start))
                        .collectList()
                        .block();
        List<AgentEvent> modelEvents =
                noopMiddleware
                        .onModelCall(
                                agent,
                                null,
                                new ModelCallInput(List.of(), null, null, new StubModel("gpt-4o")),
                                in -> Flux.just(modelEnd))
                        .collectList()
                        .block();
        List<AgentEvent> toolEvents =
                noopMiddleware
                        .onActing(
                                agent,
                                null,
                                new ActingInput(List.of(toolCall)),
                                in -> Flux.just(toolEnd))
                        .collectList()
                        .block();

        assertEquals(List.of(start), agentEvents);
        assertEquals(List.of(modelEnd), modelEvents);
        assertEquals(List.of(toolEnd), toolEvents);
        assertEquals(0, spanExporter.getFinishedSpanItems().size());
        assertGlobalStillExports(openTelemetrySdk, spanExporter, null);
    }

    @Test
    void onModelCall_setsProviderNameFromModel() {
        Agent agent = stubAgent("provider-agent", "agent-provider");
        ModelCallInput input =
                new ModelCallInput(List.of(), null, null, new StubModel("qwen-plus", "dashscope"));
        middleware
                .onModelCall(
                        agent,
                        null,
                        input,
                        in -> Flux.just(new ModelCallEndEvent("reply-p", new ChatUsage(1, 1, 0.1))))
                .collectList()
                .block();

        SpanData span = spanExporter.getFinishedSpanItems().get(0);
        assertEquals(
                "dashscope",
                span.getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.provider.name")));
    }

    @Test
    void onModelCall_omitsProviderNameWhenUnknown() {
        Agent agent = stubAgent("unknown-provider-agent", "agent-unknown-provider");
        ModelCallInput input = new ModelCallInput(List.of(), null, null, new StubModel("gpt-4o"));
        middleware
                .onModelCall(
                        agent,
                        null,
                        input,
                        in -> Flux.just(new ModelCallEndEvent("reply-u", new ChatUsage(1, 1, 0.1))))
                .collectList()
                .block();

        assertNull(
                spanExporter
                        .getFinishedSpanItems()
                        .get(0)
                        .getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.provider.name")));
    }

    @Test
    void onModelCall_usesChatModelBaseTracingProviderAndOverride() {
        Agent agent = stubAgent("chat-model-agent", "agent-chat-model");
        ChatModelBase dashscope = new NamedChatModel("qwen-plus", "dashscope", null);
        middleware
                .onModelCall(
                        agent,
                        null,
                        new ModelCallInput(List.of(), null, null, dashscope),
                        in -> Flux.just(new ModelCallEndEvent("reply-d", new ChatUsage(1, 1, 0.1))))
                .collectList()
                .block();
        assertEquals(
                "dashscope",
                spanExporter
                        .getFinishedSpanItems()
                        .get(0)
                        .getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.provider.name")));

        spanExporter.reset();
        ChatModelBase gateway = new NamedChatModel("qwen-plus", "dashscope", "custom-gateway");
        middleware
                .onModelCall(
                        agent,
                        null,
                        new ModelCallInput(List.of(), null, null, gateway),
                        in -> Flux.just(new ModelCallEndEvent("reply-g", new ChatUsage(1, 1, 0.1))))
                .collectList()
                .block();
        assertEquals(
                "custom-gateway",
                spanExporter
                        .getFinishedSpanItems()
                        .get(0)
                        .getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.provider.name")));
    }

    @Test
    void middlewareProviderOverrideWinsOverModel() {
        OtelTracingMiddleware overridden =
                OtelTracingMiddleware.builder().providerName("gateway-a").build();
        Agent agent = stubAgent("override-agent", "agent-override");
        overridden
                .onModelCall(
                        agent,
                        null,
                        new ModelCallInput(
                                List.of(), null, null, new StubModel("qwen-plus", "dashscope")),
                        in -> Flux.just(new ModelCallEndEvent("reply-o", new ChatUsage(1, 1, 0.1))))
                .collectList()
                .block();
        overridden
                .onActing(agent, null, new ActingInput(List.of()), in -> Flux.empty())
                .collectList()
                .block();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(2, spans.size());
        for (SpanData span : spans) {
            assertEquals(
                    "gateway-a",
                    span.getAttributes()
                            .get(
                                    io.opentelemetry.api.common.AttributeKey.stringKey(
                                            "gen_ai.provider.name")));
        }
    }

    @Test
    void onModelCall_doesNotEmitMessageEventsByDefault() {
        Agent agent = stubAgent("no-content-agent", "agent-no-content");
        List<Msg> messages = List.of(new SystemMessage("be helpful"), new UserMessage("hello"));
        middleware
                .onModelCall(
                        agent,
                        null,
                        new ModelCallInput(messages, null, null, new StubModel("gpt-4o")),
                        in ->
                                Flux.just(
                                        new TextBlockDeltaEvent("reply-c", "b1", "world"),
                                        new ModelCallEndEvent("reply-c", new ChatUsage(1, 1, 0.1))))
                .collectList()
                .block();

        SpanData span = spanExporter.getFinishedSpanItems().get(0);
        assertTrue(span.getEvents().isEmpty());
    }

    @Test
    void onModelCall_emitsMessageEventsWhenEnabled() {
        OtelTracingMiddleware capturing =
                OtelTracingMiddleware.builder().captureMessageContent(true).build();
        Agent agent = stubAgent("content-agent", "agent-content");
        List<Msg> messages = new ArrayList<>();
        messages.add(new SystemMessage("be helpful"));
        messages.add(
                new UserMessage(
                        TextBlock.builder().text("look").build(),
                        new ImageBlock(new URLSource("https://example.com/cat.png"))));
        messages.add(new ToolResultMessage("call-1", "search", "found"));
        messages.add(null);
        capturing
                .onModelCall(
                        agent,
                        null,
                        new ModelCallInput(messages, null, null, new StubModel("gpt-4o")),
                        in ->
                                Flux.just(
                                        new TextBlockDeltaEvent("reply-c", "b1", "hi "),
                                        new TextBlockDeltaEvent("reply-c", "b1", "there"),
                                        new ToolCallStartEvent("reply-c", "call-2", "search"),
                                        new ToolCallDeltaEvent(
                                                "reply-c", "call-2", "search", "{\"q\":"),
                                        new ToolCallDeltaEvent(
                                                "reply-c", "call-2", "search", "\"x\"}"),
                                        new ToolCallEndEvent("reply-c", "call-2", "search"),
                                        new ModelCallEndEvent("reply-c", new ChatUsage(1, 1, 0.1))))
                .collectList()
                .block();

        SpanData span = spanExporter.getFinishedSpanItems().get(0);
        List<EventData> events = span.getEvents();
        assertEquals(4, events.size());
        assertEquals("gen_ai.system.message", events.get(0).getName());
        assertEquals(
                "be helpful",
                events.get(0)
                        .getAttributes()
                        .get(io.opentelemetry.api.common.AttributeKey.stringKey("content")));
        assertEquals("gen_ai.user.message", events.get(1).getName());
        assertEquals(
                "look\n[image]",
                events.get(1)
                        .getAttributes()
                        .get(io.opentelemetry.api.common.AttributeKey.stringKey("content")));
        assertEquals("gen_ai.user.message", events.get(2).getName());
        assertEquals(
                "tool",
                events.get(2)
                        .getAttributes()
                        .get(
                                io.opentelemetry.api.common.AttributeKey.stringKey(
                                        "gen_ai.message.role")));
        assertEquals("gen_ai.assistant.message", events.get(3).getName());
        assertEquals(
                "hi there",
                events.get(3)
                        .getAttributes()
                        .get(io.opentelemetry.api.common.AttributeKey.stringKey("content")));
        String toolCalls =
                events.get(3)
                        .getAttributes()
                        .get(io.opentelemetry.api.common.AttributeKey.stringKey("tool_calls"));
        assertNotNull(toolCalls);
        assertTrue(toolCalls.contains("search"));
        assertTrue(toolCalls.contains("call-2"));
    }

    @Test
    void injectedTracer_recordsHooksAndRejectsNull() {
        NullPointerException rejected =
                assertThrows(
                        NullPointerException.class,
                        () -> OtelTracingMiddleware.builder().tracer(null));
        assertEquals("tracer must not be null", rejected.getMessage());

        InMemorySpanExporter exporterB = InMemorySpanExporter.create();
        OpenTelemetrySdk sdkB = buildSdk(exporterB, false);
        try {
            Tracer tracer = sdkB.getTracer("custom-scope");
            OtelTracingMiddleware injected = OtelTracingMiddleware.builder().tracer(tracer).build();
            injected.onAgent(
                            stubAgent("tracer-agent", "agent-tracer"),
                            null,
                            new AgentInput(List.of()),
                            in ->
                                    Flux.just(
                                            new AgentStartEvent(
                                                    "sess-t", "reply-t", "tracer-agent")))
                    .collectList()
                    .block();

            List<SpanData> spans = exporterB.getFinishedSpanItems();
            assertEquals(1, spans.size());
            assertEquals("invoke_agent tracer-agent", spans.get(0).getName());
            assertEquals("custom-scope", spans.get(0).getInstrumentationScopeInfo().getName());
            assertEquals(0, spanExporter.getFinishedSpanItems().size());
        } finally {
            sdkB.close();
        }
    }

    @Test
    void builder_usesInjectedOpenTelemetryAndDefaultFallsBackToGlobal() {
        InMemorySpanExporter exporterB = InMemorySpanExporter.create();
        OpenTelemetrySdk sdkB = buildSdk(exporterB, false);
        try {
            OtelTracingMiddleware injected =
                    OtelTracingMiddleware.builder().openTelemetry(sdkB).build();
            injected.onAgent(
                            stubAgent("builder-agent", "agent-builder"),
                            null,
                            new AgentInput(List.of()),
                            in ->
                                    Flux.just(
                                            new AgentStartEvent(
                                                    "sess-b", "reply-b", "builder-agent")))
                    .collectList()
                    .block();
            assertEquals(1, exporterB.getFinishedSpanItems().size());
            assertEquals(0, spanExporter.getFinishedSpanItems().size());

            middleware
                    .onAgent(
                            stubAgent("global-agent", "agent-global"),
                            null,
                            new AgentInput(List.of()),
                            in ->
                                    Flux.just(
                                            new AgentStartEvent(
                                                    "sess-g", "reply-g", "global-agent")))
                    .collectList()
                    .block();
            assertEquals(1, spanExporter.getFinishedSpanItems().size());
            assertEquals(
                    "invoke_agent global-agent",
                    spanExporter.getFinishedSpanItems().get(0).getName());
        } finally {
            sdkB.close();
        }
    }

    @Test
    void injectedSdk_resolvesTracerOnceAndReusesItOnEachHook() {
        AtomicInteger lookups = new AtomicInteger();
        OpenTelemetry counting =
                new OpenTelemetry() {
                    @Override
                    public TracerProvider getTracerProvider() {
                        lookups.incrementAndGet();
                        return OpenTelemetry.noop().getTracerProvider();
                    }

                    @Override
                    public ContextPropagators getPropagators() {
                        return OpenTelemetry.noop().getPropagators();
                    }
                };
        OtelTracingMiddleware cached = new OtelTracingMiddleware(counting);
        assertEquals(1, lookups.get(), "app-owned tracer is resolved once at construction");

        Agent agent = stubAgent("cache-agent", "agent-cache");
        AgentStartEvent start = new AgentStartEvent("sess-c", "reply-c", "cache-agent");
        assertEquals(
                List.of(start),
                cached.onAgent(agent, null, new AgentInput(List.of()), in -> Flux.just(start))
                        .collectList()
                        .block());
        ModelCallEndEvent modelEnd = new ModelCallEndEvent("reply-c", new ChatUsage(1, 1, 0.1));
        assertEquals(
                List.of(modelEnd),
                cached.onModelCall(
                                agent,
                                null,
                                new ModelCallInput(List.of(), null, null, new StubModel("gpt-4o")),
                                in -> Flux.just(modelEnd))
                        .collectList()
                        .block());
        assertEquals(
                List.of(),
                cached.onActing(agent, null, new ActingInput(List.of()), in -> Flux.empty())
                        .collectList()
                        .block());
        assertEquals(1, lookups.get(), "hooks reuse the tracer cached for this OpenTelemetry");
        assertEquals(0, spanExporter.getFinishedSpanItems().size());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static OpenTelemetrySdk registerGlobalSdk(InMemorySpanExporter exporter) {
        return buildSdk(exporter, true);
    }

    private static OpenTelemetrySdk buildSdk(
            InMemorySpanExporter exporter, boolean registerGlobal) {
        SdkTracerProvider tracerProvider =
                SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                        .build();
        var builder = OpenTelemetrySdk.builder().setTracerProvider(tracerProvider);
        return registerGlobal ? builder.buildAndRegisterGlobal() : builder.build();
    }

    private static SpanData spanNamed(List<SpanData> spans, String prefix) {
        return spans.stream()
                .filter(span -> span.getName().startsWith(prefix))
                .findFirst()
                .orElseThrow();
    }

    /**
     * GlobalOpenTelemetry.get() wraps the registered SDK, so identity is the tracer provider plus a
     * span that only the global exporter receives.
     */
    private static void assertGlobalStillExports(
            OpenTelemetrySdk sdk,
            InMemorySpanExporter globalExporter,
            InMemorySpanExporter otherExporter) {
        assertSame(sdk.getTracerProvider(), GlobalOpenTelemetry.get().getTracerProvider());
        int globalBefore = globalExporter.getFinishedSpanItems().size();
        int otherBefore = otherExporter == null ? 0 : otherExporter.getFinishedSpanItems().size();
        GlobalOpenTelemetry.getTracer("io.agentscope")
                .spanBuilder("global-probe")
                .startSpan()
                .end();
        List<SpanData> globalSpans = globalExporter.getFinishedSpanItems();
        assertEquals(globalBefore + 1, globalSpans.size());
        SpanData probe = globalSpans.get(globalSpans.size() - 1);
        assertEquals("global-probe", probe.getName());
        assertEquals("io.agentscope", probe.getInstrumentationScopeInfo().getName());
        if (otherExporter != null) {
            assertEquals(otherBefore, otherExporter.getFinishedSpanItems().size());
        }
    }

    private static Agent stubAgent(String name, String agentId) {
        return new StubAgent(name, agentId);
    }

    private static class StubAgent implements Agent {
        private final String name;
        private final String agentId;

        StubAgent(String name, String agentId) {
            this.name = name;
            this.agentId = agentId;
        }

        @Override
        public String getAgentId() {
            return agentId;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public void interrupt() {}

        @Override
        public void interrupt(Msg msg) {}

        @Override
        public Mono<Msg> call(List<Msg> msgs) {
            return Mono.empty();
        }

        @Override
        public Mono<Msg> call(List<Msg> msgs, Class<?> structuredModel) {
            return Mono.empty();
        }

        @Override
        public Mono<Msg> call(List<Msg> msgs, JsonNode schema) {
            return Mono.empty();
        }

        @Override
        public Mono<Void> observe(Msg msg) {
            return Mono.empty();
        }

        @Override
        public Mono<Void> observe(List<Msg> msgs) {
            return Mono.empty();
        }

        @Override
        @SuppressWarnings("deprecation")
        public Flux<Event> stream(List<Msg> msgs, StreamOptions options) {
            return Flux.empty();
        }

        @Override
        @SuppressWarnings("deprecation")
        public Flux<Event> stream(List<Msg> msgs, StreamOptions options, Class<?> structuredModel) {
            return Flux.empty();
        }

        @Override
        @SuppressWarnings("deprecation")
        public Flux<Event> stream(List<Msg> msgs, StreamOptions options, JsonNode schema) {
            return Flux.empty();
        }
    }

    private static final class StubModel implements io.agentscope.core.model.Model {
        private final String name;
        private final String providerName;

        StubModel(String name) {
            this(name, null);
        }

        StubModel(String name, String providerName) {
            this.name = name;
            this.providerName = providerName;
        }

        @Override
        public String getModelName() {
            return name;
        }

        @Override
        public String getTracingProviderName() {
            return providerName;
        }

        @Override
        public Flux<io.agentscope.core.model.ChatResponse> stream(
                List<Msg> messages,
                List<io.agentscope.core.model.ToolSchema> tools,
                io.agentscope.core.model.GenerateOptions options) {
            return Flux.empty();
        }
    }

    private static final class NamedChatModel extends ChatModelBase {
        private final String name;
        private final String defaultProvider;

        NamedChatModel(String name, String defaultProvider, String override) {
            this.name = name;
            this.defaultProvider = defaultProvider;
            setTracingProviderName(override);
        }

        @Override
        public String getModelName() {
            return name;
        }

        @Override
        protected String defaultTracingProviderName() {
            return defaultProvider;
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.empty();
        }
    }
}
