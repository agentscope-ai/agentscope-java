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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.fail;

import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekSearchTool.Image;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

class DeepSeekImageDeduplicationTest {

    private static final String CDN = "https://search-image.deepseeksvc.com/";

    @ParameterizedTest
    @ValueSource(strings = {"text_to_image", "image_to_image"})
    void keepsFirstMatchAndDistinctResultsInEachSearch(String type) {
        var first = item("first", CDN + "red");
        var other = item("other", CDN + "blue");
        var all = List.of(first, item("copy", CDN + "near-red"), other);
        var tool =
                tool(type, all)
                        .withImageDeduplication(DeepSeekImageDeduplicationTest::loadThumbnail);
        Image image =
                type.equals("image_to_image")
                        ? new Image("https://example.org/query", null, null)
                        : null;

        for (int i = 0; i < 2; i++) {
            var result = tool.search(type, "photo", image, 3, true).block();
            assertEquals(ToolResultState.SUCCESS, result.getState());
            assertEquals(List.of(first, other), result.getMetadata().get("results"));
            assertEquals(all, result.getMetadata().get("raw_results"));
            assertEquals(
                    List.of(
                            TextBlock.builder().text("first").build(),
                            new ImageBlock(new URLSource("https://example.org/first")),
                            TextBlock.builder().text("Details of first").build(),
                            TextBlock.builder().text("other").build(),
                            new ImageBlock(new URLSource("https://example.org/other")),
                            TextBlock.builder().text("Details of other").build()),
                    result.getOutput());
        }
    }

    @Test
    void matchesAWebPThumbnailAndAResizedPng() {
        var first = item("webp", CDN + "tiny");
        var tool =
                tool("text_to_image", List.of(first, item("png", CDN + "red")))
                        .withImageDeduplication(DeepSeekImageDeduplicationTest::loadThumbnail);
        var result = tool.search("text_to_image", "photo", null, 2, false).block();
        assertEquals(List.of(first), result.getMetadata().get("results"));
    }

    @Test
    void enablingDeduplicationLeavesOriginalToolUnchanged() {
        var all = List.of(item("first", CDN + "red"), item("copy", CDN + "red"));
        var original = tool("text_to_image", all);
        assertNotSame(original, original.withImageDeduplication());
        var result = original.search("text_to_image", "photo", null, 2, true).block();
        assertEquals(Map.of("type", "text_to_image", "results", all), result.getMetadata());
        assertEquals(6, result.getOutput().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"text", "text_to_image"})
    void skipsThumbnailsForTextSearchAndSingleImage(String type) {
        var first = item("first", CDN + "red");
        var all = type.equals("text") ? List.of(first, item("copy", CDN + "red")) : List.of(first);
        var tool = tool(type, all).withImageDeduplication(uri -> fail("Unexpected fetch " + uri));
        var result = tool.search(type, "photo", null, 2, true).block();
        assertEquals(Map.of("type", type, "results", all), result.getMetadata());
    }

    @Test
    void retainsUnavailableThumbnailsAndStillFiltersLaterMatches() {
        var all =
                List.of(
                        Map.of("image", Map.of("url", CDN + "full")),
                        item("foreign", "https://search-image.deepseeksvc.com.example.org/unsafe"),
                        item("insecure", "http://search-image.deepseeksvc.com/unsafe"),
                        item("user", "https://user@search-image.deepseeksvc.com/unsafe"),
                        item("port", "https://search-image.deepseeksvc.com:8080/unsafe"),
                        item("broken", CDN + "bad path"),
                        item("unreadable", CDN + "corrupt"),
                        item("failed", CDN + "failed"),
                        item("first", CDN + "red"),
                        item("copy", CDN + "same-red"));
        var tool =
                tool("text_to_image", all)
                        .withImageDeduplication(DeepSeekImageDeduplicationTest::loadThumbnail);
        var result = tool.search("text_to_image", "photo", null, all.size(), true).block();
        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals(all.subList(0, all.size() - 1), result.getMetadata().get("results"));
        assertEquals(all, result.getMetadata().get("raw_results"));
    }

    private static Map<String, Object> item(String title, String thumbnail) {
        return Map.of(
                "title",
                title,
                "image",
                Map.of("url", "https://example.org/" + title, "thumbnail_url", thumbnail),
                "content",
                "Details of " + title);
    }

    private static byte[] loadThumbnail(URI uri) throws IOException {
        return switch (uri.toString()) {
            // Synthetic 1x1 red, lossless WebP.
            case CDN + "tiny" ->
                    HexFormat.of()
                            .parseHex(
                                    "524946461e000000574542505650384c120000002f0000000088fe47ff030000000000000000");
            case CDN + "red", CDN + "same-red" -> png(0xff0000);
            case CDN + "near-red" -> png(0xfd0202);
            case CDN + "blue" -> png(0x0000ff);
            case CDN + "corrupt" -> new byte[] {1, 2, 3};
            case CDN + "failed" -> throw new IOException("Thumbnail unavailable");
            default -> fail("Unexpected fetch " + uri);
        };
    }

    private static byte[] png(int rgb) throws IOException {
        var image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                image.setRGB(x, y, rgb);
            }
        }
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }

    private static DeepSeekSearchTool tool(String type, List<?> results) {
        String body = JsonUtils.getJsonCodec().toJson(Map.of("type", type, "results", results));
        return new DeepSeekSearchTool("fake-key", null, new FakeTransport(body));
    }

    private record FakeTransport(String body) implements HttpTransport {
        @Override
        public HttpResponse execute(HttpRequest request) {
            return HttpResponse.builder().statusCode(200).body(body).build();
        }

        @Override
        public Flux<String> stream(HttpRequest request) {
            throw new AssertionError("Search must not stream");
        }

        @Override
        public void close() {}
    }
}
