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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.util.JsonUtils;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/**
 * Tests for per-tool {@link ToolCallInterceptor} registration (tool-instance and Toolkit
 * registration) and {@link ToolEmitter} progress-chunk interception.
 */
@Tag("unit")
@DisplayName("Per-tool ToolCallInterceptor and ToolEmitter interception")
class PerToolInterceptorTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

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
        @Tool(name = "stream_task", description = "Emits streaming progress chunks")
        public ToolResultBlock run(
                @ToolParam(name = "input", description = "Input data") String input,
                ToolEmitter emitter) {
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

    /** Wraps the emitter: redacts "secret", drops chunks starting with "drop", tags the call id. */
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
            return new ToolEmitter() {
                @Override
                public void emit(ToolResultBlock chunk) {
                    String text = ((TextBlock) chunk.getOutput().get(0)).getText();
                    if (text.startsWith("drop")) {
                        return;
                    }
                    emitter.emit(ToolResultBlock.text(text.replace("secret", "***")));
                }

                @Override
                public String getToolCallId() {
                    return emitter.getToolCallId();
                }
            };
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
            return new ToolEmitter() {
                @Override
                public void emit(ToolResultBlock chunk) {
                    String text = ((TextBlock) chunk.getOutput().get(0)).getText();
                    emitter.emit(ToolResultBlock.text(text + marker));
                }

                @Override
                public String getToolCallId() {
                    return emitter.getToolCallId();
                }
            };
        }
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

        String alphaResult =
                textOf(
                        toolkit.callTool(
                                        ToolCallParam.builder()
                                                .toolUseBlock(call("c1", "alpha", Map.of()))
                                                .build())
                                .block(TIMEOUT));
        String betaResult =
                textOf(
                        toolkit.callTool(
                                        ToolCallParam.builder()
                                                .toolUseBlock(call("c2", "beta", Map.of()))
                                                .build())
                                .block(TIMEOUT));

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

        TextTool appended = new TextTool("appended", "ok", List.of(first, second));
        assertEquals(List.of(first, second), appended.getInterceptors());

        TextTool built =
                new TextTool(
                        ToolBase.builder()
                                .name("replaced")
                                .description("Test tool replaced")
                                .inputSchema(Map.of("type", "object", "properties", Map.of()))
                                .interceptor(first)
                                .interceptor(second)
                                .interceptors(List.of(replacement)),
                        "ok");
        assertEquals(List.of(replacement), built.getInterceptors());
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

        assertEquals(
                "registered-result",
                textOf(
                        toolkit.callTool(
                                        ToolCallParam.builder()
                                                .toolUseBlock(call("c1", "registered", Map.of()))
                                                .build())
                                .block(TIMEOUT)));
        assertEquals(
                "other-result",
                textOf(
                        toolkit.callTool(
                                        ToolCallParam.builder()
                                                .toolUseBlock(call("c2", "other", Map.of()))
                                                .build())
                                .block(TIMEOUT)));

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

        toolkit.callTool(
                        ToolCallParam.builder()
                                .toolUseBlock(call("c1", "stream_task", Map.of("input", "x")))
                                .build())
                .block(TIMEOUT);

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

        toolkit.callTool(
                        ToolCallParam.builder().toolUseBlock(call("c1", "alpha", Map.of())).build())
                .block(TIMEOUT);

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
    @DisplayName("Per-tool interceptors rewrite input and transform the result")
    void perToolInterceptorRewritesInputAndTransformsResult() {
        AtomicReference<Map<String, Object>> seen = new AtomicReference<>();
        ToolCallInterceptor rewrite =
                new ToolCallInterceptor() {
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
        TextTool tool = new TextTool("alpha", "raw", List.of(rewrite));
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerAgentTool(tool);

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(
                                                call(
                                                        "c1",
                                                        "alpha",
                                                        Map.of("file_path", "relative.txt")))
                                        .build())
                        .block(TIMEOUT);

        assertEquals("relative.txt", seen.get().get("file_path"));
        assertEquals("resolved.txt", tool.inputs.get(0).get("file_path"));
        assertEquals("guarded:raw", textOf(result));
    }

    @Test
    @DisplayName("Emitter wrapper can redact and drop progress chunks while keeping the call id")
    void emitterWrapperTransformsAndDropsProgressChunks() {
        RedactingEmitterInterceptor redactor = new RedactingEmitterInterceptor(1);
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registration().tool(new StreamingTools()).interceptor(redactor).apply();

        List<String> progress = new CopyOnWriteArrayList<>();
        List<String> progressCallIds = new CopyOnWriteArrayList<>();
        ToolExecutionCallback callback =
                new ToolExecutionCallback() {
                    @Override
                    public void onProgress(ToolUseBlock call, ToolResultBlock chunk) {
                        progress.add(textOf(chunk));
                        progressCallIds.add(call.getId());
                    }
                };

        List<ToolResultBlock> results =
                toolkit.callToolsWithCallback(
                                List.of(call("c1", "stream_task", Map.of("input", "x"))),
                                null,
                                null,
                                null,
                                null,
                                callback)
                        .block(TIMEOUT);

        assertEquals("final:x", textOf(results.get(0)));
        assertEquals(List.of("***-a", "keep-b"), progress);
        assertEquals(List.of("c1", "c1"), progressCallIds);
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

        toolkit.callTool(
                        ToolCallParam.builder()
                                .toolUseBlock(call("c1", "stream_task", Map.of("input", "x")))
                                .build())
                .block(TIMEOUT);

        assertEquals(
                List.of("secret-a-outer-inner", "keep-b-outer-inner", "drop-c-outer-inner"),
                progress,
                "The higher-order wrapper must run first on each emitted chunk");
    }

    @Test
    @DisplayName("Emitter wrapper preserves the tool call id")
    void emitterWrapperPreservesToolCallId() {
        AtomicReference<String> observedCallId = new AtomicReference<>();
        ToolCallInterceptor captureId =
                new ToolCallInterceptor() {
                    @Override
                    public Mono<ToolResultBlock> intercept(
                            ToolInvocation invocation,
                            Function<ToolInvocation, Mono<ToolResultBlock>> next) {
                        return next.apply(invocation);
                    }

                    @Override
                    public ToolEmitter wrapEmitter(ToolInvocation invocation, ToolEmitter emitter) {
                        return new ToolEmitter() {
                            @Override
                            public void emit(ToolResultBlock chunk) {
                                observedCallId.set(getToolCallId());
                                emitter.emit(chunk);
                            }

                            @Override
                            public String getToolCallId() {
                                return emitter.getToolCallId();
                            }
                        };
                    }
                };
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registration().tool(new StreamingTools()).interceptor(captureId).apply();

        toolkit.callTool(
                        ToolCallParam.builder()
                                .toolUseBlock(call("call-42", "stream_task", Map.of("input", "x")))
                                .build())
                .block(TIMEOUT);

        assertEquals("call-42", observedCallId.get());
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
                                .toolUseBlock(call("c1", "stream_task", Map.of("input", "x")))
                                .emitter(callerEmitter)
                                .build())
                .block(TIMEOUT);

        assertEquals(List.of("***-a", "keep-b"), callerChunks);
    }

    @Test
    @DisplayName("Null ToolEmitter from wrapEmitter fails the call with an error result")
    void nullWrappedEmitterFailsTheCall() {
        TextTool tool =
                new TextTool(
                        "alpha",
                        "ok",
                        List.of(
                                new ToolCallInterceptor() {
                                    @Override
                                    public Mono<ToolResultBlock> intercept(
                                            ToolInvocation invocation,
                                            Function<ToolInvocation, Mono<ToolResultBlock>> next) {
                                        return next.apply(invocation);
                                    }

                                    @Override
                                    public ToolEmitter wrapEmitter(
                                            ToolInvocation invocation, ToolEmitter emitter) {
                                        return null;
                                    }
                                }));
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerAgentTool(tool);

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(call("c1", "alpha", Map.of()))
                                        .build())
                        .block(TIMEOUT);

        assertEquals(0, tool.calls.get(), "Tool must not execute when wrapping fails");
        assertNotNull(result);
        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals("c1", result.getId());
        assertEquals("alpha", result.getName());
        assertTrue(textOf(result).contains("null ToolEmitter"), textOf(result));
    }

    @Test
    @DisplayName("wrapEmitter failure maps to an error result")
    void wrapEmitterFailureMapsToErrorResult() {
        TextTool tool =
                new TextTool(
                        "alpha",
                        "ok",
                        List.of(
                                new ToolCallInterceptor() {
                                    @Override
                                    public Mono<ToolResultBlock> intercept(
                                            ToolInvocation invocation,
                                            Function<ToolInvocation, Mono<ToolResultBlock>> next) {
                                        return next.apply(invocation);
                                    }

                                    @Override
                                    public ToolEmitter wrapEmitter(
                                            ToolInvocation invocation, ToolEmitter emitter) {
                                        throw new IllegalStateException("wrap boom");
                                    }
                                }));
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerAgentTool(tool);

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(call("c1", "alpha", Map.of()))
                                        .build())
                        .block(TIMEOUT);

        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals(0, tool.calls.get());
        assertTrue(textOf(result).contains("wrap boom"), textOf(result));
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

        toolkit.callTool(
                        ToolCallParam.builder()
                                .toolUseBlock(call("c1", "stream_task", Map.of("input", "x")))
                                .build())
                .block(TIMEOUT);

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
        copy.callTool(ToolCallParam.builder().toolUseBlock(call("c1", "alpha", Map.of())).build())
                .block(TIMEOUT);

        assertEquals(List.of("registration", "tool"), trace);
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

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(call("c1", "mcp_echo", Map.of()))
                                        .build())
                        .block(TIMEOUT);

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

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(call("c1", "alpha", Map.of()))
                                        .build())
                        .block(TIMEOUT);

        assertEquals("denied", textOf(result));
        assertEquals(0, tool.calls.get());
        assertEquals(0, wrapCalls.get(), "wrapEmitter must only run when the tool executes");
    }

    @Test
    @DisplayName("wrapEmitter sees the input rewritten by earlier interceptors")
    void wrapEmitterSeesRewrittenInput() {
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
                        Map<String, Object> rewritten = new HashMap<>(invocation.input());
                        rewritten.put("file_path", "resolved.txt");
                        return next.apply(invocation.withInput(rewritten));
                    }
                };
        ToolCallInterceptor capture =
                new ToolCallInterceptor() {
                    @Override
                    public int order() {
                        return 1;
                    }

                    @Override
                    public Mono<ToolResultBlock> intercept(
                            ToolInvocation invocation,
                            Function<ToolInvocation, Mono<ToolResultBlock>> next) {
                        return next.apply(invocation);
                    }

                    @Override
                    public ToolEmitter wrapEmitter(ToolInvocation invocation, ToolEmitter emitter) {
                        seenByWrapper.set(invocation.input());
                        return emitter;
                    }
                };
        TextTool tool = new TextTool("alpha", "ok", List.of(rewrite, capture));
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerAgentTool(tool);

        toolkit.callTool(
                        ToolCallParam.builder()
                                .toolUseBlock(
                                        call("c1", "alpha", Map.of("file_path", "relative.txt")))
                                .build())
                .block(TIMEOUT);

        assertEquals("resolved.txt", seenByWrapper.get().get("file_path"));
    }

    @Test
    @DisplayName("External tools still short-circuit before per-tool interceptors")
    void externalToolsBypassPerToolInterceptors() {
        List<String> trace = new CopyOnWriteArrayList<>();
        ExternalTool externalTool =
                new ExternalTool("external_api", List.of(new OrderInterceptor("guard", trace, 1)));
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerAgentTool(externalTool);

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(call("c-ext", "external_api", Map.of()))
                                        .build())
                        .block(TIMEOUT);

        assertTrue(result.isSuspended(), "External tool must surface as suspended");
        assertTrue(trace.isEmpty(), "Per-tool interceptors must not run for external tools");
    }
}
