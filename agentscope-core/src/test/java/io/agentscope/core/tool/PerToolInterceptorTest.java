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
package io.agentscope.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolProgressEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.ToolContextState;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.util.JsonUtils;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Mono;

/**
 * Tests for per-tool {@link ToolCallInterceptor} registration (tool-instance and Toolkit
 * registration) and {@link ToolEmitter} progress-chunk interception.
 */
@Tag("unit")
@DisplayName("Per-tool ToolCallInterceptor and ToolEmitter interception")
class PerToolInterceptorTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void toolkitSnapshotsPreserveRegistrationsRatherThanToolObjectIdentity() {
        Toolkit toolkit = new Toolkit();
        var tool = new TextTool("lookup", "ok", List.of());
        toolkit.registerAgentTool(tool);
        toolkit.registerMetaTool();
        String meta = "reset_equipped_tools";
        var calls =
                List.of(
                        new ToolUseBlock("call", tool.getName(), Map.of()),
                        new ToolUseBlock("meta", meta, Map.of()));
        var original = toolkit.bindTools(calls, ToolRequestConfig.NONE);
        var copy = toolkit.copy();
        assertEquals(
                original.registrationId(meta), copy.bindTools(calls, null).registrationId(meta));
        String id = original.registrationId(tool.getName());
        assertEquals(id, copy.bindTools(calls, null).registrationId(tool.getName()));
        toolkit.replaceAgentTool(tool);
        assertNotEquals(id, toolkit.bindTools(calls, null).registrationId(tool.getName()));
        assertEquals(id, copy.bindTools(calls, null).registrationId(tool.getName()));
    }

    /** Concurrency-safe ToolBase subclass recording received inputs and returning a fixed text. */
    static final class TextTool extends ToolBase {
        final AtomicInteger calls = new AtomicInteger();
        final List<Map<String, Object>> inputs = new CopyOnWriteArrayList<>();
        private final String resultText;

        TextTool(String name, String resultText, List<ToolCallInterceptor> interceptors) {
            super(
                    ToolBase.builder()
                            .name(name)
                            .description("Test tool " + name)
                            .inputSchema(Map.of("type", "object", "properties", Map.of()))
                            .interceptors(interceptors));
            this.resultText = resultText;
        }

        TextTool(ToolBase.Builder builder, String resultText) {
            super(builder);
            this.resultText = resultText;
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            calls.incrementAndGet();
            inputs.add(new HashMap<>(param.getInput()));
            return Mono.just(ToolResultBlock.text(resultText));
        }
    }

    /** External ToolBase subclass that should never reach interceptors. */
    static final class ExternalTool extends ToolBase {
        ExternalTool(String name, List<ToolCallInterceptor> interceptors) {
            super(
                    ToolBase.builder()
                            .name(name)
                            .description("External tool " + name)
                            .inputSchema(Map.of("type", "object", "properties", Map.of()))
                            .externalTool(true)
                            .interceptors(interceptors));
        }
    }

    /** Reflective tool emitting three progress chunks and returning a final result. */
    static final class StreamingTools {
        private volatile String emitterCallId;

        @Tool(name = "stream_task", description = "Emits streaming progress chunks")
        public ToolResultBlock run(
                @ToolParam(name = "input", description = "Input data") String input,
                ToolEmitter emitter) {
            emitterCallId = emitter.getToolCallId();
            emitter.emit(ToolResultBlock.text("secret-a"));
            emitter.emit(ToolResultBlock.text("keep-b"));
            emitter.emit(ToolResultBlock.text("drop-c"));
            return ToolResultBlock.text("final:" + input);
        }
    }

    /** Records entry order and delegates unchanged. */
    static final class OrderInterceptor implements ToolCallInterceptor {
        private final String marker;
        private final List<String> trace;
        private final int order;

        OrderInterceptor(String marker, List<String> trace, int order) {
            this.marker = marker;
            this.trace = trace;
            this.order = order;
        }

        @Override
        public int order() {
            return order;
        }

        @Override
        public Mono<ToolResultBlock> intercept(
                ToolInvocation invocation, Function<ToolInvocation, Mono<ToolResultBlock>> next) {
            trace.add(marker);
            return next.apply(invocation);
        }
    }

    /** Wraps the emitter: redacts "secret" and drops chunks starting with "drop". */
    static final class RedactingEmitterInterceptor implements ToolCallInterceptor {
        private final int order;
        final AtomicReference<ToolInvocation> seenInvocation = new AtomicReference<>();

        RedactingEmitterInterceptor(int order) {
            this.order = order;
        }

        @Override
        public int order() {
            return order;
        }

        @Override
        public Mono<ToolResultBlock> intercept(
                ToolInvocation invocation, Function<ToolInvocation, Mono<ToolResultBlock>> next) {
            return next.apply(invocation);
        }

        @Override
        public ToolEmitter wrapEmitter(ToolInvocation invocation, ToolEmitter emitter) {
            seenInvocation.set(invocation);
            return interceptChunks(
                    emitter,
                    chunk -> {
                        String text = textOf(chunk);
                        if (!text.startsWith("drop")) {
                            emitter.emit(ToolResultBlock.text(text.replace("secret", "***")));
                        }
                    });
        }
    }

    /** Wraps the emitter by appending a marker to each chunk's text. */
    static final class MarkerEmitterInterceptor implements ToolCallInterceptor {
        private final String marker;
        private final int order;

        MarkerEmitterInterceptor(String marker, int order) {
            this.marker = marker;
            this.order = order;
        }

        @Override
        public int order() {
            return order;
        }

        @Override
        public Mono<ToolResultBlock> intercept(
                ToolInvocation invocation, Function<ToolInvocation, Mono<ToolResultBlock>> next) {
            return next.apply(invocation);
        }

        @Override
        public ToolEmitter wrapEmitter(ToolInvocation invocation, ToolEmitter emitter) {
            return interceptChunks(
                    emitter, chunk -> emitter.emit(ToolResultBlock.text(textOf(chunk) + marker)));
        }
    }

    private static ToolEmitter interceptChunks(
            ToolEmitter downstream, Consumer<ToolResultBlock> onChunk) {
        return new ToolEmitter() {
            @Override
            public void emit(ToolResultBlock chunk) {
                onChunk.accept(chunk);
            }

            @Override
            public String getToolCallId() {
                return downstream.getToolCallId();
            }
        };
    }

    private static ToolCallInterceptor emitterInterceptor(
            BiFunction<ToolInvocation, ToolEmitter, ToolEmitter> wrap) {
        return new ToolCallInterceptor() {
            @Override
            public Mono<ToolResultBlock> intercept(
                    ToolInvocation invocation,
                    Function<ToolInvocation, Mono<ToolResultBlock>> next) {
                return next.apply(invocation);
            }

            @Override
            public ToolEmitter wrapEmitter(ToolInvocation invocation, ToolEmitter emitter) {
                return wrap.apply(invocation, emitter);
            }
        };
    }

    private static ToolUseBlock call(String id, String name, Map<String, Object> input) {
        return ToolUseBlock.builder()
                .id(id)
                .name(name)
                .input(input)
                .content(JsonUtils.getJsonCodec().toJson(input))
                .build();
    }

    private static String textOf(ToolResultBlock result) {
        return ((TextBlock) result.getOutput().get(0)).getText();
    }

    private static ToolUseBlock streamCall(String id) {
        return call(id, "stream_task", Map.of("input", "x"));
    }

    private static ToolResultBlock callTool(Toolkit toolkit, ToolUseBlock call) {
        return toolkit.callTool(ToolCallParam.builder().toolUseBlock(call).build()).block(TIMEOUT);
    }

    private static ToolResultBlock callTool(Toolkit toolkit, String id, String name) {
        return callTool(toolkit, call(id, name, Map.of()));
    }

    @Test
    void replacementDuringCallKeepsToolPresetsAndInterceptorsTogether() {
        List<String> trace = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        String name = "label";
        TextTool first = new TextTool(name, "first", List.of());
        TextTool second = new TextTool(name, "second", List.of());
        RegisteredToolFunction firstBinding =
                new RegisteredToolFunction(
                        first,
                        null,
                        null,
                        Map.of("label", "a"),
                        List.of(new OrderInterceptor("a", trace, 1)));
        RegisteredToolFunction secondBinding =
                new RegisteredToolFunction(
                        second,
                        null,
                        null,
                        Map.of("label", "b"),
                        List.of(new OrderInterceptor("b", trace, 1)));
        registry.registerTool(name, first, firstBinding);
        // Replace deterministically after the executor selects its tool, before it merges presets.
        ToolGroupManager groups =
                new ToolGroupManager() {
                    @Override
                    public Set<String> getGroupsOfTool(String toolName) {
                        registry.registerTool(toolName, second, secondBinding, true);
                        return super.getGroupsOfTool(toolName);
                    }
                };
        ToolExecutor executor =
                new ToolExecutor(new Toolkit(), registry, groups, ToolkitConfig.defaultConfig());
        ToolCallParam param =
                ToolCallParam.builder().toolUseBlock(call("id", name, Map.of())).build();

        assertEquals("first", textOf(executor.execute(param).block(TIMEOUT)));
        assertEquals("second", textOf(executor.execute(param).block(TIMEOUT)));
        assertEquals(List.of(Map.of("label", "a")), first.inputs);
        assertEquals(List.of(Map.of("label", "b")), second.inputs);
        assertEquals(List.of("a", "b"), trace);
    }

    @Test
    @DisplayName("ToolBase.Builder interceptors run only for the tool that declares them")
    void toolInstanceInterceptorsRunOnlyForTheirTool() {
        List<String> trace = new CopyOnWriteArrayList<>();
        TextTool intercepted =
                new TextTool(
                        "alpha",
                        "alpha-result",
                        List.of(new OrderInterceptor("alpha-own", trace, 1)));
        TextTool plain = new TextTool("beta", "beta-result", List.of());

        assertEquals(1, intercepted.getInterceptors().size());
        assertTrue(plain.getInterceptors().isEmpty());

        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerAgentTool(intercepted);
        toolkit.registerAgentTool(plain);

        String alphaResult = textOf(callTool(toolkit, "c1", "alpha"));
        String betaResult = textOf(callTool(toolkit, "c2", "beta"));

        assertEquals("alpha-result", alphaResult);
        assertEquals("beta-result", betaResult);
        assertEquals(
                List.of("alpha-own"), trace, "The plain tool must not run alpha's interceptor");
    }

    @Test
    @DisplayName("ToolBase.Builder interceptor append and replace semantics")
    void builderInterceptorAppendAndReplace() {
        ToolCallInterceptor first = new OrderInterceptor("first", new ArrayList<>(), 1);
        ToolCallInterceptor second = new OrderInterceptor("second", new ArrayList<>(), 1);
        ToolCallInterceptor replacement = new OrderInterceptor("replacement", new ArrayList<>(), 1);

        ToolBase.Builder builder =
                ToolBase.builder()
                        .name("alpha")
                        .description("Test tool")
                        .inputSchema(Map.of("type", "object", "properties", Map.of()))
                        .interceptor(first)
                        .interceptor(second);
        TextTool appended = new TextTool(builder, "ok");
        assertEquals(List.of(first, second), appended.getInterceptors());
        TextTool replaced = new TextTool(builder.interceptors(List.of(replacement)), "ok");
        assertEquals(List.of(replacement), replaced.getInterceptors());
    }

    @Test
    @DisplayName("Toolkit registration interceptors apply to the registered tool only")
    void registrationInterceptorsApplyToRegisteredTool() {
        List<String> trace = new CopyOnWriteArrayList<>();
        TextTool registered = new TextTool("registered", "registered-result", List.of());
        TextTool other = new TextTool("other", "other-result", List.of());

        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registration()
                .agentTool(registered)
                .interceptor(new OrderInterceptor("replaced-guard", trace, 1))
                .interceptors(List.of(new OrderInterceptor("registered-guard", trace, 1)))
                .apply();
        toolkit.registerAgentTool(other);

        assertEquals("registered-result", textOf(callTool(toolkit, "c1", "registered")));
        assertEquals("other-result", textOf(callTool(toolkit, "c2", "other")));

        assertEquals(List.of("registered-guard"), trace);
    }

    @Test
    @DisplayName("Registration interceptors also apply to reflective @Tool objects")
    void registrationInterceptorsApplyToReflectiveTools() {
        List<String> trace = new CopyOnWriteArrayList<>();
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registration()
                .tool(new StreamingTools())
                .interceptor(new OrderInterceptor("reflective-guard", trace, 1))
                .apply();

        callTool(toolkit, streamCall("c1"));

        assertEquals(List.of("reflective-guard"), trace);
    }

    @Test
    @DisplayName("Global, registration and tool-instance interceptors compose by order and scope")
    void compositionOrderAndEqualOrderTieBreak() {
        List<String> trace = new CopyOnWriteArrayList<>();
        TextTool tool =
                new TextTool(
                        "alpha",
                        "ok",
                        List.of(
                                new OrderInterceptor("tool-high", trace, 5),
                                new OrderInterceptor("tool-low", trace, 1)));

        Toolkit toolkit =
                new Toolkit(
                        ToolkitConfig.builder()
                                .parallel(false)
                                .interceptor(new OrderInterceptor("global-low", trace, 1))
                                .interceptor(new OrderInterceptor("global-high", trace, 5))
                                .build());
        toolkit.registration()
                .agentTool(tool)
                .interceptor(new OrderInterceptor("reg-low", trace, 1))
                .interceptor(new OrderInterceptor("reg-high", trace, 5))
                .apply();

        callTool(toolkit, "c1", "alpha");

        assertEquals(
                List.of(
                        "global-high",
                        "reg-high",
                        "tool-high",
                        "global-low",
                        "reg-low",
                        "tool-low"),
                trace,
                "Higher order runs outermost; equal orders keep global > registration > tool");
    }

    @Test
    @DisplayName("Input rewrites reach the emitter wrapper and tool; the result can be transformed")
    void perToolInterceptorRewritesInputAndTransformsResult() {
        AtomicReference<Map<String, Object>> seen = new AtomicReference<>();
        AtomicReference<Map<String, Object>> seenByWrapper = new AtomicReference<>();
        ToolCallInterceptor rewrite =
                new ToolCallInterceptor() {
                    @Override
                    public int order() {
                        return 10;
                    }

                    @Override
                    public Mono<ToolResultBlock> intercept(
                            ToolInvocation invocation,
                            Function<ToolInvocation, Mono<ToolResultBlock>> next) {
                        seen.set(invocation.input());
                        Map<String, Object> rewritten = new HashMap<>(invocation.input());
                        rewritten.put("file_path", "resolved.txt");
                        return next.apply(invocation.withInput(rewritten))
                                .map(result -> ToolResultBlock.text("guarded:" + textOf(result)));
                    }
                };
        ToolCallInterceptor capture =
                emitterInterceptor(
                        (invocation, emitter) -> {
                            seenByWrapper.set(invocation.input());
                            return emitter;
                        });
        TextTool tool = new TextTool("alpha", "raw", List.of(rewrite, capture));
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerAgentTool(tool);

        ToolResultBlock result =
                callTool(toolkit, call("c1", "alpha", Map.of("file_path", "relative.txt")));

        assertEquals("relative.txt", seen.get().get("file_path"));
        assertEquals("resolved.txt", seenByWrapper.get().get("file_path"));
        assertEquals("resolved.txt", tool.inputs.get(0).get("file_path"));
        assertEquals("guarded:raw", textOf(result));
    }

    @Test
    @DisplayName("Agent stream exposes only forwarded progress, with the original call id")
    void agentStreamExposesOnlyForwardedProgress() {
        RedactingEmitterInterceptor redactor = new RedactingEmitterInterceptor(1);
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        StreamingTools tools = new StreamingTools();
        toolkit.registration().tool(tools).interceptor(redactor).apply();
        ChatResponse toolCall = ChatResponse.builder().content(List.of(streamCall("c1"))).build();
        ChatResponse done =
                ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("done").build()))
                        .build();
        AtomicInteger turns = new AtomicInteger();
        MockModel model =
                new MockModel(messages -> List.of(turns.getAndIncrement() == 0 ? toolCall : done));

        List<AgentEvent> events;
        try (ReActAgent agent =
                ReActAgent.builder().name("test").model(model).toolkit(toolkit).build()) {
            events = agent.streamEvents("run").collectList().block(TIMEOUT);
        }
        List<ToolProgressEvent> progress =
                events.stream()
                        .filter(ToolProgressEvent.class::isInstance)
                        .map(ToolProgressEvent.class::cast)
                        .toList();
        assertEquals(
                List.of("***-a", "keep-b"),
                progress.stream().map(ToolProgressEvent::getText).toList());
        assertEquals(
                List.of("c1", "c1"),
                progress.stream().map(ToolProgressEvent::getToolCallId).toList());
        assertEquals("c1", tools.emitterCallId);
        assertEquals(
                List.of("final:x"),
                events.stream()
                        .filter(ToolResultTextDeltaEvent.class::isInstance)
                        .map(ToolResultTextDeltaEvent.class::cast)
                        .map(ToolResultTextDeltaEvent::getDelta)
                        .toList());
        assertEquals("stream_task", redactor.seenInvocation.get().toolName());
        assertEquals(
                "x",
                redactor.seenInvocation.get().input().get("input"),
                "Wrapper sees final input");
    }

    @Test
    @DisplayName("Emitter wrappers compose outermost-first, matching interceptor order")
    void emitterWrappersComposeOutermostFirst() {
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registration()
                .tool(new StreamingTools())
                .interceptor(new MarkerEmitterInterceptor("-outer", 10))
                .interceptor(new MarkerEmitterInterceptor("-inner", 1))
                .apply();

        List<String> progress = new CopyOnWriteArrayList<>();
        toolkit.setChunkCallback((toolUse, chunk) -> progress.add(textOf(chunk)));

        callTool(toolkit, streamCall("c1"));

        assertEquals(
                List.of("secret-a-outer-inner", "keep-b-outer-inner", "drop-c-outer-inner"),
                progress,
                "The higher-order wrapper must run first on each emitted chunk");
    }

    @Test
    @DisplayName("Caller-supplied ToolEmitter receives wrapped progress chunks")
    void callerEmitterReceivesWrappedChunks() {
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registration()
                .tool(new StreamingTools())
                .interceptor(new RedactingEmitterInterceptor(1))
                .apply();

        List<String> callerChunks = new CopyOnWriteArrayList<>();
        ToolEmitter callerEmitter =
                new ToolEmitter() {
                    @Override
                    public void emit(ToolResultBlock chunk) {
                        callerChunks.add(textOf(chunk));
                    }
                };

        toolkit.callTool(
                        ToolCallParam.builder()
                                .toolUseBlock(streamCall("c1"))
                                .emitter(callerEmitter)
                                .build())
                .block(TIMEOUT);

        assertEquals(List.of("***-a", "keep-b"), callerChunks);
    }

    @ParameterizedTest(name = "wrapEmitter failure maps to an error containing {1}")
    @CsvSource({"false, null ToolEmitter", "true, wrap boom"})
    void wrapEmitterFailureMapsToErrorResult(boolean throwsException, String errorText) {
        ToolCallInterceptor broken =
                emitterInterceptor(
                        (invocation, emitter) -> {
                            if (throwsException) {
                                throw new IllegalStateException("wrap boom");
                            }
                            return null;
                        });
        TextTool tool = new TextTool("alpha", "ok", List.of(broken));
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerAgentTool(tool);

        ToolResultBlock result = callTool(toolkit, "c1", "alpha");

        assertEquals(0, tool.calls.get(), "Tool must not execute when wrapping fails");
        assertNotNull(result);
        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals("c1", result.getId());
        assertEquals("alpha", result.getName());
        assertTrue(textOf(result).contains(errorText), textOf(result));
    }

    @Test
    @DisplayName("Global ToolkitConfig interceptors can wrap the ToolEmitter too")
    void globalConfigInterceptorWrapsEmitter() {
        Toolkit toolkit =
                new Toolkit(
                        ToolkitConfig.builder()
                                .parallel(false)
                                .interceptor(new MarkerEmitterInterceptor("-global", 1))
                                .build());
        toolkit.registerTool(new StreamingTools());

        List<String> progress = new CopyOnWriteArrayList<>();
        toolkit.setChunkCallback((toolUse, chunk) -> progress.add(textOf(chunk)));

        callTool(toolkit, streamCall("c1"));

        assertEquals(List.of("secret-a-global", "keep-b-global", "drop-c-global"), progress);
    }

    @Test
    @DisplayName("Per-tool interceptors keep parallel batch execution concurrent")
    void parallelBatchRemainsConcurrentWithPerToolInterceptors() {
        CyclicBarrier barrier = new CyclicBarrier(2);
        AgentTool concurrent =
                new AgentTool() {
                    @Override
                    public String getName() {
                        return "concurrent";
                    }

                    @Override
                    public String getDescription() {
                        return "Waits for a sibling call to overlap";
                    }

                    @Override
                    public Map<String, Object> getParameters() {
                        return Map.of("type", "object", "properties", Map.of());
                    }

                    @Override
                    public List<ToolCallInterceptor> getInterceptors() {
                        return List.of(
                                new ToolCallInterceptor() {
                                    @Override
                                    public Mono<ToolResultBlock> intercept(
                                            ToolInvocation invocation,
                                            Function<ToolInvocation, Mono<ToolResultBlock>> next) {
                                        return next.apply(invocation);
                                    }
                                });
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        return Mono.fromCallable(
                                        () -> {
                                            barrier.await(2, TimeUnit.SECONDS);
                                            return ToolResultBlock.text("ok");
                                        })
                                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
                    }
                };
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(true).build());
        toolkit.registerAgentTool(concurrent);

        List<ToolResultBlock> results =
                toolkit.callTools(
                                List.of(
                                        call("c1", "concurrent", Map.of()),
                                        call("c2", "concurrent", Map.of())),
                                null,
                                null,
                                null)
                        .block(TIMEOUT);

        assertEquals(2, results.size());
        assertEquals("ok", textOf(results.get(0)));
        assertEquals("ok", textOf(results.get(1)));
    }

    @Test
    @DisplayName("Toolkit#copy keeps registration and tool-instance interceptors")
    void copyPreservesPerToolInterceptors() {
        List<String> trace = new CopyOnWriteArrayList<>();
        TextTool tool =
                new TextTool("alpha", "ok", List.of(new OrderInterceptor("tool", trace, 1)));
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registration()
                .agentTool(tool)
                .interceptor(new OrderInterceptor("registration", trace, 1))
                .apply();

        Toolkit copy = toolkit.copy();
        callTool(copy, "c1", "alpha");

        assertEquals(List.of("registration", "tool"), trace);
    }

    @Test
    void hookBuildPreservesSameSourceRegistrationMetadata() {
        Toolkit source = new Toolkit();
        StreamingTools reflective = new StreamingTools();
        TextTool direct = new TextTool("label", "ok", List.of());
        List<String> calls = new ArrayList<>();
        source.registration()
                .tool(reflective)
                .presetParameters(Map.of("stream_task", Map.of("input", "preset")))
                .interceptor(new OrderInterceptor("reflective", calls, 1))
                .apply();
        source.registration()
                .agentTool(direct)
                .interceptor(new OrderInterceptor("direct", calls, 1))
                .apply();
        Hook hook = mock(Hook.class);
        when(hook.tools()).thenReturn(List.of(reflective, direct));

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("test")
                        .model(new MockModel("done"))
                        .toolkit(source)
                        .hook(hook)
                        .build()) {
            Toolkit built = agent.getToolkit();
            assertEquals("final:preset", textOf(callTool(built, streamCall("c1"))));
            assertEquals("ok", textOf(callTool(built, "c2", "label")));
            assertEquals(List.of("reflective", "direct"), calls);
        }
    }

    @Test
    void copyAndAgentBuildPreserveMetaToolRegistrationInterceptorExactlyOnce() {
        String name = "reset_equipped_tools";
        Toolkit source = new Toolkit();
        source.registerMetaTool();
        List<String> calls = new ArrayList<>();
        source.registration()
                .agentTool(source.getTool(name))
                .interceptor(new OrderInterceptor("meta", calls, 1))
                .apply();
        source.updateToolPresetParameters(name, Map.of("to_activate", List.of("local")));

        assertActivatesLocalGroup(source.copy());
        assertEquals(List.of("meta"), calls);

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("test")
                        .model(new MockModel("done"))
                        .toolkit(source)
                        .enableMetaTool(true)
                        .build()) {
            assertActivatesLocalGroup(agent.getToolkit());
            assertEquals(List.of("meta", "meta"), calls);
        }
    }

    private static void assertActivatesLocalGroup(Toolkit toolkit) {
        toolkit.createToolGroup("local", "Group only in this copy", false);
        ToolContextState state = ToolContextState.builder().build();
        ToolCallParam param =
                ToolCallParam.builder()
                        .toolUseBlock(
                                call(
                                        "reset",
                                        "reset_equipped_tools",
                                        Map.of("to_activate", List.of())))
                        .runtimeContext(
                                RuntimeContext.builder()
                                        .agentState(AgentState.builder().toolContext(state).build())
                                        .build())
                        .build();
        ToolResultBlock result = toolkit.callTool(param).block(TIMEOUT);
        assertEquals(ToolResultState.SUCCESS, result.getState(), () -> textOf(result));
        assertEquals(List.of("local"), state.getActivatedGroups());
    }

    @Test
    void sameNamedReplacementDoesNotInheritMetaToolRegistrationInterceptors() {
        String name = "reset_equipped_tools";
        Toolkit toolkit = new Toolkit();
        toolkit.registerMetaTool();
        List<String> trace = new ArrayList<>();
        toolkit.registration()
                .agentTool(toolkit.getTool(name))
                .interceptor(new OrderInterceptor("meta", trace, 1))
                .apply();
        TextTool replacement = new TextTool(name, "replacement", List.of());
        toolkit.replaceAgentTool(replacement);
        assertEquals("replacement", textOf(callTool(toolkit.copy(), "replacement", name)));
        assertTrue(trace.isEmpty());

        toolkit.registration()
                .agentTool(replacement)
                .interceptor(new OrderInterceptor("replacement", trace, 1))
                .apply();
        toolkit.registerMetaTool();
        toolkit.updateToolPresetParameters(name, Map.of("to_activate", List.of("local")));
        assertActivatesLocalGroup(toolkit);
        assertTrue(trace.isEmpty());
    }

    @Test
    @DisplayName("MCP client registration interceptors apply to every tool from that client")
    void mcpClientRegistrationInterceptorsApply() {
        List<String> trace = new CopyOnWriteArrayList<>();
        McpClientWrapper wrapper = mock(McpClientWrapper.class);
        when(wrapper.getName()).thenReturn("demo-client");
        when(wrapper.initialize()).thenReturn(Mono.empty());
        McpSchema.Tool mcpTool = mock(McpSchema.Tool.class);
        when(mcpTool.name()).thenReturn("mcp_echo");
        when(mcpTool.description()).thenReturn("mcp echo");
        when(mcpTool.inputSchema()).thenReturn(Map.of("type", "object", "properties", Map.of()));
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(mcpTool)));

        ToolCallInterceptor guard =
                new ToolCallInterceptor() {
                    @Override
                    public Mono<ToolResultBlock> intercept(
                            ToolInvocation invocation,
                            Function<ToolInvocation, Mono<ToolResultBlock>> next) {
                        trace.add(invocation.toolName());
                        return Mono.just(ToolResultBlock.text("guarded"));
                    }
                };

        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registration().mcpClient(wrapper).interceptor(guard).apply();

        ToolResultBlock result = callTool(toolkit, "c1", "mcp_echo");

        assertEquals("guarded", textOf(result));
        assertEquals(List.of("mcp_echo"), trace);
    }

    @Test
    @DisplayName("Denied calls never invoke wrapEmitter")
    void deniedCallSkipsEmitterWrapping() {
        AtomicInteger wrapCalls = new AtomicInteger();
        ToolCallInterceptor deny =
                new ToolCallInterceptor() {
                    @Override
                    public Mono<ToolResultBlock> intercept(
                            ToolInvocation invocation,
                            Function<ToolInvocation, Mono<ToolResultBlock>> next) {
                        return Mono.just(
                                ToolResultBlock.text("denied").withState(ToolResultState.DENIED));
                    }

                    @Override
                    public ToolEmitter wrapEmitter(ToolInvocation invocation, ToolEmitter emitter) {
                        wrapCalls.incrementAndGet();
                        return emitter;
                    }
                };
        TextTool tool = new TextTool("alpha", "ok", List.of(deny));
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerAgentTool(tool);

        ToolResultBlock result = callTool(toolkit, "c1", "alpha");

        assertEquals("denied", textOf(result));
        assertEquals(0, tool.calls.get());
        assertEquals(0, wrapCalls.get(), "wrapEmitter must only run when the tool executes");
    }

    @Test
    @DisplayName("External tools still short-circuit before per-tool interceptors")
    void externalToolsBypassPerToolInterceptors() {
        List<String> trace = new CopyOnWriteArrayList<>();
        ExternalTool externalTool =
                new ExternalTool("external_api", List.of(new OrderInterceptor("guard", trace, 1)));
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerAgentTool(externalTool);

        ToolResultBlock result = callTool(toolkit, "c-ext", "external_api");

        assertTrue(result.isSuspended(), "External tool must surface as suspended");
        assertTrue(trace.isEmpty(), "Per-tool interceptors must not run for external tools");
    }
}
