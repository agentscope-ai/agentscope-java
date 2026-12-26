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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ModelCallStartEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tracing.OtelTracingMiddleware;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/**
 * The auxiliary SUMMARY model call never crosses the {@code ON_MODEL_CALL} middleware seam, so it
 * must parent its own span on the surrounding model-call trace read from the Reactor Context;
 * without an active trace it stays untraced (#4269).
 */
class ContextModelCallsSpanTest {

    private InMemorySpanExporter spanExporter;
    private OpenTelemetrySdk openTelemetrySdk;

    @BeforeEach
    void setUp() {
        GlobalOpenTelemetry.resetForTest();
        spanExporter = InMemorySpanExporter.create();
        SdkTracerProvider tracerProvider =
                SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(spanExporter))
                        .build();
        openTelemetrySdk =
                OpenTelemetrySdk.builder()
                        .setTracerProvider(tracerProvider)
                        .buildAndRegisterGlobal();
    }

    @AfterEach
    void tearDown() {
        if (openTelemetrySdk != null) {
            openTelemetrySdk.close();
            openTelemetrySdk = null;
        }
        GlobalOpenTelemetry.resetForTest();
    }

    private static final class StubModel implements Model {
        @Override
        public String getModelName() {
            return "summary-stub";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("summary body").build()))
                            .build());
        }
    }

    @Test
    void auxiliarySummaryCallInsideATracedModelCallGetsAChildSpan() {
        OtelTracingMiddleware middleware = new OtelTracingMiddleware();
        Model auxiliaryModel = new StubModel();
        Model mainModel = new StubModel();
        Agent agent = null;

        ModelCallInput input = new ModelCallInput(List.of(), null, null, mainModel);
        Flux<AgentEvent> result =
                middleware.onModelCall(
                        agent,
                        null,
                        input,
                        in ->
                                // The auxiliary call runs inside the traced pipeline: its span
                                // must parent on the surrounding chat span. It subscribes in
                                // chain (no detached block) so the Reactor Context carries the
                                // surrounding OTEL context.
                                ContextModelCalls.auxiliary(
                                                auxiliaryModel,
                                                List.of(
                                                        Msg.builder()
                                                                .textContent("summarize")
                                                                .build()))
                                        .collectList()
                                        .flatMapMany(
                                                responses -> {
                                                    assertNotNull(responses);
                                                    return Flux.<AgentEvent>just(
                                                            new ModelCallStartEvent("main"),
                                                            new ModelCallEndEvent("main", null));
                                                }));
        result.collectList().block();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(2, spans.size(), "the SUMMARY call must be traced alongside the main call");

        SpanData summary =
                spans.stream()
                        .filter(
                                s ->
                                        s.getAttributes()
                                                        .get(
                                                                AttributeKey.stringKey(
                                                                        "agentscope.call.purpose"))
                                                != null)
                        .findFirst()
                        .orElseThrow();
        assertEquals("chat summary-stub", summary.getName());
        assertEquals(
                "SUMMARY",
                summary.getAttributes().get(AttributeKey.stringKey("agentscope.call.purpose")));
        assertEquals(
                1L,
                summary.getAttributes().get(AttributeKey.longKey("gen_ai.request.messages.count")));

        SpanData main = spans.stream().filter(s -> s != summary).findFirst().orElseThrow();
        assertTrue(
                summary.getParentSpanId().equals(main.getSpanId()),
                "the SUMMARY span must be a child of the surrounding chat span");
    }

    @Test
    void auxiliarySummaryCallWithoutAnActiveTraceStaysUntraced() {
        // No middleware anywhere: no OTEL context in the Reactor Context and no current span.
        List<ChatResponse> responses =
                ContextModelCalls.auxiliary(
                                new StubModel(),
                                List.of(Msg.builder().textContent("summarize").build()))
                        .collectList()
                        .block();
        assertNotNull(responses);
        assertEquals(1, responses.size());
        assertEquals(
                0,
                spanExporter.getFinishedSpanItems().size(),
                "untraced deployments must not gain spans");
    }
}
