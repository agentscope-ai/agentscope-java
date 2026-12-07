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
package io.agentscope.core.formatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

import java.awt.image.BufferedImage;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

class MediaUtilsImageStreamTest {

    @TempDir Path tempDir;

    @Test
    void closesSourceBeforeReturningIndependentRgbaStream() throws IOException {
        Path path = tempDir.resolve("image.png");
        BufferedImage image = new BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0xff123456);
        image.setRGB(1, 0, 0x00000000);
        assertTrue(ImageIO.write(image, "png", path.toFile()));

        try (TrackedInputStream source = new TrackedInputStream(path);
                MockedStatic<MediaUtils> media = mockStatic(MediaUtils.class)) {
            media.when(() -> MediaUtils.urlToInputStream(path.toString())).thenReturn(source);
            media.when(() -> MediaUtils.urlToRgbaImageInputStream(path.toString()))
                    .thenCallRealMethod();

            try (InputStream converted = MediaUtils.urlToRgbaImageInputStream(path.toString())) {
                assertTrue(source.closed, "The source must not be owned by the returned stream");
                BufferedImage result = ImageIO.read(converted);
                assertNotNull(result);
                assertEquals(2, result.getWidth());
                assertEquals(1, result.getHeight());
                assertTrue(result.getColorModel().hasAlpha());
                assertEquals(0xff123456, result.getRGB(0, 0));
                assertEquals(0, result.getRGB(1, 0));
            }
        }
    }

    @Test
    void closesSourceWhenNoImageReaderRecognizesInput() throws IOException {
        Path path = tempDir.resolve("not-an-image.txt");
        Files.writeString(path, "This is not an image");

        try (TrackedInputStream source = new TrackedInputStream(path);
                MockedStatic<MediaUtils> media = mockStatic(MediaUtils.class)) {
            media.when(() -> MediaUtils.urlToInputStream(path.toString())).thenReturn(source);
            media.when(() -> MediaUtils.urlToRgbaImageInputStream(path.toString()))
                    .thenCallRealMethod();

            IllegalArgumentException failure =
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> MediaUtils.urlToRgbaImageInputStream(path.toString()));
            assertTrue(failure.getMessage().contains("Unable to read image"));
            assertTrue(source.closed, "Unsupported input must not leave the source open");
        }
    }

    @Test
    void closesSourceWhenImageDecodingFails() throws IOException {
        Path path = tempDir.resolve("truncated.png");
        Files.write(path, new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10});

        try (TrackedInputStream source = new TrackedInputStream(path);
                MockedStatic<MediaUtils> media = mockStatic(MediaUtils.class)) {
            media.when(() -> MediaUtils.urlToInputStream(path.toString())).thenReturn(source);
            media.when(() -> MediaUtils.urlToRgbaImageInputStream(path.toString()))
                    .thenCallRealMethod();

            assertThrows(
                    IOException.class, () -> MediaUtils.urlToRgbaImageInputStream(path.toString()));
            assertTrue(source.closed, "Decoder failures must not leave the source open");
        }
    }

    private static final class TrackedInputStream extends FilterInputStream {
        private boolean closed;

        private TrackedInputStream(Path path) throws IOException {
            super(Files.newInputStream(path));
        }

        @Override
        public void close() throws IOException {
            closed = true;
            super.close();
        }
    }
}
