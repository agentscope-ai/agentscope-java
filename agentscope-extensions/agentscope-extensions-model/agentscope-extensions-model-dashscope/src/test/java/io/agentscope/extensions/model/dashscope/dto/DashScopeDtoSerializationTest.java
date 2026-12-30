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
package io.agentscope.extensions.model.dashscope.dto;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.util.JsonCodec;
import io.agentscope.core.util.JsonUtils;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests for DashScope DTO serialization and deserialization.
 */
class DashScopeDtoSerializationTest {

    private JsonCodec jsonCodec;

    @BeforeEach
    void setUp() {
        jsonCodec = JsonUtils.getJsonCodec();
    }

    @Test
    void testDashScopeMessageTextContent() throws Exception {
        DashScopeMessage message =
                DashScopeMessage.builder().role("user").content("Hello, world!").build();

        String json = jsonCodec.toJson(message);
        DashScopeMessage deserialized = jsonCodec.fromJson(json, DashScopeMessage.class);

        assertEquals("user", deserialized.getRole());
        assertEquals("Hello, world!", deserialized.getContentAsString());
        assertFalse(deserialized.isMultimodal());
    }

    @Test
    void testDashScopeMessageMultimodalContent() throws Exception {
        List<DashScopeContentPart> parts =
                Arrays.asList(
                        DashScopeContentPart.text("What is in this image?"),
                        DashScopeContentPart.image("https://example.com/image.jpg"));

        DashScopeMessage message = DashScopeMessage.builder().role("user").content(parts).build();

        String json = jsonCodec.toJson(message);
        assertTrue(json.contains("text"));
        assertTrue(json.contains("image"));
    }

    @Test
    void testDashScopeMessageWithToolCalls() throws Exception {
        DashScopeFunction function =
                DashScopeFunction.of("get_weather", "{\"location\":\"Beijing\"}");
        DashScopeToolCall toolCall =
                DashScopeToolCall.builder()
                        .id("call_123")
                        .type("function")
                        .function(function)
                        .build();

        DashScopeMessage message =
                DashScopeMessage.builder()
                        .role("assistant")
                        .content((String) null)
                        .toolCalls(List.of(toolCall))
                        .build();

        String json = jsonCodec.toJson(message);
        assertTrue(json.contains("tool_calls"));
        assertTrue(json.contains("call_123"));
        assertTrue(json.contains("get_weather"));
    }

    @Test
    void testDashScopeToolResultMessage() throws Exception {
        DashScopeMessage message =
                DashScopeMessage.builder()
                        .role("tool")
                        .toolCallId("call_123")
                        .name("get_weather")
                        .content("The weather in Beijing is sunny, 25°C")
                        .build();

        String json = jsonCodec.toJson(message);
        assertTrue(json.contains("tool"));
        assertTrue(json.contains("tool_call_id"));
        assertTrue(json.contains("call_123"));
    }

    @Test
    void testDashScopeContentPartTypes() {
        DashScopeContentPart text = DashScopeContentPart.text("Hello");
        assertEquals("Hello", text.getText());
        assertNull(text.getImage());

        DashScopeContentPart image = DashScopeContentPart.image("http://example.com/img.png");
        assertEquals("http://example.com/img.png", image.getImage());
        assertNull(image.getText());

        DashScopeContentPart audio = DashScopeContentPart.audio("http://example.com/audio.mp3");
        assertEquals("http://example.com/audio.mp3", audio.getAudio());

        DashScopeContentPart video = DashScopeContentPart.video("http://example.com/video.mp4");
        assertEquals("http://example.com/video.mp4", video.getVideoAsString());
    }

    @Test
    void testDashScopeRequestSerialization() throws Exception {
        DashScopeMessage msg =
                DashScopeMessage.builder().role("user").content("Tell me a joke").build();

        DashScopeParameters params =
                DashScopeParameters.builder()
                        .resultFormat("message")
                        .temperature(0.7)
                        .maxTokens(1000)
                        .build();

        DashScopeRequest request =
                DashScopeRequest.builder()
                        .model("dashscope:qwen-plus")
                        .input(DashScopeInput.of(List.of(msg)))
                        .parameters(params)
                        .build();

        String json = jsonCodec.toJson(request);

        assertTrue(json.contains("qwen-plus"));
        assertTrue(json.contains("Tell me a joke"));
        assertTrue(json.contains("temperature"));
        assertTrue(json.contains("result_format"));
    }

    @Test
    void testDashScopeRequestWithTools() throws Exception {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("type", "object");
        Map<String, Object> properties = new HashMap<>();
        Map<String, Object> locationProp = new HashMap<>();
        locationProp.put("type", "string");
        locationProp.put("description", "City name");
        properties.put("location", locationProp);
        parameters.put("properties", properties);
        parameters.put("required", List.of("location"));

        DashScopeToolFunction toolFunction =
                DashScopeToolFunction.builder()
                        .name("get_weather")
                        .description("Get weather information")
                        .parameters(parameters)
                        .build();

        DashScopeTool tool = DashScopeTool.function(toolFunction);

        DashScopeParameters params =
                DashScopeParameters.builder()
                        .resultFormat("message")
                        .tools(List.of(tool))
                        .toolChoice("auto")
                        .build();

        DashScopeRequest request =
                DashScopeRequest.builder()
                        .model("dashscope:qwen-plus")
                        .input(DashScopeInput.of(List.of()))
                        .parameters(params)
                        .build();

        String json = jsonCodec.toJson(request);

        assertTrue(json.contains("tools"));
        assertTrue(json.contains("function"));
        assertTrue(json.contains("get_weather"));
        assertTrue(json.contains("tool_choice"));
    }

    @Test
    void testDashScopeResponseDeserialization() throws Exception {
        String json =
                """
                {
                  "request_id": "req-123",
                  "output": {
                    "choices": [
                      {
                        "message": {
                          "role": "assistant",
                          "content": "Hello! How can I help you?"
                        },
                        "finish_reason": "stop"
                      }
                    ]
                  },
                  "usage": {
                    "input_tokens": 10,
                    "output_tokens": 8,
                    "total_tokens": 18
                  }
                }
                """;

        DashScopeResponse response = jsonCodec.fromJson(json, DashScopeResponse.class);

        assertEquals("req-123", response.getRequestId());
        assertFalse(response.isError());
        assertNotNull(response.getOutput());
        assertNotNull(response.getOutput().getFirstChoice());

        DashScopeChoice choice = response.getOutput().getFirstChoice();
        assertEquals("stop", choice.getFinishReason());
        assertEquals("assistant", choice.getMessage().getRole());
        assertEquals("Hello! How can I help you?", choice.getMessage().getContentAsString());

        DashScopeUsage usage = response.getUsage();
        assertEquals(10, usage.getInputTokens());
        assertEquals(8, usage.getOutputTokens());
    }

    @Test
    void testDashScopeResponseWithToolCalls() throws Exception {
        String json =
                """
                {
                  "request_id": "req-456",
                  "output": {
                    "choices": [
                      {
                        "message": {
                          "role": "assistant",
                          "content": null,
                          "tool_calls": [
                            {
                              "id": "call_abc",
                              "type": "function",
                              "function": {
                                "name": "get_weather",
                                "arguments": "{\\"location\\": \\"Beijing\\"}"
                              }
                            }
                          ]
                        },
                        "finish_reason": "tool_calls"
                      }
                    ]
                  },
                  "usage": {
                    "input_tokens": 20,
                    "output_tokens": 15
                  }
                }
                """;

        DashScopeResponse response = jsonCodec.fromJson(json, DashScopeResponse.class);

        DashScopeMessage message = response.getOutput().getFirstChoice().getMessage();
        assertNull(message.getContentAsString());
        assertNotNull(message.getToolCalls());
        assertEquals(1, message.getToolCalls().size());

        DashScopeToolCall toolCall = message.getToolCalls().get(0);
        assertEquals("call_abc", toolCall.getId());
        assertEquals("function", toolCall.getType());
        assertEquals("get_weather", toolCall.getFunction().getName());
        assertTrue(toolCall.getFunction().getArguments().contains("Beijing"));
    }

    @Test
    void testDashScopeResponseWithThinking() throws Exception {
        String json =
                """
                {
                  "request_id": "req-789",
                  "output": {
                    "choices": [
                      {
                        "message": {
                          "role": "assistant",
                          "reasoning_content": "Let me think about this...",
                          "content": "The answer is 42."
                        },
                        "finish_reason": "stop"
                      }
                    ]
                  }
                }
                """;

        DashScopeResponse response = jsonCodec.fromJson(json, DashScopeResponse.class);

        DashScopeMessage message = response.getOutput().getFirstChoice().getMessage();
        assertEquals("Let me think about this...", message.getReasoningContent());
        assertEquals("The answer is 42.", message.getContentAsString());
    }

    @Test
    void testDashScopeMessageEncryptedContentRoundTrip() {
        String jsonWithBoth =
                """
                {
                  "role": "assistant",
                  "reasoning_content": "Summary",
                  "encrypted_content": " T+/1== ",
                  "content": [{"text": "Answer"}]
                }
                """;
        DashScopeMessage both = jsonCodec.fromJson(jsonWithBoth, DashScopeMessage.class);
        String serializedBoth = jsonCodec.toJson(both);
        assertTrue(serializedBoth.contains("\"reasoning_content\":\"Summary\""), serializedBoth);
        assertTrue(serializedBoth.contains("\"encrypted_content\":\" T+/1== \""), serializedBoth);

        String jsonEncryptedOnly =
                """
                {
                  "role": "assistant",
                  "encrypted_content": "Only+/2=="
                }
                """;
        DashScopeMessage encryptedOnly =
                jsonCodec.fromJson(jsonEncryptedOnly, DashScopeMessage.class);
        String serializedOnly = jsonCodec.toJson(encryptedOnly);
        assertTrue(serializedOnly.contains("\"encrypted_content\":\"Only+/2==\""), serializedOnly);
        assertFalse(serializedOnly.contains("reasoning_content"), serializedOnly);

        String jsonMissing =
                """
                {
                  "role": "assistant",
                  "content": "Answer"
                }
                """;
        String serializedMissing =
                jsonCodec.toJson(jsonCodec.fromJson(jsonMissing, DashScopeMessage.class));
        assertFalse(serializedMissing.contains("encrypted_content"), serializedMissing);

        String jsonNull =
                """
                {
                  "role": "assistant",
                  "encrypted_content": null,
                  "content": "Answer"
                }
                """;
        String serializedNull =
                jsonCodec.toJson(jsonCodec.fromJson(jsonNull, DashScopeMessage.class));
        assertFalse(serializedNull.contains("encrypted_content"), serializedNull);
    }

    @Test
    void testDashScopeMessageEmptyEncryptedContentPreservedInDto() {
        String jsonEmpty =
                """
                {
                  "role": "assistant",
                  "encrypted_content": "",
                  "content": "Answer"
                }
                """;
        DashScopeMessage message = jsonCodec.fromJson(jsonEmpty, DashScopeMessage.class);
        String serialized = jsonCodec.toJson(message);
        assertTrue(serialized.contains("\"encrypted_content\":\"\""), serialized);
    }

    @Test
    void testDashScopeErrorResponse() throws Exception {
        String json =
                """
                {
                  "request_id": "req-err",
                  "code": "InvalidParameter",
                  "message": "Invalid model name"
                }
                """;

        DashScopeResponse response = jsonCodec.fromJson(json, DashScopeResponse.class);

        assertTrue(response.isError());
        assertEquals("InvalidParameter", response.getCode());
        assertEquals("Invalid model name", response.getMessage());
    }

    @Test
    void testDashScopeParametersBuilder() {
        DashScopeParameters params =
                DashScopeParameters.builder()
                        .resultFormat("message")
                        .incrementalOutput(true)
                        .temperature(0.8)
                        .topP(0.95)
                        .maxTokens(2048)
                        .enableThinking(true)
                        .thinkingBudget(500)
                        .seed(42)
                        .frequencyPenalty(0.5)
                        .presencePenalty(0.3)
                        .build();

        assertEquals("message", params.getResultFormat());
        assertTrue(params.getIncrementalOutput());
        assertEquals(0.8, params.getTemperature());
        assertEquals(0.95, params.getTopP());
        assertEquals(2048, params.getMaxTokens());
        assertTrue(params.getEnableThinking());
        assertEquals(500, params.getThinkingBudget());
        assertEquals(42, params.getSeed());
        assertEquals(0.5, params.getFrequencyPenalty());
        assertEquals(0.3, params.getPresencePenalty());
    }

    @Test
    void testDashScopeParametersReasoningEffort() {
        DashScopeParameters params = DashScopeParameters.builder().reasoningEffort("high").build();

        assertEquals("high", params.getReasoningEffort());

        String json = jsonCodec.toJson(params);
        assertTrue(json.contains("\"reasoning_effort\":\"high\""));

        DashScopeParameters deserialized = jsonCodec.fromJson(json, DashScopeParameters.class);
        assertEquals("high", deserialized.getReasoningEffort());

        String emptyJson = jsonCodec.toJson(DashScopeParameters.builder().build());
        assertFalse(emptyJson.contains("reasoning_effort"));
    }

    @Test
    void testDashScopeContentPartWithImagePixels() throws Exception {
        DashScopeContentPart imagePart =
                DashScopeContentPart.builder()
                        .image("https://example.com/image.jpg")
                        .minPixels(256)
                        .maxPixels(1048576)
                        .build();

        String json = jsonCodec.toJson(imagePart);
        assertTrue(json.contains("image"));
        assertTrue(json.contains("min_pixels"));
        assertTrue(json.contains("max_pixels"));

        DashScopeContentPart deserialized = jsonCodec.fromJson(json, DashScopeContentPart.class);
        assertEquals("https://example.com/image.jpg", deserialized.getImage());
        assertEquals(256, deserialized.getMinPixels());
        assertEquals(1048576, deserialized.getMaxPixels());
    }

    @Test
    void testDashScopeContentPartWithVideoParameters() throws Exception {
        DashScopeContentPart videoPart =
                DashScopeContentPart.builder()
                        .video("https://example.com/video.mp4")
                        .fps(2.5f)
                        .maxFrames(32)
                        .minPixels(128)
                        .maxPixels(512000)
                        .totalPixels(8192000)
                        .build();

        String json = jsonCodec.toJson(videoPart);
        assertTrue(json.contains("video"));
        assertTrue(json.contains("fps"));
        assertTrue(json.contains("max_frames"));
        assertTrue(json.contains("min_pixels"));
        assertTrue(json.contains("max_pixels"));
        assertTrue(json.contains("total_pixels"));

        DashScopeContentPart deserialized = jsonCodec.fromJson(json, DashScopeContentPart.class);
        assertEquals("https://example.com/video.mp4", deserialized.getVideoAsString());
        assertEquals(2.5f, deserialized.getFps());
        assertEquals(32, deserialized.getMaxFrames());
        assertEquals(128, deserialized.getMinPixels());
        assertEquals(512000, deserialized.getMaxPixels());
        assertEquals(8192000, deserialized.getTotalPixels());
    }

    @Test
    void testDashScopeContentPartBuilderMethods() {
        DashScopeContentPart part =
                DashScopeContentPart.builder()
                        .text("Hello")
                        .image("https://example.com/image.png")
                        .audio("https://example.com/audio.wav")
                        .video("https://example.com/video.mp4")
                        .fps(2.0f)
                        .maxFrames(16)
                        .minPixels(256)
                        .maxPixels(512000)
                        .totalPixels(8192000)
                        .build();

        assertEquals("Hello", part.getText());
        assertEquals("https://example.com/image.png", part.getImage());
        assertEquals("https://example.com/audio.wav", part.getAudio());
        assertEquals("https://example.com/video.mp4", part.getVideoAsString());
        assertEquals(2.0f, part.getFps());
        assertEquals(16, part.getMaxFrames());
        assertEquals(256, part.getMinPixels());
        assertEquals(512000, part.getMaxPixels());
        assertEquals(8192000, part.getTotalPixels());
    }

    @Test
    void testDashScopeContentPartWithDocUrl() throws Exception {
        DashScopeContentPart part =
                DashScopeContentPart.builder()
                        .docUrl(List.of("https://example.com/report.pdf"))
                        .fileParsingStrategy("text_and_images")
                        .build();

        String json = jsonCodec.toJson(part);
        assertTrue(json.contains("\"type\":\"doc_url\""), json);
        assertTrue(json.contains("\"doc_url\":[\"https://example.com/report.pdf\"]"), json);
        assertTrue(json.contains("\"file_parsing_strategy\":\"text_and_images\""), json);

        DashScopeContentPart deserialized = jsonCodec.fromJson(json, DashScopeContentPart.class);
        assertEquals("doc_url", deserialized.getType());
        assertEquals(List.of("https://example.com/report.pdf"), deserialized.getDocUrl());
        assertEquals("text_and_images", deserialized.getFileParsingStrategy());
    }

    @Test
    void testDashScopeContentPartWithoutDocUrlOmitsType() {
        String json = jsonCodec.toJson(DashScopeContentPart.text("Hello"));

        assertFalse(json.contains("\"type\""), json);
        assertFalse(json.contains("doc_url"), json);
    }

    @Test
    void testDashScopeSkillSerialization() throws Exception {
        DashScopeSkill skill = DashScopeSkill.pptTemplate(DashScopeSkill.TEMPLATE_NEWS);

        String json = jsonCodec.toJson(skill);
        assertTrue(json.contains("\"type\":\"ppt\""), json);
        assertTrue(json.contains("\"mode\":\"general\""), json);
        assertTrue(json.contains("\"template_id\":\"news_01\""), json);

        DashScopeSkill deserialized = jsonCodec.fromJson(json, DashScopeSkill.class);
        assertEquals("ppt", deserialized.getType());
        assertEquals("general", deserialized.getMode());
        assertEquals("news_01", deserialized.getTemplateId());
    }

    @Test
    void testDashScopeParametersSkill() {
        DashScopeParameters params =
                DashScopeParameters.builder().skill(List.of(DashScopeSkill.pptCreative())).build();

        String json = jsonCodec.toJson(params);
        assertTrue(json.contains("\"skill\":[{\"type\":\"ppt\",\"mode\":\"creative\"}]"), json);

        DashScopeParameters deserialized = jsonCodec.fromJson(json, DashScopeParameters.class);
        assertEquals(1, deserialized.getSkill().size());
        assertEquals("creative", deserialized.getSkill().get(0).getMode());

        String emptyJson = jsonCodec.toJson(DashScopeParameters.builder().build());
        assertFalse(emptyJson.contains("\"skill\""), emptyJson);
    }

    @Test
    void testDashScopeSkillValidation() {
        assertThrows(
                IllegalArgumentException.class, () -> DashScopeSkill.builder().type("pdf").build());
        assertThrows(
                IllegalArgumentException.class,
                () -> DashScopeSkill.builder().type("ppt").mode("fancy").build());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        DashScopeSkill.builder()
                                .type("ppt")
                                .mode("creative")
                                .templateId("news_01")
                                .build());

        // Creative mode without a template and template mode with one are both valid.
        assertEquals("ppt", DashScopeSkill.pptCreative().getType());
        assertNull(DashScopeSkill.pptCreative().getTemplateId());
        assertEquals("news_01", DashScopeSkill.pptTemplate("news_01").getTemplateId());
    }

    @Test
    void testDashScopeContentPartNullParameters() {
        DashScopeContentPart part =
                DashScopeContentPart.builder().image("https://example.com/image.png").build();

        assertEquals("https://example.com/image.png", part.getImage());
        assertNull(part.getFps());
        assertNull(part.getMaxFrames());
        assertNull(part.getMinPixels());
        assertNull(part.getMaxPixels());
        assertNull(part.getTotalPixels());
    }
}
