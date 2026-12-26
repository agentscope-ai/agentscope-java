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
package io.agentscope.extensions.model.anthropic.formatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anthropic.core.JsonNull;
import com.anthropic.core.ObjectMappers;
import com.anthropic.models.messages.CitationCharLocationParam;
import com.anthropic.models.messages.CitationsConfigParam;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.ContentBlockSourceContent;
import com.anthropic.models.messages.DocumentBlockParam;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.SearchResultBlockParam;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUnion;
import com.anthropic.models.messages.WebSearchTool20250305;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.anthropic.tool.AnthropicServerTool;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Unit tests for AnthropicToolsHelper. */
class AnthropicToolsHelperTest {

    /** Helper method to create a builder with required dummy message. */
    private MessageCreateParams.Builder createBuilder() {
        return MessageCreateParams.builder()
                .model("claude-sonnet-4-5-20250929")
                .maxTokens(1024)
                .addMessage(MessageParam.ofUser("test"));
    }

    private static GenerateOptions.Builder legacyOptions() {
        return GenerateOptions.builder().additionalHeader("anthropic-version", "2023-06-01");
    }

    private static JsonNode requestBody(MessageCreateParams params) {
        return ObjectMappers.jsonMapper().valueToTree(params._body());
    }

    @Test
    void additionalBodyKeepsExplicitJsonNullButOmitsNullMapEntries() {
        var nested = new HashMap<String, Object>();
        nested.put("omitted", null);
        nested.put("kept", JsonNull.of());
        var options =
                GenerateOptions.builder()
                        .additionalBodyParam("nested", Map.of("items", List.of(nested)))
                        .additionalBodyParam("explicit", null)
                        .build();
        var builder = createBuilder();

        AnthropicToolsHelper.applyOptions(builder, options, null);

        var body = requestBody(builder.build());
        assertTrue(body.at("/nested/items/0/omitted").isMissingNode());
        assertTrue(body.at("/nested/items/0/kept").isNull());
        assertTrue(body.path("explicit").isNull());
    }

    @Test
    void rejectsCitationsOnUserTextAcrossContentShapes() {
        var text =
                TextBlockParam.builder()
                        .text("reference")
                        .addCitation(
                                CitationCharLocationParam.builder()
                                        .citedText("reference")
                                        .documentIndex(0)
                                        .documentTitle("guide")
                                        .startCharIndex(0)
                                        .endCharIndex(9)
                                        .build())
                        .build();
        var search =
                SearchResultBlockParam.builder()
                        .title("Search result")
                        .source("https://example.com")
                        .addContent(text)
                        .build();
        var document =
                DocumentBlockParam.builder()
                        .contentSourceOfBlockSource(List.of(ContentBlockSourceContent.ofText(text)))
                        .build();

        for (var block :
                List.of(
                        ContentBlockParam.ofText(text),
                        ContentBlockParam.ofSearchResult(search),
                        ContentBlockParam.ofDocument(document),
                        userToolResult(ToolResultBlockParam.Content.Block.ofText(text)),
                        userToolResult(ToolResultBlockParam.Content.Block.ofSearchResult(search)),
                        userToolResult(ToolResultBlockParam.Content.Block.ofDocument(document)))) {
            var params =
                    createBuilder()
                            .addMessage(MessageParam.ofUserOfContentBlockParams(List.of(block)))
                            .build();
            var error =
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> AnthropicToolsHelper.validateMessageHistory(params));
            assertTrue(error.getMessage().contains("citations on text in user message 1"));
            AnthropicToolsHelper.validateMessageHistory(
                    params.toBuilder()
                            .putAdditionalHeader("anthropic-version", "2023-06-01")
                            .build());
        }
    }

    private static ContentBlockParam userToolResult(ToolResultBlockParam.Content.Block block) {
        return ContentBlockParam.ofToolResult(
                ToolResultBlockParam.builder()
                        .toolUseId("toolu_123")
                        .contentOfBlocks(List.of(block))
                        .build());
    }

    @Test
    void rejectsConflictingVersionsWithinTheSameOptions() {
        var options = legacyOptions().additionalHeader("Anthropic-Version", "2026-10-21").build();

        var error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> AnthropicToolsHelper.applyOptions(createBuilder(), options, null));

        assertEquals("Conflicting anthropic-version headers", error.getMessage());
    }

    @Test
    void preservesUserDocumentsAndNestedToolResultDocuments() {
        var document =
                DocumentBlockParam.builder()
                        .textSource("document")
                        .citations(CitationsConfigParam.builder().enabled(true).build())
                        .build();
        var toolResult =
                ToolResultBlockParam.builder()
                        .toolUseId("toolu_123")
                        .contentOfBlocks(
                                List.of(ToolResultBlockParam.Content.Block.ofDocument(document)))
                        .build();
        var params =
                createBuilder()
                        .addMessage(
                                MessageParam.ofUserOfContentBlockParams(
                                        List.of(
                                                ContentBlockParam.ofDocument(document),
                                                ContentBlockParam.ofToolResult(toolResult))))
                        .build();

        AnthropicToolsHelper.validateMessageHistory(params);

        var body = requestBody(params);
        assertTrue(body.at("/messages/1/content/0/citations/enabled").asBoolean());
        assertTrue(body.at("/messages/1/content/1/content/0/citations/enabled").asBoolean());
    }

    @Test
    void testApplyToolsWithSimpleSchema() {
        MessageCreateParams.Builder builder = createBuilder();

        Map<String, Object> parameters = new HashMap<>();
        var querySchema = new HashMap<String, Object>();
        querySchema.put("type", "string");
        querySchema.put("description", null);
        querySchema.put("default", JsonNull.of());
        parameters.put("type", "object");
        parameters.put("properties", Map.of("query", querySchema));
        parameters.put("required", List.of("query"));

        ToolSchema toolSchema =
                ToolSchema.builder()
                        .name("search")
                        .description("Search for information")
                        .parameters(parameters)
                        .build();

        GenerateOptions options = GenerateOptions.builder().build();
        AnthropicToolsHelper.applyTools(builder, List.of(toolSchema), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.tools().isPresent());
        List<ToolUnion> tools = params.tools().get();
        assertEquals(1, tools.size());

        assertTrue(tools.get(0).isTool());
        Tool tool = tools.get(0).asTool();
        assertEquals("search", tool.name());
        assertEquals("Search for information", tool.description().get());
        var body = requestBody(params);
        assertTrue(body.at("/tools/0/input_schema/properties/query/description").isMissingNode());
        assertTrue(body.at("/tools/0/input_schema/properties/query/default").isNull());
        // Note: inputSchema validation is handled by Anthropic SDK during API calls
    }

    @Test
    void testApplyToolsWithMultipleSchemas() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema schema1 =
                ToolSchema.builder()
                        .name("tool1")
                        .description("First tool")
                        .parameters(Map.of("type", "object"))
                        .build();

        ToolSchema schema2 =
                ToolSchema.builder()
                        .name("tool2")
                        .description("Second tool")
                        .parameters(Map.of("type", "object"))
                        .build();

        GenerateOptions options = GenerateOptions.builder().build();
        AnthropicToolsHelper.applyTools(builder, List.of(schema1, schema2), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.tools().isPresent());
        assertEquals(2, params.tools().get().size());
    }

    @Test
    void testApplyToolsWithNullOrEmptyList() {
        MessageCreateParams.Builder builder = createBuilder();

        // Null list
        AnthropicToolsHelper.applyTools(builder, null, null);
        MessageCreateParams params1 = builder.build();
        assertTrue(params1.tools().isEmpty());

        // Empty list
        builder = createBuilder();
        AnthropicToolsHelper.applyTools(builder, List.of(), null);
        MessageCreateParams params2 = builder.build();
        assertTrue(params2.tools().isEmpty());
    }

    @Test
    void testApplyToolChoiceAuto() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema schema =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();

        GenerateOptions options =
                GenerateOptions.builder().toolChoice(new ToolChoice.Auto()).build();
        AnthropicToolsHelper.applyTools(builder, List.of(schema), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.toolChoice().isPresent());
        assertTrue(params.toolChoice().get().isAuto());
    }

    @Test
    void testApplyToolChoiceNone() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema schema =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();

        GenerateOptions options =
                GenerateOptions.builder().toolChoice(new ToolChoice.None()).build();
        AnthropicToolsHelper.applyTools(builder, List.of(schema), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.toolChoice().isPresent());
        // None correctly maps to "none" in Anthropic — tools exist but are disabled for this turn
        assertTrue(params.toolChoice().get().isNone());
        // Exclusive: must not be confused with "any" (forced tool use) or "auto"
        assertTrue(!params.toolChoice().get().isAny());
        assertTrue(!params.toolChoice().get().isAuto());

        // Tools list must still be present and intact
        assertTrue(params.tools().isPresent());
        assertEquals(1, params.tools().get().size());
    }

    @Test
    void testApplyToolChoiceNoneWithEmptyToolsSkipsToolChoice() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options =
                GenerateOptions.builder().toolChoice(new ToolChoice.None()).build();
        // Empty tools list — applyTools returns early, toolChoice should not be set
        AnthropicToolsHelper.applyTools(builder, List.of(), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.toolChoice().isEmpty());
    }

    @Test
    void testApplyToolChoiceRequired() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema schema =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();

        GenerateOptions options =
                GenerateOptions.builder().toolChoice(new ToolChoice.Required()).build();
        AnthropicToolsHelper.applyTools(builder, List.of(schema), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.toolChoice().isPresent());
        // Required maps to "any" in Anthropic
        assertTrue(params.toolChoice().get().isAny());
    }

    @Test
    void testApplyToolChoiceSpecific() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema schema =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();

        GenerateOptions options =
                GenerateOptions.builder().toolChoice(new ToolChoice.Specific("search")).build();
        AnthropicToolsHelper.applyTools(builder, List.of(schema), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.toolChoice().isPresent());
        assertTrue(params.toolChoice().get().isTool());
        assertEquals("search", params.toolChoice().get().asTool().name());
    }

    @Test
    void testApplyToolChoiceAutoWithParallelDisabled() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema schema =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();

        GenerateOptions options =
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Auto())
                        .parallelToolCalls(false)
                        .build();
        AnthropicToolsHelper.applyTools(builder, List.of(schema), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.toolChoice().isPresent());
        assertTrue(params.toolChoice().get().isAuto());
        // parallelToolCalls=false -> disable_parallel_tool_use=true
        assertTrue(params.toolChoice().get().asAuto().disableParallelToolUse().isPresent());
        assertTrue(params.toolChoice().get().asAuto().disableParallelToolUse().get());
    }

    @Test
    void testApplyToolChoiceAutoWithParallelEnabled() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema schema =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();

        GenerateOptions options =
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Auto())
                        .parallelToolCalls(true)
                        .build();
        AnthropicToolsHelper.applyTools(builder, List.of(schema), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.toolChoice().isPresent());
        assertTrue(params.toolChoice().get().isAuto());
        // parallelToolCalls=true -> disable_parallel_tool_use=false
        assertTrue(params.toolChoice().get().asAuto().disableParallelToolUse().isPresent());
        assertTrue(!params.toolChoice().get().asAuto().disableParallelToolUse().get());
    }

    @Test
    void testApplyToolChoiceRequiredWithParallelDisabled() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema schema =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();

        GenerateOptions options =
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Required())
                        .parallelToolCalls(false)
                        .build();
        AnthropicToolsHelper.applyTools(builder, List.of(schema), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.toolChoice().isPresent());
        assertTrue(params.toolChoice().get().isAny());
        // Required maps to "any"; disable_parallel_tool_use=true
        assertTrue(params.toolChoice().get().asAny().disableParallelToolUse().isPresent());
        assertTrue(params.toolChoice().get().asAny().disableParallelToolUse().get());
    }

    @Test
    void testAllowedToolsFiltersClientSchemasAndRejectsUnknownNames() {
        MessageCreateParams.Builder builder = createBuilder();
        ToolSchema weather =
                ToolSchema.builder()
                        .name("weather")
                        .description("Weather")
                        .parameters(Map.of("type", "object"))
                        .build();
        ToolSchema search =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();

        GenerateOptions options =
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Auto(List.of("search")))
                        .build();
        AnthropicToolsHelper.applyTools(builder, List.of(weather, search), options);

        MessageCreateParams params = builder.build();
        assertEquals(1, params.tools().orElseThrow().size());
        assertEquals("search", params.tools().orElseThrow().get(0).asTool().name());
        assertTrue(params.toolChoice().orElseThrow().isAuto());

        GenerateOptions invalid =
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Auto(List.of("missing")))
                        .build();
        assertThrows(
                IllegalArgumentException.class,
                () -> AnthropicToolsHelper.applyTools(createBuilder(), List.of(weather), invalid));
    }

    @Test
    void testAllowedToolsWithServerToolsAndSpecificValidation() {
        ToolSchema weather =
                ToolSchema.builder()
                        .name("weather")
                        .description("Weather")
                        .parameters(Map.of("type", "object"))
                        .build();
        ToolSchema search =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();
        AnthropicServerTool webSearch =
                AnthropicServerTool.of(
                        ToolUnion.ofWebSearchTool20250305(WebSearchTool20250305.builder().build()));

        // Allowed client subset retains server tools alongside filtered client tools.
        MessageCreateParams.Builder subsetBuilder = createBuilder();
        AnthropicToolsHelper.applyTools(
                subsetBuilder,
                List.of(weather, search),
                List.of(webSearch),
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Auto(List.of("search")))
                        .build(),
                null);
        MessageCreateParams subsetParams = subsetBuilder.build();
        assertEquals(2, subsetParams.tools().orElseThrow().size());
        assertTrue(subsetParams.tools().orElseThrow().get(0).isWebSearchTool20250305());
        assertEquals("search", subsetParams.tools().orElseThrow().get(1).asTool().name());

        // Server tool names are not valid in client allowedTools.
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        AnthropicToolsHelper.applyTools(
                                createBuilder(),
                                List.of(weather),
                                List.of(webSearch),
                                GenerateOptions.builder()
                                        .toolChoice(
                                                new ToolChoice.Auto(List.of(webSearch.getName())))
                                        .build(),
                                null));

        // Unrestricted Specific targeting a server tool is accepted; unknown Specific is rejected.
        MessageCreateParams.Builder serverSpecificBuilder = createBuilder();
        AnthropicToolsHelper.applyTools(
                serverSpecificBuilder,
                List.of(weather),
                List.of(webSearch),
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Specific(webSearch.getName()))
                        .build(),
                null);
        assertEquals(
                webSearch.getName(),
                serverSpecificBuilder.build().toolChoice().orElseThrow().asTool().name());

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        AnthropicToolsHelper.applyTools(
                                createBuilder(),
                                List.of(weather),
                                List.of(webSearch),
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Specific("missing"))
                                        .build(),
                                null));

        // Server-tools-only calls still reject client allowedTools rather than leaking server
        // tools.
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        AnthropicToolsHelper.applyTools(
                                createBuilder(),
                                List.of(),
                                List.of(webSearch),
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Auto(List.of("weather")))
                                        .build(),
                                null));

        // Tool-less calls skip allowedTools validation and omit tools/toolChoice (matching Python).
        MessageCreateParams.Builder emptyToolsBuilder = createBuilder();
        AnthropicToolsHelper.applyTools(
                emptyToolsBuilder,
                List.of(),
                List.of(),
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Auto(List.of("missing")))
                        .build(),
                null);
        MessageCreateParams emptyToolsParams = emptyToolsBuilder.build();
        assertTrue(emptyToolsParams.tools().isEmpty());
        assertTrue(emptyToolsParams.toolChoice().isEmpty());
    }

    @Test
    void testApplyToolChoiceSpecificWithParallelDisabled() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema schema =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();

        GenerateOptions options =
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Specific("search"))
                        .parallelToolCalls(false)
                        .build();
        AnthropicToolsHelper.applyTools(builder, List.of(schema), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.toolChoice().isPresent());
        assertTrue(params.toolChoice().get().isTool());
        assertEquals("search", params.toolChoice().get().asTool().name());
        // disable_parallel_tool_use=true
        assertTrue(params.toolChoice().get().asTool().disableParallelToolUse().isPresent());
        assertTrue(params.toolChoice().get().asTool().disableParallelToolUse().get());
    }

    @Test
    void testApplyToolChoiceNoneWithParallelDisabled() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema schema =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();

        GenerateOptions options =
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.None())
                        .parallelToolCalls(false)
                        .build();
        AnthropicToolsHelper.applyTools(builder, List.of(schema), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.toolChoice().isPresent());
        // None correctly maps to "none"; disable_parallel_tool_use is not supported and ignored
        assertTrue(params.toolChoice().get().isNone());
        assertTrue(!params.toolChoice().get().isAny());
        assertTrue(!params.toolChoice().get().isAuto());
    }

    @Test
    void testApplyToolsParallelDisabledWithoutToolChoice() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema schema =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();

        // Only parallelToolCalls is set, no explicit toolChoice
        GenerateOptions options = GenerateOptions.builder().parallelToolCalls(false).build();
        AnthropicToolsHelper.applyTools(builder, List.of(schema), options);

        MessageCreateParams params = builder.build();
        // An implicit "auto" tool_choice is created to carry disable_parallel_tool_use
        assertTrue(params.toolChoice().isPresent());
        assertTrue(params.toolChoice().get().isAuto());
        assertTrue(params.toolChoice().get().asAuto().disableParallelToolUse().isPresent());
        assertTrue(params.toolChoice().get().asAuto().disableParallelToolUse().get());
    }

    @Test
    void testServerOnlyToolsApplyParallelToolUseOptions() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options = GenerateOptions.builder().parallelToolCalls(false).build();
        AnthropicToolsHelper.applyTools(
                builder, List.of(), List.of(webSearchServerTool()), options, null);

        MessageCreateParams params = builder.build();
        assertTrue(params.tools().isPresent());
        assertEquals(1, params.tools().get().size());
        assertTrue(params.tools().get().get(0).isWebSearchTool20250305());
        assertTrue(params.toolChoice().isPresent());
        assertTrue(params.toolChoice().get().isAuto());
        assertTrue(params.toolChoice().get().asAuto().disableParallelToolUse().isPresent());
        assertTrue(params.toolChoice().get().asAuto().disableParallelToolUse().get());
    }

    @Test
    void testServerOnlyToolsApplyToolChoice() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options =
                GenerateOptions.builder().toolChoice(new ToolChoice.Specific("web_search")).build();
        AnthropicToolsHelper.applyTools(
                builder, List.of(), List.of(webSearchServerTool()), options, null);

        MessageCreateParams params = builder.build();
        assertTrue(params.toolChoice().isPresent());
        assertTrue(params.toolChoice().get().isTool());
        assertEquals("web_search", params.toolChoice().get().asTool().name());
    }

    @Test
    void testClientAndServerToolsAreAppliedAsOneToolSet() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema clientTool =
                ToolSchema.builder()
                        .name("get_weather")
                        .description("Get weather")
                        .parameters(Map.of("type", "object"))
                        .build();
        GenerateOptions options = GenerateOptions.builder().parallelToolCalls(false).build();
        AnthropicToolsHelper.applyTools(
                builder, List.of(clientTool), List.of(webSearchServerTool()), options, null);

        MessageCreateParams params = builder.build();
        assertTrue(params.tools().isPresent());
        assertEquals(2, params.tools().get().size());
        assertTrue(params.tools().get().get(0).isWebSearchTool20250305());
        assertTrue(params.tools().get().get(1).isTool());
        assertEquals("get_weather", params.tools().get().get(1).asTool().name());
        assertTrue(params.toolChoice().isPresent());
        assertTrue(params.toolChoice().get().isAuto());
        assertTrue(params.toolChoice().get().asAuto().disableParallelToolUse().get());
    }

    @Test
    void testClientAndServerToolNameCollisionFailsFast() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema clientTool =
                ToolSchema.builder()
                        .name("web_search")
                        .description("Local search")
                        .parameters(Map.of("type", "object"))
                        .build();

        IllegalArgumentException exception =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                AnthropicToolsHelper.applyTools(
                                        builder,
                                        List.of(clientTool),
                                        List.of(webSearchServerTool()),
                                        GenerateOptions.builder().build(),
                                        null));
        assertTrue(exception.getMessage().contains("web_search"));
        assertTrue(builder.build().tools().isEmpty());
    }

    @Test
    void testApplyToolChoiceAutoWithoutParallel() {
        MessageCreateParams.Builder builder = createBuilder();

        ToolSchema schema =
                ToolSchema.builder()
                        .name("search")
                        .description("Search")
                        .parameters(Map.of("type", "object"))
                        .build();

        // toolChoice set, but parallelToolCalls left null (default behavior)
        GenerateOptions options =
                GenerateOptions.builder().toolChoice(new ToolChoice.Auto()).build();
        AnthropicToolsHelper.applyTools(builder, List.of(schema), options);

        MessageCreateParams params = builder.build();
        assertTrue(params.toolChoice().isPresent());
        assertTrue(params.toolChoice().get().isAuto());
        // No disable_parallel_tool_use set -> Anthropic default (parallel enabled)
        assertTrue(params.toolChoice().get().asAuto().disableParallelToolUse().isEmpty());
    }

    @Test
    void testApplyOptionsWithTemperature() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options = legacyOptions().temperature(0.7).build();

        AnthropicToolsHelper.applyOptions(builder, options, null);

        MessageCreateParams params = builder.build();
        assertEquals(0.7, requestBody(params).path("temperature").asDouble(), 0.001);
    }

    @Test
    void testApplyOptionsWithTopP() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options = legacyOptions().topP(0.9).build();

        AnthropicToolsHelper.applyOptions(builder, options, null);

        MessageCreateParams params = builder.build();
        assertEquals(0.9, requestBody(params).path("top_p").asDouble(), 0.001);
    }

    @Test
    void testApplyOptionsWithMaxTokens() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options = GenerateOptions.builder().maxTokens(2048).build();

        AnthropicToolsHelper.applyOptions(builder, options, null);

        MessageCreateParams params = builder.build();
        assertEquals(2048, params.maxTokens());
    }

    @Test
    void testApplyOptionsWithAllParameters() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options =
                legacyOptions().temperature(0.8).topP(0.95).maxTokens(3000).build();

        AnthropicToolsHelper.applyOptions(builder, options, null);

        MessageCreateParams params = builder.build();
        assertEquals(0.8, requestBody(params).path("temperature").asDouble(), 0.001);
        assertEquals(0.95, requestBody(params).path("top_p").asDouble(), 0.001);
        assertEquals(3000, params.maxTokens());
    }

    @Test
    void testApplyOptionsWithDefaultFallback() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions defaultOptions = legacyOptions().temperature(0.5).topP(0.9).build();

        // No options provided, should use default
        AnthropicToolsHelper.applyOptions(builder, null, defaultOptions);

        MessageCreateParams params = builder.build();
        assertEquals(0.5, requestBody(params).path("temperature").asDouble(), 0.001);
        assertEquals(0.9, requestBody(params).path("top_p").asDouble(), 0.001);
    }

    @Test
    void testApplyOptionsOverridesDefault() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options = legacyOptions().temperature(0.7).build();
        GenerateOptions defaultOptions = legacyOptions().temperature(0.5).build();

        // Options should override default
        AnthropicToolsHelper.applyOptions(builder, options, defaultOptions);

        MessageCreateParams params = builder.build();
        assertEquals(0.7, requestBody(params).path("temperature").asDouble(), 0.001);
    }

    @Test
    void testApplyToolsWithComplexParameters() {
        MessageCreateParams.Builder builder = createBuilder();

        Map<String, Object> properties = new HashMap<>();
        properties.put("name", Map.of("type", "string", "description", "Person name"));
        properties.put("age", Map.of("type", "integer", "minimum", 0, "maximum", 150));
        properties.put("tags", Map.of("type", "array", "items", Map.of("type", "string")));

        Map<String, Object> parameters = new HashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", properties);
        parameters.put("required", List.of("name"));

        ToolSchema schema =
                ToolSchema.builder()
                        .name("create_person")
                        .description("Create a person")
                        .parameters(parameters)
                        .build();

        AnthropicToolsHelper.applyTools(builder, List.of(schema), null);

        MessageCreateParams params = builder.build();
        assertTrue(params.tools().isPresent());
        assertEquals(1, params.tools().get().size());
        assertTrue(params.tools().get().get(0).isTool());
        Tool tool = params.tools().get().get(0).asTool();
        assertEquals("create_person", tool.name());
        // Note: inputSchema validation is handled by Anthropic SDK during API calls
    }

    // ==================== New Parameters Tests ====================

    @Test
    void testApplyOptionsWithTopK() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options = legacyOptions().topK(40).build();

        AnthropicToolsHelper.applyOptions(builder, options, null);

        MessageCreateParams params = builder.build();
        assertEquals(40L, requestBody(params).path("top_k").asLong());
    }

    @Test
    void testApplyOptionsWithAdditionalHeaders() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options =
                GenerateOptions.builder()
                        .additionalHeader("X-Custom-Header", "custom-value")
                        .additionalHeader("X-Request-Id", "req-123")
                        .build();

        AnthropicToolsHelper.applyOptions(builder, options, null);

        // Build should succeed with additional headers applied
        MessageCreateParams params = builder.build();
        assertNotNull(params);
    }

    @Test
    void testApplyOptionsWithAdditionalBodyParams() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options =
                GenerateOptions.builder()
                        .additionalBodyParam("custom_param", "value1")
                        .additionalBodyParam("nested_param", Map.of("key", "value"))
                        .build();

        AnthropicToolsHelper.applyOptions(builder, options, null);

        // Build should succeed with additional body params applied
        MessageCreateParams params = builder.build();
        assertNotNull(params);
    }

    @Test
    void testApplyOptionsWithAdditionalQueryParams() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options =
                GenerateOptions.builder()
                        .additionalQueryParam("api_version", "2024-01-01")
                        .additionalQueryParam("debug", "true")
                        .build();

        AnthropicToolsHelper.applyOptions(builder, options, null);

        // Build should succeed with additional query params applied
        MessageCreateParams params = builder.build();
        assertNotNull(params);
    }

    @Test
    void testApplyOptionsWithAllNewParameters() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options =
                legacyOptions()
                        .temperature(0.8)
                        .topK(50)
                        .additionalHeader("X-Api-Key", "secret")
                        .additionalBodyParam("stream", true)
                        .additionalQueryParam("version", "v1")
                        .build();

        AnthropicToolsHelper.applyOptions(builder, options, null);

        MessageCreateParams params = builder.build();
        assertEquals(0.8, requestBody(params).path("temperature").asDouble(), 0.001);
        assertEquals(50L, requestBody(params).path("top_k").asLong());
    }

    @Test
    void testApplyOptionsTopKFromDefaultOptions() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options = legacyOptions().temperature(0.5).build();
        GenerateOptions defaultOptions = legacyOptions().topK(30).build();

        AnthropicToolsHelper.applyOptions(builder, options, defaultOptions);

        MessageCreateParams params = builder.build();
        assertEquals(0.5, requestBody(params).path("temperature").asDouble(), 0.001);
        assertEquals(30L, requestBody(params).path("top_k").asLong());
    }

    @Test
    void testApplyOptionsWithEmptyAdditionalParams() {
        MessageCreateParams.Builder builder = createBuilder();

        GenerateOptions options = legacyOptions().temperature(0.5).build();

        // Should handle empty additional params gracefully
        AnthropicToolsHelper.applyOptions(builder, options, null);

        MessageCreateParams params = builder.build();
        assertEquals(0.5, requestBody(params).path("temperature").asDouble(), 0.001);
    }

    @Test
    void testApplyOptionsMergesAdditionalHeadersFromBothOptionsAndDefault() {
        MessageCreateParams.Builder builder = createBuilder();

        // Default options has header A and B
        GenerateOptions defaultOptions =
                GenerateOptions.builder()
                        .additionalHeader("X-Header-A", "value-a-default")
                        .additionalHeader("X-Header-B", "value-b")
                        .build();

        // Options has header A (override) and C (new)
        GenerateOptions options =
                GenerateOptions.builder()
                        .additionalHeader("X-Header-A", "value-a-override")
                        .additionalHeader("X-Header-C", "value-c")
                        .build();

        // Should merge: A=override, B=value-b, C=value-c
        AnthropicToolsHelper.applyOptions(builder, options, defaultOptions);

        MessageCreateParams params = builder.build();
        assertNotNull(params);
    }

    @Test
    void testApplyOptionsMergesAdditionalBodyParamsFromBothOptionsAndDefault() {
        MessageCreateParams.Builder builder = createBuilder();

        // Default options has param A and B
        GenerateOptions defaultOptions =
                GenerateOptions.builder()
                        .additionalBodyParam("param_a", "value-a-default")
                        .additionalBodyParam("param_b", "value-b")
                        .build();

        // Options has param A (override) and C (new)
        GenerateOptions options =
                GenerateOptions.builder()
                        .additionalBodyParam("param_a", "value-a-override")
                        .additionalBodyParam("param_c", "value-c")
                        .build();

        // Should merge: A=override, B=value-b, C=value-c
        AnthropicToolsHelper.applyOptions(builder, options, defaultOptions);

        MessageCreateParams params = builder.build();
        assertNotNull(params);
    }

    @Test
    void testApplyOptionsMergesAdditionalQueryParamsFromBothOptionsAndDefault() {
        MessageCreateParams.Builder builder = createBuilder();

        // Default options has query param A and B
        GenerateOptions defaultOptions =
                GenerateOptions.builder()
                        .additionalQueryParam("query_a", "value-a-default")
                        .additionalQueryParam("query_b", "value-b")
                        .build();

        // Options has query param A (override) and C (new)
        GenerateOptions options =
                GenerateOptions.builder()
                        .additionalQueryParam("query_a", "value-a-override")
                        .additionalQueryParam("query_c", "value-c")
                        .build();

        // Should merge: A=override, B=value-b, C=value-c
        AnthropicToolsHelper.applyOptions(builder, options, defaultOptions);

        MessageCreateParams params = builder.build();
        assertNotNull(params);
    }

    private static AnthropicServerTool webSearchServerTool() {
        return AnthropicServerTool.of(
                ToolUnion.ofWebSearchTool20250305(WebSearchTool20250305.builder().build()));
    }
}
