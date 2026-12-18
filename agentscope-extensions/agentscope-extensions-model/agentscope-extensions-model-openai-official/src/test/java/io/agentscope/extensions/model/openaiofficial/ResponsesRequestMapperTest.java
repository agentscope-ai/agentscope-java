/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openai.core.JsonValue;
import com.openai.core.ObjectMappers;
import com.openai.models.responses.EasyInputMessage;
import com.openai.models.responses.FunctionTool;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseFunctionCallOutputItem;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseIncludable;
import com.openai.models.responses.ResponseInputContent;
import com.openai.models.responses.ResponseInputFile;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseTextConfig;
import com.openai.models.responses.Tool;
import com.openai.models.responses.ToolSearchTool;
import com.openai.models.responses.WebSearchTool;
import io.agentscope.core.formatter.JsonSchema;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.openaiofficial.tool.OpenAIServerTool;
import io.agentscope.extensions.model.openaiofficial.tool.ResponsesServerToolHelper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for {@link ResponsesRequestMapper}, grouped by request-mapping sections.
 */
class ResponsesRequestMapperTest {

    private static final String MODEL = "gpt-4o";

    private static GenerateOptions baseOptions() {
        return GenerateOptions.builder().modelName(MODEL).stream(false).build();
    }

    private static TextBlock text(String t) {
        return TextBlock.builder().text(t).build();
    }

    private static ResponseCreateParams mapWith(
            GenerateOptions options, List<ToolSchema> tools, Boolean strictTools) {
        return ResponsesRequestMapper.map(
                List.of(SystemMessage.builder().content(text("system")).build()),
                tools,
                null,
                options,
                strictTools,
                null,
                ResponsesRequestMapper::mapHistory);
    }

    private static ResponseCreateParams mapWithServerTools(
            GenerateOptions options, List<ToolSchema> tools, List<OpenAIServerTool> serverTools) {
        return ResponsesRequestMapper.map(
                List.of(SystemMessage.builder().content(text("system")).build()),
                tools,
                serverTools,
                options,
                null,
                null,
                ResponsesRequestMapper::mapHistory);
    }

    private static ResponseCreateParams mapHistory(
            GenerateOptions options, List<? extends Msg> messages) {
        @SuppressWarnings("unchecked")
        List<Msg> msgs = (List<Msg>) messages;
        return ResponsesRequestMapper.map(
                msgs, null, null, options, null, null, ResponsesRequestMapper::mapHistory);
    }

    // ── Options mapping ──────────────────────────────────────────

    @Nested
    class OptionsMapping {

        @Test
        void temperature() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .temperature(0.7)
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertEquals(0.7, params.temperature().orElseThrow());
        }

        @Test
        void topP() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false).topP(0.9).build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertEquals(0.9, params.topP().orElseThrow());
        }

        @Test
        void maxOutputTokensFromMaxTokens() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .maxTokens(4096)
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertEquals(4096L, params.maxOutputTokens().orElseThrow());
        }

        @Test
        void maxOutputTokensPriorityMaxCompletionTokens() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .maxTokens(1000)
                            .maxCompletionTokens(2000)
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertEquals(2000L, params.maxOutputTokens().orElseThrow());
        }

        @Test
        void parallelToolCalls() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .parallelToolCalls(false)
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertFalse(params.parallelToolCalls().orElseThrow());
        }

        @Test
        void reasoningEffort() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .reasoningEffort("high")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.reasoning().isPresent());
            assertTrue(params.reasoning().get().effort().isPresent());
            assertEquals("high", params.reasoning().get().effort().get().asString());
        }

        @Test
        void reasoningSummaryOptIn() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("reasoning.summary", "auto")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.reasoning().isPresent());
            assertTrue(params.reasoning().get().summary().isPresent());
            assertEquals("auto", params.reasoning().get().summary().get().asString());
        }

        @Test
        void noReasoningWhenAllNull() {
            ResponseCreateParams params = mapWith(baseOptions(), null, null);
            assertFalse(params.reasoning().isPresent());
        }

        @Test
        void storeDefaultsToFalse() {
            ResponseCreateParams params = mapWith(baseOptions(), null, null);
            assertFalse(params.store().orElseThrow());
        }

        @Test
        void modelNameSet() {
            ResponseCreateParams params = mapWith(baseOptions(), null, null);
            assertNotNull(params.model());
        }

        @Test
        void responseFormatJsonObject() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(ResponseFormat.jsonObject())
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.text().isPresent());
        }

        @Test
        void responseFormatJsonSchema() {
            JsonSchema schema =
                    JsonSchema.builder().name("Result").schema(Map.of("type", "object")).build();
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(ResponseFormat.jsonSchema(schema))
                            .build();
            ResponseCreateParams params =
                    ResponsesRequestMapper.map(
                            List.of(SystemMessage.builder().content(text("s")).build()),
                            null,
                            null,
                            opts,
                            null,
                            true,
                            ResponsesRequestMapper::mapHistory);
            assertTrue(params.text().isPresent());
        }

        @Test
        void toolChoiceAuto() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .toolChoice(new ToolChoice.Auto())
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.toolChoice().isPresent());
        }

        @Test
        void toolChoiceSpecific() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .toolChoice(new ToolChoice.Specific("my_tool"))
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.toolChoice().orElseThrow().isFunction());
            assertEquals("my_tool", params.toolChoice().orElseThrow().asFunction().nameOrThrow());
        }

        @Test
        void reasoningContext() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("reasoning.context", "current_turn")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.reasoning().isPresent());
            assertTrue(params.reasoning().get().context().isPresent());
            assertEquals("current_turn", params.reasoning().get().context().get().asString());
        }

        @Test
        void reasoningMode() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("reasoning.mode", "standard")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.reasoning().isPresent());
            assertTrue(params.reasoning().get().mode().isPresent());
            assertEquals("standard", params.reasoning().get().mode().get().asString());
        }

        @Test
        void responseFormatText() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(ResponseFormat.text())
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertFalse(params.text().isPresent());
        }

        @Test
        void responseFormatUnknownTypeFailsFast() {
            ResponseFormat format = ResponseFormat.builder().type("xml").build();
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(format)
                            .build();
            assertThrows(OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void jsonSchemaNullNameFailsFast() {
            JsonSchema schema = JsonSchema.builder().schema(Map.of("type", "object")).build();
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(ResponseFormat.jsonSchema(schema))
                            .build();
            assertThrows(
                    OpenAIOfficialModelException.class,
                    () ->
                            ResponsesRequestMapper.map(
                                    List.of(SystemMessage.builder().content(text("s")).build()),
                                    null,
                                    null,
                                    opts,
                                    null,
                                    null,
                                    ResponsesRequestMapper::mapHistory));
        }

        @Test
        void toolChoiceNone() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .toolChoice(new ToolChoice.None())
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.toolChoice().isPresent());
        }

        @Test
        void toolChoiceRequired() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .toolChoice(new ToolChoice.Required())
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.toolChoice().isPresent());
        }

        @ParameterizedTest
        @ValueSource(strings = {"low", "medium", "high"})
        void textVerbosity(String verbosity) {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("text.verbosity", verbosity)
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.text().isPresent());
            assertFalse(params.text().orElseThrow().format().isPresent());
            assertEquals(
                    verbosity, params.text().orElseThrow().verbosity().orElseThrow().asString());
        }

        @Test
        void textVerbosityInvalidValueThrows() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("text.verbosity", "verbose")
                            .build();
            assertThrows(RuntimeException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void textVerbosityWithResponseFormatText() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(ResponseFormat.text())
                            .additionalBodyParam("text.verbosity", "low")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.text().isPresent());
            assertFalse(params.text().orElseThrow().format().isPresent());
            assertEquals(
                    ResponseTextConfig.Verbosity.LOW,
                    params.text().orElseThrow().verbosity().orElseThrow());
        }

        @Test
        void textVerbosityCoexistsWithJsonObject() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(ResponseFormat.jsonObject())
                            .additionalBodyParam("text.verbosity", "low")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.text().isPresent());
            assertTrue(params.text().orElseThrow().format().orElseThrow().isJsonObject());
            assertEquals(
                    ResponseTextConfig.Verbosity.LOW,
                    params.text().orElseThrow().verbosity().orElseThrow());
        }

        @Test
        void textVerbosityCoexistsWithJsonSchema() {
            JsonSchema schema =
                    JsonSchema.builder().name("Result").schema(Map.of("type", "object")).build();
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(ResponseFormat.jsonSchema(schema))
                            .additionalBodyParam("text.verbosity", "high")
                            .build();
            ResponseCreateParams params =
                    ResponsesRequestMapper.map(
                            List.of(SystemMessage.builder().content(text("s")).build()),
                            null,
                            null,
                            opts,
                            null,
                            true,
                            ResponsesRequestMapper::mapHistory);
            ResponseTextConfig textConfig = params.text().orElseThrow();
            assertTrue(textConfig.format().orElseThrow().isJsonSchema());
            assertEquals(
                    true, textConfig.format().orElseThrow().asJsonSchema().strict().orElseThrow());
            assertEquals(ResponseTextConfig.Verbosity.HIGH, textConfig.verbosity().orElseThrow());
        }

        @ParameterizedTest
        @ValueSource(strings = {"xhigh", "max"})
        void reasoningEffortAcceptsXhighAndMax(String effort) {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .reasoningEffort(effort)
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.reasoning().isPresent());
            assertEquals(effort, params.reasoning().get().effort().orElseThrow().asString());
        }
    }

    // ── AdditionalBodyParams whitelist ──────────────────────────

    @Nested
    class AdditionalBodyParams {

        @Test
        void store() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("store", true)
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.store().orElseThrow());
        }

        @Test
        void storeAcceptsStringValue() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("store", "true")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.store().orElseThrow());
        }

        @Test
        void previousResponseId() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("previous_response_id", "resp_123")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertEquals("resp_123", params.previousResponseId().orElseThrow());
        }

        @Test
        void previousResponseIdUsesStringValue() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("previous_response_id", 123)
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertEquals("123", params.previousResponseId().orElseThrow());
        }

        @Test
        void maxToolCalls() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("max_tool_calls", "5")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertEquals(5L, params.maxToolCalls().orElseThrow());
        }

        @Test
        void serviceTier() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("service_tier", "flex")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.serviceTier().isPresent());
        }

        @Test
        void promptCacheKey() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("prompt_cache_key", "key1")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertEquals("key1", params.promptCacheKey().orElseThrow());
        }

        @Test
        void safetyIdentifier() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("safety_identifier", "sid-123")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertEquals("sid-123", params.safetyIdentifier().orElseThrow());
        }

        @Test
        void nonWhitelistKeyFailsFast() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("unknown_param", "value")
                            .build();
            OpenAIOfficialModelException ex =
                    assertThrows(
                            OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
            assertTrue(ex.getMessage().contains("unknown_param"));
        }

        @Test
        void promptCacheOptions() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam(
                                    "prompt_cache_options",
                                    Map.of("mode", "explicit", "ttl", "30m"))
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.promptCacheOptions().isPresent());
        }

        @Test
        void maxToolCallsInvalidValueFailsFast() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("max_tool_calls", "abc")
                            .build();
            OpenAIOfficialModelException ex =
                    assertThrows(
                            OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
            assertTrue(ex.getMessage().contains("max_tool_calls"));
        }

        @Test
        void promptCacheOptionsNonMapFailsFast() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("prompt_cache_options", "not-a-map")
                            .build();
            assertThrows(OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
        }
    }

    // ── Rejected fields ──────────────────────────────────────────

    @Nested
    class RejectedFields {

        @Test
        void frequencyPenalty() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .frequencyPenalty(0.5)
                            .build();
            assertThrows(OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void presencePenalty() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .presencePenalty(0.3)
                            .build();
            assertThrows(OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void topK() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false).topK(40).build();
            assertThrows(OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void seed() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false).seed(42L).build();
            assertThrows(OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void cacheControl() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .cacheControl(true)
                            .build();
            assertThrows(OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void thinkingBudget() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .thinkingBudget(1000)
                            .build();
            assertThrows(OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void additionalHeadersFailsFast() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalHeader("X-Custom", "val")
                            .build();
            assertThrows(OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void endpointPathFailsFast() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .endpointPath("/custom/path")
                            .build();
            assertThrows(OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void additionalQueryParamsFailsFast() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalQueryParam("param", "val")
                            .build();
            assertThrows(OpenAIOfficialModelException.class, () -> mapWith(opts, null, null));
        }
    }

    // ── History mapping ──────────────────────────────────────────

    @Nested
    class HistoryMapping {

        @Test
        void systemTextMappedAsEasyInputMessage() {
            List<Msg> messages =
                    List.of(SystemMessage.builder().content(text("You are helpful.")).build());
            ResponseCreateParams params = mapHistory(baseOptions(), messages);
            assertNotNull(params.input());
        }

        @Test
        void userTextOnlyMappedAsStringContent() {
            List<Msg> messages = List.of(UserMessage.builder().content(text("Hello!")).build());
            ResponseCreateParams params = mapHistory(baseOptions(), messages);
            assertNotNull(params.input());
        }

        @Test
        void userMultimodalMappedAsContentList() {
            List<Msg> messages =
                    List.of(
                            UserMessage.builder()
                                    .content(text("What is this?"))
                                    .content(
                                            ImageBlock.builder()
                                                    .source(
                                                            new URLSource(
                                                                    "https://example.com/img.png"))
                                                    .build())
                                    .build());
            ResponseCreateParams params = mapHistory(baseOptions(), messages);
            assertNotNull(params.input());
        }

        @Test
        void assistantTextMappedAsAssistantMessage() {
            List<Msg> messages =
                    List.of(AssistantMessage.builder().content(text("I can help.")).build());
            ResponseCreateParams params = mapHistory(baseOptions(), messages);
            assertNotNull(params.input());
        }

        @Test
        void assistantToolUseMappedAsFunctionCall() {
            List<Msg> messages =
                    List.of(
                            AssistantMessage.builder()
                                    .content(
                                            ToolUseBlock.builder()
                                                    .id("call_1")
                                                    .name("search")
                                                    .input(Map.of("q", "test"))
                                                    .content("{\"q\":\"test\"}")
                                                    .build())
                                    .build());
            ResponseCreateParams params = mapHistory(baseOptions(), messages);
            assertNotNull(params.input());
        }

        @Test
        void assistantDocumentIsPreservedAsATextReference() {
            DocumentBlock document =
                    DocumentBlock.builder()
                            .source(new URLSource("https://example.com/report.pdf"))
                            .name("report.pdf")
                            .mimeType("application/pdf")
                            .build();
            List<Msg> messages = List.of(AssistantMessage.builder().content(document).build());

            ResponseCreateParams params = mapHistory(baseOptions(), messages);

            ResponseInputItem item = params.input().orElseThrow().asResponse().get(0);
            assertEquals(EasyInputMessage.Role.ASSISTANT, item.asEasyInputMessage().roleOrThrow());
            assertEquals(
                    "[document: report.pdf, application/pdf, url:"
                            + " https://example.com/report.pdf]",
                    item.asEasyInputMessage().contentOrThrow().asTextInput());
        }

        @Test
        void assistantMessageReplaysCommentaryPhase() {
            Msg assistant =
                    AssistantMessage.builder()
                            .content(text("Checking files..."))
                            .metadata(
                                    Map.of(OpenAIOfficialConstants.MD_MESSAGE_PHASE, "commentary"))
                            .build();

            ResponseCreateParams params = mapHistory(baseOptions(), List.of(assistant));

            EasyInputMessage item =
                    params.input().orElseThrow().asResponse().get(0).asEasyInputMessage();
            assertEquals(EasyInputMessage.Role.ASSISTANT, item.role());
            assertEquals("Checking files...", item.content().asTextInput());
            assertEquals(EasyInputMessage.Phase.COMMENTARY, item.phase().orElseThrow());
        }

        @Test
        void assistantMessageReplaysFinalAnswerPhase() {
            Msg assistant =
                    AssistantMessage.builder()
                            .content(text("All done."))
                            .metadata(
                                    Map.of(
                                            OpenAIOfficialConstants.MD_MESSAGE_PHASE,
                                            "final_answer"))
                            .build();

            ResponseCreateParams params = mapHistory(baseOptions(), List.of(assistant));

            EasyInputMessage item =
                    params.input().orElseThrow().asResponse().get(0).asEasyInputMessage();
            assertEquals(EasyInputMessage.Phase.FINAL_ANSWER, item.phase().orElseThrow());
        }

        @Test
        void assistantMessageReplaysUnknownPhaseForwardCompatibly() {
            Msg assistant =
                    AssistantMessage.builder()
                            .content(text("Draft"))
                            .metadata(
                                    Map.of(
                                            OpenAIOfficialConstants.MD_MESSAGE_PHASE,
                                            "custom_phase"))
                            .build();

            ResponseCreateParams params = mapHistory(baseOptions(), List.of(assistant));

            EasyInputMessage item =
                    params.input().orElseThrow().asResponse().get(0).asEasyInputMessage();
            assertEquals("custom_phase", item.phase().orElseThrow().asString());
        }

        @Test
        void assistantMessageWithoutPhaseOmitsPhase() {
            Msg assistant = AssistantMessage.builder().content(text("Plain reply")).build();

            ResponseCreateParams params = mapHistory(baseOptions(), List.of(assistant));

            EasyInputMessage item =
                    params.input().orElseThrow().asResponse().get(0).asEasyInputMessage();
            assertFalse(item.phase().isPresent());
        }

        @Test
        void assistantMultipleMessagesReplayPreservesIndividualPhases() {
            Msg assistant =
                    AssistantMessage.builder()
                            .content(text("Checking...Done."))
                            .metadata(
                                    Map.of(
                                            OpenAIOfficialConstants.MD_MESSAGE_PHASE,
                                            "final_answer",
                                            OpenAIOfficialConstants.MD_ASSISTANT_MESSAGES,
                                            List.of(
                                                    Map.of(
                                                            "text", "Checking...",
                                                            "phase", "commentary"),
                                                    Map.of(
                                                            "text", "Done.",
                                                            "phase", "final_answer"))))
                            .build();

            ResponseCreateParams params = mapHistory(baseOptions(), List.of(assistant));

            List<ResponseInputItem> input = params.input().orElseThrow().asResponse();
            assertEquals(2, input.size());
            EasyInputMessage first = input.get(0).asEasyInputMessage();
            EasyInputMessage second = input.get(1).asEasyInputMessage();
            assertEquals("Checking...", first.content().asTextInput());
            assertEquals(EasyInputMessage.Phase.COMMENTARY, first.phase().orElseThrow());
            assertEquals("Done.", second.content().asTextInput());
            assertEquals(EasyInputMessage.Phase.FINAL_ANSWER, second.phase().orElseThrow());
        }

        @Test
        void assistantEditedTextFallsBackToSingleMessageWithFallbackPhase() {
            Msg assistant =
                    AssistantMessage.builder()
                            .content(text("Edited summary"))
                            .metadata(
                                    Map.of(
                                            OpenAIOfficialConstants.MD_MESSAGE_PHASE,
                                            "final_answer",
                                            OpenAIOfficialConstants.MD_ASSISTANT_MESSAGES,
                                            List.of(
                                                    Map.of(
                                                            "text", "Checking...",
                                                            "phase", "commentary"),
                                                    Map.of(
                                                            "text", "Done.",
                                                            "phase", "final_answer"))))
                            .build();

            ResponseCreateParams params = mapHistory(baseOptions(), List.of(assistant));

            List<ResponseInputItem> input = params.input().orElseThrow().asResponse();
            assertEquals(1, input.size());
            EasyInputMessage item = input.get(0).asEasyInputMessage();
            assertEquals("Edited summary", item.content().asTextInput());
            assertEquals(EasyInputMessage.Phase.FINAL_ANSWER, item.phase().orElseThrow());
        }

        @Test
        void toolResultMappedAsFunctionCallOutput() {
            List<Msg> messages =
                    List.of(
                            ToolResultMessage.builder()
                                    .content(
                                            ToolResultBlock.builder()
                                                    .id("call_1")
                                                    .name("search")
                                                    .output(text("result"))
                                                    .build())
                                    .build());
            ResponseCreateParams params = mapHistory(baseOptions(), messages);
            assertNotNull(params.input());
        }

        @Test
        void toolResultWithTextOnlyUsesStringForm() {
            List<Msg> messages =
                    List.of(
                            ToolResultMessage.builder()
                                    .content(
                                            ToolResultBlock.builder()
                                                    .id("call_1")
                                                    .name("search")
                                                    .output(text("result"))
                                                    .build())
                                    .build());
            ResponseCreateParams params = mapHistory(baseOptions(), messages);
            List<ResponseInputItem> input = params.input().orElseThrow().asResponse();
            ResponseInputItem.FunctionCallOutput fco = input.get(0).asFunctionCallOutput();
            assertTrue(fco.outputOrThrow().isString());
        }

        @Test
        void toolResultWithImageOutputMappedAsList() {
            List<Msg> messages =
                    List.of(
                            ToolResultMessage.builder()
                                    .content(
                                            ToolResultBlock.builder()
                                                    .id("call_1")
                                                    .name("screenshot")
                                                    .output(
                                                            ImageBlock.builder()
                                                                    .source(
                                                                            new URLSource(
                                                                                    "https://example.com/shot.png"))
                                                                    .build())
                                                    .build())
                                    .build());
            ResponseCreateParams params = mapHistory(baseOptions(), messages);
            List<ResponseInputItem> input = params.input().orElseThrow().asResponse();
            ResponseInputItem.FunctionCallOutput fco = input.get(0).asFunctionCallOutput();
            assertTrue(fco.outputOrThrow().isResponseFunctionCallOutputItemList());
            List<ResponseFunctionCallOutputItem> outputItems =
                    fco.outputOrThrow().asResponseFunctionCallOutputItemList();
            assertEquals(1, outputItems.size());
            assertTrue(outputItems.get(0).isInputImage());
        }

        @Test
        void toolResultWithMixedTextAndImagePreservesOrder() {
            List<Msg> messages =
                    List.of(
                            ToolResultMessage.builder()
                                    .content(
                                            ToolResultBlock.builder()
                                                    .id("call_1")
                                                    .name("describe")
                                                    .output(
                                                            List.<ContentBlock>of(
                                                                    text("before image"),
                                                                    ImageBlock.builder()
                                                                            .source(
                                                                                    new URLSource(
                                                                                            "https://example.com/img.png"))
                                                                            .build(),
                                                                    text("after image")))
                                                    .build())
                                    .build());
            ResponseCreateParams params = mapHistory(baseOptions(), messages);
            List<ResponseInputItem> input = params.input().orElseThrow().asResponse();
            ResponseInputItem.FunctionCallOutput fco = input.get(0).asFunctionCallOutput();
            assertTrue(fco.outputOrThrow().isResponseFunctionCallOutputItemList());
            List<ResponseFunctionCallOutputItem> outputItems =
                    fco.outputOrThrow().asResponseFunctionCallOutputItemList();
            assertEquals(3, outputItems.size());
            assertTrue(outputItems.get(0).isInputText());
            assertTrue(outputItems.get(1).isInputImage());
            assertTrue(outputItems.get(2).isInputText());
        }

        @Test
        void toolResultWithDataBlockImageMappedAsList() {
            List<Msg> messages =
                    List.of(
                            ToolResultMessage.builder()
                                    .content(
                                            ToolResultBlock.builder()
                                                    .id("call_1")
                                                    .name("capture")
                                                    .output(
                                                            DataBlock.builder()
                                                                    .source(
                                                                            new URLSource(
                                                                                    "https://example.com/data.png"))
                                                                    .build())
                                                    .build())
                                    .build());
            ResponseCreateParams params = mapHistory(baseOptions(), messages);
            List<ResponseInputItem> input = params.input().orElseThrow().asResponse();
            ResponseInputItem.FunctionCallOutput fco = input.get(0).asFunctionCallOutput();
            assertTrue(fco.outputOrThrow().isResponseFunctionCallOutputItemList());
            List<ResponseFunctionCallOutputItem> outputItems =
                    fco.outputOrThrow().asResponseFunctionCallOutputItemList();
            assertEquals(1, outputItems.size());
            assertTrue(outputItems.get(0).isInputImage());
        }

        @Test
        void toolResultDocumentIsPreservedAsATextReference() {
            DocumentBlock document =
                    DocumentBlock.builder()
                            .source(new FileIdSource("anthropic", "file-123"))
                            .name("report.pdf")
                            .mimeType("application/pdf")
                            .build();
            List<Msg> messages =
                    List.of(
                            ToolResultMessage.builder()
                                    .content(
                                            ToolResultBlock.builder()
                                                    .id("call_1")
                                                    .name("read_report")
                                                    .output(document)
                                                    .build())
                                    .build());

            ResponseCreateParams params = mapHistory(baseOptions(), messages);

            ResponseInputItem.FunctionCallOutput output =
                    params.input().orElseThrow().asResponse().get(0).asFunctionCallOutput();
            assertTrue(output.outputOrThrow().isResponseFunctionCallOutputItemList());
            List<ResponseFunctionCallOutputItem> outputItems =
                    output.outputOrThrow().asResponseFunctionCallOutputItemList();
            assertEquals(1, outputItems.size());
            assertEquals(
                    "[document: report.pdf, application/pdf, provider file id:"
                            + " file-123 (anthropic)]",
                    outputItems.get(0).asInputText().textOrThrow());
        }

        @Test
        void thinkingBlockWithoutEncryptedContentFailsFast() {
            List<Msg> messages =
                    List.of(
                            AssistantMessage.builder()
                                    .content(
                                            ThinkingBlock.builder()
                                                    .thinking("some reasoning")
                                                    .build())
                                    .build());
            assertThrows(
                    OpenAIOfficialModelException.class, () -> mapHistory(baseOptions(), messages));
        }

        @Test
        void reasoningReplayWithEncryptedContent() {
            List<Msg> messages =
                    List.of(
                            AssistantMessage.builder()
                                    .content(
                                            ThinkingBlock.builder()
                                                    .thinking("some reasoning")
                                                    .metadata(
                                                            Map.of(
                                                                    OpenAIOfficialConstants
                                                                            .MD_REASONING_ENCRYPTED_CONTENT,
                                                                    "encrypted123"))
                                                    .build())
                                    .build());
            ResponseCreateParams params = mapHistory(baseOptions(), messages);
            assertNotNull(params.input());
        }

        @Test
        void assistantMessageWithUnsupportedBlockFailsFast() {
            List<Msg> messages =
                    List.of(
                            AssistantMessage.builder()
                                    .content(
                                            ImageBlock.builder()
                                                    .source(
                                                            new URLSource(
                                                                    "https://example.com/img.png"))
                                                    .build())
                                    .build());
            assertThrows(
                    OpenAIOfficialModelException.class, () -> mapHistory(baseOptions(), messages));
        }

        @Test
        void emptyToolMessageFailsFast() {
            List<Msg> messages = List.of(ToolResultMessage.builder().build());
            assertThrows(
                    OpenAIOfficialModelException.class, () -> mapHistory(baseOptions(), messages));
        }
    }

    @Nested
    class DocumentInput {

        @TempDir Path directory;

        private List<ResponseInputContent> parts(ContentBlock... blocks) {
            return mapHistory(
                            baseOptions(),
                            List.of(UserMessage.builder().content(List.of(blocks)).build()))
                    .input()
                    .orElseThrow()
                    .asResponse()
                    .get(0)
                    .asEasyInputMessage()
                    .contentOrThrow()
                    .asResponseInputMessageContentList();
        }

        private ResponseInputFile file(DocumentBlock document) {
            return parts(document).get(0).asInputFile();
        }

        @Test
        void remoteDocumentUrlIsPassedThroughWithoutDownloading() {
            String url = "https://example.invalid/report.docx?token=signed%2Bvalue";
            ResponseInputFile file =
                    file(DocumentBlock.builder().source(new URLSource(url)).build());
            assertEquals(url, file.fileUrl().orElseThrow());
            assertTrue(file.fileData().isEmpty());
            assertTrue(file.fileId().isEmpty());
        }

        @Test
        void documentSerializesAsNativeInputFile() throws Exception {
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(new Base64Source("text/plain", "YWJj"))
                                    .name("report.txt")
                                    .build());
            assertEquals(
                    ObjectMappers.jsonMapper()
                            .readTree(
                                    "{\"type\":\"input_file\",\"filename\":\"report.txt\",\"file_data\":\"data:text/plain;base64,YWJj\"}"),
                    ObjectMappers.jsonMapper().valueToTree(file));
        }

        @Test
        void base64PreservesExplicitFilenameAndNonPdfMimeType() {
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(
                                            new Base64Source(
                                                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                                    "YWJj"))
                                    .name("报告.docx")
                                    .build());
            assertEquals("报告.docx", file.filename().orElseThrow());
            assertEquals(
                    "data:application/vnd.openxmlformats-officedocument.wordprocessingml.document;base64,YWJj",
                    file.fileData().orElseThrow());
            assertTrue(file.fileUrl().isEmpty());
            assertTrue(file.fileId().isEmpty());
        }

        @Test
        void missingBase64NameAsksForFilename() {
            OpenAIOfficialModelException error =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () ->
                                    file(
                                            DocumentBlock.builder()
                                                    .source(
                                                            new Base64Source(
                                                                    "application/pdf", "YWJj"))
                                                    .build()));
            assertTrue(error.getMessage().contains("DocumentBlock.name"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"text/plain;charset=utf-8", "TEXT/PLAIN;charset=UTF-8"})
        void base64MimeParametersArePreserved(String mimeType) {
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(new Base64Source(mimeType, "YWJj"))
                                    .name("report.txt")
                                    .build());
            assertEquals("report.txt", file.filename().orElseThrow());
            assertEquals("data:" + mimeType + ";base64,YWJj", file.fileData().orElseThrow());
        }

        @Test
        void localDocumentPreservesDeclaredMimeParameters() throws Exception {
            Path path = directory.resolve("report.txt");
            Files.writeString(path, "abc");
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(new URLSource(path.toString()))
                                    .mimeType("text/plain;charset=utf-8")
                                    .build());
            assertEquals("report.txt", file.filename().orElseThrow());
            assertEquals(
                    "data:text/plain;charset=utf-8;base64,YWJj", file.fileData().orElseThrow());
        }

        @Test
        void explicitNameDoesNotRequireAMimeTypeWhitelist() {
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(new Base64Source("text/x-java-source", "YWJj"))
                                    .name("Example.java")
                                    .build());
            assertEquals("Example.java", file.filename().orElseThrow());
        }

        @Test
        void unknownMimeWithoutNameAsksForFilename() {
            OpenAIOfficialModelException error =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () ->
                                    file(
                                            DocumentBlock.builder()
                                                    .source(
                                                            new Base64Source(
                                                                    "application/octet-stream",
                                                                    "YWJj"))
                                                    .build()));
            assertTrue(error.getMessage().contains("name"));
        }

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void localFilesAndEncodedFileUrisAreRead(boolean useUri) throws Exception {
            Path path = directory.resolve("报告 #1.pdf");
            Files.writeString(path, "abc");
            String url = useUri ? path.toUri().toString() : path.toString();
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(new URLSource(url))
                                    .mimeType("application/pdf")
                                    .build());
            assertEquals("报告 #1.pdf", file.filename().orElseThrow());
            assertEquals("data:application/pdf;base64,YWJj", file.fileData().orElseThrow());
            assertTrue(file.fileUrl().isEmpty());
        }

        @ParameterizedTest
        @ValueSource(strings = {"report.xyz", "report"})
        void localDocumentMimeIsRequired(String filename) throws Exception {
            Path path = directory.resolve(filename);
            Files.writeString(path, "abc");
            OpenAIOfficialModelException error =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () ->
                                    file(
                                            DocumentBlock.builder()
                                                    .source(new URLSource(path.toString()))
                                                    .build()));
            assertTrue(error.getMessage().contains("DocumentBlock.mimeType"));
            assertTrue(error.getMessage().contains("URLSource.mimeType"));
        }

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void unknownLocalExtensionAcceptsExplicitMimeWithoutAWhitelist(boolean documentMime)
                throws Exception {
            Path path = directory.resolve("report.xyz");
            Files.writeString(path, "abc");
            String mimeType = "text/x-java-source";
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(
                                            new URLSource(
                                                    path.toString(),
                                                    documentMime ? null : mimeType))
                                    .mimeType(documentMime ? mimeType : null)
                                    .name("Example.java")
                                    .build());
            assertEquals("Example.java", file.filename().orElseThrow());
            assertEquals("data:" + mimeType + ";base64,YWJj", file.fileData().orElseThrow());
        }

        @Test
        void declaredMimeOverridesSourceMimeAndExtension() throws Exception {
            Path path = directory.resolve("report.docx");
            Files.writeString(path, "abc");
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(new URLSource(path.toString(), "text/plain"))
                                    .mimeType("text/csv")
                                    .build());
            assertEquals("data:text/csv;base64,YWJj", file.fileData().orElseThrow());
        }

        @Test
        void localNonPdfUsesDeclaredMimeAndExplicitName() throws Exception {
            Path path = directory.resolve("data.bin");
            Files.writeString(path, "abc");
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(new URLSource(path.toString()))
                                    .mimeType("text/csv")
                                    .name("report.csv")
                                    .build());
            assertEquals("report.csv", file.filename().orElseThrow());
            assertEquals("data:text/csv;base64,YWJj", file.fileData().orElseThrow());
        }

        @Test
        void localFileUsesSourceMimeHint() throws Exception {
            Path path = directory.resolve("download");
            Files.writeString(path, "abc");
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(new URLSource(path.toUri().toString(), "text/plain"))
                                    .build());
            assertEquals("data:text/plain;base64,YWJj", file.fileData().orElseThrow());
        }

        @Test
        void missingLocalFilePreservesIoCause() {
            OpenAIOfficialModelException error =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () ->
                                    file(
                                            DocumentBlock.builder()
                                                    .source(
                                                            new URLSource(
                                                                    directory
                                                                            .resolve("missing.pdf")
                                                                            .toString()))
                                                    .build()));
            assertTrue(error.getCause() instanceof java.io.IOException);
        }

        @Test
        void oversizedLocalDocumentUsesExistingSizeLimit() throws Exception {
            Path path = directory.resolve("large.pdf");
            try (java.io.RandomAccessFile file =
                    new java.io.RandomAccessFile(path.toFile(), "rw")) {
                file.setLength(50L * 1024 * 1024 + 1);
            }
            OpenAIOfficialModelException error =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () ->
                                    file(
                                            DocumentBlock.builder()
                                                    .source(new URLSource(path.toString()))
                                                    .mimeType("application/pdf")
                                                    .build()));
            assertTrue(error.getCause() instanceof java.io.IOException);
            assertTrue(error.getCause().getMessage().contains("File too large"));
        }

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void base64AtTheDecodedSizeLimitIsAccepted(boolean padded) {
            Base64.Encoder encoder = Base64.getEncoder();
            if (!padded) {
                encoder = encoder.withoutPadding();
            }
            String data = encoder.encodeToString(new byte[50 * 1024 * 1024]);
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(new Base64Source("application/pdf", data))
                                    .name("report.pdf")
                                    .build());
            assertEquals("report.pdf", file.filename().orElseThrow());
            assertEquals(
                    "data:application/pdf;base64,".length() + data.length(),
                    file.fileData().orElseThrow().length());
        }

        @ParameterizedTest
        @ValueSource(ints = {1, 2, 3})
        void oversizedBase64IsRejectedRegardlessOfSizeMetadata(int extraBytes) {
            String data =
                    Base64.getEncoder().encodeToString(new byte[50 * 1024 * 1024 + extraBytes]);
            OpenAIOfficialModelException error =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () ->
                                    file(
                                            DocumentBlock.builder()
                                                    .source(
                                                            new Base64Source(
                                                                    "application/pdf", data))
                                                    .sizeBytes(1L)
                                                    .build()));
            assertTrue(error.getMessage().contains("50 MB"));
        }

        @Test
        void emptyLocalDocumentIsRejected() throws Exception {
            Path path = Files.createFile(directory.resolve("empty.pdf"));
            OpenAIOfficialModelException error =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () ->
                                    file(
                                            DocumentBlock.builder()
                                                    .source(new URLSource(path.toString()))
                                                    .mimeType("application/pdf")
                                                    .build()));
            assertTrue(error.getMessage().contains("must not be empty"));
        }

        @Test
        void directoryIsRejectedAsAnUnreadableDocument() {
            OpenAIOfficialModelException error =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () ->
                                    file(
                                            DocumentBlock.builder()
                                                    .source(
                                                            new URLSource(
                                                                    directory.toUri().toString()))
                                                    .build()));
            assertTrue(error.getCause().getMessage().contains("regular file"));
        }

        @Test
        void emptyBase64DocumentIsRejected() {
            assertThrows(
                    OpenAIOfficialModelException.class,
                    () ->
                            file(
                                    DocumentBlock.builder()
                                            .source(new Base64Source("application/pdf", " "))
                                            .build()));
        }

        @Test
        void blankSourceMimeCanUseDeclaredDocumentMime() {
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(new Base64Source("", "YWJj"))
                                    .mimeType("text/plain")
                                    .name("report.txt")
                                    .build());
            assertEquals("report.txt", file.filename().orElseThrow());
            assertEquals("data:text/plain;base64,YWJj", file.fileData().orElseThrow());
        }

        @Test
        void missingInlineMimeIsRejectedWithAnActionableMessage() {
            OpenAIOfficialModelException error =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () ->
                                    file(
                                            DocumentBlock.builder()
                                                    .source(new Base64Source(" ", "YWJj"))
                                                    .name("report.pdf")
                                                    .build()));
            assertTrue(error.getMessage().contains("MIME"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"openai", "openai-official"})
        void openAiFileIdsArePassedThrough(String provider) {
            ResponseInputFile file =
                    file(
                            DocumentBlock.builder()
                                    .source(new FileIdSource(provider, "file-123"))
                                    .build());
            assertEquals("file-123", file.fileId().orElseThrow());
            assertTrue(file.fileUrl().isEmpty());
            assertTrue(file.fileData().isEmpty());
        }

        @Test
        void anotherProvidersFileIdIsRejected() {
            OpenAIOfficialModelException error =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () ->
                                    file(
                                            DocumentBlock.builder()
                                                    .source(
                                                            new FileIdSource(
                                                                    "anthropic", "file-123"))
                                                    .build()));
            assertTrue(error.getMessage().contains("provider"));
        }

        @Test
        void emptyFileIdIsRejected() {
            assertThrows(
                    OpenAIOfficialModelException.class,
                    () ->
                            file(
                                    DocumentBlock.builder()
                                            .source(new FileIdSource("openai", " "))
                                            .build()));
        }

        @ParameterizedTest
        @ValueSource(
                strings = {
                    "ftp://example.com/doc.pdf",
                    "s3://bucket/doc.pdf",
                    "data:application/pdf;base64,YWJj",
                    " "
                })
        void unsupportedDocumentUrlsAreRejected(String url) {
            assertThrows(
                    OpenAIOfficialModelException.class,
                    () -> file(DocumentBlock.builder().source(new URLSource(url)).build()));
        }

        @Test
        void unknownDocumentSourceIsRejected() {
            assertThrows(
                    OpenAIOfficialModelException.class,
                    () -> file(DocumentBlock.builder().source(new Source()).build()));
        }

        @Test
        void mixedTextImageAndMultipleDocumentsKeepOrder() {
            List<ResponseInputContent> parts =
                    parts(
                            text("before"),
                            DocumentBlock.builder()
                                    .source(new URLSource("https://example.com/a.pdf"))
                                    .build(),
                            ImageBlock.builder()
                                    .source(new URLSource("https://example.com/image.png"))
                                    .build(),
                            DocumentBlock.builder()
                                    .source(new FileIdSource("openai", "file-b"))
                                    .build(),
                            text("after"));
            assertEquals(5, parts.size());
            assertEquals("before", parts.get(0).asInputText().textOrThrow());
            assertEquals(
                    "https://example.com/a.pdf",
                    parts.get(1).asInputFile().fileUrl().orElseThrow());
            assertTrue(parts.get(2).isInputImage());
            assertEquals("file-b", parts.get(3).asInputFile().fileId().orElseThrow());
            assertEquals("after", parts.get(4).asInputText().textOrThrow());
        }

        @Test
        void documentDoesNotChangeDataBlockImageOnlyContract() {
            assertThrows(
                    OpenAIOfficialModelException.class,
                    () ->
                            parts(
                                    DataBlock.builder()
                                            .source(new Base64Source("application/pdf", "YWJj"))
                                            .build()));
        }
    }

    // ── Tool definition mapping ─────────────────────────────────

    @Nested
    class ToolsMapping {

        @Test
        void basicToolDefinition() {
            ToolSchema schema =
                    ToolSchema.builder()
                            .name("get_weather")
                            .description("Get weather")
                            .parameters(Map.of("type", "object", "properties", Map.of()))
                            .build();
            ResponseCreateParams params = mapWith(baseOptions(), List.of(schema), null);
            assertTrue(params.tools().isPresent());
            assertEquals(1, params.tools().get().size());
            FunctionTool tool = params.tools().get().get(0).asFunction();
            assertEquals("get_weather", tool.nameOrThrow());
            assertTrue(tool.description().isPresent());
            assertEquals("Get weather", tool.description().orElseThrow());
        }

        @Test
        void deferredToolSchemaIsDeferredWithToolSearch() {
            ToolSchema schema =
                    ToolSchema.builder()
                            .name("get_weather")
                            .description("Get weather")
                            .deferLoading(true)
                            .build();
            OpenAIServerTool serverTool =
                    OpenAIServerTool.of(
                            Tool.ofSearch(
                                    ToolSearchTool.builder()
                                            .type(JsonValue.from("tool_search"))
                                            .parameters(JsonValue.from(Map.of("type", "object")))
                                            .build()));

            ResponseCreateParams params =
                    mapWithServerTools(baseOptions(), List.of(schema), List.of(serverTool));

            FunctionTool tool = params.tools().orElseThrow().get(0).asFunction();
            assertTrue(tool.deferLoading().isPresent());
            assertEquals(true, tool.deferLoading().orElseThrow());
        }

        @Test
        void toolSearchDoesNotDeferUnmarkedLocalFunctionTools() {
            ToolSchema schema =
                    ToolSchema.builder().name("get_weather").description("Get weather").build();
            OpenAIServerTool serverTool =
                    OpenAIServerTool.of(
                            Tool.ofSearch(
                                    ToolSearchTool.builder()
                                            .type(JsonValue.from("tool_search"))
                                            .parameters(JsonValue.from(Map.of("type", "object")))
                                            .build()));

            ResponseCreateParams params =
                    mapWithServerTools(baseOptions(), List.of(schema), List.of(serverTool));

            FunctionTool tool = params.tools().orElseThrow().get(0).asFunction();
            assertFalse(tool.deferLoading().isPresent());
        }

        @Test
        void deferredToolWithoutToolSearchFailsFast() {
            ToolSchema schema =
                    ToolSchema.builder()
                            .name("get_weather")
                            .description("Get weather")
                            .deferLoading(true)
                            .build();

            OpenAIOfficialModelException exception =
                    assertThrows(
                            OpenAIOfficialModelException.class,
                            () -> mapWith(baseOptions(), List.of(schema), null));

            assertTrue(exception.getMessage().contains("deferLoading"));
            assertTrue(exception.getMessage().contains("tool_search"));
        }

        @Test
        void otherServerToolsDoNotDeferUnmarkedLocalFunctionTools() {
            ToolSchema schema =
                    ToolSchema.builder().name("get_weather").description("Get weather").build();
            OpenAIServerTool serverTool =
                    OpenAIServerTool.of(
                            Tool.ofWebSearch(
                                    WebSearchTool.builder()
                                            .type(WebSearchTool.Type.WEB_SEARCH)
                                            .build()));

            ResponseCreateParams params =
                    mapWithServerTools(baseOptions(), List.of(schema), List.of(serverTool));

            FunctionTool tool = params.tools().orElseThrow().get(0).asFunction();
            assertFalse(tool.deferLoading().isPresent());
        }

        @Test
        void strictFromToolSchema() {
            ToolSchema schema =
                    ToolSchema.builder().name("tool1").description("d").strict(true).build();
            ResponseCreateParams params = mapWith(baseOptions(), List.of(schema), null);
            assertTrue(params.tools().isPresent());
            FunctionTool tool = params.tools().get().get(0).asFunction();
            assertTrue(tool.strict().isPresent());
            assertEquals(true, tool.strict().orElseThrow());
        }

        @Test
        void strictFallbackToBuilder() {
            ToolSchema schema = ToolSchema.builder().name("tool1").description("d").build();
            ResponseCreateParams params = mapWith(baseOptions(), List.of(schema), true);
            assertTrue(params.tools().isPresent());
            FunctionTool tool = params.tools().get().get(0).asFunction();
            assertTrue(tool.strict().isPresent());
            assertEquals(true, tool.strict().orElseThrow());
        }

        @Test
        void emptyToolsNotSet() {
            ResponseCreateParams params = mapWith(baseOptions(), List.of(), null);
            assertFalse(params.tools().isPresent());
        }

        @Test
        void strictWithEmptyParamsSynthesizesMinimalSchema() {
            ToolSchema schema =
                    ToolSchema.builder().name("tool1").description("d").strict(true).build();
            ResponseCreateParams params = mapWith(baseOptions(), List.of(schema), null);
            assertTrue(params.tools().isPresent());
        }

        @Test
        void localFunctionNameMayEqualServerToolType() {
            ToolSchema local =
                    ToolSchema.builder().name("web_search").description("local overload").build();
            OpenAIServerTool serverTool =
                    OpenAIServerTool.of(
                            Tool.ofWebSearch(
                                    WebSearchTool.builder()
                                            .type(WebSearchTool.Type.WEB_SEARCH)
                                            .build()));

            ResponseCreateParams params =
                    mapWithServerTools(baseOptions(), List.of(local), List.of(serverTool));

            assertEquals(2, params.tools().orElseThrow().size());
            assertTrue(params.tools().orElseThrow().get(0).isFunction());
            assertTrue(params.tools().orElseThrow().get(1).isWebSearch());
        }

        @Test
        void serverToolsAreSentAndWebSearchResultsAreIncluded() {
            OpenAIServerTool serverTool =
                    OpenAIServerTool.of(
                            Tool.ofWebSearch(
                                    WebSearchTool.builder()
                                            .type(WebSearchTool.Type.WEB_SEARCH)
                                            .build()));

            ResponseCreateParams params =
                    mapWithServerTools(baseOptions(), null, List.of(serverTool));

            assertEquals(1, params.tools().orElseThrow().size());
            List<ResponseIncludable> includes = params.include().orElseThrow();
            assertTrue(includes.contains(ResponseIncludable.WEB_SEARCH_CALL_RESULTS));
            assertTrue(includes.contains(ResponseIncludable.WEB_SEARCH_CALL_ACTION_SOURCES));
        }

        @Test
        void outputSchemaMapped() {
            ToolSchema schema =
                    ToolSchema.builder()
                            .name("tool1")
                            .description("d")
                            .outputSchema(Map.of("type", "object"))
                            .build();
            ResponseCreateParams params = mapWith(baseOptions(), List.of(schema), null);
            assertTrue(params.tools().isPresent());
        }

        @Test
        void strictDefaultsToFalseWhenBothNull() {
            ToolSchema schema = ToolSchema.builder().name("tool1").description("d").build();
            ResponseCreateParams params = mapWith(baseOptions(), List.of(schema), null);
            assertTrue(params.tools().isPresent());
            FunctionTool tool = params.tools().get().get(0).asFunction();
            assertTrue(tool.strict().isPresent());
            assertEquals(false, tool.strict().orElseThrow());
        }

        @Test
        void emptyParamsNonStrictOmitsAdditionalProperties() {
            ToolSchema schema =
                    ToolSchema.builder().name("tool1").description("d").strict(false).build();
            ResponseCreateParams params = mapWith(baseOptions(), List.of(schema), null);
            FunctionTool tool = params.tools().get().get(0).asFunction();
            // Non-strict empty params should not impose additionalProperties:false
            // (only strict=true synthesizes the minimal strict schema)
            Map<String, JsonValue> paramMap = tool.parameters().orElseThrow()._allProperties();
            assertFalse(paramMap.containsKey("additionalProperties"));
        }
    }

    // ── Reasoning validation ──────────────────────────────────────

    @Nested
    class ReasoningValidation {

        @Test
        void reasoningEffortInvalidValueThrows() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .reasoningEffort("extreme")
                            .build();
            assertThrows(RuntimeException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void reasoningContextAllTurns() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("reasoning.context", "all_turns")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.reasoning().isPresent());
            assertTrue(params.reasoning().get().context().isPresent());
            assertEquals("all_turns", params.reasoning().get().context().get().asString());
        }

        @Test
        void reasoningContextInvalidValueThrows() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("reasoning.context", "every_turn")
                            .build();
            assertThrows(RuntimeException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void reasoningModePro() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("reasoning.mode", "pro")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.reasoning().isPresent());
            assertTrue(params.reasoning().get().mode().isPresent());
            assertEquals("pro", params.reasoning().get().mode().get().asString());
        }

        @Test
        void reasoningModeInvalidValueThrows() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("reasoning.mode", "ultra")
                            .build();
            assertThrows(RuntimeException.class, () -> mapWith(opts, null, null));
        }

        @Test
        void reasoningSummaryOptInRequestSide() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("reasoning.summary", "auto")
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.reasoning().isPresent());
            assertTrue(params.reasoning().get().summary().isPresent());
            assertEquals("auto", params.reasoning().get().summary().get().asString());
        }

        @Test
        void reasoningSummaryNoOptInRequestSide() {
            ResponseCreateParams params = mapWith(baseOptions(), null, null);
            assertFalse(params.reasoning().isPresent());
        }

        @Test
        void enableThinkingNotMappedByRequestMapper() {
            ResponseCreateParams params = mapWith(baseOptions(), null, null);
            assertFalse(params.reasoning().isPresent());
        }
    }

    // ── Structured output ─────────────────────────────────────────

    @Nested
    class StructuredOutputTests {

        @Test
        void responseFormatJsonSchemaStrictTrue() {
            JsonSchema schema =
                    JsonSchema.builder().name("Result").schema(Map.of("type", "object")).build();
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(ResponseFormat.jsonSchema(schema))
                            .build();
            ResponseCreateParams params =
                    ResponsesRequestMapper.map(
                            List.of(SystemMessage.builder().content(text("s")).build()),
                            null,
                            null,
                            opts,
                            null,
                            true,
                            ResponsesRequestMapper::mapHistory);
            assertTrue(params.text().isPresent());
            assertTrue(params.text().orElseThrow().format().orElseThrow().isJsonSchema());
            assertEquals(
                    true,
                    params.text()
                            .orElseThrow()
                            .format()
                            .orElseThrow()
                            .asJsonSchema()
                            .strict()
                            .orElseThrow());
        }

        @Test
        void responseFormatJsonSchemaStrictNullNotSet() {
            JsonSchema schema =
                    JsonSchema.builder().name("Result").schema(Map.of("type", "object")).build();
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(ResponseFormat.jsonSchema(schema))
                            .build();
            ResponseCreateParams params =
                    ResponsesRequestMapper.map(
                            List.of(SystemMessage.builder().content(text("s")).build()),
                            null,
                            null,
                            opts,
                            null,
                            null,
                            ResponsesRequestMapper::mapHistory);
            assertTrue(params.text().isPresent());
            assertTrue(params.text().orElseThrow().format().orElseThrow().isJsonSchema());
            assertFalse(
                    params.text()
                            .orElseThrow()
                            .format()
                            .orElseThrow()
                            .asJsonSchema()
                            .strict()
                            .isPresent());
        }

        @Test
        void strictJsonSchemaOrthogonalToToolStrict() {
            ToolSchema toolSchema =
                    ToolSchema.builder().name("tool1").description("d").strict(false).build();
            JsonSchema jsonSchema =
                    JsonSchema.builder().name("Result").schema(Map.of("type", "object")).build();
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(ResponseFormat.jsonSchema(jsonSchema))
                            .build();
            ResponseCreateParams params =
                    ResponsesRequestMapper.map(
                            List.of(SystemMessage.builder().content(text("s")).build()),
                            List.of(toolSchema),
                            null,
                            opts,
                            null,
                            true,
                            ResponsesRequestMapper::mapHistory);
            FunctionTool tool = params.tools().orElseThrow().get(0).asFunction();
            assertEquals(false, tool.strict().orElseThrow());
            assertTrue(
                    params.text()
                            .orElseThrow()
                            .format()
                            .orElseThrow()
                            .asJsonSchema()
                            .strict()
                            .isPresent());
        }

        @Test
        void serverToolHistoryIsRestoredFromRawItem() {
            List<ContentBlock> blocks =
                    ResponsesServerToolHelper.decodeBlocks(TestSdkFixtures.webSearchItem());
            List<Msg> messages = List.of(AssistantMessage.builder().content(blocks).build());

            ResponseCreateParams params = mapHistory(baseOptions(), messages);

            List<ResponseInputItem> input = params.input().orElseThrow().asResponse();
            assertEquals(1, input.size());
            assertTrue(input.get(0).isWebSearchCall());
            assertFalse(input.get(0).isFunctionCall());
            assertFalse(input.get(0).isFunctionCallOutput());
        }

        @Test
        void embeddedServerToolResultOwnsRawItemReplay() {
            ResponseOutputItem doneItem = TestSdkFixtures.webSearchItem("done snapshot");
            ResponseOutputItem terminalItem = TestSdkFixtures.webSearchItem("terminal snapshot");
            ToolUseBlock call = ResponsesServerToolHelper.decodeCallBlock(doneItem).orElseThrow();
            ToolResultBlock result =
                    ResponsesServerToolHelper.decodeResultBlock(terminalItem).orElseThrow();

            assertNull(call.getMetadata().get("openai.serverToolItem"));
            List<ContentBlock> blocks = new ArrayList<>();
            blocks.add(call);
            blocks.add(result);
            List<Msg> messages = List.of(AssistantMessage.builder().content(blocks).build());

            ResponseCreateParams params = mapHistory(baseOptions(), messages);

            List<ResponseInputItem> input = params.input().orElseThrow().asResponse();
            assertEquals(1, input.size());
            assertEquals(
                    "terminal snapshot",
                    input.get(0)
                            .asWebSearchCall()
                            .actionOrThrow()
                            .asSearch()
                            .query()
                            .orElseThrow());
        }

        @Test
        void separatedServerToolHistoryRestoresCallAndResultItems() {
            List<ContentBlock> blocks = new ArrayList<>();
            blocks.addAll(
                    ResponsesServerToolHelper.decodeBlocks(TestSdkFixtures.toolSearchCallItem()));
            ResponsesServerToolHelper.decodeResultBlock(TestSdkFixtures.toolSearchOutputItem())
                    .ifPresent(blocks::add);
            List<Msg> messages = List.of(AssistantMessage.builder().content(blocks).build());

            ResponseCreateParams params = mapHistory(baseOptions(), messages);

            List<ResponseInputItem> input = params.input().orElseThrow().asResponse();
            assertEquals(2, input.size());
            assertTrue(input.get(0).isToolSearchCall());
            assertTrue(input.get(1).isToolSearchOutput());
            assertFalse(input.get(1).isFunctionCallOutput());
        }

        @Test
        void functionCallNamespaceIsPreservedForHistoryReplay() {
            ResponseOutputItem item =
                    ResponseOutputItem.ofFunctionCall(
                            ResponseFunctionToolCall.builder()
                                    .callId("call_weather")
                                    .name("get_weather")
                                    .namespace("weather")
                                    .arguments("{\"city\":\"Shanghai\"}")
                                    .build());
            ChatResponse parsed =
                    ResponsesResponseParser.parse(
                            TestSdkFixtures.completedResponse(List.of(item)), MODEL, Instant.now());
            ToolUseBlock call =
                    parsed.getContent().get(0) instanceof ToolUseBlock toolUse ? toolUse : null;
            assertNotNull(call);
            assertEquals(
                    "weather",
                    call.getMetadata().get(OpenAIOfficialConstants.MD_FUNCTION_CALL_NAMESPACE));

            List<Msg> messages = List.of(AssistantMessage.builder().content(List.of(call)).build());
            ResponseCreateParams params = mapHistory(baseOptions(), messages);

            ResponseFunctionToolCall replayed =
                    params.input().orElseThrow().asResponse().get(0).asFunctionCall();
            assertEquals("weather", replayed.namespace().orElseThrow());
        }

        @Test
        void responseFormatJsonSchemaSchemaLevelStrictTrue() {
            JsonSchema schema =
                    JsonSchema.builder()
                            .name("Result")
                            .schema(Map.of("type", "object"))
                            .strict(true)
                            .build();
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(ResponseFormat.jsonSchema(schema))
                            .build();
            ResponseCreateParams params =
                    ResponsesRequestMapper.map(
                            List.of(SystemMessage.builder().content(text("s")).build()),
                            null,
                            null,
                            opts,
                            null,
                            null,
                            ResponsesRequestMapper::mapHistory);
            assertTrue(params.text().isPresent());
            assertTrue(params.text().orElseThrow().format().orElseThrow().isJsonSchema());
            assertEquals(
                    true,
                    params.text()
                            .orElseThrow()
                            .format()
                            .orElseThrow()
                            .asJsonSchema()
                            .strict()
                            .orElseThrow());
        }

        @Test
        void responseFormatJsonSchemaSchemaLevelOverridesBuilder() {
            JsonSchema schema =
                    JsonSchema.builder()
                            .name("Result")
                            .schema(Map.of("type", "object"))
                            .strict(false)
                            .build();
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .responseFormat(ResponseFormat.jsonSchema(schema))
                            .build();
            ResponseCreateParams params =
                    ResponsesRequestMapper.map(
                            List.of(SystemMessage.builder().content(text("s")).build()),
                            null,
                            null,
                            opts,
                            null,
                            true,
                            ResponsesRequestMapper::mapHistory);
            assertTrue(params.text().isPresent());
            assertTrue(params.text().orElseThrow().format().orElseThrow().isJsonSchema());
            assertEquals(
                    false,
                    params.text()
                            .orElseThrow()
                            .format()
                            .orElseThrow()
                            .asJsonSchema()
                            .strict()
                            .orElseThrow());
        }
    }

    // ── Prompt cache options detail ───────────────────────────────

    @Nested
    class PromptCacheOptionsDetail {

        @Test
        void promptCacheOptionsWithModeAndTtl() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam(
                                    "prompt_cache_options",
                                    Map.of("mode", "explicit", "ttl", "30m"))
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.promptCacheOptions().isPresent());
            assertEquals(
                    "explicit",
                    params.promptCacheOptions().orElseThrow().mode().orElseThrow().asString());
            assertEquals(
                    "30m",
                    params.promptCacheOptions().orElseThrow().ttl().orElseThrow().asString());
        }

        @Test
        void promptCacheOptionsCoexistsWithPromptCacheKey() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("prompt_cache_key", "key1")
                            .additionalBodyParam("prompt_cache_options", Map.of("mode", "implicit"))
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertEquals("key1", params.promptCacheKey().orElseThrow());
            assertTrue(params.promptCacheOptions().isPresent());
            assertEquals(
                    "implicit",
                    params.promptCacheOptions().orElseThrow().mode().orElseThrow().asString());
        }

        @Test
        void promptCacheOptionsWithOnlyMode() {
            GenerateOptions opts =
                    GenerateOptions.builder().modelName(MODEL).stream(false)
                            .additionalBodyParam("prompt_cache_options", Map.of("mode", "explicit"))
                            .build();
            ResponseCreateParams params = mapWith(opts, null, null);
            assertTrue(params.promptCacheOptions().isPresent());
            assertTrue(params.promptCacheOptions().orElseThrow().mode().isPresent());
            assertFalse(params.promptCacheOptions().orElseThrow().ttl().isPresent());
        }
    }
}
