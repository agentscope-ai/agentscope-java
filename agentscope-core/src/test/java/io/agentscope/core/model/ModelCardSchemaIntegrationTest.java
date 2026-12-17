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
package io.agentscope.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.credential.ModelCard;
import io.agentscope.core.model.spi.ModelProvider;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ModelCardSchemaIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void synthesizeSchemaFromSpiAndNotOverwriteProviderMetadata(@TempDir Path root)
            throws Exception {
        Path services = Files.createDirectories(root.resolve("META-INF/services"));
        Files.writeString(
                services.resolve(ModelProvider.class.getName()), DedicatedProvider.class.getName());
        Path cards = Files.createDirectories(root.resolve("models/schema-test"));
        Files.writeString(
                cards.resolve("text.yaml"),
                """
                name: alpha-text
                context_size: 8000
                output_size: 900
                output_types: [text/plain]
                parameter_overrides:
                  max_tokens: {maximum: 2000}
                  temperature: {default: 0.4, x-label: adjusted}
                  hidden_field: {hidden: true, default: 4}
                  removed_field: null
                  thinking_budget: {default: 500}
                  voice: {default: example}
                  unknown: {default: 42}
                """);
        Files.writeString(
                cards.resolve("audio.yaml"),
                """
                name: beta-audio
                context_size: 16000
                output_size: 1000
                output_types: [text/plain, audio/wav, application/x-thinking]
                parameter_overrides:
                  max_tokens: {maximum: 800}
                  voice: {default: demo}
                """);
        List<ModelCard> discovered = withCatalog(root, "schema-test");
        assertEquals(
                List.of("alpha-text", "beta-audio"),
                discovered.stream().map(ModelCard::modelName).toList());

        JsonNode text = JSON.valueToTree(discovered.get(0).parameterSchema());
        assertEquals("object", text.path("type").asText());
        assertEquals(JSON.readTree("[\"max_tokens\",\"temperature\"]"), text.path("required"));
        JsonNode tp = text.path("properties");
        assertEquals(900, tp.path("max_tokens").path("maximum").asInt());
        assertEquals(0.4, tp.path("temperature").path("default").asDouble());
        assertEquals("#/$defs/sampling", tp.path("temperature").path("$ref").asText());
        assertEquals("number", text.path("$defs").path("sampling").path("type").asText());
        assertEquals("adjusted", tp.path("temperature").path("x-label").asText());
        assertEquals(0, tp.path("max_continuations").path("default").asInt(-1));
        assertFalse(tp.has("thinking_budget"));
        assertFalse(tp.has("voice"));
        assertFalse(tp.has("hidden_field"));
        assertFalse(tp.has("removed_field"));
        assertFalse(tp.has("unknown"));

        JsonNode audio = JSON.valueToTree(discovered.get(1).parameterSchema());
        assertEquals(800, audio.at("/properties/max_tokens/maximum").asInt());
        assertEquals("demo", audio.at("/properties/voice/default").asText());
        assertEquals("integer", audio.at("/properties/thinking_budget/type").asText());

        assertFalse(DedicatedProvider.SCHEMA.get("properties").toString().contains("maximum"));
    }

    @Test
    void deriveOnlySupportedGenerationParametersForBuiltInProviders(@TempDir Path root)
            throws Exception {
        for (String id : List.of("openai", "dashscope", "gemini", "anthropic", "ollama")) {
            Path dir = Files.createDirectories(root.resolve("models/" + id));
            Files.writeString(
                    dir.resolve("test.yaml"),
                    """
                    name: fixture
                    context_size: 1024
                    output_size: 512
                    output_types: [application/x-thinking, audio/mp3]
                    """);
        }
        assertEquals("string", schema(root, "openai").at("/properties/voice/type").asText());
        assertEquals(
                "integer",
                schema(root, "dashscope").at("/properties/thinking_budget/type").asText());
        assertEquals(
                "string", schema(root, "gemini").at("/properties/thinking_level/type").asText());
        assertEquals(
                "string", schema(root, "anthropic").at("/properties/thinking_mode/type").asText());
        assertFalse(schema(root, "ollama").path("properties").has("thinking_mode"));
        assertEquals(512, schema(root, "ollama").at("/properties/max_tokens/maximum").asInt());
    }

    private static JsonNode schema(Path root, String id) throws Exception {
        var cards = withCatalog(root, id);
        return JSON.valueToTree(
                cards.stream()
                        .filter(c -> c.modelName().equals("fixture"))
                        .findFirst()
                        .orElseThrow()
                        .parameterSchema());
    }

    private static List<ModelCard> withCatalog(Path root, String provider) throws Exception {
        Thread thread = Thread.currentThread();
        ClassLoader original = thread.getContextClassLoader();
        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {root.toUri().toURL()}, original)) {
            thread.setContextClassLoader(loader);
            ModelRegistry.reloadProviders();
            return ModelRegistry.listModels(provider).block(Duration.ofSeconds(10));
        } finally {
            thread.setContextClassLoader(original);
            ModelRegistry.reloadProviders();
        }
    }

    public static class DedicatedProvider implements ModelProvider {
        private static final Map<String, Object> SCHEMA =
                Map.of(
                        "properties",
                                Map.of(
                                        "temperature",
                                        Map.of("$ref", "#/$defs/sampling"),
                                        "thinking_budget",
                                        Map.of("type", "integer"),
                                        "voice",
                                        Map.of("type", "string"),
                                        "removed_field",
                                        Map.of("type", "number"),
                                        "hidden_field",
                                        Map.of("type", "number"),
                                        "max_tokens",
                                        Map.of("type", "integer")),
                        "required",
                                List.of(
                                        "max_tokens",
                                        "temperature",
                                        "thinking_budget",
                                        "removed_field",
                                        "hidden_field",
                                        "voice"),
                        "$defs", Map.of("sampling", Map.of("type", "number", "minimum", 0)));

        public String providerId() {
            return "schema-test";
        }

        public Map<String, Object> parameterSchema() {
            return SCHEMA;
        }

        public boolean supports(String modelId) {
            throw new AssertionError("metadata only");
        }

        public Model create(String modelId) {
            throw new AssertionError("metadata only");
        }
    }
}
