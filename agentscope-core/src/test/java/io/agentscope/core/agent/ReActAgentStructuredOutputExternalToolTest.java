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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ExternalExecutionResultEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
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
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

class ReActAgentStructuredOutputExternalToolTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String VERIFIED = "Records verified";
    private static final List<Msg> INPUT =
            List.of(new UserMessage("Verify the requested records."));
    private static final JsonNode SCHEMA =
            JsonUtils.getJsonCodec()
                    .fromJson(
                            """
                            {"type":"object","properties":{"answer":{"type":"string"}},
                             "required":["answer"],"additionalProperties":false}
                            """,
                            JsonNode.class);

    public record Answer(String answer) {}

    enum Invocation {
        CALL_CLASS,
        CALL_SCHEMA,
        STREAM_CLASS,
        STREAM_SCHEMA
    }

    enum Continuation {
        SAME_AGENT,
        JOURNAL_RESTORED,
        SNAPSHOT_RESTORED
    }

    static Stream<Arguments> invocationModes() {
        List<Arguments> modes = new ArrayList<>();
        for (Invocation invocation : Invocation.values()) {
            for (boolean nativeOutput : List.of(false, true)) {
                for (Continuation continuation : Continuation.values()) {
                    modes.add(Arguments.of(invocation, nativeOutput, continuation));
                }
            }
        }
        return modes.stream();
    }

    @ParameterizedTest(name = "{0}, native={1}, continuation={2}")
    @MethodSource("invocationModes")
    void suspendedToolKeepsItsIdentityUntilTheCallerSuppliesAResult(
            Invocation invocation, boolean nativeOutput, Continuation continuation) {
        LookupModel model = new LookupModel(nativeOutput, false);
        Toolkit toolkit = toolkit();
        ReActAgent.Builder builder =
                ReActAgent.builder().name("record-reviewer").model(model).toolkit(toolkit);
        if (continuation == Continuation.SNAPSHOT_RESTORED) {
            builder.stateStore(new InMemoryAgentStateStore());
        } else {
            builder.threadJournalStore(new InMemoryThreadJournalStore());
        }

        Run paused;
        try (ReActAgent agent = builder.build()) {
            paused = invoke(agent, INPUT, invocation);
            assertSuspended(paused.result(), List.of("lookup-1-42"));
            assertEquals(1, model.requests.get(), "Suspension must not retry model generation");
            if (isStreaming(invocation)) {
                List<RequireExternalExecutionEvent> requests = externalRequests(paused);
                assertEquals(1, requests.size());
                assertEquals(
                        paused.result().getContentBlocks(ToolUseBlock.class),
                        requests.get(0).getToolCalls());
            }
            if (continuation == Continuation.SAME_AGENT) {
                assertResumed(agent, model, paused, invocation);
                return;
            }
        }
        // A new RuntimeContext and agent must recover pending calls from the configured store.
        try (ReActAgent restored = builder.build()) {
            assertResumed(restored, model, paused, invocation);
        }
    }

    @ParameterizedTest(name = "journal={0}")
    @ValueSource(booleans = {false, true})
    void partialExternalResultsDoNotRepeatCompletedLocalTools(boolean journal) {
        LookupModel model = new LookupModel(true, true);
        Toolkit toolkit = toolkit();
        LocalTools localTools = new LocalTools();
        toolkit.registerTool(localTools);
        ReActAgent.Builder builder =
                ReActAgent.builder().name("record-reviewer").model(model).toolkit(toolkit);
        if (journal) {
            builder.threadJournalStore(new InMemoryThreadJournalStore());
        } else {
            builder.stateStore(new InMemoryAgentStateStore());
        }
        try (ReActAgent agent = builder.build()) {
            Run first = invoke(agent, INPUT, Invocation.STREAM_CLASS);
            assertSuspended(first.result(), List.of("lookup-1-42", "lookup-1-43"));
            assertEquals(1, externalRequests(first).size());
            assertEquals(1, localTools.calls.get());

            Run partial =
                    invoke(
                            agent,
                            List.of(
                                    receipt(
                                            first.result()
                                                    .getContentBlocks(ToolUseBlock.class)
                                                    .get(0))),
                            Invocation.CALL_SCHEMA);
            assertSuspended(partial.result(), List.of("lookup-1-43"));
            assertEquals(1, model.requests.get(), "Partial results must remain suspended");
        }
        try (ReActAgent restored = builder.build()) {
            Run completed =
                    invoke(
                            restored,
                            List.of(
                                    new ToolResultMessage(
                                            "lookup-1-43", "lookup_record", "Record 43 verified")),
                            Invocation.STREAM_SCHEMA);
            assertEquals(new Answer(VERIFIED), completed.result().getStructuredData(Answer.class));
            assertEquals(2, model.requests.get());
            assertEquals(1, model.requestsWithResults.get());
            assertEquals(1, localTools.calls.get(), "The completed local tool must not run again");
        }
    }

    private static void assertResumed(
            ReActAgent agent, LookupModel model, Run paused, Invocation invocation) {
        ToolUseBlock requested = paused.result().getContentBlocks(ToolUseBlock.class).get(0);
        Run resumed = invoke(agent, List.of(receipt(requested)), invocation);
        assertEquals(new Answer(VERIFIED), resumed.result().getStructuredData(Answer.class));
        assertEquals(2, model.requests.get());
        assertEquals(1, model.requestsWithResults.get());
        assertTrue(externalRequests(resumed).isEmpty());
        if (isStreaming(invocation)) {
            ExternalExecutionResultEvent resultEvent =
                    resumed.events().stream()
                            .filter(ExternalExecutionResultEvent.class::isInstance)
                            .map(ExternalExecutionResultEvent.class::cast)
                            .findFirst()
                            .orElseThrow();
            assertEquals(externalRequests(paused).get(0).getReplyId(), resultEvent.getReplyId());
        }
    }

    private static void assertSuspended(Msg result, List<String> expectedIds) {
        assertNotNull(result);
        assertEquals(GenerateReason.TOOL_SUSPENDED, result.getGenerateReason());
        assertFalse(result.hasStructuredData());
        assertEquals(
                expectedIds,
                result.getContentBlocks(ToolUseBlock.class).stream()
                        .map(ToolUseBlock::getId)
                        .toList());
    }

    private static Msg receipt(ToolUseBlock requested) {
        return new ToolResultMessage(
                requested.getId(),
                requested.getName(),
                "Record " + requested.getInput().get("record_id") + " verified");
    }

    private static List<RequireExternalExecutionEvent> externalRequests(Run run) {
        return run.events().stream()
                .filter(RequireExternalExecutionEvent.class::isInstance)
                .map(RequireExternalExecutionEvent.class::cast)
                .toList();
    }

    private static boolean isStreaming(Invocation invocation) {
        return invocation == Invocation.STREAM_CLASS || invocation == Invocation.STREAM_SCHEMA;
    }

    private static Run invoke(ReActAgent agent, List<Msg> messages, Invocation invocation) {
        RuntimeContext context = RuntimeContext.builder().sessionId("record-review").build();
        if (!isStreaming(invocation)) {
            Msg result =
                    invocation == Invocation.CALL_CLASS
                            ? agent.call(messages, Answer.class, context).block(TIMEOUT)
                            : agent.call(messages, SCHEMA, context).block(TIMEOUT);
            return new Run(result, List.of());
        }
        Flux<AgentEvent> stream =
                invocation == Invocation.STREAM_CLASS
                        ? agent.streamEvents(messages, Answer.class, context)
                        : agent.streamEvents(messages, SCHEMA, context);
        List<AgentEvent> events = stream.collectList().block(TIMEOUT);
        assertNotNull(events);
        Msg result =
                events.stream()
                        .filter(AgentResultEvent.class::isInstance)
                        .map(AgentResultEvent.class::cast)
                        .map(AgentResultEvent::getResult)
                        .reduce((first, last) -> last)
                        .orElseThrow();
        return new Run(result, events);
    }

    private record Run(Msg result, List<AgentEvent> events) {}

    private static Toolkit toolkit() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerSchema(
                ToolSchema.builder()
                        .name("lookup_record")
                        .description("Read a record through the caller's integration")
                        .parameters(
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("record_id", Map.of("type", "string")),
                                        "required", List.of("record_id")))
                        .build());
        return toolkit;
    }

    public static class LocalTools {
        final AtomicInteger calls = new AtomicInteger();

        @Tool(description = "Load local record metadata")
        public ToolResultBlock load_metadata() {
            calls.incrementAndGet();
            return ToolResultBlock.success("Metadata loaded");
        }
    }

    private static final class LookupModel implements Model {
        final AtomicInteger requests = new AtomicInteger();
        final AtomicInteger requestsWithResults = new AtomicInteger();
        private final boolean nativeOutput;
        private final boolean mixedBatch;

        LookupModel(boolean nativeOutput, boolean mixedBatch) {
            this.nativeOutput = nativeOutput;
            this.mixedBatch = mixedBatch;
        }

        @Override
        public String getModelName() {
            return "record-lookup-model";
        }

        @Override
        public boolean supportsNativeStructuredOutput() {
            return nativeOutput;
        }

        @Override
        public boolean supportsNativeStructuredOutputWithTools() {
            return nativeOutput;
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            int request = requests.incrementAndGet();
            List<String> records = mixedBatch ? List.of("42", "43") : List.of("42");
            boolean hasResults =
                    records.stream()
                            .allMatch(
                                    record ->
                                            hasResult(messages, "Record " + record + " verified"));
            List<ContentBlock> content = new ArrayList<>();
            if (!hasResults) {
                records.forEach(
                        record ->
                                content.add(
                                        toolCall(
                                                "lookup-" + request + "-" + record,
                                                "lookup_record",
                                                Map.of("record_id", record))));
                if (mixedBatch) {
                    content.add(toolCall("metadata-" + request, "load_metadata", Map.of()));
                }
            } else {
                requestsWithResults.incrementAndGet();
                if (mixedBatch) {
                    assertTrue(hasResult(messages, "Metadata loaded"));
                }
                if (options.getResponseFormat() != null) {
                    content.add(
                            TextBlock.builder().text("{\"answer\":\"" + VERIFIED + "\"}").build());
                } else {
                    content.add(
                            toolCall(
                                    "answer-" + request,
                                    "generate_response",
                                    Map.of("response", Map.of("answer", VERIFIED))));
                }
            }
            return Flux.just(ChatResponse.builder().content(content).build());
        }

        private static boolean hasResult(List<Msg> messages, String text) {
            return messages.stream()
                    .flatMap(message -> message.getContentBlocks(ToolResultBlock.class).stream())
                    .filter(result -> !result.isSuspended())
                    .flatMap(result -> result.getOutput().stream())
                    .anyMatch(
                            block ->
                                    block instanceof TextBlock output
                                            && text.equals(output.getText()));
        }

        private static ToolUseBlock toolCall(String id, String name, Map<String, Object> input) {
            return ToolUseBlock.builder()
                    .id(id)
                    .name(name)
                    .input(input)
                    .content(JsonUtils.getJsonCodec().toJson(input))
                    .build();
        }
    }
}
