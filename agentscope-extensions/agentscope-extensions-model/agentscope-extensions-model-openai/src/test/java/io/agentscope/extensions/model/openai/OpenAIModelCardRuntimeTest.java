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
package io.agentscope.extensions.model.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelContextWindows;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OpenAIModelCardRuntimeTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<Msg> MESSAGES =
            List.of(Msg.builder().role(MsgRole.USER).textContent("test").build());

    @Test
    void providerContextWindowUsesExactMatchButExplicitValuesWin(@TempDir Path root)
            throws Exception {
        cards(root);
        inCatalog(
                root,
                () -> {
                    var builder = context("http://localhost:12345/v1");
                    assertEquals(
                            12345,
                            ModelRegistry.resolve(
                                            "openai:gpt-4o-mini-catalog-test", builder.build())
                                    .getContextWindowSize());
                    assertEquals(
                            1,
                            ModelRegistry.resolve(
                                            "openai:gpt-4o-mini-catalog-test",
                                            builder.option("contextWindowSize", 1).build())
                                    .getContextWindowSize());
                    assertEquals(
                            ModelContextWindows.resolve(
                                    "gpt-4.1-catalog-invalid", ModelContextWindows.OPENAI),
                            ModelRegistry.resolve(
                                            "openai:gpt-4.1-catalog-invalid",
                                            context("http://localhost:12345/v1").build())
                                    .getContextWindowSize());
                    assertEquals(
                            12345,
                            OpenAIChatModel.builder()
                                    .apiKey("test")
                                    .modelName("gpt-4o-mini-catalog-test")
                                    .build()
                                    .getContextWindowSize());
                    assertEquals(
                            23456,
                            ModelRegistry.resolve(
                                            "deepseek:catalog-fixture",
                                            context("http://localhost:12345/v1").build())
                                    .getContextWindowSize());
                });
    }

    @Test
    void streamUsesLowestPriorityDefaultsAndPassesInputTypesToFormatter(@TempDir Path root)
            throws Exception {
        cards(root);
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            String endpoint = server.url("/v1").toString();
            AtomicReference<List<String>> observed = new AtomicReference<>(List.of());
            var formatter =
                    new OpenAIChatFormatter() {
                        public List<OpenAIMessage> format(
                                List<Msg> messages,
                                GenerateOptions options,
                                List<String> inputTypes) {
                            observed.set(List.copyOf(inputTypes));
                            return super.format(messages, options);
                        }
                    };
            AtomicReference<Model> result = new AtomicReference<>();
            inCatalog(
                    root,
                    () ->
                            result.set(
                                    ModelRegistry.resolve(
                                            "openai:gpt-4o-mini-catalog-test",
                                            context(endpoint)
                                                    .component(OpenAIChatFormatter.class, formatter)
                                                    .component(
                                                            GenerateOptions.class,
                                                            GenerateOptions.builder()
                                                                    .temperature(0.45)
                                                                    .build())
                                                    .build())));
            Model model = result.get();
            JsonNode config = requestBody(server, model, null);
            assertEquals(0.45, config.path("temperature").asDouble());
            assertEquals(0.8, config.path("top_p").asDouble());
            assertEquals(21, config.path("max_tokens").asInt());
            assertFalse(config.has("frequency_penalty"), "wrong-type defaults are ignored");
            assertFalse(config.has("voice"), "text-only model has no voice default");
            assertEquals(List.of("text/plain", "image/png"), observed.get());

            JsonNode explicit =
                    requestBody(
                            server,
                            model,
                            GenerateOptions.builder()
                                    .temperature(0.6)
                                    .topP(0.4)
                                    .maxCompletionTokens(13)
                                    .build());
            assertEquals(0.6, explicit.path("temperature").asDouble());
            assertEquals(0.4, explicit.path("top_p").asDouble());
            assertEquals(13, explicit.path("max_completion_tokens").asInt());
            assertFalse(explicit.has("max_tokens"));

            JsonNode different =
                    requestBody(
                            server,
                            model,
                            GenerateOptions.builder().modelName("gpt-4.1-catalog-invalid").build());
            assertEquals("gpt-4.1-catalog-invalid", different.path("model").asText());
            assertFalse(different.has("top_p"));
            assertFalse(different.has("max_tokens"));
            assertEquals(List.of(), observed.get());
        }
    }

    private static JsonNode requestBody(MockWebServer server, Model model, GenerateOptions options)
            throws Exception {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody(
                                """
                                {"id":"fake","object":"chat.completion","created":0,"model":"gpt-4o-mini",
                                 "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},
                                  "finish_reason":"stop"}]}
                                """));
        assertNotNull(model.stream(MESSAGES, null, options).blockLast(Duration.ofSeconds(10)));
        var request = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals("Bearer test-key", request.getHeader("Authorization"));
        return JSON.readTree(request.getBody().readUtf8());
    }

    private static void cards(Path root) throws Exception {
        Path openai = Files.createDirectories(root.resolve("models/openai"));
        Files.writeString(
                openai.resolve("gpt-test.yaml"),
                """
                name: gpt-4o-mini-catalog-test
                context_size: 12345
                output_size: 500
                input_types: [text/plain, image/png]
                output_types: [text/plain]
                parameter_overrides:
                  temperature: {default: 0.2}
                  top_p: {default: 0.8}
                  max_tokens: {default: 21}
                  frequency_penalty: {default: broken}
                  voice: {default: ignored}
                  api_key: {default: ignore}
                """);
        Files.writeString(
                openai.resolve("bad.yml"), "name: gpt-4.1-catalog-invalid\ncontext_size: -7\n");
        Path deepseek = Files.createDirectories(root.resolve("models/deepseek"));
        Files.writeString(
                deepseek.resolve("catalog.yaml"), "name: catalog-fixture\ncontext_size: 23456");
    }

    private static ModelCreationContext.Builder context(String endpoint) {
        return ModelCreationContext.builder().apiKey("test-key").stream(false).baseUrl(endpoint);
    }

    private static void inCatalog(Path root, Runnable action) throws Exception {
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {root.toUri().toURL()}, previous)) {
            thread.setContextClassLoader(loader);
            action.run();
        } finally {
            thread.setContextClassLoader(previous);
        }
    }
}
