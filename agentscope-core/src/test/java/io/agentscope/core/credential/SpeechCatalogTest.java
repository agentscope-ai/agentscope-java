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
package io.agentscope.core.credential;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.model.ChatModelBase;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

class SpeechCatalogTest {
    @Test
    void appliesRecognitionOverridesWithoutLeakingHiddenOrUnknownFields() {
        var card =
                new ASRModelCard(
                        "qwen-audio-3.1-asr-flash",
                        null,
                        null,
                        null,
                        null,
                        false,
                        false,
                        Map.of(
                                "sample_rate",
                                Map.of("hidden", true),
                                "unknown",
                                Map.of("default", 1),
                                "keep_dialect",
                                Map.of("default", true, "hidden", false)));
        var fields = (Map<?, ?>) card.parameterSchema().get("properties");
        assertEquals(Map.of("type", "boolean", "default", true), fields.get("keep_dialect"));
        assertTrue(!fields.containsKey("sample_rate") && !fields.containsKey("unknown"));
    }

    @Test
    void bothCatalogsOffloadDiscoveryFromNonBlockingThreads() {
        var callers = new ConcurrentLinkedQueue<Boolean>();
        var credential =
                new CredentialBase(null) {
                    @Override
                    protected String speechProviderId() {
                        callers.add(Schedulers.isInNonBlockingThread());
                        return "offline";
                    }

                    @Override
                    public Class<? extends ChatModelBase> getChatModelClass() {
                        return null;
                    }
                };
        Mono.zip(credential.listTtsModels(), credential.listAsrModels())
                .subscribeOn(Schedulers.parallel())
                .block(Duration.ofSeconds(5));
        assertEquals(List.of(false, false), List.copyOf(callers));
    }

    @Test
    void loadsProviderJarWithoutDirectoryEntriesAndSkipsBrokenCards(@TempDir Path tmp)
            throws IOException {
        Path jar = tmp.resolve("provider.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(
                    new JarEntry("META-INF/services/io.agentscope.core.model.spi.ModelProvider"));
            out.closeEntry();
            out.putNextEntry(new JarEntry("models/example/tts/invalid.yaml"));
            out.write("name: [".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new JarEntry("models/example/tts/good.yaml"));
            out.write(
                    "name: speech\nvoices: [one, two]\nrealtime: true\n"
                            .getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        try (var loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null)) {
            var cards = SpeechCatalog.load("example", "tts", TTSModelCard.class, loader);
            assertEquals(1, cards.size());
            assertEquals(List.of("one", "two"), cards.get(0).voices());
            assertTrue(cards.get(0).realtime());
            assertTrue(SpeechCatalog.load("example", "asr", ASRModelCard.class, loader).isEmpty());
        }
    }
}
