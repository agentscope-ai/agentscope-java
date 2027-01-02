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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.credential.ModelCard;
import io.agentscope.core.model.spi.ModelProvider;
import io.agentscope.core.util.JacksonJsonCodec;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import reactor.test.StepVerifier;

class ModelCatalogTest {
    @Test
    void legacyConstructorAndJsonKeepTheirThreeFields() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String json =
                """
                {"model_name":"test","display_name":null,"context_size":2048}
                """;
        ModelCard card = new ModelCard("test", null, 2048);
        assertEquals(card, mapper.readValue(json, ModelCard.class));
        assertEquals(mapper.readTree(json), mapper.valueToTree(card));

        ObjectMapper omitNulls =
                new ObjectMapper().setDefaultPropertyInclusion(JsonInclude.Include.NON_NULL);
        assertEquals(
                omitNulls.readTree("{\"model_name\":\"test\",\"context_size\":2048}"),
                omitNulls.valueToTree(card));
    }

    @Test
    void lifecycleAndOverridesRoundTripWithoutSynthesizingParameters() {
        JacksonJsonCodec codec = new JacksonJsonCodec();
        ModelCard card =
                codec.fromJson(
                        """
                        {
                          "model_name":"chat", "display_name":"Old label", "label":"New label",
                          "context_size":2048, "output_size":128, "status":"sunset",
                          "release_date":"2024-05-01", "deprecated_at":"2026-03-01T00:00:00",
                          "input_types":["text/plain","image/png"], "output_types":["text/plain"],
                          "parameter_schema":{"type":"object"},
                          "parameters_overrides":{"voice":null, "temperature":{"default":0.7}}
                        }
                        """,
                        ModelCard.class);
        assertEquals("Old label", card.displayName());
        assertEquals("New label", card.label());
        assertEquals(ModelCard.Status.SUNSET, card.status());
        assertEquals(LocalDate.of(2024, 5, 1), card.releaseDate());
        assertEquals(LocalDateTime.of(2026, 3, 1, 0, 0), card.deprecatedAt());
        assertEquals(128, card.outputSize());
        assertEquals(List.of("text/plain", "image/png"), card.inputTypes());
        assertEquals(List.of("text/plain"), card.outputTypes());
        assertEquals(Map.of("type", "object"), card.parameterSchema());
        assertTrue(card.parametersOverrides().containsKey("voice"));
        assertNull(card.parametersOverrides().get("voice"));
        assertThrows(UnsupportedOperationException.class, () -> card.inputTypes().clear());
        String serialized = codec.toJson(card);
        assertTrue(serialized.contains("\"status\":\"sunset\""));
        assertEquals(card, codec.fromJson(serialized, ModelCard.class));
    }

    @Test
    void loadsProviderDirectoryAndJarWithoutDirectoryEntries(@TempDir Path root) throws Exception {
        Path dir = Files.createDirectories(root.resolve("models/fake-spi"));
        Files.writeString(
                dir.resolve("local.yaml"),
                """
                name: beta
                label: Local
                context_size: 2048
                status: deprecated
                release_date: 2025-03-04
                parameter_overrides:
                  temperature: {default: 0.5}
                """);
        Path jar = root.resolve("provider cards.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            entry(
                    out,
                    "META-INF/services/" + ModelProvider.class.getName(),
                    ModelRegistryTest.FakeSpiModelProvider.class.getName());
            entry(
                    out,
                    "models/fake-spi/alpha.json",
                    "{\"model_name\":\"alpha\",\"context_size\":4096,\"status\":\"active\"}");
            entry(out, "models/fake-spi/duplicate.yml", "name: beta\ncontext_size: 100\n");
            entry(out, "models/fake-spi/nested/card.yaml", "name: nested\ncontext_size: 1\n");
            entry(out, "models/other/ignored.yaml", "name: other\ncontext_size: 1\n");
        }
        List<ModelCard> cards = list(root, jar);
        assertEquals(List.of("alpha", "beta"), cards.stream().map(ModelCard::modelName).toList());
        assertEquals(ModelCard.Status.ACTIVE, cards.get(0).status());
        ModelCard local = cards.get(1);
        assertEquals("Local", local.displayName());
        assertEquals(2048, local.contextSize());
        assertEquals(ModelCard.Status.DEPRECATED, local.status());
        assertEquals(LocalDate.of(2025, 3, 4), local.releaseDate());
        assertEquals(Map.of("temperature", Map.of("default", 0.5)), local.parametersOverrides());
    }

    @Test
    void warnsAndSkipsBadFilesWithoutDroppingValidNeighbors(@TempDir Path root) throws Exception {
        Path dir = Files.createDirectories(root.resolve("models/fake-spi"));
        Files.writeString(dir.resolve("a.json"), "{");
        Files.writeString(dir.resolve("b.yml"), "name: invalid\nstatus: retired\ncontext_size: 10");
        Files.writeString(dir.resolve("c.yaml"), "name: missing-size");
        Files.writeString(
                dir.resolve("d.yaml"), "name: no-output\ncontext_size: 8\noutput_size: 0");
        Files.writeString(
                dir.resolve("e.json"), "{\"model_name\":\"extra\",\"context_size\":8} {}");
        Files.writeString(dir.resolve("z.yml"), "name: ok\ncontext_size: 32");
        Logger logger = (Logger) LoggerFactory.getLogger(ModelCatalog.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            List<ModelCard> cards = list(root);
            assertEquals(1, cards.size());
            assertEquals("ok", cards.get(0).modelName());
            assertEquals(32, cards.get(0).contextSize());
            for (String name : List.of("a.json", "b.yml", "c.yaml", "d.yaml", "e.json")) {
                assertTrue(
                        appender.list.stream()
                                .anyMatch(e -> e.getFormattedMessage().contains(name)),
                        name);
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void usesMatchingSpiClassLoaderWithoutConstructingAModel(@TempDir Path root) throws Exception {
        Path dir = Files.createDirectories(root.resolve("models/extension"));
        Files.writeString(dir.resolve("local.yaml"), "name: example\ncontext_size: 1024");
        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {root.toUri().toURL()}, getClass().getClassLoader())) {
            ModelProvider provider =
                    (ModelProvider)
                            Proxy.newProxyInstance(
                                    loader,
                                    new Class<?>[] {ModelProvider.class},
                                    (proxy, method, args) -> {
                                        return switch (method.getName()) {
                                            case "providerId" -> "extension";
                                            case "parameterSchema" -> Map.of();
                                            default -> throw new AssertionError(method.getName());
                                        };
                                    });
            assertEquals(List.of(), ModelCatalog.load("extension", null, List.of()));
            var cards = ModelCatalog.load("extension", null, List.of(provider));
            assertEquals(1, cards.size());
            assertEquals("example", cards.get(0).modelName());
        }
    }

    @Test
    void missingCatalogAndInvalidProviderIdsReturnEmptyLists() {
        for (String id :
                List.of("missing-test-provider", "", "fake-spi:any-model", "../fake-spi")) {
            StepVerifier.create(ModelRegistry.listModels(id))
                    .expectNext(List.of())
                    .verifyComplete();
        }
    }

    private static List<ModelCard> list(Path... paths) throws IOException {
        URL[] urls = new URL[paths.length];
        for (int i = 0; i < paths.length; i++) {
            urls[i] = paths[i].toUri().toURL();
        }
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        try (URLClassLoader loader = new URLClassLoader(urls, previous)) {
            thread.setContextClassLoader(loader);
            ModelRegistry.reloadProviders();
            return ModelRegistry.listModels("fake-spi").block();
        } finally {
            thread.setContextClassLoader(previous);
            ModelRegistry.reloadProviders();
        }
    }

    private static void entry(JarOutputStream out, String name, String text) throws IOException {
        out.putNextEntry(new JarEntry(name));
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
    }
}
