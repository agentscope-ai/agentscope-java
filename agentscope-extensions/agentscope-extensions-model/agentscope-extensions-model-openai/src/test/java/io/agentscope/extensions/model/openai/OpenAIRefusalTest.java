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
package io.agentscope.extensions.model.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.OkHttpTransport;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Exercises refusal decoding through the HTTP client, model, accumulator and agent APIs. */
@Tag("integration")
class OpenAIRefusalTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    static Stream<Arguments> modes() {
        return Stream.of(
                Arguments.of(false, false), Arguments.of(false, true),
                Arguments.of(true, false), Arguments.of(true, true));
    }

    @ParameterizedTest(name = "modelStreaming={0}, streamEvents={1}")
    @MethodSource("modes")
    void returnsRefusalWithoutRetryAndClearsMarkerOnNextTurn(boolean modelStreaming, boolean events)
            throws Exception {
        HttpTransport transport = new OkHttpTransport();
        InMemoryAgentStateStore store = new InMemoryAgentStateStore();
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(response(modelStreaming, true));
            server.enqueue(response(modelStreaming, false));
            OpenAIChatModel model =
                    OpenAIChatModel.builder()
                            .apiKey("local-fixture-key")
                            .modelName("fixture-model")
                            .baseUrl(server.url("/").toString())
                            .stream(modelStreaming)
                            .httpTransport(transport)
                            .generateOptions(
                                    GenerateOptions.builder()
                                            .executionConfig(
                                                    ExecutionConfig.builder()
                                                            .maxAttempts(1)
                                                            .timeout(TIMEOUT)
                                                            .build())
                                            .build())
                            .build();
            try (ReActAgent agent =
                    ReActAgent.builder()
                            .name("assistant")
                            .model(model)
                            .stateStore(store)
                            .journalEnabled(false)
                            .build()) {
                RuntimeContext context =
                        RuntimeContext.builder()
                                .userId("fixture-user")
                                .sessionId("refusal-session")
                                .build();
                Msg refused = invoke(agent, context, events, "No No");
                assertNotNull(refused, "The agent must return the refusal as a message");
                assertEquals("No No", refused.getTextContent());
                assertEquals(Boolean.TRUE, refused.getMetadata().get("openai.refusal"));
                assertEquals("refused-id", refused.getId());
                assertEquals(12, refused.getUsage().getInputTokens());
                assertEquals(3, refused.getUsage().getOutputTokens());
                assertEquals(
                        1,
                        server.getRequestCount(),
                        "A refusal must not trigger empty-response recovery");

                Msg normal = invoke(agent, context, events, "Normal answer");
                assertEquals("Normal answer", normal.getTextContent());
                assertFalse(normal.getMetadata().containsKey("openai.refusal"));
                assertEquals(2, server.getRequestCount());
            }
        } finally {
            transport.close();
            store.close();
        }
    }

    private Msg invoke(ReActAgent agent, RuntimeContext context, boolean events, String expected) {
        List<Msg> input = List.of(new UserMessage("Return the fixture response."));
        if (!events) {
            return agent.call(input, context).block(TIMEOUT);
        }
        List<AgentEvent> emitted = agent.streamEvents(input, context).collectList().block(TIMEOUT);
        String text =
                emitted.stream()
                        .filter(TextBlockDeltaEvent.class::isInstance)
                        .map(TextBlockDeltaEvent.class::cast)
                        .map(TextBlockDeltaEvent::getDelta)
                        .collect(Collectors.joining());
        assertEquals(
                expected, text, "Text events must preserve every refusal fragment exactly once");
        return emitted.stream()
                .filter(AgentResultEvent.class::isInstance)
                .map(AgentResultEvent.class::cast)
                .map(AgentResultEvent::getResult)
                .findFirst()
                .orElseThrow();
    }

    private MockResponse response(boolean streaming, boolean refused) {
        String id = refused ? "refused-id" : "normal-id";
        Map<String, Object> usage =
                Map.of("prompt_tokens", 12, "completion_tokens", 3, "total_tokens", 15);
        if (!streaming) {
            Map<String, String> message =
                    refused
                            ? Map.of("role", "assistant", "refusal", "No No")
                            : Map.of("role", "assistant", "content", "Normal answer");
            return new MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                            JsonUtils.getJsonCodec()
                                    .toJson(
                                            Map.of(
                                                    "id",
                                                    id,
                                                    "object",
                                                    "chat.completion",
                                                    "usage",
                                                    usage,
                                                    "choices",
                                                    List.of(
                                                            Map.of(
                                                                    "index",
                                                                    0,
                                                                    "finish_reason",
                                                                    "stop",
                                                                    "message",
                                                                    message)))));
        }
        StringBuilder body = new StringBuilder();
        List<String> fragments = refused ? List.of("No", " ", "No") : List.of("Normal answer");
        for (String fragment : fragments) {
            body.append("data: ")
                    .append(
                            JsonUtils.getJsonCodec()
                                    .toJson(
                                            Map.of(
                                                    "id",
                                                    id,
                                                    "object",
                                                    "chat.completion.chunk",
                                                    "choices",
                                                    List.of(
                                                            Map.of(
                                                                    "index",
                                                                    0,
                                                                    "delta",
                                                                    Map.of(
                                                                            refused
                                                                                    ? "refusal"
                                                                                    : "content",
                                                                            fragment))))))
                    .append("\n\n");
        }
        body.append("data: ")
                .append(
                        JsonUtils.getJsonCodec()
                                .toJson(
                                        Map.of(
                                                "id",
                                                id,
                                                "object",
                                                "chat.completion.chunk",
                                                "choices",
                                                List.of(
                                                        Map.of(
                                                                "index",
                                                                0,
                                                                "delta",
                                                                Map.of(),
                                                                "finish_reason",
                                                                "stop")))))
                .append("\n\n");
        body.append("data: ")
                .append(
                        JsonUtils.getJsonCodec()
                                .toJson(
                                        Map.of(
                                                "id",
                                                id,
                                                "object",
                                                "chat.completion.chunk",
                                                "choices",
                                                List.of(),
                                                "usage",
                                                usage)))
                .append("\n\ndata: [DONE]\n\n");
        return new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body.toString());
    }
}
