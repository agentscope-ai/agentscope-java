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
package io.agentscope.extensions.model.gemini;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.genai.errors.ApiException;
import com.google.genai.errors.ClientException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.errors.ServerException;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.FunctionCallingConfig;
import com.google.genai.types.FunctionCallingConfigMode;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GoogleSearch;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.ProxyOptions;
import com.google.genai.types.Tool;
import com.google.genai.types.ToolConfig;
import com.google.genai.types.UrlContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.test.ModelTestUtils;
import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.core.model.transport.ProxyConfig;
import io.agentscope.extensions.model.gemini.formatter.GeminiChatFormatter;
import io.agentscope.extensions.model.gemini.formatter.GeminiMultiAgentFormatter;
import io.agentscope.extensions.model.gemini.tool.GeminiServerTool;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/**
 * Unit tests for GeminiChatModel.
 *
 * <p>These tests verify the GeminiChatModel behavior including basic configuration, builder
 * pattern, streaming, tool calls, and various API configurations (Gemini API vs Vertex AI).
 *
 * <p>Tests use mock API keys to avoid actual network calls and focus on model construction and
 * configuration validation.
 *
 * <p>Tagged as "unit" - fast running tests without external dependencies.
 */
@Tag("unit")
@DisplayName("GeminiChatModel Unit Tests")
class GeminiChatModelTest {

    private String mockApiKey;

    @BeforeEach
    void setUp() {
        mockApiKey = ModelTestUtils.createMockApiKey();
    }

    @Test
    @DisplayName("Should apply request timeout to Gemini response streams")
    void testAppliesRequestTimeout() {
        GenerateOptions options =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .timeout(Duration.ofMillis(10))
                                        .maxAttempts(1)
                                        .build())
                        .build();

        ModelException error =
                assertThrows(
                        ModelException.class,
                        () ->
                                new TestGeminiChatModel(Flux.never())
                                        .stream(List.of(), List.of(), options)
                                                .blockLast(Duration.ofSeconds(1)));

        assertTrue(error.getMessage().contains("timeout"));
    }

    @Test
    @DisplayName("Should support forcing a specific tool")
    void testSupportsSpecificToolChoice() {
        GeminiChatModel model =
                GeminiChatModel.builder().apiKey(mockApiKey).modelName("gemini-2.0-flash").build();

        assertTrue(model.supportsToolChoiceSpecific());
    }

    @Test
    @DisplayName("Should retry Gemini response streams according to execution config")
    void testRetriesRequestThroughStreamEntryPoint() {
        AtomicInteger attempts = new AtomicInteger();
        GenerateOptions options =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .maxAttempts(2)
                                        .initialBackoff(Duration.ofMillis(1))
                                        .maxBackoff(Duration.ofMillis(1))
                                        .retryOn(error -> true)
                                        .build())
                        .build();

        assertThrows(
                RuntimeException.class,
                () ->
                        new TestGeminiChatModel(
                                        Flux.defer(
                                                () -> {
                                                    attempts.incrementAndGet();
                                                    return Flux.error(
                                                            new IllegalStateException("failed"));
                                                }))
                                .stream(List.of(), List.of(), options).blockLast());

        assertEquals(2, attempts.get());
    }

    @Test
    @DisplayName("Should create model with valid configuration")
    void testBasicModelCreation() {
        GeminiChatModel model =
                GeminiChatModel.builder().apiKey(mockApiKey).modelName("gemini-2.0-flash").build();

        assertNotNull(model, "Model should be created");
        assertEquals("gemini-2.0-flash", model.getModelName());
    }

    @Test
    @DisplayName("Should use default model name when not specified")
    void testDefaultModelName() {
        GeminiChatModel model = GeminiChatModel.builder().apiKey(mockApiKey).build();

        assertNotNull(model, "Model should be created");
        assertEquals("gemini-3.8-flash", model.getModelName());
        assertEquals(1_048_576, model.getContextWindowSize());
    }

    @Test
    @DisplayName("Should create model with Gemini API configuration")
    void testGeminiAPIConfiguration() {
        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .streamEnabled(true)
                        .build();

        assertNotNull(model, "Gemini API model should be created");
    }

    @Test
    @DisplayName("Should handle streaming configuration")
    void testStreamingConfiguration() {
        // Create streaming model
        GeminiChatModel streamingModel =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .streamEnabled(true)
                        .build();

        assertNotNull(streamingModel, "Streaming model should be created");

        // Create non-streaming model
        GeminiChatModel nonStreamingModel =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .streamEnabled(false)
                        .build();

        assertNotNull(nonStreamingModel, "Non-streaming model should be created");
    }

    @Test
    @DisplayName("Should support tool calling configuration")
    void testToolCallConfiguration() {
        // Create model
        GeminiChatModel modelWithTools =
                GeminiChatModel.builder().apiKey(mockApiKey).modelName("gemini-2.0-flash").build();

        assertNotNull(modelWithTools, "Model with tools should be created");

        // Tool schemas can be passed in stream call
        List<ToolSchema> tools =
                List.of(ModelTestUtils.createSimpleToolSchema("test_tool", "A test tool"));

        assertNotNull(tools, "Tool schemas should be created");
    }

    @Test
    @DisplayName("Should combine function tools and Gemini server tools in request config")
    void testBuildConfigCombinesFunctionAndServerTools() {
        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .serverTools(
                                List.of(
                                        GeminiServerTool.of(
                                                Tool.builder()
                                                        .googleSearch(
                                                                GoogleSearch.builder().build())
                                                        .build()),
                                        GeminiServerTool.of(
                                                Tool.builder()
                                                        .urlContext(UrlContext.builder().build())
                                                        .build())))
                        .build();
        ToolSchema functionTool =
                ModelTestUtils.createSimpleToolSchema("test_tool", "A test function tool");

        GenerateContentConfig config =
                model.buildGenerateContentConfig(List.of(functionTool), null);

        assertEquals(3, config.tools().orElseThrow().size());
        assertTrue(config.tools().orElseThrow().get(0).functionDeclarations().isPresent());
        assertTrue(config.tools().orElseThrow().get(1).googleSearch().isPresent());
        assertTrue(config.tools().orElseThrow().get(2).urlContext().isPresent());
    }

    @Test
    @DisplayName("Should handle error gracefully when API key is invalid")
    void testInvalidApiKey() {
        // Create model with invalid key
        GeminiChatModel invalidModel =
                GeminiChatModel.builder()
                        .apiKey("invalid_key")
                        .modelName("gemini-2.0-flash")
                        .build();

        assertNotNull(invalidModel, "Model should still be created with invalid key");

        // Note: Actual API call would fail, but model creation should succeed
    }

    @Test
    @DisplayName("Should require model name")
    void testModelNameRequired() {
        // Model name is required, but has default value
        assertDoesNotThrow(() -> GeminiChatModel.builder().apiKey(mockApiKey).build());
    }

    @Test
    @DisplayName("Should configure default options")
    void testDefaultOptionsConfiguration() {
        GenerateOptions options =
                GenerateOptions.builder().temperature(0.7).maxTokens(2000).topP(0.95).build();

        GeminiChatModel modelWithOptions =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .defaultOptions(options)
                        .build();

        assertNotNull(modelWithOptions);
    }

    @Test
    @DisplayName("Should return correct model name")
    void testGetModelName() {
        GeminiChatModel gemini20Flash =
                GeminiChatModel.builder().apiKey(mockApiKey).modelName("gemini-2.0-flash").build();

        assertEquals("gemini-2.0-flash", gemini20Flash.getModelName());

        GeminiChatModel gemini15Pro =
                GeminiChatModel.builder().apiKey(mockApiKey).modelName("gemini-1.5-pro").build();

        assertEquals("gemini-1.5-pro", gemini15Pro.getModelName());
    }

    @Test
    @DisplayName("Should create model with custom formatter")
    void testCustomFormatter() {
        // Test with custom formatter
        assertDoesNotThrow(
                () -> {
                    GeminiChatModel modelWithFormatter =
                            GeminiChatModel.builder()
                                    .apiKey(mockApiKey)
                                    .modelName("gemini-2.0-flash")
                                    .formatter(new GeminiChatFormatter())
                                    .build();

                    assertNotNull(modelWithFormatter);
                });
    }

    @Test
    @DisplayName("Should handle GenerateOptions configuration")
    void testGenerateOptionsConfiguration() {
        GenerateOptions options =
                GenerateOptions.builder()
                        .temperature(0.8)
                        .maxTokens(2000)
                        .topP(0.95)
                        .frequencyPenalty(0.2)
                        .presencePenalty(0.1)
                        .build();

        GeminiChatModel modelWithOptions =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .defaultOptions(options)
                        .build();

        assertNotNull(modelWithOptions);
    }

    @Test
    @DisplayName("Should build with minimal parameters")
    void testMinimalBuilder() {
        GeminiChatModel minimalModel =
                GeminiChatModel.builder().apiKey(mockApiKey).modelName("gemini-2.0-flash").build();

        assertNotNull(minimalModel);
        assertNotNull(minimalModel.getModelName());
    }

    @Test
    @DisplayName("Should handle thinking mode configuration")
    void testThinkingModeConfiguration() {
        // Test with thinking budget
        GenerateOptions thinkingOptions = GenerateOptions.builder().thinkingBudget(2000).build();

        GeminiChatModel thinkingModel =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash-thinking")
                        .defaultOptions(thinkingOptions)
                        .build();

        assertNotNull(thinkingModel);
    }

    @Test
    @DisplayName("Should create vision model")
    void testVisionModelCreation() {
        GeminiChatModel visionModel =
                GeminiChatModel.builder().apiKey(mockApiKey).modelName("gemini-1.5-pro").build();

        assertNotNull(visionModel);
        assertEquals("gemini-1.5-pro", visionModel.getModelName());
    }

    @Test
    @DisplayName("Should support multiagent formatter")
    void testMultiAgentFormatterConfiguration() {
        GeminiChatModel multiAgentModel =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .formatter(new GeminiMultiAgentFormatter())
                        .build();

        assertNotNull(multiAgentModel);
    }

    @Test
    @DisplayName("Should support different formatter types")
    void testDifferentFormatterTypes() {
        // Chat formatter
        GeminiChatModel chatModel =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .formatter(new GeminiChatFormatter())
                        .build();
        assertNotNull(chatModel);

        // MultiAgent formatter
        GeminiChatModel multiAgentModel =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .formatter(new GeminiMultiAgentFormatter())
                        .build();
        assertNotNull(multiAgentModel);
    }

    @Test
    @DisplayName("Should configure HTTP options")
    void testHttpOptionsConfiguration() {
        HttpOptions httpOptions = HttpOptions.builder().build();

        GeminiChatModel modelWithHttpOptions =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .httpOptions(httpOptions)
                        .build();

        assertNotNull(modelWithHttpOptions);
    }

    @Test
    @DisplayName("Should configure custom base URL")
    void testBaseUrlConfiguration() throws Exception {
        String baseUrl = "https://custom-gemini-endpoint.example";

        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .baseUrl(baseUrl)
                        .build();

        assertNotNull(model);
        assertEquals(baseUrl, getHttpOptions(model).baseUrl().orElseThrow());
    }

    @Test
    @DisplayName("Should override HTTP options base URL while preserving other settings")
    void testBaseUrlOverridesHttpOptionsBaseUrl() throws Exception {
        HttpOptions httpOptions =
                HttpOptions.builder()
                        .baseUrl("https://original-gemini-endpoint.example")
                        .apiVersion("v1beta")
                        .timeout(3210)
                        .build();

        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .httpOptions(httpOptions)
                        .baseUrl("https://override-gemini-endpoint.example")
                        .build();

        HttpOptions effectiveHttpOptions = getHttpOptions(model);
        assertNotNull(effectiveHttpOptions);
        assertEquals(
                "https://override-gemini-endpoint.example",
                effectiveHttpOptions.baseUrl().orElseThrow());
        assertEquals("v1beta", effectiveHttpOptions.apiVersion().orElseThrow());
        assertEquals(3210, effectiveHttpOptions.timeout().orElseThrow());
    }

    @Test
    @DisplayName("Should handle all generation options")
    void testAllGenerateOptions() {
        GenerateOptions fullOptions =
                GenerateOptions.builder()
                        .temperature(0.7)
                        .maxTokens(1500)
                        .topP(0.9)
                        .frequencyPenalty(0.3)
                        .presencePenalty(0.2)
                        .thinkingBudget(2000)
                        .build();

        GeminiChatModel modelWithFullOptions =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .defaultOptions(fullOptions)
                        .build();

        assertNotNull(modelWithFullOptions);
    }

    @Test
    @DisplayName("Should build with all builder methods for Gemini API")
    void testCompleteBuilderForGeminiAPI() {
        GenerateOptions options =
                GenerateOptions.builder()
                        .temperature(0.8)
                        .maxTokens(2000)
                        .topP(0.95)
                        .frequencyPenalty(0.2)
                        .presencePenalty(0.1)
                        .build();

        HttpOptions httpOptions = HttpOptions.builder().build();

        GeminiChatModel completeModel =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .streamEnabled(true)
                        .defaultOptions(options)
                        .formatter(new GeminiChatFormatter())
                        .httpOptions(httpOptions)
                        .build();

        assertNotNull(completeModel);
        assertEquals("gemini-2.0-flash", completeModel.getModelName());
    }

    @Test
    @DisplayName("Should support gemini-2.0-flash-exp model")
    void testExperimentalModelCreation() {
        GeminiChatModel expModel =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash-exp")
                        .build();

        assertNotNull(expModel);
        assertEquals("gemini-2.0-flash-exp", expModel.getModelName());
    }

    @Test
    @DisplayName("Should support gemini-2.0-flash-thinking model")
    void testThinkingModelCreation() {
        GeminiChatModel thinkingModel =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash-thinking")
                        .build();

        assertNotNull(thinkingModel);
        assertEquals("gemini-2.0-flash-thinking", thinkingModel.getModelName());
    }

    @Test
    @DisplayName("Should handle close operation gracefully")
    void testCloseOperation() {
        GeminiChatModel model =
                GeminiChatModel.builder().apiKey(mockApiKey).modelName("gemini-2.0-flash").build();

        assertNotNull(model);

        // Should not throw exception
        assertDoesNotThrow(() -> model.close());
    }

    @Test
    @DisplayName("Should handle multiple close calls")
    void testMultipleCloseCall() {
        GeminiChatModel model =
                GeminiChatModel.builder().apiKey(mockApiKey).modelName("gemini-2.0-flash").build();

        assertDoesNotThrow(
                () -> {
                    model.close();
                    model.close(); // Should handle gracefully
                });
    }

    @Test
    @DisplayName("Should apply model-default Specific tool choice identically to per-call Specific")
    void testDefaultToolChoiceSpecificMatchesPerCallSpecific() {
        List<ToolSchema> tools =
                List.of(ModelTestUtils.createSimpleToolSchema("get_weather", "Get the weather"));

        GeminiChatModel withDefault =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Specific("get_weather"))
                                        .build())
                        .build();
        GeminiChatModel withoutDefault =
                GeminiChatModel.builder().apiKey(mockApiKey).modelName("gemini-2.0-flash").build();

        GenerateContentConfig fromDefault = withDefault.buildGenerateContentConfig(tools, null);
        GenerateContentConfig fromPerCall =
                withoutDefault.buildGenerateContentConfig(
                        tools,
                        GenerateOptions.builder()
                                .toolChoice(new ToolChoice.Specific("get_weather"))
                                .build());

        FunctionCallingConfig defaultFunctionCalling =
                fromDefault.toolConfig().orElseThrow().functionCallingConfig().orElseThrow();
        FunctionCallingConfig perCallFunctionCalling =
                fromPerCall.toolConfig().orElseThrow().functionCallingConfig().orElseThrow();

        assertEquals(
                FunctionCallingConfigMode.Known.ANY,
                defaultFunctionCalling.mode().orElseThrow().knownEnum());
        assertEquals(
                List.of("get_weather"),
                defaultFunctionCalling.allowedFunctionNames().orElseThrow());
        assertEquals(perCallFunctionCalling, defaultFunctionCalling);
    }

    @Test
    @DisplayName("Should let per-call tool choice override the model default")
    void testPerCallToolChoiceOverridesDefault() {
        List<ToolSchema> tools =
                List.of(ModelTestUtils.createSimpleToolSchema("get_weather", "Get the weather"));

        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Specific("get_weather"))
                                        .build())
                        .build();

        GenerateContentConfig config =
                model.buildGenerateContentConfig(
                        tools, GenerateOptions.builder().toolChoice(new ToolChoice.None()).build());

        FunctionCallingConfig functionCalling =
                config.toolConfig().orElseThrow().functionCallingConfig().orElseThrow();
        assertEquals(
                FunctionCallingConfigMode.Known.NONE,
                functionCalling.mode().orElseThrow().knownEnum());
        assertTrue(functionCalling.allowedFunctionNames().isEmpty());
    }

    @Test
    @DisplayName("Should keep default tool choice when per-call options omit it")
    void testDefaultToolChoiceKeptWhenPerCallOmitsIt() {
        List<ToolSchema> tools =
                List.of(ModelTestUtils.createSimpleToolSchema("get_weather", "Get the weather"));

        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Specific("get_weather"))
                                        .temperature(0.2)
                                        .build())
                        .build();

        GenerateContentConfig config =
                model.buildGenerateContentConfig(
                        tools, GenerateOptions.builder().temperature(0.5).build());

        FunctionCallingConfig functionCalling =
                config.toolConfig().orElseThrow().functionCallingConfig().orElseThrow();
        assertEquals(
                FunctionCallingConfigMode.Known.ANY,
                functionCalling.mode().orElseThrow().knownEnum());
        assertEquals(List.of("get_weather"), functionCalling.allowedFunctionNames().orElseThrow());
        assertEquals(0.5f, config.temperature().orElseThrow());
    }

    @Test
    @DisplayName("Should not set tool config when no tools are declared")
    void testNoToolConfigWithoutTools() {
        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Required())
                                        .build())
                        .build();

        GenerateContentConfig config = model.buildGenerateContentConfig(List.of(), null);

        assertTrue(config.toolConfig().isEmpty());
    }

    @Test
    @DisplayName("Should combine default tool choice with Gemini server tools")
    void testDefaultToolChoiceWithServerTools() {
        ToolSchema functionTool =
                ModelTestUtils.createSimpleToolSchema("test_tool", "A test function tool");

        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .serverTools(
                                List.of(
                                        GeminiServerTool.of(
                                                Tool.builder()
                                                        .googleSearch(
                                                                GoogleSearch.builder().build())
                                                        .build())))
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .toolChoice(new ToolChoice.Specific("test_tool"))
                                        .build())
                        .build();

        GenerateContentConfig config =
                model.buildGenerateContentConfig(List.of(functionTool), null);

        assertEquals(2, config.tools().orElseThrow().size());
        ToolConfig toolConfig = config.toolConfig().orElseThrow();
        FunctionCallingConfig functionCalling = toolConfig.functionCallingConfig().orElseThrow();
        assertEquals(
                FunctionCallingConfigMode.Known.ANY,
                functionCalling.mode().orElseThrow().knownEnum());
        assertEquals(List.of("test_tool"), functionCalling.allowedFunctionNames().orElseThrow());
        assertTrue(toolConfig.includeServerSideToolInvocations().orElse(false));
    }

    @Test
    @DisplayName("Should create model with default streaming enabled")
    void testDefaultStreamingEnabled() {
        GeminiChatModel model =
                GeminiChatModel.builder().apiKey(mockApiKey).modelName("gemini-2.0-flash").build();

        assertNotNull(model);
        // Default streaming is true
    }

    @Test
    @DisplayName("Should handle null default options gracefully")
    void testNullDefaultOptions() {
        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .defaultOptions(null)
                        .build();

        assertNotNull(model);
    }

    @Test
    @DisplayName("Should handle null formatter gracefully")
    void testNullFormatter() {
        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .formatter(null)
                        .build();

        assertNotNull(model);
        // Should use default GeminiChatFormatter
    }

    // ===========================================================================
    // Proxy configuration tests
    // ===========================================================================

    @Test
    @DisplayName("Should create model with proxy() only")
    void testProxyOnly() {
        ProxyConfig proxy = ProxyConfig.http("proxy.example.com", 8080);

        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .proxy(proxy)
                        .build();

        assertNotNull(model);
        assertEquals("gemini-2.0-flash", model.getModelName());
    }

    @Test
    @DisplayName("Should create model with clientOptions() only (no proxy)")
    void testClientOptionsOnly() {
        ClientOptions clientOptions =
                ClientOptions.builder().maxConnections(10).maxConnectionsPerHost(5).build();

        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .clientOptions(clientOptions)
                        .build();

        assertNotNull(model);
    }

    @Test
    @DisplayName("Should smart merge proxy() into clientOptions() when clientOptions has no proxy")
    void testSmartMergeProxyIntoClientOptions() {
        // clientOptions without proxy
        ClientOptions clientOptions =
                ClientOptions.builder().maxConnections(10).maxConnectionsPerHost(5).build();

        ProxyConfig proxy = ProxyConfig.http("proxy.example.com", 8080);

        // This should merge proxy into clientOptions without warning
        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .clientOptions(clientOptions)
                        .proxy(proxy)
                        .build();

        assertNotNull(model);
    }

    @Test
    @DisplayName("Should handle proxy() with SOCKS5 type")
    void testProxyWithSocks5() {
        ProxyConfig proxy = ProxyConfig.socks5("socks.example.com", 1080, "user", "pass");

        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .proxy(proxy)
                        .build();

        assertNotNull(model);
    }

    @Test
    @DisplayName("Should handle proxy() with httpOptions() (no conflict)")
    void testProxyWithHttpOptions() {
        ProxyConfig proxy = ProxyConfig.http("proxy.example.com", 8080);
        HttpOptions httpOptions = HttpOptions.builder().build();

        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .proxy(proxy)
                        .httpOptions(httpOptions)
                        .build();

        assertNotNull(model);
    }

    @Test
    @DisplayName("Should warn when both proxy() and clientOptions.proxyOptions() are set")
    void testClientOptionsWithProxyTakesPrecedence() {
        // clientOptions that already has proxy configured
        ProxyOptions googleProxy =
                ProxyOptions.builder()
                        .host("existing-proxy.com")
                        .port(3128)
                        .type(com.google.genai.types.ProxyType.Known.HTTP)
                        .build();

        ClientOptions clientOptionsWithProxy =
                ClientOptions.builder().maxConnections(10).proxyOptions(googleProxy).build();

        // Also call proxy() with a different proxy
        ProxyConfig proxy = ProxyConfig.http("new-proxy.com", 9090);

        // This should log a warning and use clientOptions proxy
        GeminiChatModel model =
                GeminiChatModel.builder()
                        .apiKey(mockApiKey)
                        .modelName("gemini-2.0-flash")
                        .clientOptions(clientOptionsWithProxy)
                        .proxy(proxy)
                        .build();

        assertNotNull(model);
        // clientOptions proxy should take precedence, proxy() is ignored
    }

    private static HttpOptions getHttpOptions(GeminiChatModel model) throws Exception {
        Field httpOptionsField = GeminiChatModel.class.getDeclaredField("httpOptions");
        httpOptionsField.setAccessible(true);
        return (HttpOptions) httpOptionsField.get(model);
    }

    private static final class TestGeminiChatModel extends GeminiChatModel {

        private final Flux<ChatResponse> response;

        private TestGeminiChatModel(Flux<ChatResponse> response) {
            super("test-key", "gemini-test", true, null, null, null, null, null, null, null, null);
            this.response = response;
        }

        @Override
        protected Flux<ChatResponse> doStream0(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return response;
        }
    }

    // ==========================================================================
    // genai SDK exception adaptation (provider-neutral retry contract)
    // ==========================================================================

    @Test
    @DisplayName("Gemini SDK ApiException 429 is adapted to the retryable contract")
    void sdk429AdaptedToRetryableContract() {
        Throwable sdk429 = new ApiException(429, "RESOURCE_EXHAUSTED", "quota exceeded");

        Throwable adapted = GeminiChatModel.adaptSdkException(sdk429);

        assertInstanceOf(HttpTransportException.class, adapted);
        HttpTransportException transport = (HttpTransportException) adapted;
        assertEquals(Integer.valueOf(429), transport.getStatusCode());
        assertEquals(null, transport.getResponseBody(), "provider error body must not leak");
        assertEquals(true, ExecutionConfig.RETRYABLE_ERRORS.test(adapted));
    }

    @Test
    @DisplayName("Gemini SDK ServerException 5xx is adapted to the retryable contract")
    void sdk5xxAdaptedToRetryableContract() {
        Throwable sdk503 = new ServerException(503, "UNAVAILABLE", "overloaded");

        Throwable adapted = GeminiChatModel.adaptSdkException(sdk503);

        assertInstanceOf(HttpTransportException.class, adapted);
        assertEquals(Integer.valueOf(503), ((HttpTransportException) adapted).getStatusCode());
        assertEquals(true, ExecutionConfig.RETRYABLE_ERRORS.test(adapted));
    }

    @Test
    @DisplayName("Gemini SDK 4xx (400) keeps the original exception type")
    void sdk4xxKeepsOriginalExceptionType() {
        Throwable sdk400 = new ClientException(400, "INVALID_ARGUMENT", "bad request");

        Throwable adapted = GeminiChatModel.adaptSdkException(sdk400);

        assertSame(sdk400, adapted, "non-retryable SDK statuses must flow through unchanged");
        assertEquals(false, ExecutionConfig.RETRYABLE_ERRORS.test(adapted));
    }

    @Test
    @DisplayName("Wrapped Gemini SDK 429 is adapted through the cause chain")
    void wrappedSdk429AdaptedThroughCauseChain() {
        Throwable sdk429 = new ApiException(429, "RESOURCE_EXHAUSTED", "quota");
        Throwable wrapped =
                new ModelException(
                        "Gemini API call failed: " + sdk429.getMessage(),
                        sdk429,
                        "gemini-test",
                        "gemini");

        Throwable adapted = GeminiChatModel.adaptSdkException(wrapped);

        assertInstanceOf(HttpTransportException.class, adapted);
        assertEquals(true, ExecutionConfig.RETRYABLE_ERRORS.test(adapted));
    }

    @Test
    @DisplayName("GenAiIOException adapts to a status-less retryable transport error")
    void genAiIoExceptionAdaptedToRetryableTransportError() {
        Throwable io = new GenAiIOException(new java.io.IOException("connection reset"));

        Throwable adapted = GeminiChatModel.adaptSdkException(io);

        assertInstanceOf(HttpTransportException.class, adapted);
        assertEquals(null, ((HttpTransportException) adapted).getStatusCode());
        assertEquals(true, ExecutionConfig.RETRYABLE_ERRORS.test(adapted));
    }

    @Test
    @DisplayName("doStream retries a real SDK 429 via the default retry predicate")
    void doStreamRetriesSdk429() {
        java.util.concurrent.atomic.AtomicInteger attempts =
                new java.util.concurrent.atomic.AtomicInteger();
        Flux<ChatResponse> flaky =
                Flux.defer(
                        () -> {
                            attempts.incrementAndGet();
                            return Flux.error(new ApiException(429, "RESOURCE_EXHAUSTED", "quota"));
                        });
        TestGeminiChatModel testModel = new TestGeminiChatModel(flaky);

        // maxAttempts=3 with the DEFAULT retry predicate (retryOn unset in ModelUtils).
        GenerateOptions options =
                GenerateOptions.builder()
                        .executionConfig(ExecutionConfig.builder().maxAttempts(3).build())
                        .build();

        // reactor wraps retry exhaustion; the important contract is the attempt count.
        try {
            testModel.doStream(List.of(), List.of(), options).blockLast();
            org.junit.jupiter.api.Assertions.fail("expected retry exhaustion error");
        } catch (RuntimeException expected) {
            // a real 429 must be retried (this is the regression this test guards)
        }
        assertEquals(3, attempts.get(), "a real 429 must be retried up to maxAttempts");
    }
}
