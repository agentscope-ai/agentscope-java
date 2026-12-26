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
package io.agentscope.extensions.model.openai.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.URLSource;
import io.agentscope.extensions.model.openai.OpenAIClient;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

class OpenAIMultiModalToolTest {

    private OpenAIClient client;
    private OpenAIMultiModalTool tool;

    @BeforeEach
    void setUp() {
        client = mock(OpenAIClient.class);
        tool = new OpenAIMultiModalTool(client);
    }

    private void verifyImageRequest(Map<String, Object> expected) {
        verify(client).callApi(any(), any(), eq("/v1/images/generations"), eq(expected));
    }

    @Test
    void defaultImageRequestUsesGptImageAndReadsBase64() {
        when(client.callApi(any(), any(), eq("/v1/images/generations"), any()))
                .thenAnswer(
                        invocation -> {
                            assertFalse(Schedulers.isInNonBlockingThread());
                            return "{\"data\":[{\"b64_json\":\"aW1n\"}]}";
                        });

        var result =
                tool.openaiTextToImage("cat", null, null, null, null, null)
                        .subscribeOn(Schedulers.parallel())
                        .block();

        verifyImageRequest(
                Map.of(
                        "prompt",
                        "cat",
                        "model",
                        "gpt-image-2.6-flare",
                        "n",
                        1,
                        "size",
                        "1024x1024"));
        assertEquals(
                List.of(new ImageBlock(new Base64Source("image/png", "aW1n"))), result.getOutput());
    }

    @ParameterizedTest
    @ValueSource(strings = {"url", "b64_json"})
    void gptImageOmitsResponseFormatAndPreservesReturnedImageOrder(String format) {
        when(client.callApi(any(), any(), eq("/v1/images/generations"), any()))
                .thenReturn(
                        """
                        {"output_format":"webp","data":[{"b64_json":"aW1n"},
                         {"b64_json":"", "url":"https://example.com/second.webp"}]}
                        """);

        var result =
                tool.openaiTextToImage(
                                "cat", "gpt-image-2.6-sunburst", 2, "1536x1024", "high", format)
                        .block();

        verifyImageRequest(
                Map.of(
                        "prompt",
                        "cat",
                        "model",
                        "gpt-image-2.6-sunburst",
                        "n",
                        2,
                        "size",
                        "1536x1024",
                        "quality",
                        "high"));
        assertEquals(
                List.of(
                        new ImageBlock(new Base64Source("image/webp", "aW1n")),
                        new ImageBlock(new URLSource("https://example.com/second.webp"))),
                result.getOutput());
    }

    @ParameterizedTest
    @CsvSource({"standard,medium", "hd,high"})
    void legacyQualityNamesWorkWithTheNewDefault(String quality, String expected) {
        when(client.callApi(any(), any(), eq("/v1/images/generations"), any()))
                .thenReturn("{\"data\":[{\"b64_json\":\"aW1n\"}]}");
        tool.openaiTextToImage("cat", " ", null, " ", quality, "url").block();
        verifyImageRequest(
                Map.of(
                        "prompt",
                        "cat",
                        "model",
                        "gpt-image-2.6-flare",
                        "n",
                        1,
                        "size",
                        "1024x1024",
                        "quality",
                        expected));
    }

    @Test
    void compatibleEndpointCanReturnBase64DespiteRequestingUrls() {
        when(client.callApi(any(), any(), eq("/v1/images/generations"), any()))
                .thenReturn("{\"data\":[{\"url\":null,\"b64_json\":\"aW1n\"}]}");
        var result = tool.openaiTextToImage("cat", "custom", null, null, null, "url").block();
        assertEquals(
                List.of(new ImageBlock(new Base64Source("image/png", "aW1n"))), result.getOutput());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"{}", "{\"data\":[]}", "{\"data\":[{\"b64_json\":\" \",\"url\":\"\"}]}"})
    void missingImageContentReturnsToolError(String body) {
        when(client.callApi(any(), any(), eq("/v1/images/generations"), any())).thenReturn(body);
        var result = tool.openaiTextToImage("cat", null, null, null, null, null).block();
        assertEquals(ToolResultState.ERROR, result.getState());
    }

    @Test
    void testTextToImage_Url() {
        String prompt = "A cute cat";
        String jsonResponse = "{\"data\": [{\"url\": \"https://example.com/cat.png\"}]}";

        when(client.callApi(any(), any(), eq("/v1/images/generations"), any()))
                .thenReturn(jsonResponse);

        Mono<ToolResultBlock> resultMono =
                tool.openaiTextToImage(prompt, "dall-e-3", 1, "1024x1024", "standard", "url");
        ToolResultBlock result = resultMono.block();

        verifyImageRequest(
                Map.of(
                        "prompt",
                        prompt,
                        "model",
                        "dall-e-3",
                        "n",
                        1,
                        "size",
                        "1024x1024",
                        "quality",
                        "standard",
                        "response_format",
                        "url"));
        assertNotNull(result);
        List<ContentBlock> content = result.getOutput();
        assertNotNull(content);
        assertEquals(1, content.size());
        assertTrue(content.get(0) instanceof ImageBlock);
        ImageBlock image = (ImageBlock) content.get(0);
        assertTrue(image.getSource() instanceof URLSource);
        assertEquals("https://example.com/cat.png", ((URLSource) image.getSource()).getUrl());
    }

    @Test
    void testImageToText_usesCustomDefaultModel() {
        String imageUrl = "https://example.com/image.png";
        String jsonResponse =
                "{\"choices\": [{\"message\": {\"content\": \"A cat sitting on a mat.\"}}]}";

        when(client.callApi(
                        any(),
                        any(),
                        eq("/v1/chat/completions"),
                        argThat(
                                req -> {
                                    @SuppressWarnings("unchecked")
                                    java.util.Map<String, Object> map =
                                            (java.util.Map<String, Object>) req;
                                    return "my-custom-vision-model".equals(map.get("model"));
                                })))
                .thenReturn(jsonResponse);

        OpenAIMultiModalTool toolWithCustomModel =
                new OpenAIMultiModalTool(client, "my-custom-vision-model");

        Mono<ToolResultBlock> resultMono =
                toolWithCustomModel.openaiImageToText(imageUrl, null, null, null);
        ToolResultBlock result = resultMono.block();

        assertNotNull(result);
    }

    @Test
    void testConstructor_rejectsBlankDefaultModelName() {
        assertThrows(
                IllegalArgumentException.class, () -> new OpenAIMultiModalTool("key", null, ""));
        assertThrows(
                IllegalArgumentException.class, () -> new OpenAIMultiModalTool("key", null, null));
    }
}
