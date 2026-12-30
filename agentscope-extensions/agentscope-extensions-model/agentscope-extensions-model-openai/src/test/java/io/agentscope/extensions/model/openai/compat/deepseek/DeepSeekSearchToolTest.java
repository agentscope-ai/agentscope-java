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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekSearchTool.Image;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekSearchTool.Region;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

class DeepSeekSearchToolTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final FakeTransport transport = new FakeTransport();
    private final DeepSeekSearchTool search = new DeepSeekSearchTool("fake-key", null, transport);

    @Test
    void textSearchUsesDeepSeekEndpointAndPreservesOptions() throws Exception {
        transport.body =
                """
                {"type":"text","results":[{"url":"https://example.org","title":"Guide",
                  "summary":"Summary","content":"Full text","date":null}]}
                """;
        var request = search.search(null, "guide", null, 1, true, "Find a guide", "192.0.2.3");
        assertNull(transport.request);
        var result = request.subscribeOn(Schedulers.parallel()).block();

        assertEquals("https://api.deepseek.com/v1/tools/search", transport.request.getUrl());
        assertEquals("POST", transport.request.getMethod());
        assertEquals("Bearer fake-key", transport.request.getHeaders().get("Authorization"));
        assertEquals("application/json", transport.request.getHeaders().get("Content-Type"));
        assertEquals(
                JSON.readTree(
                        """
                        {"type":"text","query":"guide","count":1,"need_content":true,
                         "ori_question":"Find a guide","localization":"192.0.2.3"}
                        """),
                JSON.readTree(transport.request.getBody()));
        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals("Guide\nhttps://example.org\nSummary", text(result.getOutput().get(0)));
        assertEquals("Full text", text(result.getOutput().get(1)));
    }

    @Test
    void imageSearchKeepsTemporaryLinksAndOrderedContent() throws Exception {
        transport.body =
                """
                {"type":"text_to_image","results":[
                  {"title":"Photo","url":"https://example.org/source","snippet":"A panda",
                   "image":{"url":"https://images.example.org/full","thumbnail_url":"https://images.example.org/small"},
                   "content":[{"type":"text","text":"Before"},{"type":"image","img_url":"https://example.org/photo.jpg"},{"type":"text","text":"After"}]},
                  {"title":"Another","image":{"url":null,"thumbnail_url":"https://images.example.org/other"}},
                  {"title":"Missing","image":{"url":null,"thumbnail_url":null,"originurl":"file:///not-a-remote-image"}}]}
                """;
        var result = search.search("text_to_image", "panda", null, 50, true).block();
        assertEquals(
                JSON.readTree(
                        """
                        {"type":"text_to_image","query":"panda","count":50,"need_content":true}
                        """),
                JSON.readTree(transport.request.getBody()));
        assertEquals(JSON.readTree(transport.body), JSON.valueToTree(result.getMetadata()));
        List<ContentBlock> output = result.getOutput();
        assertEquals(8, output.size());
        assertEquals("Photo\nhttps://example.org/source\nA panda", text(output.get(0)));
        assertEquals("https://images.example.org/full", url(output.get(1)));
        assertEquals("Before", text(output.get(2)));
        assertEquals("https://example.org/photo.jpg", url(output.get(3)));
        assertEquals("After", text(output.get(4)));
        assertEquals("https://images.example.org/other", url(output.get(6)));
        assertEquals("Missing", text(output.get(7)));
    }

    @Test
    void toolkitConvertsImageAndRelativeCropCoordinates() throws Exception {
        var toolkit = new Toolkit();
        toolkit.registerTool(search);
        var schema = toolkit.getToolSchemas().get(0);
        assertEquals("deepseek_search", schema.getName());
        JsonNode parameters = JSON.valueToTree(schema.getParameters());
        JsonNode region = parameters.at("/properties/image/properties/region/properties");
        assertEquals("number", region.at("/x_min/type").asText());
        assertFalse(region.has("xMin"));
        Map<String, Object> input =
                Map.of(
                        "type",
                        "image_to_image",
                        "query",
                        "panda",
                        "count",
                        2,
                        "image",
                        Map.of(
                                "url",
                                "https://example.org/panda.jpg",
                                "region",
                                Map.of("x_min", 0.25, "y_min", 0.1, "x_max", 0.75, "y_max", 0.9)));
        var call =
                ToolUseBlock.builder().id("search-1").name("deepseek_search").input(input).build();
        var result =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(call).input(input).build())
                        .block();
        assertEquals(
                ToolResultState.SUCCESS, result.getState(), () -> result.getOutput().toString());
        assertEquals(JSON.valueToTree(input), JSON.readTree(transport.request.getBody()));
        assertEquals(List.of(), result.getMetadata().get("results"));
        assertEquals("No results.", text(result.getOutput().get(0)));
    }

    @Test
    void imageSearchAcceptsBareBase64WithoutQueryAndPartialCrop() throws Exception {
        var tool = new DeepSeekSearchTool("fake-key", "https://proxy.example.org/v1/", transport);
        var image = new Image(null, "YWJj", new Region(null, null, 0.7, null));
        var result = tool.search("image_to_image", null, image, null, null).block();
        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals("https://proxy.example.org/v1/tools/search", transport.request.getUrl());
        assertEquals(
                JSON.readTree(
                        """
                        {"type":"image_to_image","image":{"base64":"YWJj","region":{"x_max":0.7}}}
                        """),
                JSON.readTree(transport.request.getBody()));
    }

    @Test
    void invalidArgumentsFailBeforeSending() {
        assertThrows(
                IllegalArgumentException.class, () -> new DeepSeekSearchTool(" ", null, transport));
        var image = new Image("https://example.org/photo.png", null, null);
        invalid("unknown", "abc", null, 1);
        invalid("text", "a", null, 0);
        invalid("text", "a", null, 51);
        invalid("text", "a".repeat(10001), null, 1);
        invalid("text_to_image", " ", null, 1);
        invalid("text_to_image", "a", image, 1);
        invalid("image_to_image", null, null, 1);
        invalid("image_to_image", " ", image, 1);
        invalid("image_to_image", null, new Image(image.url(), "YWJj", null), 1);
        invalid("image_to_image", null, new Image(null, null, null), 1);
        invalid("image_to_image", null, new Image("https://user:pass@example.org", null, null), 1);
        invalid("image_to_image", null, new Image("file:///local.png", null, null), 1);
        invalid("image_to_image", null, new Image(null, "data:image/png;base64,YWJj", null), 1);
        invalid(
                "image_to_image",
                null,
                new Image(image.url(), null, new Region(0.5, 0.0, 0.5, 1.0)),
                1);
        invalid(
                "image_to_image",
                null,
                new Image(image.url(), null, new Region(null, -0.2, null, null)),
                1);
        assertNull(transport.request);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not JSON", "{}", "{\"type\":\"text\",\"results\":[null]}"})
    void malformedResponseIsNotAnEmptySearch(String body) {
        transport.body = body;
        var result = search.search("text", "panda", null, 1, false).block();
        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals(
                "upstream_error", result.getMetadata().get(ToolResultBlock.METADATA_ERROR_KIND));
    }

    @Test
    void rateLimitIsRetriableWithoutExposingServerBody() {
        transport.status = 429;
        transport.body = "{\"error\":{\"message\":\"secret\"}}";
        var result = search.search("text", "panda", null, 1, false).block();
        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals("rate_limited", result.getMetadata().get(ToolResultBlock.METADATA_ERROR_KIND));
        assertEquals(true, result.getMetadata().get(ToolResultBlock.METADATA_RETRIABLE));
        assertTrue(text(result.getOutput().get(0)).contains("429"));
        assertFalse(text(result.getOutput().get(0)).contains("secret"));
    }

    private void invalid(String type, String query, Image image, int count) {
        var result = search.search(type, query, image, count, false).block();
        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals(
                "invalid_argument", result.getMetadata().get(ToolResultBlock.METADATA_ERROR_KIND));
    }

    private static String url(ContentBlock block) {
        return assertInstanceOf(
                        URLSource.class, assertInstanceOf(ImageBlock.class, block).getSource())
                .getUrl();
    }

    private static String text(ContentBlock block) {
        return assertInstanceOf(TextBlock.class, block).getText();
    }

    private static final class FakeTransport implements HttpTransport {
        private HttpRequest request;
        private String body = "{\"type\":\"image_to_image\",\"results\":[]}";
        private int status = 200;

        @Override
        public HttpResponse execute(HttpRequest request) {
            assertFalse(Schedulers.isInNonBlockingThread());
            this.request = request;
            return HttpResponse.builder().statusCode(status).body(body).build();
        }

        @Override
        public Flux<String> stream(HttpRequest request) {
            throw new AssertionError("Search must not stream");
        }

        @Override
        public void close() {}
    }
}
