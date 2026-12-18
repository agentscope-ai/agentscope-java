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
package io.agentscope.extensions.model.gemini.interactions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.genai.gaos.models.interactions.CreateModelInteraction;
import com.google.genai.gaos.models.interactions.Function;
import com.google.genai.gaos.models.interactions.FunctionCallStep;
import com.google.genai.gaos.models.interactions.FunctionResultStep;
import com.google.genai.gaos.models.interactions.GenerationConfig;
import com.google.genai.gaos.models.interactions.ImageContent;
import com.google.genai.gaos.models.interactions.ModelOutputStep;
import com.google.genai.gaos.models.interactions.Step;
import com.google.genai.gaos.models.interactions.TextContent;
import com.google.genai.gaos.models.interactions.ThinkingLevel;
import com.google.genai.gaos.models.interactions.ThinkingSummaries;
import com.google.genai.gaos.models.interactions.ThoughtStep;
import com.google.genai.gaos.models.interactions.ToolChoiceType;
import com.google.genai.gaos.models.interactions.UserInputStep;
import com.google.genai.gaos.models.operations.CreateInteractionRequest;
import com.google.genai.gaos.utils.JSON;
import io.agentscope.core.formatter.JsonSchema;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("unit")
class InteractionsRequestMapperTest {

    private static final String MODEL = "gemini-2.5-flash";

    @Test
    void testMapsStatelessFlagsAndGenerationConfig() {
        GenerateOptions opts =
                GenerateOptions.builder().modelName("gemini-2.5-pro").stream(false)
                        .temperature(0.25)
                        .topP(0.9)
                        .maxTokens(2048)
                        .seed(42L)
                        .reasoningEffort("HIGH")
                        .includeThoughts(true)
                        .toolChoice(new ToolChoice.Specific("lookup"))
                        .build();

        ToolSchema lookup =
                ToolSchema.builder()
                        .name("lookup")
                        .description("Lookup record")
                        .parameters(
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of("q", Map.of("type", "string"))))
                        .build();

        CreateModelInteraction body =
                InteractionsRequestMapper.mapRequest(
                        List.of(userMsg("hello")),
                        List.of(lookup),
                        opts,
                        MODEL,
                        "key-1",
                        "https://example.com",
                        true);
        CreateInteractionRequest req = InteractionsRequestMapper.wrapStatelessRequest(body);

        assertFalse(req.automaticContinuation().orElseThrow());
        assertFalse(body.store().orElseThrow());
        assertFalse(body.stream().orElseThrow());
        assertEquals("gemini-2.5-pro", body.model().orElseThrow().value());

        GenerationConfig cfg = body.generationConfig().orElseThrow();
        assertEquals(0.25f, cfg.temperature().orElseThrow());
        assertEquals(0.9f, cfg.topP().orElseThrow());
        assertEquals(2048, cfg.maxOutputTokens().orElseThrow());
        assertEquals(42, cfg.seed().orElseThrow());
        assertEquals(ThinkingLevel.HIGH, cfg.thinkingLevel().orElseThrow());
        assertEquals(ThinkingSummaries.AUTO, cfg.thinkingSummaries().orElseThrow());

        var allowed =
                cfg.toolChoice()
                        .orElseThrow()
                        .toolChoiceConfig()
                        .orElseThrow()
                        .allowedTools()
                        .orElseThrow();
        assertEquals(ToolChoiceType.ANY, allowed.mode().orElseThrow());
        assertEquals(List.of("lookup"), allowed.tools().orElseThrow());

        Function fn = assertInstanceOf(Function.class, body.tools().orElseThrow().get(0));
        assertEquals("lookup", fn.name().orElseThrow());
        assertEquals("Lookup record", fn.description().orElseThrow());
    }

    @Test
    void testMapsAllReasoningEffortsAndToolChoices() {
        for (Map.Entry<String, ThinkingLevel> entry :
                Map.of(
                                "minimal", ThinkingLevel.MINIMAL,
                                "low", ThinkingLevel.LOW,
                                "medium", ThinkingLevel.MEDIUM,
                                "high", ThinkingLevel.HIGH,
                                "xhigh", ThinkingLevel.XHIGH)
                        .entrySet()) {
            CreateModelInteraction body =
                    InteractionsRequestMapper.mapRequest(
                            List.of(userMsg("hi")),
                            List.of(),
                            GenerateOptions.builder()
                                    .reasoningEffort(entry.getKey())
                                    .includeThoughts(false)
                                    .build(),
                            MODEL,
                            null,
                            null,
                            true);
            assertEquals(
                    entry.getValue(),
                    body.generationConfig().orElseThrow().thinkingLevel().orElseThrow());
            assertEquals(
                    ThinkingSummaries.NONE,
                    body.generationConfig().orElseThrow().thinkingSummaries().orElseThrow());
        }

        assertEquals(
                ToolChoiceType.AUTO,
                InteractionsRequestMapper.mapRequest(
                                List.of(userMsg("hi")),
                                List.of(),
                                GenerateOptions.builder().toolChoice(new ToolChoice.Auto()).build(),
                                MODEL,
                                null,
                                null,
                                true)
                        .generationConfig()
                        .orElseThrow()
                        .toolChoice()
                        .orElseThrow()
                        .toolChoiceType()
                        .orElseThrow());
        assertEquals(
                ToolChoiceType.NONE,
                InteractionsRequestMapper.mapRequest(
                                List.of(userMsg("hi")),
                                List.of(),
                                GenerateOptions.builder().toolChoice(new ToolChoice.None()).build(),
                                MODEL,
                                null,
                                null,
                                true)
                        .generationConfig()
                        .orElseThrow()
                        .toolChoice()
                        .orElseThrow()
                        .toolChoiceType()
                        .orElseThrow());
        assertEquals(
                ToolChoiceType.ANY,
                InteractionsRequestMapper.mapRequest(
                                List.of(userMsg("hi")),
                                List.of(),
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Required())
                                        .build(),
                                MODEL,
                                null,
                                null,
                                true)
                        .generationConfig()
                        .orElseThrow()
                        .toolChoice()
                        .orElseThrow()
                        .toolChoiceType()
                        .orElseThrow());
    }

    @Test
    void testStructuredOutputJsonSerializationWireShape() throws Exception {
        Map<String, Object> schemaMap =
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of("answer", Map.of("type", "string")),
                        "required",
                        List.of("answer"));

        CreateModelInteraction body =
                InteractionsRequestMapper.mapRequest(
                        List.of(userMsg("extract")),
                        List.of(),
                        GenerateOptions.builder()
                                .responseFormat(
                                        ResponseFormat.jsonSchema(
                                                JsonSchema.builder()
                                                        .name("Answer")
                                                        .schema(schemaMap)
                                                        .build()))
                                .build(),
                        MODEL,
                        null,
                        null,
                        false);

        String json = JSON.getMapper().writeValueAsString(body);
        JsonNode root = JSON.getMapper().readTree(json);
        assertFalse(root.has("response_mime_type"), "Must not set top-level response_mime_type");
        assertTrue(root.has("response_format"));
        JsonNode rf = root.get("response_format");
        assertEquals("text", rf.get("type").asText());
        assertEquals("application/json", rf.get("mime_type").asText());
        assertEquals("object", rf.get("schema").get("type").asText());
        assertTrue(rf.get("schema").get("properties").has("answer"));

        CreateModelInteraction jsonObjBody =
                InteractionsRequestMapper.mapRequest(
                        List.of(userMsg("json")),
                        List.of(),
                        GenerateOptions.builder()
                                .responseFormat(ResponseFormat.jsonObject())
                                .build(),
                        MODEL,
                        null,
                        null,
                        false);
        JsonNode jsonObjNode =
                JSON.getMapper().readTree(JSON.getMapper().writeValueAsString(jsonObjBody));
        assertEquals(
                "application/json", jsonObjNode.get("response_format").get("mime_type").asText());

        CreateModelInteraction textBody =
                InteractionsRequestMapper.mapRequest(
                        List.of(userMsg("text")),
                        List.of(),
                        GenerateOptions.builder().responseFormat(ResponseFormat.text()).build(),
                        MODEL,
                        null,
                        null,
                        false);
        assertTrue(textBody.responseFormat().isEmpty());
    }

    @Test
    void testLeadingAndMidConversationSystemMessages() {
        Msg leadingSys = Msg.builder().role(MsgRole.SYSTEM).textContent("System rule 1").build();
        Msg leadingSys2 = Msg.builder().role(MsgRole.SYSTEM).textContent("System rule 2").build();
        Msg user1 =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Question").build(),
                                        ImageBlock.builder()
                                                .source(
                                                        Base64Source.builder()
                                                                .mediaType("image/png")
                                                                .data("aGVsbG8=")
                                                                .build())
                                                .build()))
                        .build();
        Msg midSys = Msg.builder().role(MsgRole.SYSTEM).textContent("Injected reminder").build();
        Msg user2 = userMsg("Next question");

        CreateModelInteraction body =
                InteractionsRequestMapper.mapRequest(
                        List.of(leadingSys, leadingSys2, user1, midSys, user2),
                        List.of(),
                        GenerateOptions.builder().build(),
                        MODEL,
                        null,
                        null,
                        false);

        assertEquals("System rule 1\n\nSystem rule 2", body.systemInstruction().orElseThrow());
        List<Step> steps = body.input().orElseThrow().arrayOfStep().orElseThrow();
        assertEquals(3, steps.size());

        UserInputStep user1Step = assertInstanceOf(UserInputStep.class, steps.get(0));
        assertInstanceOf(ImageContent.class, user1Step.content().orElseThrow().get(1));

        UserInputStep midSysStep = assertInstanceOf(UserInputStep.class, steps.get(1));
        assertEquals(
                "Injected reminder",
                assertInstanceOf(TextContent.class, midSysStep.content().orElseThrow().get(0))
                        .text()
                        .orElseThrow());
        assertInstanceOf(UserInputStep.class, steps.get(2));
    }

    @Test
    void testThinkingSignatureToolUseAndMultimodalToolResultRoundTrip() {
        ThinkingBlock signedWithAndWithoutSummary =
                ThinkingBlock.builder()
                        .thinking("summarized thought")
                        .metadata(
                                Map.of(
                                        GeminiInteractionsConstants.METADATA_THOUGHTS,
                                        List.of(
                                                Map.of(
                                                        GeminiInteractionsConstants
                                                                .THOUGHT_SIGNATURE_KEY,
                                                        "sig_1",
                                                        GeminiInteractionsConstants
                                                                .THOUGHT_SUMMARY_KEY,
                                                        "summarized thought"),
                                                Map.of(
                                                        GeminiInteractionsConstants
                                                                .THOUGHT_SIGNATURE_KEY,
                                                        "sig_only"))))
                        .build();
        ThinkingBlock unsignedThinking =
                ThinkingBlock.builder().thinking("legacy unsigned text").build();

        ToolUseBlock jsonOnlyArgsTool =
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("fetch")
                        .content("{\"city\":\"Tokyo\"}")
                        .build();
        ToolUseBlock zeroArgTool = ToolUseBlock.builder().id("call_2").name("ping").build();

        Msg assistant =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        unsignedThinking,
                                        signedWithAndWithoutSummary,
                                        TextBlock.builder().text("Calling tools").build(),
                                        jsonOnlyArgsTool,
                                        zeroArgTool))
                        .build();

        Msg toolResults =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.of(
                                                "call_1",
                                                "fetch",
                                                List.of(
                                                        TextBlock.builder().text("sunny").build(),
                                                        ImageBlock.builder()
                                                                .source(
                                                                        Base64Source.builder()
                                                                                .mediaType(
                                                                                        "image/png")
                                                                                .data("aW1n")
                                                                                .build())
                                                                .build())),
                                        ToolResultBlock.builder()
                                                .id("call_2")
                                                .name("ping")
                                                .output(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("timeout")
                                                                        .build()))
                                                .state(ToolResultState.ERROR)
                                                .build()))
                        .build();

        CreateModelInteraction body =
                InteractionsRequestMapper.mapRequest(
                        List.of(userMsg("Start"), assistant, toolResults),
                        List.of(),
                        GenerateOptions.builder().build(),
                        MODEL,
                        null,
                        null,
                        false);

        List<Step> steps = body.input().orElseThrow().arrayOfStep().orElseThrow();
        assertEquals(8, steps.size());

        ThoughtStep thought1 = assertInstanceOf(ThoughtStep.class, steps.get(1));
        assertEquals("sig_1", thought1.signature().orElseThrow());
        assertEquals(1, thought1.summary().orElseThrow().size());

        ThoughtStep thought2 = assertInstanceOf(ThoughtStep.class, steps.get(2));
        assertEquals("sig_only", thought2.signature().orElseThrow());
        assertTrue(thought2.summary().isEmpty());

        ModelOutputStep modelText = assertInstanceOf(ModelOutputStep.class, steps.get(3));
        assertEquals(
                "Calling tools",
                assertInstanceOf(TextContent.class, modelText.content().orElseThrow().get(0))
                        .text()
                        .orElseThrow());

        FunctionCallStep fc1 = assertInstanceOf(FunctionCallStep.class, steps.get(4));
        assertEquals("call_1", fc1.id().orElseThrow());
        assertEquals("Tokyo", fc1.arguments().orElseThrow().get("city"));

        FunctionCallStep fc2 = assertInstanceOf(FunctionCallStep.class, steps.get(5));
        assertEquals("call_2", fc2.id().orElseThrow());
        assertEquals(Map.of(), fc2.arguments().orElseThrow());

        FunctionResultStep fr1 = assertInstanceOf(FunctionResultStep.class, steps.get(6));
        assertEquals("call_1", fr1.callId().orElseThrow());
        assertEquals(
                2,
                fr1.result().orElseThrow().arrayOfFunctionResultSubcontent().orElseThrow().size());

        FunctionResultStep fr2 = assertInstanceOf(FunctionResultStep.class, steps.get(7));
        assertEquals("call_2", fr2.callId().orElseThrow());
        assertTrue(fr2.isError().orElseThrow());
        assertEquals("timeout", fr2.result().orElseThrow().string().orElseThrow());
    }

    @Test
    void testFailFastRejectionsForStatefulParamsAndUnsupportedOptions() {
        assertRejects(
                GenerateOptions.builder().additionalBodyParams(Map.of("store", true)).build(),
                "additionalBodyParams");
        assertRejects(
                GenerateOptions.builder()
                        .additionalBodyParams(Map.of("previous_interaction_id", "ix_1"))
                        .build(),
                "additionalBodyParams");
        assertRejects(
                GenerateOptions.builder().additionalBodyParams(Map.of("custom", 1)).build(),
                "additionalBodyParams");
        assertRejects(GenerateOptions.builder().apiKey("override-key").build(), "apiKey");
        assertRejects(GenerateOptions.builder().baseUrl("https://other").build(), "baseUrl");
        assertRejects(GenerateOptions.builder().endpointPath("/custom").build(), "endpointPath");
        assertRejects(
                GenerateOptions.builder().additionalHeaders(Map.of("X-Test", "1")).build(),
                "additionalHeaders");
        assertRejects(
                GenerateOptions.builder().additionalQueryParams(Map.of("k", "v")).build(),
                "additionalQueryParams");
        assertRejects(GenerateOptions.builder().topK(20).build(), "topK");
        assertRejects(GenerateOptions.builder().frequencyPenalty(0.5).build(), "frequencyPenalty");
        assertRejects(GenerateOptions.builder().presencePenalty(0.5).build(), "presencePenalty");
        assertRejects(GenerateOptions.builder().thinkingBudget(1024).build(), "thinkingBudget");
        assertRejects(GenerateOptions.builder().cacheControl(true).build(), "cacheControl");
        assertRejects(
                GenerateOptions.builder().parallelToolCalls(true).build(), "parallelToolCalls");
        assertRejects(
                GenerateOptions.builder().maxCompletionTokens(100).build(), "maxCompletionTokens");
        assertRejects(
                GenerateOptions.builder().reasoningEffort("extreme").build(), "reasoningEffort");

        ToolSchema deferredTool =
                ToolSchema.builder()
                        .name("hidden")
                        .description("Hidden tool")
                        .deferLoading(true)
                        .build();
        assertThrows(
                GeminiInteractionsModelException.class,
                () ->
                        InteractionsRequestMapper.mapRequest(
                                List.of(userMsg("hi")),
                                List.of(deferredTool),
                                GenerateOptions.builder().build(),
                                MODEL,
                                null,
                                null,
                                false));

        ToolSchema searchTool =
                ToolSchema.builder()
                        .name("search")
                        .description("Search tool")
                        .toolSearch(true)
                        .build();
        assertThrows(
                GeminiInteractionsModelException.class,
                () ->
                        InteractionsRequestMapper.mapRequest(
                                List.of(userMsg("hi")),
                                List.of(searchTool),
                                GenerateOptions.builder().build(),
                                MODEL,
                                null,
                                null,
                                false));
    }

    private static void assertRejects(GenerateOptions opts, String expectedText) {
        GeminiInteractionsModelException ex =
                assertThrows(
                        GeminiInteractionsModelException.class,
                        () ->
                                InteractionsRequestMapper.mapRequest(
                                        List.of(userMsg("hi")),
                                        List.of(),
                                        opts,
                                        MODEL,
                                        "configured-key",
                                        "https://configured.example.com",
                                        false));
        assertFalse(ex.isRetryable());
        assertTrue(ex.getMessage().contains(expectedText), ex.getMessage());
    }

    private static Msg userMsg(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }
}
