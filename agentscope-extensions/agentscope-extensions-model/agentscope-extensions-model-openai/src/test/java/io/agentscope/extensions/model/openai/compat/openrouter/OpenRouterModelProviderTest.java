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
package io.agentscope.extensions.model.openai.compat.openrouter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.formatter.Formatter;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.model.CachePolicy;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openai.OpenAIClient;
import io.agentscope.extensions.model.openai.compat.openrouter.OpenRouterOptions.MaxPrice;
import io.agentscope.extensions.model.openai.compat.openrouter.OpenRouterOptions.ProviderPreferences;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.dto.OpenAIResponse;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import io.agentscope.extensions.model.openai.formatter.OpenAIReasoningReplayPolicy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

@DisplayName("OpenRouterModelProvider Unit Tests")
class OpenRouterModelProviderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @AfterEach
    void tearDown() {
        ModelRegistry.reset();
    }

    @Test
    @DisplayName("Returns provider id")
    void returnsProviderId() {
        assertEquals("openrouter", new OpenRouterModelProvider().providerId());
    }

    @Test
    @DisplayName("Supports OpenRouter model ids including variant suffixes")
    void supportsOpenRouterModelIds() {
        OpenRouterModelProvider provider = new OpenRouterModelProvider();

        assertTrue(provider.supports("openrouter:anthropic/claude-sonnet-4"));
        assertTrue(provider.supports("openrouter:deepseek/deepseek-chat:free"));
        assertTrue(provider.supports("openrouter:google/gemini-2.5-pro:thinking"));
        assertTrue(provider.supports("openrouter:openrouter/auto"));
        assertFalse(provider.supports("openrouter:"));
        assertFalse(provider.supports("openrouter:   "));
        assertFalse(provider.supports("OPENROUTER:openai/gpt-4o"));
        assertFalse(provider.supports("openai:gpt-4o-mini"));
        assertFalse(provider.supports(null));
    }

    @Test
    @DisplayName("Rejects unsupported model ids before reading environment")
    void createRejectsUnsupportedModelIdsBeforeReadingEnvironment() {
        OpenRouterModelProvider provider = new OpenRouterModelProvider();

        assertThrows(IllegalArgumentException.class, () -> provider.create("openrouter:"));
        assertThrows(IllegalArgumentException.class, () -> provider.create("openrouter:   "));
        assertThrows(IllegalArgumentException.class, () -> provider.create("openai:gpt-4o-mini"));
        assertThrows(IllegalArgumentException.class, () -> provider.create(null));
    }

    @Test
    @DisplayName("Resolves API key from context then OPENROUTER_API_KEY")
    void resolvesApiKeyFromContextThenEnvironment() {
        Map<String, String> env = Map.of("OPENROUTER_API_KEY", "env-key");

        assertEquals(
                "ctx-key",
                OpenRouterModelProvider.resolveApiKey(
                        ModelCreationContext.builder().apiKey("ctx-key").build(), env::get));
        assertEquals(
                "env-key",
                OpenRouterModelProvider.resolveApiKey(ModelCreationContext.empty(), env::get));
        assertEquals(
                "env-key",
                OpenRouterModelProvider.resolveApiKey(
                        ModelCreationContext.builder().apiKey("   ").build(), env::get));
        assertNull(
                OpenRouterModelProvider.resolveApiKey(
                        ModelCreationContext.empty(), Map.of("OPENROUTER_API_KEY", "   ")::get));
        assertNull(
                OpenRouterModelProvider.resolveApiKey(
                        ModelCreationContext.empty(), Map.<String, String>of()::get));
    }

    @Test
    @DisplayName("Fails clearly when OPENROUTER_API_KEY is missing")
    void createFailsClearlyWhenApiKeyMissing() {
        assumeTrue(System.getenv("OPENROUTER_API_KEY") == null);
        OpenRouterModelProvider provider = new OpenRouterModelProvider();

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () -> provider.create("openrouter:anthropic/claude-sonnet-4"));

        assertTrue(error.getMessage().contains("OPENROUTER_API_KEY"));
    }

    @Test
    @DisplayName("Applies OpenRouter defaults, attribution headers, and safe capability flags")
    void createAppliesDefaultsAndAttributionHeaders() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey("test-openrouter-key")
                        .baseUrl("   ")
                        .endpointPath("   ")
                        .stream(false)
                        .component(HttpTransport.class, transport)
                        .build();

        Model model =
                new OpenRouterModelProvider()
                        .create("openrouter:deepseek/deepseek-chat:free", context);

        assertInstanceOf(OpenAIChatModel.class, model);
        assertEquals("deepseek/deepseek-chat:free", model.getModelName());
        assertFalse(model.supportsNativeStructuredOutput());
        assertFalse(model.supportsToolChoiceSpecific());

        ((OpenAIChatModel) model).stream(userMessages(), null, null).blockLast();

        assertEquals("https://openrouter.ai/api/v1/chat/completions", transport.request.getUrl());
        assertEquals(
                "Bearer test-openrouter-key", transport.request.getHeaders().get("Authorization"));
        assertEquals(
                OpenRouterModelProvider.DEFAULT_HTTP_REFERER,
                transport.request.getHeaders().get("HTTP-Referer"));
        assertEquals(
                OpenRouterModelProvider.DEFAULT_X_TITLE,
                transport.request.getHeaders().get("X-Title"));

        Map<String, Object> body = parseBody(transport.request.getBody());
        assertEquals("deepseek/deepseek-chat:free", body.get("model"));
        assertEquals(false, body.get("stream"));
        assertFalse(body.containsKey("models"));
        assertFalse(body.containsKey("provider"));
        assertFalse(body.containsKey("transforms"));
    }

    @Test
    @DisplayName("Resolves context window for namespaced OpenRouter model ids")
    void createResolvesContextWindowForNamespacedModels() {
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey("test-openrouter-key").build();
        OpenRouterModelProvider provider = new OpenRouterModelProvider();

        assertEquals(
                128_000,
                provider.create("openrouter:openai/gpt-4o-mini", context).getContextWindowSize());
        assertEquals(
                1_000_000,
                provider.create("openrouter:deepseek/deepseek-v4-flash", context)
                        .getContextWindowSize());
    }

    @Test
    @DisplayName("Applies typed OpenRouterOptions routing parameters to request body")
    void createAppliesTypedOpenRouterRoutingOptions() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        OpenRouterOptions routing =
                OpenRouterOptions.builder()
                        .models(List.of("anthropic/claude-sonnet-4", "openai/gpt-4o"))
                        .provider(
                                ProviderPreferences.builder()
                                        .order(List.of("anthropic", "amazon-bedrock"))
                                        .allowFallbacks(false)
                                        .requireParameters(true)
                                        .dataCollection(ProviderPreferences.DATA_COLLECTION_DENY)
                                        .zdr(true)
                                        .only(List.of("anthropic"))
                                        .ignore(List.of("azure"))
                                        .quantizations(List.of("bf16", "fp8"))
                                        .sort(ProviderPreferences.SORT_PRICE)
                                        .maxPrice(
                                                MaxPrice.builder()
                                                        .prompt(1.5)
                                                        .completion(5.0)
                                                        .request(0.01)
                                                        .image(0.0)
                                                        .build())
                                        .build())
                        .transforms(List.of(OpenRouterOptions.TRANSFORM_MIDDLE_OUT))
                        .build();

        ModelCreationContext context =
                ModelCreationContext.builder().apiKey("test-openrouter-key").stream(false)
                        .component(OpenRouterOptions.class, routing)
                        .component(HttpTransport.class, transport)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel)
                        new OpenRouterModelProvider()
                                .create("openrouter:anthropic/claude-sonnet-4", context);

        model.stream(userMessages(), null, null).blockLast();

        Map<String, Object> body = parseBody(transport.request.getBody());
        assertEquals(List.of("anthropic/claude-sonnet-4", "openai/gpt-4o"), body.get("models"));
        assertEquals(List.of("middle-out"), body.get("transforms"));
        assertEquals(
                Map.ofEntries(
                        Map.entry("order", List.of("anthropic", "amazon-bedrock")),
                        Map.entry("allow_fallbacks", false),
                        Map.entry("require_parameters", true),
                        Map.entry("data_collection", "deny"),
                        Map.entry("zdr", true),
                        Map.entry("only", List.of("anthropic")),
                        Map.entry("ignore", List.of("azure")),
                        Map.entry("quantizations", List.of("bf16", "fp8")),
                        Map.entry("sort", "price"),
                        Map.entry(
                                "max_price",
                                Map.of(
                                        "prompt", 1.5,
                                        "completion", 5.0,
                                        "request", 0.01,
                                        "image", 0.0))),
                body.get("provider"));
    }

    @Test
    @DisplayName("Allows user headers and body params to override provider defaults")
    void userOptionsOverrideAttributionHeadersAndRoutingDefaults() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        OpenRouterOptions routing =
                OpenRouterOptions.builder()
                        .provider(ProviderPreferences.builder().zdr(true).build())
                        .transforms(List.of(OpenRouterOptions.TRANSFORM_MIDDLE_OUT))
                        .build();
        GenerateOptions userOptions =
                GenerateOptions.builder()
                        .additionalHeader("http-referer", "https://first.example.com")
                        .additionalHeader("HTTP-Referer", "https://old.example.com")
                        .additionalHeader("http-referer", "https://app.example.com")
                        .additionalHeader("x-title", "My App")
                        .additionalBodyParam("provider", Map.of("only", List.of("openai")))
                        .build();

        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey("test-openrouter-key")
                        .baseUrl("https://proxy.example.com/api/v1")
                        .endpointPath("/custom/chat")
                        .stream(false)
                        .component(OpenRouterOptions.class, routing)
                        .component(GenerateOptions.class, userOptions)
                        .component(HttpTransport.class, transport)
                        .option("nativeStructuredOutput", true)
                        .option("supportsToolChoiceSpecific", true)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel)
                        new OpenRouterModelProvider().create("openrouter:openai/gpt-4o", context);

        assertTrue(model.supportsNativeStructuredOutput());
        assertTrue(model.supportsToolChoiceSpecific());

        model.stream(
                        userMessages(),
                        null,
                        GenerateOptions.builder()
                                .additionalHeader("X-Title", "Per-Request App")
                                .additionalBodyParams(
                                        OpenRouterOptions.builder()
                                                .transforms(List.of())
                                                .build()
                                                .toBodyParams())
                                .build())
                .blockLast();

        assertEquals("https://proxy.example.com/api/v1/custom/chat", transport.request.getUrl());
        Map<String, String> headers = transport.request.getHeaders();
        assertEquals("https://app.example.com", headers.get("http-referer"));
        assertFalse(headers.containsKey("HTTP-Referer"));
        assertEquals("Per-Request App", headers.get("X-Title"));
        assertFalse(headers.containsKey("x-title"));

        Map<String, Object> body = parseBody(transport.request.getBody());
        assertEquals(Map.of("only", List.of("openai")), body.get("provider"));
        assertEquals(List.of(), body.get("transforms"));
    }

    @Test
    @DisplayName("Omits empty routing fields while preserving explicit empty transforms")
    void optionsOmitsEmptyFieldsAndPreservesExplicitEmptyTransforms() {
        assertEquals(
                Map.of(),
                OpenRouterOptions.builder()
                        .models(List.of())
                        .provider(
                                ProviderPreferences.builder()
                                        .dataCollection("   ")
                                        .sort(" ")
                                        .maxPrice(MaxPrice.builder().build())
                                        .build())
                        .build()
                        .toBodyParams());

        assertEquals(
                Map.of("transforms", List.of()),
                OpenRouterOptions.builder().transforms(List.of()).build().toBodyParams());
    }

    @Test
    @DisplayName("Normalizes negative zero price ceilings to positive zero")
    void optionsNormalizesNegativeZeroPrice() {
        MaxPrice maxPrice = MaxPrice.builder().prompt(-0.0).completion(-0.0).build();
        assertEquals(
                Double.doubleToRawLongBits(0.0), Double.doubleToRawLongBits(maxPrice.getPrompt()));
        assertEquals(
                Double.doubleToRawLongBits(0.0),
                Double.doubleToRawLongBits(maxPrice.getCompletion()));
    }

    @Test
    @DisplayName("Validates OpenRouterOptions inputs")
    void optionsValidatesInvalidInputs() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        OpenRouterOptions.builder()
                                .models(Arrays.asList("openai/gpt-4o", " "))
                                .build());
        assertThrows(
                IllegalArgumentException.class,
                () -> OpenRouterOptions.builder().transforms(Arrays.asList((String) null)).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ProviderPreferences.builder().quantizations(List.of("")).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ProviderPreferences.builder().order(Arrays.asList("anthropic", " ")).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ProviderPreferences.builder().only(List.of("")).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ProviderPreferences.builder().ignore(Arrays.asList((String) null)).build());
        assertThrows(IllegalArgumentException.class, () -> MaxPrice.builder().prompt(-0.1).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> MaxPrice.builder().completion(Double.NaN).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> MaxPrice.builder().request(Double.POSITIVE_INFINITY).build());
        assertThrows(
                IllegalArgumentException.class, () -> MaxPrice.builder().request(-0.01).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> MaxPrice.builder().image(Double.NEGATIVE_INFINITY).build());
    }

    @Test
    @DisplayName("Supports toBuilder derivation and copies mutable input lists")
    void optionsToBuilderPreservesConstraintsAndDefensivelyCopiesLists() {
        List<String> mutableModels = new ArrayList<>(List.of("openai/gpt-4o"));
        List<String> mutableTransforms = new ArrayList<>(List.of("middle-out"));
        List<String> mutableOrder = new ArrayList<>(List.of("anthropic"));

        OpenRouterOptions baseline =
                OpenRouterOptions.builder()
                        .models(mutableModels)
                        .transforms(mutableTransforms)
                        .provider(
                                ProviderPreferences.builder()
                                        .order(mutableOrder)
                                        .zdr(true)
                                        .dataCollection(ProviderPreferences.DATA_COLLECTION_DENY)
                                        .sort(ProviderPreferences.SORT_LATENCY)
                                        .maxPrice(
                                                MaxPrice.builder()
                                                        .prompt(2.0)
                                                        .completion(10.0)
                                                        .build())
                                        .build())
                        .build();

        mutableModels.add("google/gemini-2.5-pro");
        mutableTransforms.clear();
        mutableOrder.add("openai");

        assertEquals(List.of("openai/gpt-4o"), baseline.getModels());
        assertEquals(List.of("middle-out"), baseline.getTransforms());
        assertEquals(List.of("anthropic"), baseline.getProvider().getOrder());

        OpenRouterOptions derived =
                baseline.toBuilder()
                        .provider(
                                baseline.getProvider().toBuilder()
                                        .sort(ProviderPreferences.SORT_PRICE)
                                        .maxPrice(
                                                baseline.getProvider().getMaxPrice().toBuilder()
                                                        .completion(8.0)
                                                        .build())
                                        .build())
                        .build();

        assertEquals(List.of("openai/gpt-4o"), derived.getModels());
        assertEquals(List.of("middle-out"), derived.getTransforms());
        assertEquals(true, derived.getProvider().getZdr());
        assertEquals("deny", derived.getProvider().getDataCollection());
        assertEquals("price", derived.getProvider().getSort());
        assertEquals(2.0, derived.getProvider().getMaxPrice().getPrompt());
        assertEquals(8.0, derived.getProvider().getMaxPrice().getCompletion());
        assertEquals("latency", baseline.getProvider().getSort());
        assertEquals(10.0, baseline.getProvider().getMaxPrice().getCompletion());
    }

    @Test
    @DisplayName("Streams SSE responses by default with stream_options, headers, and routing")
    void defaultStreamingSseUsesOpenRouterDefaultsAndParsesResponse() throws Exception {
        CapturingTransport transport =
                new CapturingTransport(
                        Flux.just(
                                """
                                {"id":"or-1","object":"chat.completion.chunk","created":1,"model":"anthropic/claude-sonnet-4","choices":[{"index":0,"delta":{"role":"assistant","content":"po"}}]}
                                """
                                        .trim(),
                                """
                                {"id":"or-1","object":"chat.completion.chunk","created":1,"model":"anthropic/claude-sonnet-4","choices":[{"index":0,"delta":{"content":"ng"},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}
                                """
                                        .trim(),
                                "[DONE]"));
        OpenRouterOptions routing =
                OpenRouterOptions.builder()
                        .models(List.of("openai/gpt-4o"))
                        .provider(ProviderPreferences.builder().zdr(true).build())
                        .build();
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey("test-openrouter-key")
                        .component(OpenRouterOptions.class, routing)
                        .component(HttpTransport.class, transport)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel)
                        new OpenRouterModelProvider()
                                .create("openrouter:anthropic/claude-sonnet-4", context);

        List<ChatResponse> responses =
                model.stream(userMessages(), null, null).collectList().block();

        assertNotNull(responses);
        assertEquals(
                "pong",
                responses.stream()
                        .flatMap(r -> r.getContent().stream())
                        .filter(TextBlock.class::isInstance)
                        .map(b -> ((TextBlock) b).getText())
                        .reduce("", String::concat));
        ChatResponse finalChunk = responses.get(responses.size() - 1);
        assertNotNull(finalChunk.getUsage());
        assertEquals(3, finalChunk.getUsage().getInputTokens());
        assertEquals(1, finalChunk.getUsage().getOutputTokens());

        assertEquals("https://openrouter.ai/api/v1/chat/completions", transport.request.getUrl());
        assertEquals(
                OpenRouterModelProvider.DEFAULT_HTTP_REFERER,
                transport.request.getHeaders().get("HTTP-Referer"));
        assertEquals(
                OpenRouterModelProvider.DEFAULT_X_TITLE,
                transport.request.getHeaders().get("X-Title"));

        Map<String, Object> body = parseBody(transport.request.getBody());
        assertEquals(true, body.get("stream"));
        assertEquals(Map.of("include_usage", true), body.get("stream_options"));
        assertEquals(List.of("openai/gpt-4o"), body.get("models"));
        assertEquals(Map.of("zdr", true), body.get("provider"));
    }

    @Test
    @DisplayName("Normalizes baseUrl without /v1 or with trailing slash")
    void createNormalizesOpenRouterBaseUrlVariants() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        OpenRouterModelProvider provider = new OpenRouterModelProvider();

        for (String baseUrl :
                List.of("https://openrouter.ai/api", "https://openrouter.ai/api/v1/")) {
            OpenAIChatModel model =
                    (OpenAIChatModel)
                            provider.create(
                                    "openrouter:openai/gpt-4o-mini",
                                    ModelCreationContext.builder()
                                            .apiKey("test-openrouter-key")
                                            .baseUrl(baseUrl)
                                            .stream(false)
                                            .component(HttpTransport.class, transport)
                                            .build());
            model.stream(userMessages(), null, null).blockLast();
            assertEquals(
                    "https://openrouter.ai/api/v1/chat/completions", transport.request.getUrl());
        }
    }

    @Test
    @DisplayName(
            "Merges non-conflicting GenerateOptions, overrides models and formatter, rejects bad"
                    + " options")
    void mergesGenerateOptionsOverridesFormatterAndRejectsInvalidOptionTypes() throws Exception {
        CapturingTransport transport = new CapturingTransport();
        Formatter<OpenAIMessage, OpenAIResponse, OpenAIRequest> customFormatter =
                new OpenAIChatFormatter() {
                    @Override
                    public void applyOptions(
                            OpenAIRequest request,
                            GenerateOptions options,
                            GenerateOptions defaultOptions) {
                        super.applyOptions(request, options, defaultOptions);
                        request.addExtraParam("custom_formatter_marker", true);
                    }
                };
        OpenRouterOptions routing =
                OpenRouterOptions.builder()
                        .models(List.of("openai/gpt-4o"))
                        .transforms(List.of(OpenRouterOptions.TRANSFORM_MIDDLE_OUT))
                        .build();
        GenerateOptions userOptions =
                GenerateOptions.builder()
                        .temperature(0.2)
                        .reasoningEffort("medium")
                        .additionalBodyParam("models", List.of("google/gemini-2.5-pro"))
                        .build();
        ModelCreationContext context =
                ModelCreationContext.builder().apiKey("test-openrouter-key").stream(false)
                        .component(OpenRouterOptions.class, routing)
                        .component(GenerateOptions.class, userOptions)
                        .component(Formatter.class, customFormatter)
                        .component(HttpTransport.class, transport)
                        .build();

        OpenAIChatModel model =
                (OpenAIChatModel)
                        new OpenRouterModelProvider()
                                .create("openrouter:anthropic/claude-sonnet-4", context);

        model.stream(userMessages(), null, null).blockLast();

        Map<String, Object> body = parseBody(transport.request.getBody());
        assertEquals(0.2, body.get("temperature"));
        assertEquals("medium", body.get("reasoning_effort"));
        assertEquals(List.of("google/gemini-2.5-pro"), body.get("models"));
        assertEquals(List.of("middle-out"), body.get("transforms"));
        assertEquals(true, body.get("custom_formatter_marker"));

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new OpenRouterModelProvider()
                                .create(
                                        "openrouter:anthropic/claude-sonnet-4",
                                        ModelCreationContext.builder()
                                                .apiKey("test-openrouter-key")
                                                .option("nativeStructuredOutput", "yes")
                                                .build()));
    }

    @Test
    @DisplayName("Isolates reasoning_details replay by OpenRouter endpoint and model provenance")
    void reasoningDetailsProvenanceUsesOpenRouterEndpointAndIsolatesAcrossTargets()
            throws Exception {
        String reasoningBody =
                """
                {
                  "id": "or-reasoning",
                  "object": "chat.completion",
                  "created": 1,
                  "model": "google/gemini-2.5-pro",
                  "choices": [{
                    "index": 0,
                    "message": {
                      "role": "assistant",
                      "content": "done",
                      "reasoning_details": [{
                        "type": "reasoning.text",
                        "text": "thought step",
                        "format": "google-gemini-v1"
                      }]
                    },
                    "finish_reason": "stop"
                  }],
                  "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
                }
                """;
        CapturingTransport transport = new CapturingTransport(reasoningBody);
        OpenRouterModelProvider provider = new OpenRouterModelProvider();

        OpenAIChatModel gemini =
                (OpenAIChatModel)
                        provider.create(
                                "openrouter:google/gemini-2.5-pro",
                                ModelCreationContext.builder().apiKey("test-openrouter-key").stream(
                                                false)
                                        .component(HttpTransport.class, transport)
                                        .build());
        ChatResponse response = gemini.stream(userMessages(), null, null).blockLast();

        assertNotNull(response);
        String expectedEndpoint =
                OpenAIReasoningReplayPolicy.endpointFingerprint(
                        OpenRouterModelProvider.DEFAULT_BASE_URL);
        assertEquals(
                OpenAIReasoningReplayPolicy.PROVIDER_OPENAI,
                response.getMetadata().get(MessageMetadataKeys.MODEL_PROVIDER));
        assertEquals(
                "google/gemini-2.5-pro",
                response.getMetadata().get(MessageMetadataKeys.MODEL_NAME));
        assertEquals(
                expectedEndpoint, response.getMetadata().get(MessageMetadataKeys.MODEL_ENDPOINT));
        assertNotEquals(
                OpenAIReasoningReplayPolicy.endpointFingerprint(
                        OpenAIClient.DEFAULT_BASE_URL_WITH_VERSION),
                expectedEndpoint);

        Msg assistantHistory =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(response.getContent())
                        .metadata(response.getMetadata())
                        .build();
        assertTrue(assistantHistory.hasContentBlocks(ThinkingBlock.class));
        List<Msg> conversation =
                List.of(
                        userMessages().get(0),
                        assistantHistory,
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Continue").build()))
                                .build());

        gemini.stream(conversation, null, null).blockLast();
        assertNotNull(
                extractAssistantMessage(transport.request.getBody()).get("reasoning_details"));

        OpenAIChatModel claude =
                (OpenAIChatModel)
                        provider.create(
                                "openrouter:anthropic/claude-sonnet-4",
                                ModelCreationContext.builder().apiKey("test-openrouter-key").stream(
                                                false)
                                        .component(HttpTransport.class, transport)
                                        .build());
        claude.stream(conversation, null, null).blockLast();
        assertNull(extractAssistantMessage(transport.request.getBody()).get("reasoning_details"));

        OpenAIChatModel otherEndpoint =
                (OpenAIChatModel)
                        provider.create(
                                "openrouter:google/gemini-2.5-pro",
                                ModelCreationContext.builder()
                                        .apiKey("test-openrouter-key")
                                        .baseUrl(OpenAIClient.DEFAULT_BASE_URL_WITH_VERSION)
                                        .stream(false)
                                        .component(HttpTransport.class, transport)
                                        .build());
        otherEndpoint.stream(conversation, null, null).blockLast();
        assertNull(extractAssistantMessage(transport.request.getBody()).get("reasoning_details"));
    }

    @Test
    @DisplayName("Registers through ServiceLoader and enforces cacheId with OpenRouterOptions")
    void modelRegistryResolvesOpenRouterAndEnforcesOpaqueCacheId() {
        assertTrue(ModelRegistry.canResolve("openrouter:anthropic/claude-sonnet-4"));

        OpenRouterOptions routing =
                OpenRouterOptions.builder()
                        .provider(ProviderPreferences.builder().zdr(true).build())
                        .build();
        ModelCreationContext missingCacheId =
                ModelCreationContext.builder()
                        .apiKey("test-openrouter-key")
                        .cachePolicy(CachePolicy.ENABLED)
                        .component(OpenRouterOptions.class, routing)
                        .build();
        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ModelRegistry.resolve(
                                        "openrouter:anthropic/claude-sonnet-4", missingCacheId));
        assertTrue(error.getMessage().contains("cacheId"));

        ModelCreationContext withCacheId =
                missingCacheId.toBuilder().cacheId("openrouter-zdr").build();
        Model first = ModelRegistry.resolve("openrouter:anthropic/claude-sonnet-4", withCacheId);
        Model second = ModelRegistry.resolve("openrouter:anthropic/claude-sonnet-4", withCacheId);
        assertInstanceOf(OpenAIChatModel.class, first);
        assertSame(first, second);
    }

    private static List<Msg> userMessages() {
        return List.of(
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(List.of(TextBlock.builder().text("Reply with pong").build()))
                        .build());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractAssistantMessage(String body) throws Exception {
        List<Map<String, Object>> messages =
                (List<Map<String, Object>>) parseBody(body).get("messages");
        return messages.stream()
                .filter(message -> "assistant".equals(message.get("role")))
                .findFirst()
                .orElseThrow();
    }

    private static Map<String, Object> parseBody(String body) throws Exception {
        return MAPPER.readValue(body, new TypeReference<Map<String, Object>>() {});
    }

    private static final class CapturingTransport implements HttpTransport {
        private static final String DEFAULT_RESPONSE_BODY =
                """
                {
                  "id": "openrouter-test",
                  "object": "chat.completion",
                  "created": 1,
                  "model": "anthropic/claude-sonnet-4",
                  "choices": [{
                    "index": 0,
                    "message": {
                      "role": "assistant",
                      "content": "pong"
                    },
                    "finish_reason": "stop"
                  }],
                  "usage": {
                    "prompt_tokens": 1,
                    "completion_tokens": 1,
                    "total_tokens": 2
                  }
                }
                """;

        private final String responseBody;
        private final Flux<String> streamChunks;
        private HttpRequest request;

        private CapturingTransport() {
            this(DEFAULT_RESPONSE_BODY, Flux.empty());
        }

        private CapturingTransport(String responseBody) {
            this(responseBody, Flux.empty());
        }

        private CapturingTransport(Flux<String> streamChunks) {
            this(DEFAULT_RESPONSE_BODY, streamChunks);
        }

        private CapturingTransport(String responseBody, Flux<String> streamChunks) {
            this.responseBody = responseBody;
            this.streamChunks = streamChunks;
        }

        @Override
        public HttpResponse execute(HttpRequest request) {
            this.request = request;
            return HttpResponse.builder().statusCode(200).body(responseBody).build();
        }

        @Override
        public Flux<String> stream(HttpRequest request) {
            this.request = request;
            return streamChunks;
        }

        @Override
        public void close() {}
    }
}
