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
package io.agentscope.extensions.model.openai.compat.deepseek;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/** Best-effort comparison of the primary images in one ranked search response. */
final class DeepSeekImageDeduplicator {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_PIXELS = 4_000_000;
    private static final int SIDE = 16;
    private static final int MAX_RMS_DIFFERENCE = 8;

    private DeepSeekImageDeduplicator() {}

    @FunctionalInterface
    interface ThumbnailLoader {
        byte[] load(URI uri) throws IOException;
    }

    static List<Map<String, Object>> filter(
            List<Map<String, Object>> results, ThumbnailLoader loader) {
        List<Map<String, Object>> kept = new ArrayList<>();
        List<Preview> seen = new ArrayList<>();
        long start = System.nanoTime();
        for (int i = 0; i < results.size(); i++) {
            if (Thread.currentThread().isInterrupted()
                    || System.nanoTime() - start > TimeUnit.SECONDS.toNanos(10)) {
                kept.addAll(results.subList(i, results.size()));
                break;
            }
            Map<String, Object> result = results.get(i);
            Preview picture = preview(result, loader);
            if (picture != null) {
                if (seen.stream().anyMatch(picture::similarTo)) {
                    continue;
                }
                seen.add(picture);
            }
            kept.add(result);
        }
        return kept;
    }

    private static Preview preview(Map<String, Object> result, ThumbnailLoader loader) {
        if (!(result.get("image") instanceof Map<?, ?> image)
                || !(image.get("thumbnail_url") instanceof String url)) {
            return null;
        }
        try {
            URI uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || !"search-image.deepseeksvc.com".equalsIgnoreCase(uri.getHost())
                    || uri.getUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443)) {
                return null;
            }
            byte[] bytes = loader.load(uri);
            if (bytes == null || bytes.length > MAX_BYTES) {
                return null;
            }
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) {
                    return null;
                }
                ImageReader reader = readers.next();
                try {
                    reader.setInput(input, true, true);
                    int width = reader.getWidth(0);
                    int height = reader.getHeight(0);
                    if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS) {
                        return null;
                    }
                    return Preview.of(reader.read(0));
                } finally {
                    reader.dispose();
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Bad URLs, transient download failures and malformed images do not invalidate a match.
            return null;
        }
    }

    static byte[] download(URI uri) {
        // Never send the search API key or follow a redirect to a third-party site.
        return HttpClient.create()
                .followRedirect(false)
                .get()
                .uri(uri)
                .response(
                        (response, data) -> {
                            if (response.status().code() != 200) {
                                return Mono.<byte[]>empty();
                            }
                            return data.asByteArray()
                                    .collect(
                                            ByteArrayOutputStream::new,
                                            DeepSeekImageDeduplicator::append)
                                    .map(ByteArrayOutputStream::toByteArray);
                        })
                .singleOrEmpty()
                .block(Duration.ofSeconds(3));
    }

    private static void append(ByteArrayOutputStream buffer, byte[] chunk) {
        if (chunk.length > MAX_BYTES - buffer.size()) {
            throw new IllegalArgumentException("DeepSeek thumbnail too large");
        }
        buffer.writeBytes(chunk);
    }

    private record Preview(double aspect, int[] pixels) {
        static Preview of(BufferedImage image) {
            // Area averaging suppresses resizing and compression noise while retaining local color.
            BufferedImage small = new BufferedImage(SIDE, SIDE, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = small.createGraphics();
            try {
                if (!graphics.drawImage(
                        image.getScaledInstance(SIDE, SIDE, Image.SCALE_AREA_AVERAGING),
                        0,
                        0,
                        Color.WHITE,
                        null)) {
                    return null;
                }
            } finally {
                graphics.dispose();
            }
            return new Preview(
                    (double) image.getWidth() / image.getHeight(),
                    small.getRGB(0, 0, SIDE, SIDE, null, 0, SIDE));
        }

        boolean similarTo(Preview other) {
            if (Math.max(aspect, other.aspect) > Math.min(aspect, other.aspect) * 1.05) {
                return false;
            }
            // Root mean square difference over all RGB channels, each in [0, 255].
            int squaredError = 0;
            for (int i = 0; i < pixels.length; i++) {
                for (int shift = 0; shift <= 16; shift += 8) {
                    int difference =
                            ((pixels[i] >> shift) & 255) - ((other.pixels[i] >> shift) & 255);
                    squaredError += difference * difference;
                }
            }
            return squaredError <= pixels.length * 3 * MAX_RMS_DIFFERENCE * MAX_RMS_DIFFERENCE;
        }
    }
}
