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
package io.agentscope.core.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.io.IOException;
import java.net.JarURLConnection;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Checks the bundled YAML resources without requiring an API key or a provider connection. */
class ProviderCatalogTest {
    @ParameterizedTest
    @CsvSource({
        "anthropic,15",
        "dashscope,23",
        "deepseek,5",
        "gemini,15",
        "glm,3",
        "kimi,10",
        "minimax,4",
        "ollama,9",
        "openai,17",
        "openai-official,19",
        "volcengine,5",
        "xai,11"
    })
    void loadsEveryBundledCard(String provider, int expected) throws Exception {
        String directory = "/models/" + provider + "/";
        var root = getClass().getResource(directory);
        assertNotNull(root, provider);
        if (root.openConnection() instanceof JarURLConnection jar) {
            try (var fs = FileSystems.newFileSystem(Path.of(jar.getJarFileURL().toURI()))) {
                checkCards(fs.getPath(directory), expected);
            }
        } else {
            checkCards(Path.of(root.toURI()), expected);
        }
    }

    private static void checkCards(Path directory, int expected) throws IOException {
        var names = new HashSet<String>();
        try (var files = Files.list(directory)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".yaml")).toList()) {
                JsonNode card = YAML.readTree(Files.readAllBytes(file));
                String name = card.path("name").asText("");
                assertFalse(name.isBlank(), file.toString());
                assertTrue(names.add(name), name);
                assertFalse(card.path("label").asText("").isBlank(), name);
                assertTrue(
                        Set.of("active", "deprecated", "sunset")
                                .contains(card.path("status").asText()),
                        name);
                for (String field : Set.of("input_types", "output_types")) {
                    assertTrue(card.path(field).isArray() && !card.path(field).isEmpty(), name);
                }
                assertTrue(card.path("context_size").asInt() > 0, name);
                assertTrue(card.path("output_size").asInt() > 0, name);
            }
        }
        assertEquals(expected, names.size(), directory.toString());
    }

    private static final YAMLMapper YAML = new YAMLMapper();

    @Test
    void preservesLifecycleCapabilitiesAndParameterOverrides() throws IOException {
        JsonNode audio = read("openai/gpt-audio-mini");
        assertEquals("deprecated", audio.path("status").asText());
        assertEquals("2027-01-20T00:00:00", audio.path("deprecated_at").asText());
        assertEquals("2025-10-06", audio.path("release_date").asText());
        assertTrue(hasOutput(audio, "audio/wav"));
        assertTrue(audio.path("parameter_overrides").has("voice"));
        assertEquals("sunset", read("deepseek/deepseek-chat").path("status").asText());
        assertTrue(hasOutput(read("dashscope/qwen3.5-omni-plus"), "application/x-thinking"));
        assertEquals("qwen3:8b", read("ollama/qwen3-8b").path("name").asText());
    }

    private static boolean hasOutput(JsonNode card, String mime) {
        for (var output : card.path("output_types")) {
            if (mime.equals(output.asText())) return true;
        }
        return false;
    }

    private JsonNode read(String path) throws IOException {
        try (var input = getClass().getResourceAsStream("/models/" + path + ".yaml")) {
            assertNotNull(input, path);
            return YAML.readTree(input);
        }
    }
}
