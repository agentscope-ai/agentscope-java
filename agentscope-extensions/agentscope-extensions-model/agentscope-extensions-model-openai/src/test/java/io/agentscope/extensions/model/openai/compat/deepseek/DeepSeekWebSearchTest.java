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
package io.agentscope.extensions.model.openai.compat.deepseek;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.dto.OpenAIResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

class DeepSeekWebSearchTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String SEARCH_FIELDS =
            """
            "server_tool_calls":[{"index":0,"calls":[{
              "index":0,"id":"srvtoolu_s_01","type":"deepseek_web_search","kind":"image_search",
              "action":{"type":"search","queries":[]},"status":"completed",
              "sources":[{"type":"url","url":"https://example.org/page","image_url":"https://example.org/match.png"}]
            }]}],
            "annotations":[{"type":"url_citation","url_citation":{
              "url":"https://example.org/page","title":"Match","start_index":0,"end_index":5
            }}]
            """;
    private static final String USAGE =
            """
            {"prompt_tokens":10,"completion_tokens":2,"total_tokens":12,
             "server_tool_use":{"tool_search":0,"tool_fetch":0,"tool_image_search":1}}
            """;

    @Test
    void addsSearchAlongsideFunctionToolsWithoutDuplicatingTheToolsField() {
        var formatter = new DeepSeekFormatter(false, true);
        var request = OpenAIRequest.builder().build();
        var lookup = ToolSchema.builder().name("lookup").description("Look up a record").build();
        formatter.applyTools(request, List.of(lookup));
        formatter.applyOptions(request, null, null);
        JsonNode tools = JSON.valueToTree(request).path("tools");
        assertEquals(2, tools.size());
        assertEquals("lookup", tools.at("/0/function/name").asText());
        assertEquals("deepseek_web_search", tools.at("/1/type").asText());
        var built =
                formatter.buildRequest(
                        "deepseek-flash", List.of(), false, null, null, List.of(lookup), null);
        assertEquals(tools, JSON.valueToTree(built).path("tools"));
        var manual = GenerateOptions.builder().additionalBodyParam("tools", List.of()).build();
        assertThrows(
                IllegalArgumentException.class,
                () -> formatter.applyOptions(OpenAIRequest.builder().build(), manual, null));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replaysOnlyFinalReasoningOutsideTheSearchSteps(boolean streaming) throws Exception {
        var formatter = new DeepSeekFormatter(false, true);
        String message =
                """
                {"choices":[{"%s":{"server_tool_calls":[
                   {"index":0,"reasoning_content":"search","calls":[]},
                   {"index":1,"reasoning_content":"read","calls":[]}
                ]},"finish_reason":"stop"}]}
                """
                        .formatted(streaming ? "delta" : "message");
        var parsed =
                formatter.parseResponse(
                        JSON.readValue(message, OpenAIResponse.class), Instant.now());
        String thinking = streaming ? "searchreadsearch again" : "search again";
        Msg answer =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .metadata(parsed.getMetadata())
                        .content(ThinkingBlock.builder().thinking(thinking).build())
                        .build();
        var replay = formatter.format(List.of(answer)).get(0);
        assertEquals("search again", replay.getReasoningContent());
        assertEquals(2, replay.getServerToolCalls().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesImageSearchResultsAndReplaysCallsOnTheNextTurn(boolean streaming)
            throws Exception {
        SearchTransport transport = new SearchTransport();
        ModelCreationContext options =
                ModelCreationContext.builder().apiKey("test").stream(streaming)
                        .enableThinking(false)
                        .option("webSearch", true)
                        .component(HttpTransport.class, transport)
                        .build();
        RuntimeContext session =
                RuntimeContext.builder().userId("user").sessionId("search").build();
        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("assistant")
                        .model(ModelRegistry.resolve("deepseek:deepseek-flash", options))
                        .stateStore(new InMemoryAgentStateStore())
                        .journalEnabled(false)
                        .build()) {
            String image = "https://example.org/query.png";
            List<Msg> input = List.of(new UserMessage(new ImageBlock(new URLSource(image))));
            Msg answer =
                    streaming
                            ? agent.streamEvents(input, session)
                                    .ofType(AgentResultEvent.class)
                                    .map(AgentResultEvent::getResult)
                                    .single()
                                    .block(TIMEOUT)
                            : agent.call(input, session).block(TIMEOUT);
            assertNotNull(answer);
            assertEquals("Match", answer.getTextContent());
            JsonNode request = JSON.readTree(transport.request.getBody());
            assertEquals(streaming, request.path("stream").booleanValue());
            assertEquals(
                    image, request.path("messages").findPath("image_url").path("url").asText());
            assertEquals(
                    JSON.readTree("{\"type\":\"deepseek_web_search\"}"), request.at("/tools/0"));

            JsonNode fields = JSON.readTree("{" + SEARCH_FIELDS + "}");
            JsonNode metadata = JSON.valueToTree(answer.getMetadata());
            assertEquals(
                    fields.get("server_tool_calls"), metadata.get("deepseek.server_tool_calls"));
            assertEquals(fields.get("annotations"), metadata.get("deepseek.annotations"));
            assertEquals(
                    JSON.readTree(USAGE).get("server_tool_use"),
                    metadata.get("deepseek.server_tool_use"));

            agent.call("Where was it found?", session).block(TIMEOUT);
            JsonNode history = JSON.readTree(transport.request.getBody()).path("messages");
            JsonNode assistant = history.findParent("server_tool_calls");
            assertNotNull(assistant);
            assertEquals("assistant", assistant.path("role").asText());
            assertEquals(fields.get("server_tool_calls"), assistant.get("server_tool_calls"));
            assertFalse(assistant.has("annotations"));

            var otherEndpoint =
                    GenerateOptions.builder()
                            .modelName("deepseek-flash")
                            .baseUrl("https://other.example.org")
                            .build();
            var outbound = new DeepSeekFormatter().format(List.of(answer), otherEndpoint).get(0);
            assertNull(outbound.getServerToolCalls());
            assertEquals("Match", outbound.getContent());
            assertNotNull(answer.getMetadata().get(DeepSeekFormatter.SERVER_TOOL_CALLS));
        }
    }

    private static final class SearchTransport implements HttpTransport {
        private HttpRequest request;

        @Override
        public HttpResponse execute(HttpRequest request) {
            this.request = request;
            String response =
                    """
                    {"id":"answer","object":"chat.completion","choices":[{"index":0,
                     "message":{"role":"assistant","content":"Match",%s},"finish_reason":"stop"}],"usage":%s}
                    """
                            .formatted(SEARCH_FIELDS, USAGE);
            return HttpResponse.builder().statusCode(200).body(response).build();
        }

        @Override
        public Flux<String> stream(HttpRequest request) {
            this.request = request;
            return Flux.just(
                    """
                    {"id":"answer","object":"chat.completion.chunk","choices":[{"index":0,
                     "delta":{"role":"assistant","content":"Match"}}]}
                    """,
                    """
                    {"id":"answer","object":"chat.completion.chunk","choices":[{"index":0,
                     "delta":{%s},"finish_reason":"stop"}]}
                    """
                            .formatted(SEARCH_FIELDS),
                    """
                    {"id":"answer","object":"chat.completion.chunk","choices":[],"usage":%s}
                    """
                            .formatted(USAGE),
                    "[DONE]");
        }

        @Override
        public void close() {}
    }
}
