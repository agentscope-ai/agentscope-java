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
package io.agentscope.extensions.model.openaiofficial;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openai.models.responses.Tool;
import com.openai.models.responses.WebSearchTool;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openaiofficial.tool.OpenAIServerTool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Public Agent -> public provider -> real SDK -> local HTTP, without private mapper calls. */
class ResponsesOrderedReplayTest {
    @TempDir Path stateDirectory;

    static Stream<Arguments> scenarios() {
        var cases = new ArrayList<Arguments>();
        for (boolean streaming : List.of(false, true)) {
            for (boolean restart : List.of(false, true)) {
                for (int count : List.of(1, 2)) {
                    cases.add(Arguments.of(streaming, restart, count));
                }
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "stream={0}, restart={1}, reasoningItems={2}")
    @MethodSource("scenarios")
    void nextWireRequestMustKeepEveryReasoningItem(boolean streaming, boolean restart, int count)
            throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var first = output(count);
            var second = List.of(message("msg_second", "second answer"));
            server.enqueue(reply(streaming, first, "resp_first"));
            server.enqueue(reply(streaming, second, "resp_second"));
            var ctx =
                    RuntimeContext.builder()
                            .userId("audit-user")
                            .sessionId("audit-session")
                            .build();
            var model = model(server, streaming);
            var agent = agent(model);
            try {
                Msg result =
                        agent.call(List.of(user("first question")), ctx)
                                .block(Duration.ofSeconds(15));
                assertNotNull(result);
                assertTrue(result.getTextContent().contains("first answer"));
                var firstRequest = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(firstRequest);
                assertEquals("/v1/responses", firstRequest.getPath());
                String firstBody = firstRequest.getBody().readUtf8();
                assertEquals(Boolean.FALSE, object(firstBody).get("store"));

                if (restart) {
                    agent.close();
                    agent = agent(model(server, streaming));
                }
                Msg followup =
                        agent.call(List.of(user("continue")), ctx).block(Duration.ofSeconds(15));
                assertNotNull(followup);
                assertTrue(followup.getTextContent().contains("second answer"));
                var nextRequest = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(nextRequest);
                String nextBody = nextRequest.getBody().readUtf8();
                var request = object(nextBody);
                assertEquals(Boolean.FALSE, request.get("store"));
                @SuppressWarnings("unchecked")
                var input = (List<Map<String, Object>>) request.get("input");
                var actual =
                        input.stream()
                                .filter(item -> "reasoning".equals(item.get("type")))
                                .map(item -> (String) item.get("encrypted_content"))
                                .toList();
                var expected =
                        count == 1
                                ? List.of("opaque_first")
                                : List.of("opaque_first", "opaque_second");
                var kinds =
                        input.stream()
                                .map(item -> item.getOrDefault("type", "message").toString())
                                .toList();
                String label = "stream-" + streaming + "-restart-" + restart + "-count-" + count;
                assertEquals(
                        count == 1
                                ? List.of(
                                        "message",
                                        "reasoning",
                                        "web_search_call",
                                        "message",
                                        "message")
                                : List.of(
                                        "message",
                                        "reasoning",
                                        "web_search_call",
                                        "reasoning",
                                        "message",
                                        "message"),
                        kinds);
                System.out.println(
                        "WIRE_AUDIT "
                                + label
                                + " expected="
                                + expected
                                + " actual="
                                + actual
                                + " inputKinds="
                                + kinds
                                + " requestCount="
                                + server.getRequestCount());
                String evidenceRoot = System.getProperty("audit.evidence.dir");
                if (evidenceRoot != null) {
                    Path directory = Path.of(evidenceRoot);
                    Files.createDirectories(directory);
                    Files.writeString(
                            directory.resolve(label + "-response.json"),
                            json(response(first, "resp_first")));
                    Files.writeString(directory.resolve(label + "-request1.json"), firstBody);
                    Files.writeString(directory.resolve(label + "-request2.json"), nextBody);
                }
                assertEquals(
                        2, server.getRequestCount(), "exactly two normal model calls are required");
                assertEquals(
                        expected,
                        actual,
                        "outgoing HTTP history must preserve every encrypted item");
            } finally {
                agent.close();
            }
        }
    }

    @ParameterizedTest(name = "stream={0}")
    @ValueSource(booleans = {false, true})
    void unsupportedOutputSkipsWholeSnapshotAndFallsBackToSingleReasoningItem(boolean streaming)
            throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var first = new ArrayList<>(output(2));
            first.add(
                    2,
                    Map.of(
                            "type", "future_output",
                            "id", "unsupported_first",
                            "status", "completed"));
            server.enqueue(reply(streaming, first, "resp_first"));
            server.enqueue(
                    reply(
                            streaming,
                            List.of(message("msg_second", "second answer")),
                            "resp_second"));
            var ctx =
                    RuntimeContext.builder()
                            .userId("fallback-user")
                            .sessionId("fallback-session")
                            .build();
            try (var agent = agent(model(server, streaming))) {
                Msg result =
                        agent.call(List.of(user("first question")), ctx)
                                .block(Duration.ofSeconds(15));
                assertNotNull(result);
                assertEquals("first answer", result.getTextContent());
                assertFalse(
                        result.getMetadata()
                                .containsKey(OpenAIOfficialConstants.MD_RESPONSE_REPLAY),
                        "One unsupported output item must prevent capture of the entire snapshot");
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS));

                Msg followup =
                        agent.call(List.of(user("continue")), ctx).block(Duration.ofSeconds(15));
                assertNotNull(followup);
                assertEquals("second answer", followup.getTextContent());
                var nextRequest = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(nextRequest);
                @SuppressWarnings("unchecked")
                var input =
                        (List<Map<String, Object>>)
                                object(nextRequest.getBody().readUtf8()).get("input");
                assertEquals(
                        List.of("opaque_first"),
                        input.stream()
                                .filter(item -> "reasoning".equals(item.get("type")))
                                .map(item -> item.get("encrypted_content"))
                                .toList(),
                        "Legacy fallback replays only the first encrypted reasoning item");
                assertFalse(
                        input.stream().anyMatch(item -> "future_output".equals(item.get("type"))));
                assertTrue(
                        input.stream()
                                .anyMatch(item -> "first answer".equals(item.get("content"))));
                assertEquals(
                        1,
                        input.stream()
                                .filter(item -> "web_search_call".equals(item.get("type")))
                                .count());
                assertEquals(2, server.getRequestCount());
            }
        }
    }

    private ReActAgent agent(OpenAIResponsesChatModel model) {
        return agent(model, new Toolkit());
    }

    private ReActAgent agent(OpenAIResponsesChatModel model, Toolkit toolkit) {
        return ReActAgent.builder()
                .agentId("wire-replay-audit")
                .name("assistant")
                .model(model)
                .toolkit(toolkit)
                .maxIters(3)
                .stateStore(new JsonFileAgentStateStore(stateDirectory))
                .build();
    }

    static Stream<Arguments> toolScenarios() {
        return Stream.of(
                Arguments.of(false, 1),
                Arguments.of(false, 2),
                Arguments.of(true, 1),
                Arguments.of(true, 2));
    }

    public static class Probe {
        final AtomicInteger calls = new AtomicInteger();

        @io.agentscope.core.tool.Tool(
                name = "local_probe",
                description = "Local test probe",
                readOnly = true)
        public String probe() {
            calls.incrementAndGet();
            return "local probe result";
        }
    }

    @ParameterizedTest(name = "same-turn stream={0}, reasoningItems={1}")
    @MethodSource("toolScenarios")
    void automaticToolContinuationMustKeepEveryReasoningItem(boolean streaming, int count)
            throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var first = new ArrayList<>(output(count));
            first.remove(first.size() - 1);
            first.add(
                    Map.of(
                            "type",
                            "function_call",
                            "id",
                            "fc_local",
                            "call_id",
                            "call_local",
                            "name",
                            "local_probe",
                            "arguments",
                            "{}",
                            "status",
                            "completed"));
            server.enqueue(reply(streaming, first, "resp_first"));
            server.enqueue(
                    reply(
                            streaming,
                            List.of(message("msg_second", "second answer")),
                            "resp_second"));
            var probe = new Probe();
            var toolkit = new Toolkit();
            toolkit.registerTool(probe);
            var ctx =
                    RuntimeContext.builder()
                            .userId("audit-user")
                            .sessionId("audit-session")
                            .build();
            try (var agent = agent(model(server, streaming), toolkit)) {
                Msg result =
                        agent.call(List.of(user("Use local_probe and finish")), ctx)
                                .block(Duration.ofSeconds(15));
                assertNotNull(result);
                assertTrue(result.getTextContent().contains("second answer"));
                assertEquals(1, probe.calls.get(), "the real local tool must execute exactly once");
                var initial = server.takeRequest(5, TimeUnit.SECONDS);
                var next = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(initial);
                assertNotNull(next);
                String initialBody = initial.getBody().readUtf8();
                String nextBody = next.getBody().readUtf8();
                var request = object(nextBody);
                assertEquals(Boolean.FALSE, request.get("store"));
                @SuppressWarnings("unchecked")
                var input = (List<Map<String, Object>>) request.get("input");
                assertTrue(
                        input.stream()
                                .anyMatch(
                                        item ->
                                                "function_call_output".equals(item.get("type"))
                                                        && "call_local"
                                                                .equals(item.get("call_id"))));
                var actual =
                        input.stream()
                                .filter(item -> "reasoning".equals(item.get("type")))
                                .map(item -> (String) item.get("encrypted_content"))
                                .toList();
                var expected =
                        count == 1
                                ? List.of("opaque_first")
                                : List.of("opaque_first", "opaque_second");
                var kinds =
                        input.stream()
                                .map(item -> item.getOrDefault("type", "message").toString())
                                .toList();
                String label = "same-turn-stream-" + streaming + "-count-" + count;
                assertEquals(
                        count == 1
                                ? List.of(
                                        "message",
                                        "reasoning",
                                        "web_search_call",
                                        "function_call",
                                        "function_call_output")
                                : List.of(
                                        "message",
                                        "reasoning",
                                        "web_search_call",
                                        "reasoning",
                                        "function_call",
                                        "function_call_output"),
                        kinds);
                System.out.println(
                        "WIRE_AUDIT "
                                + label
                                + " expected="
                                + expected
                                + " actual="
                                + actual
                                + " inputKinds="
                                + kinds
                                + " localCalls="
                                + probe.calls.get());
                String evidenceRoot = System.getProperty("audit.evidence.dir");
                if (evidenceRoot != null) {
                    Path directory = Path.of(evidenceRoot);
                    Files.createDirectories(directory);
                    Files.writeString(
                            directory.resolve(label + "-response.json"),
                            json(response(first, "resp_first")));
                    Files.writeString(directory.resolve(label + "-request1.json"), initialBody);
                    Files.writeString(directory.resolve(label + "-request2.json"), nextBody);
                }
                assertEquals(2, server.getRequestCount());
                assertEquals(
                        expected,
                        actual,
                        "same-turn tool continuation must preserve encrypted reasoning");
            }
        }
    }

    private static OpenAIResponsesChatModel model(MockWebServer server, boolean streaming) {
        return OpenAIResponsesChatModel.builder()
                .apiKey("local-fixture-no-real-credentials")
                .baseUrl(server.url("/v1").toString())
                .modelName("gpt-5")
                .stream(streaming)
                .generateOptions(
                        GenerateOptions.builder()
                                .executionConfig(
                                        ExecutionConfig.builder()
                                                .maxAttempts(1)
                                                .timeout(Duration.ofSeconds(10))
                                                .build())
                                .build())
                .serverTools(
                        List.of(
                                OpenAIServerTool.of(
                                        Tool.ofWebSearch(
                                                WebSearchTool.builder()
                                                        .type(WebSearchTool.Type.WEB_SEARCH)
                                                        .build()))))
                .build();
    }

    private static Msg user(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static List<Map<String, Object>> output(int count) {
        var items = new ArrayList<Map<String, Object>>();
        items.add(reasoning("rs_first", "before search", "opaque_first"));
        items.add(
                Map.of(
                        "type",
                        "web_search_call",
                        "id",
                        "ws_first",
                        "status",
                        "completed",
                        "action",
                        Map.of("type", "search", "query", "local fixture", "sources", List.of())));
        if (count == 2) items.add(reasoning("rs_second", "after search", "opaque_second"));
        items.add(message("msg_first", "first answer"));
        return items;
    }

    private static Map<String, Object> reasoning(String id, String summary, String opaque) {
        return Map.of(
                "id",
                id,
                "type",
                "reasoning",
                "status",
                "completed",
                "summary",
                List.of(Map.of("type", "summary_text", "text", summary)),
                "encrypted_content",
                opaque);
    }

    private static Map<String, Object> message(String id, String text) {
        return Map.of(
                "id",
                id,
                "type",
                "message",
                "role",
                "assistant",
                "status",
                "completed",
                "content",
                List.of(Map.of("type", "output_text", "text", text, "annotations", List.of())));
    }

    private static Map<String, Object> response(List<Map<String, Object>> output, String id) {
        var response = new LinkedHashMap<String, Object>();
        response.put("id", id);
        response.put("object", "response");
        response.put("created_at", 1795996800L);
        response.put("status", "completed");
        response.put("model", "gpt-5");
        response.put("output", output);
        response.put("parallel_tool_calls", true);
        response.put("tool_choice", "auto");
        response.put("tools", List.of(Map.of("type", "web_search")));
        return response;
    }

    private static MockResponse reply(
            boolean streaming, List<Map<String, Object>> output, String id) {
        var completed = response(output, id);
        if (!streaming)
            return new MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody(json(completed));
        var body = new StringBuilder();
        int sequence = 0;
        var created = new LinkedHashMap<>(completed);
        created.put("output", List.of());
        created.put("status", "in_progress");
        append(
                body,
                Map.of(
                        "type",
                        "response.created",
                        "sequence_number",
                        sequence++,
                        "response",
                        created));
        for (int index = 0; index < output.size(); index++) {
            var item = output.get(index);
            var initial = new LinkedHashMap<>(item);
            initial.put("status", "in_progress");
            if ("reasoning".equals(item.get("type"))) {
                initial.put("summary", List.of());
                initial.remove("encrypted_content");
            } else if ("message".equals(item.get("type"))) initial.put("content", List.of());
            else if ("function_call".equals(item.get("type"))) initial.put("arguments", "");
            append(
                    body,
                    Map.of(
                            "type",
                            "response.output_item.added",
                            "sequence_number",
                            sequence++,
                            "output_index",
                            index,
                            "item",
                            initial));
            if ("reasoning".equals(item.get("type"))) {
                @SuppressWarnings("unchecked")
                var summaries = (List<Map<String, Object>>) item.get("summary");
                append(
                        body,
                        Map.of(
                                "type",
                                "response.reasoning_summary_text.delta",
                                "sequence_number",
                                sequence++,
                                "output_index",
                                index,
                                "item_id",
                                item.get("id"),
                                "summary_index",
                                0,
                                "delta",
                                summaries.get(0).get("text")));
            } else if ("message".equals(item.get("type"))) {
                @SuppressWarnings("unchecked")
                var content = (List<Map<String, Object>>) item.get("content");
                append(
                        body,
                        Map.of(
                                "type",
                                "response.output_text.delta",
                                "sequence_number",
                                sequence++,
                                "output_index",
                                index,
                                "item_id",
                                item.get("id"),
                                "content_index",
                                0,
                                "delta",
                                content.get(0).get("text"),
                                "logprobs",
                                List.of()));
            } else if ("function_call".equals(item.get("type"))) {
                append(
                        body,
                        Map.of(
                                "type",
                                "response.function_call_arguments.delta",
                                "sequence_number",
                                sequence++,
                                "output_index",
                                index,
                                "item_id",
                                item.get("id"),
                                "delta",
                                item.get("arguments")));
            }
            append(
                    body,
                    Map.of(
                            "type",
                            "response.output_item.done",
                            "sequence_number",
                            sequence++,
                            "output_index",
                            index,
                            "item",
                            item));
        }
        append(
                body,
                Map.of(
                        "type",
                        "response.completed",
                        "sequence_number",
                        sequence,
                        "response",
                        completed));
        return new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body.toString());
    }

    private static void append(StringBuilder body, Map<String, Object> event) {
        body.append("event: ")
                .append(event.get("type"))
                .append("\ndata: ")
                .append(json(event))
                .append("\n\n");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(String json) {
        return JsonUtils.getJsonCodec().fromJson(json, Map.class);
    }

    private static String json(Object value) {
        return JsonUtils.getJsonCodec().toJson(value);
    }
}
