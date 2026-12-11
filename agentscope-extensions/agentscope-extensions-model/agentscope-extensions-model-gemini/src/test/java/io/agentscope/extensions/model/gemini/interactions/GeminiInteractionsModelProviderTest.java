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

import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.HttpOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.core.model.transport.ProxyConfig;
import io.agentscope.extensions.model.gemini.GeminiChatModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("unit")
class GeminiInteractionsModelProviderTest {

    @BeforeEach
    void setUp() {
        ModelRegistry.reset();
    }

    @AfterEach
    void tearDown() {
        ModelRegistry.reset();
    }

    @Test
    void testProviderIdAndSpiResolutionDoesNotCollideWithGeminiProvider() {
        GeminiInteractionsModelProvider provider = new GeminiInteractionsModelProvider();
        assertEquals("gemini-interactions", provider.providerId());
        assertTrue(provider.supports("gemini-interactions:gemini-2.5-flash"));
        assertFalse(provider.supports("gemini:gemini-2.5-flash"));
        assertFalse(provider.supports("gemini-interactions:"));
        assertFalse(provider.supports(null));

        ModelCreationContext ctx = ModelCreationContext.builder().apiKey("mock-api-key").build();
        Model interactionsModel =
                ModelRegistry.resolve("gemini-interactions:gemini-2.5-flash", ctx);
        Model legacyModel = ModelRegistry.resolve("gemini:gemini-2.5-flash", ctx);

        GeminiInteractionsChatModel typedInteractions =
                assertInstanceOf(GeminiInteractionsChatModel.class, interactionsModel);
        assertEquals("gemini-2.5-flash", typedInteractions.getModelName());
        assertInstanceOf(GeminiChatModel.class, legacyModel);
    }

    @Test
    void testConfiguresAdvancedOptionsThinkingVertexAiAndRejectsEndpointPath() {
        InteractionsMultiAgentFormatter formatter = new InteractionsMultiAgentFormatter();
        ModelCreationContext context =
                ModelCreationContext.builder()
                        .apiKey("mock-api-key")
                        .baseUrl("https://proxy.example.com")
                        .stream(false)
                        .enableThinking(true)
                        .component(HttpOptions.class, HttpOptions.builder().timeout(3000).build())
                        .component(
                                ClientOptions.class,
                                ClientOptions.builder().maxConnections(8).build())
                        .component(ProxyConfig.class, ProxyConfig.http("proxy.local", 8888))
                        .component(InteractionsMultiAgentFormatter.class, formatter)
                        .option("contextWindowSize", 32768)
                        .build();

        GeminiInteractionsChatModel model =
                assertInstanceOf(
                        GeminiInteractionsChatModel.class,
                        ModelRegistry.resolve("gemini-interactions:gemini-2.5-pro", context));
        assertFalse(model.isStreamEnabled());
        assertEquals("https://proxy.example.com", model.getBaseUrl());
        assertTrue(model.getDefaultOptions().getIncludeThoughts());
        assertEquals(32768, model.getContextWindowSize());
        assertEquals(formatter, model.getMultiAgentFormatter());
        assertTrue(model.getClientOptions().proxyOptions().isPresent());

        GoogleCredentials creds = GoogleCredentials.create(new AccessToken("token", null));
        ModelCreationContext vertexCtx =
                ModelCreationContext.builder()
                        .option("vertexAI", true)
                        .option("project", "my-project")
                        .option("location", "us-central1")
                        .component(GoogleCredentials.class, creds)
                        .build();
        GeminiInteractionsChatModel vertexModel =
                assertInstanceOf(
                        GeminiInteractionsChatModel.class,
                        ModelRegistry.resolve("gemini-interactions:gemini-2.5-flash", vertexCtx));
        assertTrue(vertexModel.getVertexAI());
        assertEquals("my-project", vertexModel.getProject());
        assertEquals("us-central1", vertexModel.getLocation());

        ModelCreationContext missingProjectCtx =
                ModelCreationContext.builder().option("vertexAI", true).build();
        assertThrows(
                IllegalStateException.class,
                () ->
                        new GeminiInteractionsModelProvider()
                                .create("gemini-interactions:gemini-2.5-flash", missingProjectCtx));

        ModelCreationContext endpointOverrideCtx =
                ModelCreationContext.builder()
                        .apiKey("mock-api-key")
                        .endpointPath("/custom")
                        .build();
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new GeminiInteractionsModelProvider()
                                .create(
                                        "gemini-interactions:gemini-2.5-flash",
                                        endpointOverrideCtx));
    }
}
