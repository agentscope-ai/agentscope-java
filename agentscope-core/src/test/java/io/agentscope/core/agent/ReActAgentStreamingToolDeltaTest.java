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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.management.ThreadMXBean;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.accumulator.ToolCallsAccumulator;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.ReasoningChunkEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** End-to-end regression tests for streaming tool-call delta identity resolution. */
class ReActAgentStreamingToolDeltaTest {

    private static final int FRAGMENT_SIZE = 32;
    private static final long MAX_LINEAR_ALLOCATION_BYTES = 32L * 1024 * 1024;

    private static final class ScriptedModel extends ChatModelBase {
        private final List<Supplier<Flux<ChatResponse>>> scripts;
        private final AtomicInteger idx = new AtomicInteger(0);

        ScriptedModel(List<Supplier<Flux<ChatResponse>>> scripts) {
            this.scripts = scripts;
        }

        @Override
        public String getModelName() {
            return "scripted";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            int i = idx.getAndIncrement();
            if (i >= scripts.size()) {
                return Flux.just(textResponse(""));
            }
            return scripts.get(i).get();
        }
    }

    private static final class PayloadTool implements AgentTool {
        final List<String> received = new CopyOnWriteArrayList<>();

        @Override
        public String getName() {
            return "write_file";
        }

        @Override
        public String getDescription() {
            return "Writes the given payload";
        }

        @Override
        public Map<String, Object> getParameters() {
            Map<String, Object> schema = new HashMap<>();
            schema.put("type", "object");
            schema.put("properties", Map.of("payload", Map.of("type", "string")));
            schema.put("required", List.of("payload"));
            return schema;
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            Object payload = param.getInput() == null ? null : param.getInput().get("payload");
            received.add(payload == null ? null : payload.toString());
            return Mono.just(ToolResultBlock.text("ok"));
        }
    }

    private static ChatResponse textResponse(String text) {
        return ChatResponse.builder()
                .content(List.<ContentBlock>of(TextBlock.builder().text(text).build()))
                .build();
    }

    private static ChatResponse response(ContentBlock... blocks) {
        return ChatResponse.builder().content(List.of(blocks)).build();
    }

    private static ToolUseBlock toolBlock(String id, String name, String content) {
        ToolUseBlock.Builder builder = ToolUseBlock.builder().name(name).content(content);
        if (id != null) {
            builder.id(id);
        }
        return builder.build();
    }

    private static Toolkit toolkitWith(PayloadTool tool) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);
        return toolkit;
    }

    private static void warmUpStreamingToolDelta() {
        PayloadTool warmTool = new PayloadTool();
        ScriptedModel warmModel =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                response(
                                                        toolBlock(
                                                                "call_warm",
                                                                "write_file",
                                                                "{\"payload\":\"wa")),
                                                response(
                                                        toolBlock(
                                                                "call_warm",
                                                                "__fragment__",
                                                                "rm\"}"))),
                                () -> Flux.just(textResponse("done"))));
        try (ReActAgent warmAgent =
                ReActAgent.builder()
                        .name("warmup")
                        .model(warmModel)
                        .toolkit(toolkitWith(warmTool))
                        .build()) {
            List<AgentEvent> ignored =
                    warmAgent.streamEvents(List.of()).collectList().block(Duration.ofSeconds(10));
            assertNotNull(ignored);
        }
    }

    @Test
    @DisplayName(
            "64 KiB / 2048-chunk stream keeps identity, deltas, execution, and linear allocation")
    void largeStreamingToolCallKeepsIdentityAndLinearAllocation() {
        PayloadTool tool = new PayloadTool();
        String prefix = "{\"payload\":\"";
        String suffix = "\"}";
        String payload = "a".repeat(64 * 1024 - prefix.length() - suffix.length());
        String json = prefix + payload + suffix;

        List<ChatResponse> chunks = new ArrayList<>();
        for (int start = 0; start < json.length(); start += FRAGMENT_SIZE) {
            int end = Math.min(json.length(), start + FRAGMENT_SIZE);
            boolean first = start == 0;
            chunks.add(
                    response(
                            toolBlock(
                                    "call_big",
                                    first ? "write_file" : "__fragment__",
                                    json.substring(start, end))));
        }
        assertEquals(2048, chunks.size());
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () -> Flux.fromIterable(chunks),
                                () -> Flux.just(textResponse("done"))));

        warmUpStreamingToolDelta();

        try (ReActAgent agent =
                ReActAgent.builder().name("asst").model(model).toolkit(toolkitWith(tool)).build()) {
            java.lang.management.ThreadMXBean platformBean = ManagementFactory.getThreadMXBean();
            ThreadMXBean mx = platformBean instanceof ThreadMXBean candidate ? candidate : null;
            boolean canMeasure =
                    mx != null
                            && mx.isThreadAllocatedMemorySupported()
                            && mx.isThreadAllocatedMemoryEnabled();
            long tid = Thread.currentThread().getId();
            long allocBefore = canMeasure ? mx.getThreadAllocatedBytes(tid) : 0L;
            Set<Long> deltaThreads = ConcurrentHashMap.newKeySet();

            List<AgentEvent> events =
                    agent.streamEvents(List.of())
                            .doOnNext(
                                    event -> {
                                        if (event instanceof ToolCallDeltaEvent) {
                                            deltaThreads.add(Thread.currentThread().getId());
                                        }
                                    })
                            .collectList()
                            .block(Duration.ofSeconds(30));

            long allocAfter = canMeasure ? mx.getThreadAllocatedBytes(tid) : 0L;
            assertNotNull(events);

            List<ToolCallStartEvent> starts =
                    events.stream()
                            .filter(ToolCallStartEvent.class::isInstance)
                            .map(ToolCallStartEvent.class::cast)
                            .toList();
            assertEquals(1, starts.size(), "one tool call start expected");
            assertEquals("call_big", starts.get(0).getToolCallId());
            assertEquals("write_file", starts.get(0).getToolCallName());

            List<ToolCallDeltaEvent> deltas =
                    events.stream()
                            .filter(ToolCallDeltaEvent.class::isInstance)
                            .map(ToolCallDeltaEvent.class::cast)
                            .toList();
            assertEquals(2048, deltas.size(), "one delta per non-empty fragment expected");
            StringBuilder assembled = new StringBuilder();
            for (ToolCallDeltaEvent delta : deltas) {
                assertEquals("call_big", delta.getToolCallId());
                assertEquals("write_file", delta.getToolCallName());
                assembled.append(delta.getDelta());
            }
            assertEquals(json, assembled.toString());

            List<ToolCallEndEvent> ends =
                    events.stream()
                            .filter(ToolCallEndEvent.class::isInstance)
                            .map(ToolCallEndEvent.class::cast)
                            .toList();
            assertEquals(1, ends.size());
            assertEquals("call_big", ends.get(0).getToolCallId());
            assertEquals("write_file", ends.get(0).getToolCallName());

            int startIdx = events.indexOf(starts.get(0));
            int endIdx = events.indexOf(ends.get(0));
            int firstDeltaIdx = events.indexOf(deltas.get(0));
            int lastDeltaIdx = events.indexOf(deltas.get(deltas.size() - 1));
            assertTrue(startIdx >= 0 && startIdx < firstDeltaIdx, "start must precede deltas");
            assertTrue(lastDeltaIdx < endIdx, "all deltas must precede the tool call end");

            assertEquals(List.of(payload), tool.received, "tool must receive assembled arguments");

            List<Msg> history = agent.getAgentState().getContext();
            List<ToolUseBlock> calls =
                    history.stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolUseBlock.class).stream())
                            .toList();
            assertEquals(1, calls.size());
            assertEquals("call_big", calls.get(0).getId());
            assertEquals("write_file", calls.get(0).getName());
            assertEquals(payload, calls.get(0).getInput().get("payload"));
            assertEquals(json, calls.get(0).getContent());

            List<ToolResultBlock> results =
                    history.stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();
            assertEquals(1, results.size());
            assertEquals("call_big", results.get(0).getId());
            assertEquals("write_file", results.get(0).getName());

            if (canMeasure) {
                assertFalse(deltaThreads.isEmpty(), "streaming deltas must be observed");
                assertTrue(
                        deltaThreads.stream().allMatch(thread -> thread == tid),
                        "streaming deltas must run on the measured thread, saw " + deltaThreads);
                long allocated = allocAfter - allocBefore;
                assertTrue(allocated > 0, "allocation measurement must observe the stream");
                assertTrue(
                        allocated < MAX_LINEAR_ALLOCATION_BYTES,
                        "64 KiB / 2048-chunk stream must stay within linear allocation, allocated="
                                + allocated);
            }
        }
    }

    @Test
    @DisplayName("Missing-ID streaming call correlates one generated ID across events and history")
    void missingIdStreamingCallCorrelatesSingleIdentity() {
        PayloadTool tool = new PayloadTool();
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                response(
                                                        toolBlock(
                                                                null,
                                                                "write_file",
                                                                "{\"payload\":\"pi")),
                                                response(toolBlock(null, "__fragment__", "ng")),
                                                response(toolBlock(null, "", "\"}"))),
                                () -> Flux.just(textResponse("done"))));

        try (ReActAgent agent =
                ReActAgent.builder().name("asst").model(model).toolkit(toolkitWith(tool)).build()) {
            List<AgentEvent> events =
                    agent.streamEvents(List.of()).collectList().block(Duration.ofSeconds(10));
            assertNotNull(events);

            ToolCallStartEvent start =
                    events.stream()
                            .filter(ToolCallStartEvent.class::isInstance)
                            .map(ToolCallStartEvent.class::cast)
                            .findFirst()
                            .orElseThrow();
            String id = start.getToolCallId();
            assertNotNull(id);
            assertTrue(id.startsWith("tool_call_"), "generated fallback ID expected: " + id);
            assertEquals("write_file", start.getToolCallName());

            List<ToolCallDeltaEvent> deltas =
                    events.stream()
                            .filter(ToolCallDeltaEvent.class::isInstance)
                            .map(ToolCallDeltaEvent.class::cast)
                            .toList();
            assertEquals(3, deltas.size());
            for (ToolCallDeltaEvent delta : deltas) {
                assertEquals(id, delta.getToolCallId());
                assertEquals("write_file", delta.getToolCallName());
            }
            assertEquals(
                    "{\"payload\":\"ping\"}",
                    deltas.stream()
                            .map(ToolCallDeltaEvent::getDelta)
                            .collect(Collectors.joining()));

            List<ToolCallEndEvent> ends =
                    events.stream()
                            .filter(ToolCallEndEvent.class::isInstance)
                            .map(ToolCallEndEvent.class::cast)
                            .toList();
            assertEquals(1, ends.size());
            assertEquals(id, ends.get(0).getToolCallId());
            assertEquals("write_file", ends.get(0).getToolCallName());

            List<ToolResultEndEvent> results =
                    events.stream()
                            .filter(ToolResultEndEvent.class::isInstance)
                            .map(ToolResultEndEvent.class::cast)
                            .toList();
            assertEquals(1, results.size());
            assertEquals(id, results.get(0).getToolCallId());
            assertEquals("write_file", results.get(0).getToolCallName());

            assertEquals(List.of("ping"), tool.received);

            List<Msg> history = agent.getAgentState().getContext();
            List<ToolUseBlock> calls =
                    history.stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolUseBlock.class).stream())
                            .toList();
            List<ToolResultBlock> resultBlocks =
                    history.stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                            .toList();
            assertEquals(List.of(id), calls.stream().map(ToolUseBlock::getId).toList());
            assertEquals(List.of(id), resultBlocks.stream().map(ToolResultBlock::getId).toList());
        }
    }

    @Test
    @DisplayName(
            "Mixed interleaved streaming chunks keep per-call identity, execution, and history")
    void mixedInterleavedChunksKeepPerCallIdentity() {
        PayloadTool tool = new PayloadTool();
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                response(
                                                        toolBlock(
                                                                "call_a",
                                                                "write_file",
                                                                "{\"payload\":\"al")),
                                                response(
                                                        toolBlock("", "__fragment__", "pha\"}"),
                                                        toolBlock(
                                                                "call_b",
                                                                "write_file",
                                                                "{\"payload\":\"be")),
                                                response(toolBlock("", "__fragment__", "ta\"}"))),
                                () -> Flux.just(textResponse("done"))));

        try (ReActAgent agent =
                ReActAgent.builder().name("asst").model(model).toolkit(toolkitWith(tool)).build()) {
            List<AgentEvent> events =
                    agent.streamEvents(List.of()).collectList().block(Duration.ofSeconds(10));
            assertNotNull(events);

            List<String> lifecycle = new ArrayList<>();
            for (AgentEvent event : events) {
                if (event instanceof ToolCallStartEvent start) {
                    lifecycle.add("start:" + start.getToolCallId() + ":" + start.getToolCallName());
                } else if (event instanceof ToolCallDeltaEvent delta) {
                    lifecycle.add(
                            "delta:"
                                    + delta.getToolCallId()
                                    + ":"
                                    + delta.getToolCallName()
                                    + ":"
                                    + delta.getDelta());
                } else if (event instanceof ToolCallEndEvent end) {
                    lifecycle.add("end:" + end.getToolCallId());
                }
            }
            assertEquals(
                    List.of(
                            "start:call_a:write_file",
                            "delta:call_a:write_file:{\"payload\":\"al",
                            "delta:call_a:write_file:pha\"}",
                            "end:call_a",
                            "start:call_b:write_file",
                            "delta:call_b:write_file:{\"payload\":\"be",
                            "delta:call_b:write_file:ta\"}",
                            "end:call_b"),
                    lifecycle);

            assertEquals(
                    Set.of("alpha", "beta"),
                    Set.copyOf(tool.received),
                    "each tool must receive its exact accumulated arguments");

            List<Msg> history = agent.getAgentState().getContext();
            List<ToolUseBlock> calls =
                    history.stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolUseBlock.class).stream())
                            .toList();
            assertEquals(2, calls.size());
            assertEquals(
                    Map.of(
                            "call_a", "{\"payload\":\"alpha\"}",
                            "call_b", "{\"payload\":\"beta\"}"),
                    calls.stream()
                            .collect(
                                    Collectors.toMap(
                                            ToolUseBlock::getId, ToolUseBlock::getContent)));
            assertEquals(
                    List.of("alpha", "beta"),
                    calls.stream().map(call -> (String) call.getInput().get("payload")).toList());
        }
    }

    @Test
    @DisplayName("Truncated streaming arguments are rejected with one sanitized warning")
    void truncatedStreamingArgumentsAreRejectedWithOneSanitizedWarning() {
        Logger logger = (Logger) LoggerFactory.getLogger(ToolCallsAccumulator.class);
        Level previousLevel = logger.getLevel();
        logger.setLevel(Level.WARN);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            PayloadTool tool = new PayloadTool();
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(
                                    () ->
                                            Flux.just(
                                                    response(
                                                            toolBlock(
                                                                    "call_bad",
                                                                    "write_file",
                                                                    "{\"payload\":\"secret-trunc")),
                                                    response(
                                                            toolBlock(
                                                                    "call_bad",
                                                                    "__fragment__",
                                                                    "ated"))),
                                    () -> Flux.just(textResponse("done"))));

            try (ReActAgent agent =
                    ReActAgent.builder()
                            .name("asst")
                            .model(model)
                            .toolkit(toolkitWith(tool))
                            .build()) {
                List<AgentEvent> events =
                        agent.streamEvents(List.of()).collectList().block(Duration.ofSeconds(10));
                assertNotNull(events);
                assertTrue(tool.received.isEmpty(), "malformed tool call must not be executed");

                List<Msg> history = agent.getAgentState().getContext();
                List<ToolUseBlock> calls =
                        history.stream()
                                .flatMap(msg -> msg.getContentBlocks(ToolUseBlock.class).stream())
                                .toList();
                assertEquals(1, calls.size());
                ToolUseBlock malformedCall = calls.get(0);
                assertEquals("call_bad", malformedCall.getId());
                assertTrue(malformedCall.hasMalformedArguments());
                assertEquals(
                        Boolean.TRUE,
                        malformedCall.getMetadata().get(ToolUseBlock.METADATA_MALFORMED_ARGUMENTS));

                List<ToolResultBlock> results =
                        history.stream()
                                .flatMap(
                                        msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                                .toList();
                assertEquals(1, results.size());
                assertEquals("call_bad", results.get(0).getId());
                assertEquals(ToolResultState.ERROR, results.get(0).getState());

                assertTrue(
                        events.stream()
                                .filter(ToolResultEndEvent.class::isInstance)
                                .map(ToolResultEndEvent.class::cast)
                                .anyMatch(e -> "call_bad".equals(e.getToolCallId())),
                        "malformed tool call must still emit a paired error result event");

                List<ILoggingEvent> warns =
                        appender.list.stream()
                                .filter(event -> event.getLevel() == Level.WARN)
                                .filter(event -> event.getFormattedMessage().contains("call_bad"))
                                .toList();
                assertEquals(1, warns.size(), "expected exactly one warning, got: " + warns);
                String message = warns.get(0).getFormattedMessage();
                assertFalse(
                        message.contains("secret-trunc"),
                        "warning must not leak raw arguments: " + message);
                assertNull(warns.get(0).getThrowableProxy(), "warning must carry no stack trace");
            }
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    @DisplayName("Registered legacy hook still receives accumulated ToolUseBlock snapshots")
    void registeredLegacyHookReceivesAccumulatedToolUseSnapshots() {
        PayloadTool tool = new PayloadTool();
        List<String> accumulatedContents = new CopyOnWriteArrayList<>();
        List<String> accumulatedNames = new CopyOnWriteArrayList<>();
        Hook hook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof ReasoningChunkEvent chunk) {
                            ToolUseBlock block =
                                    chunk.getAccumulated().getFirstContentBlock(ToolUseBlock.class);
                            if (block != null) {
                                accumulatedContents.add(block.getContent());
                                accumulatedNames.add(block.getName());
                            }
                        }
                        return Mono.just(event);
                    }
                };
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                response(
                                                        toolBlock(
                                                                "call_hook",
                                                                "write_file",
                                                                "{\"payload\":\"ho")),
                                                response(
                                                        toolBlock(
                                                                "call_hook",
                                                                "__fragment__",
                                                                "ok\"}"))),
                                () -> Flux.just(textResponse("done"))));

        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkitWith(tool))
                        .hook(hook)
                        .build()) {
            List<AgentEvent> events =
                    agent.streamEvents(List.of()).collectList().block(Duration.ofSeconds(10));
            assertNotNull(events);

            assertEquals(
                    List.of("{}", "{\"payload\":\"hook\"}"),
                    accumulatedContents,
                    "hook must receive the accumulated ToolUseBlock snapshot per chunk"
                            + " (incomplete first snapshot serializes as '{}' as before)");
            assertEquals(List.of("write_file", "write_file"), accumulatedNames);
            assertEquals(List.of("hook"), tool.received);
            assertTrue(events.stream().anyMatch(ToolCallStartEvent.class::isInstance));
            assertTrue(events.stream().anyMatch(ToolCallDeltaEvent.class::isInstance));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"__fragment__", ""})
    @DisplayName("Leading placeholder names never leak into streaming tool events")
    void leadingPlaceholderNamesNeverLeakThroughStreamingEvents(String placeholderName) {
        PayloadTool tool = new PayloadTool();
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                () ->
                                        Flux.just(
                                                response(
                                                        toolBlock(
                                                                "call_late",
                                                                placeholderName,
                                                                "{\"payload\":\"la")),
                                                response(
                                                        toolBlock(
                                                                "call_late",
                                                                "write_file",
                                                                "te\"}"))),
                                () -> Flux.just(textResponse("done"))));

        try (ReActAgent agent =
                ReActAgent.builder().name("asst").model(model).toolkit(toolkitWith(tool)).build()) {
            List<AgentEvent> events =
                    agent.streamEvents(List.of()).collectList().block(Duration.ofSeconds(10));
            assertNotNull(events);

            ToolCallStartEvent start =
                    events.stream()
                            .filter(ToolCallStartEvent.class::isInstance)
                            .map(ToolCallStartEvent.class::cast)
                            .findFirst()
                            .orElseThrow();
            assertEquals("call_late", start.getToolCallId());
            assertEquals("write_file", start.getToolCallName());

            List<ToolCallDeltaEvent> deltas =
                    events.stream()
                            .filter(ToolCallDeltaEvent.class::isInstance)
                            .map(ToolCallDeltaEvent.class::cast)
                            .toList();
            assertEquals(2, deltas.size());
            assertNull(
                    deltas.get(0).getToolCallName(),
                    "placeholder/empty leading name must not leak before the real name arrives");
            assertEquals("write_file", deltas.get(1).getToolCallName());
            assertEquals("call_late", deltas.get(0).getToolCallId());
            assertEquals("call_late", deltas.get(1).getToolCallId());

            List<ToolCallEndEvent> ends =
                    events.stream()
                            .filter(ToolCallEndEvent.class::isInstance)
                            .map(ToolCallEndEvent.class::cast)
                            .toList();
            assertEquals(1, ends.size());
            assertEquals("write_file", ends.get(0).getToolCallName());

            assertEquals(List.of("late"), tool.received);
            List<Msg> history = agent.getAgentState().getContext();
            List<ToolUseBlock> calls =
                    history.stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolUseBlock.class).stream())
                            .toList();
            assertEquals(1, calls.size());
            assertEquals("write_file", calls.get(0).getName());
            assertEquals("late", calls.get(0).getInput().get("payload"));
        }
    }
}
