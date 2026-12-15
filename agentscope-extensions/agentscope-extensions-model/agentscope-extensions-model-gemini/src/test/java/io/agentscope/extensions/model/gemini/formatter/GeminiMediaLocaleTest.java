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
package io.agentscope.extensions.model.gemini.formatter;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentscope.core.formatter.MediaUtils;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.URLSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated("Changes the JVM default locale")
class GeminiMediaLocaleTest {
    @Test
    void uppercaseExtensionKeepsItsProtocolMimeType(@TempDir Path dir) throws Exception {
        Locale original = Locale.getDefault();
        Locale display = Locale.getDefault(Locale.Category.DISPLAY);
        Locale format = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            Path file = Files.write(dir.resolve("image.HEIC"), new byte[] {1});
            var image =
                    ImageBlock.builder()
                            .source(URLSource.builder().url(file.toString()).build())
                            .build();
            assertEquals("image/heic", MediaUtils.determineMediaType(file.toString()));
            assertEquals(
                    "image/heic",
                    new GeminiMediaConverter()
                            .convertToInlineDataPart(image)
                            .inlineData()
                            .orElseThrow()
                            .mimeType()
                            .orElseThrow());
        } finally {
            Locale.setDefault(original);
            Locale.setDefault(Locale.Category.DISPLAY, display);
            Locale.setDefault(Locale.Category.FORMAT, format);
        }
    }
}
