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
package io.agentscope.core.embedding.gemini;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.embedding.EmbeddingException;
import io.agentscope.core.embedding.EmbeddingModel;
import io.agentscope.core.embedding.dashscope.DashScopeMultiModalEmbedding;
import io.agentscope.core.embedding.dashscope.DashScopeTextEmbedding;
import io.agentscope.core.embedding.ollama.OllamaTextEmbedding;
import io.agentscope.core.embedding.openai.OpenAITextEmbedding;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.rag.knowledge.SimpleKnowledge;
import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/**
 * Verifies that {@code com.google.genai:google-genai} behaves strictly as an optional dependency:
 * sibling RAG classes work when {@code com.google.genai.*} is absent from the classpath, and
 * invoking {@link GeminiEmbeddingModel} without the SDK produces a clear {@link EmbeddingException}.
 */
@Tag("unit")
@DisplayName("GeminiEmbeddingModel Optional Classpath Tests")
class GeminiEmbeddingOptionalClasspathTest {

    @Test
    @DisplayName("Should load sibling RAG classes and fail clearly on Gemini without google-genai")
    void testOptionalClasspathIsolation() throws Exception {
        URL classesRoot =
                GeminiEmbeddingModel.class.getProtectionDomain().getCodeSource().getLocation();
        List<URL> urls = new ArrayList<>();
        urls.add(classesRoot);
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            Path path = Path.of(entry);
            String fileName = path.getFileName().toString();
            if (fileName.contains("google-genai")) {
                continue;
            }
            urls.add(path.toUri().toURL());
        }

        ClassLoader parentWithoutGenAi =
                new ClassLoader(GeminiEmbeddingModel.class.getClassLoader()) {
                    @Override
                    protected Class<?> loadClass(String name, boolean resolve)
                            throws ClassNotFoundException {
                        if (name.startsWith("com.google.genai.")) {
                            throw new ClassNotFoundException(
                                    "Simulated missing optional dependency: " + name);
                        }
                        if (name.startsWith("io.agentscope.core.embedding.gemini.")) {
                            throw new ClassNotFoundException("Load in child loader: " + name);
                        }
                        return super.loadClass(name, resolve);
                    }
                };

        try (URLClassLoader isolatedLoader =
                new URLClassLoader(urls.toArray(new URL[0]), parentWithoutGenAi)) {
            // Confirm google-genai is genuinely hidden.
            assertThrows(
                    ClassNotFoundException.class,
                    () -> isolatedLoader.loadClass("com.google.genai.Client"));

            // Sibling RAG classes load cleanly without google-genai.
            assertNotNull(isolatedLoader.loadClass(SimpleKnowledge.class.getName()));
            assertNotNull(isolatedLoader.loadClass(OpenAITextEmbedding.class.getName()));
            assertNotNull(isolatedLoader.loadClass(DashScopeTextEmbedding.class.getName()));
            assertNotNull(isolatedLoader.loadClass(DashScopeMultiModalEmbedding.class.getName()));
            assertNotNull(isolatedLoader.loadClass(OllamaTextEmbedding.class.getName()));

            AtomicInteger retryDecisions = new AtomicInteger();
            ExecutionConfig retryConfig =
                    ExecutionConfig.builder()
                            .maxAttempts(3)
                            .initialBackoff(Duration.ofSeconds(1))
                            .maxBackoff(Duration.ofSeconds(2))
                            .retryOn(
                                    err -> {
                                        retryDecisions.incrementAndGet();
                                        return true;
                                    })
                            .build();

            // GeminiEmbeddingModel itself can be loaded and built cleanly until SDK client init.
            Class<?> geminiClass = isolatedLoader.loadClass(GeminiEmbeddingModel.class.getName());
            Object builder = geminiClass.getMethod("builder").invoke(null);
            Class<?> builderClass = builder.getClass();
            builderClass.getMethod("apiKey", String.class).invoke(builder, "test-key");
            builderClass
                    .getMethod("executionConfig", ExecutionConfig.class)
                    .invoke(builder, retryConfig);
            Object modelInstance = builderClass.getMethod("build").invoke(builder);

            assertInstanceOf(EmbeddingModel.class, modelInstance);
            EmbeddingModel model = (EmbeddingModel) modelInstance;
            assertEquals("gemini-embedding-001", model.getModelName());

            // Subscribing without google-genai fails fast outside the retry pipeline.
            Mono<?> mono = model.embed(TextBlock.builder().text("hello").build());
            EmbeddingException error = assertThrows(EmbeddingException.class, mono::block);
            assertTrue(
                    error.getMessage().contains("com.google.genai:google-genai"),
                    "Expected actionable dependency message, got: " + error.getMessage());
            assertEquals(
                    0,
                    retryDecisions.get(),
                    "Missing optional SDK must fail fast without entering retry pipeline");

            Method closeMethod = geminiClass.getMethod("close");
            closeMethod.invoke(modelInstance);
        }
    }
}
