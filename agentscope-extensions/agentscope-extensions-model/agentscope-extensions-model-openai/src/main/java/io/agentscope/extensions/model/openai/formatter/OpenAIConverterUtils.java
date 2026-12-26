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
package io.agentscope.extensions.model.openai.formatter;

import io.agentscope.core.formatter.MediaUtils;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.URLSource;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Utility class for OpenAI message and conversation conversion.
 */
public final class OpenAIConverterUtils {

    private OpenAIConverterUtils() {
        // Utility class, no instantiation
    }

    /**
     * Convert an image source to a URL string.
     *
     * @param source The image source (URLSource or Base64Source)
     * @return The URL string or data URI
     * @throws IllegalArgumentException if source is null or of unknown type
     */
    public static String convertImageSourceToUrl(Source source) {
        if (source == null) {
            throw new IllegalArgumentException("Image source cannot be null");
        }
        if (source instanceof URLSource urlSource) {
            String url = urlSource.getUrl();
            if (url == null || url.isEmpty()) {
                throw new IllegalArgumentException("URLSource has null or empty URL");
            }
            return url;
        } else if (source instanceof Base64Source b64Source) {
            // Convert base64 data to data URI
            String data = b64Source.getData();
            if (data == null || data.isEmpty()) {
                throw new IllegalArgumentException("Base64Source has null or empty data");
            }
            String mediaType =
                    b64Source.getMediaType() != null ? b64Source.getMediaType() : "image/png";
            return "data:" + mediaType + ";base64," + data;
        } else {
            throw new IllegalArgumentException("Unknown source type: " + source.getClass());
        }
    }

    /**
     * Detect audio format from media type.
     *
     * @param mediaType The media type (e.g., "audio/wav")
     * @return The format string (e.g., "wav")
     */
    public static String detectAudioFormat(String mediaType) {
        if (mediaType == null) {
            return "mp3";
        }
        if (mediaType.contains("wav")) {
            return "wav";
        } else if (mediaType.contains("mp3")) {
            return "mp3";
        } else if (mediaType.contains("opus")) {
            return "opus";
        } else if (mediaType.contains("flac")) {
            return "flac";
        } else {
            return "mp3";
        }
    }

    /**
     * Resolve an OpenAI Chat Completions {@code input_audio} format from a MIME type.
     *
     * <p>OpenAI currently accepts only {@code wav} and {@code mp3}. Returns {@code null} when the
     * MIME type cannot be promoted to {@code input_audio} (caller should keep a text reference).
     *
     * @param mediaType MIME type or short format hint (e.g. {@code audio/wav}, {@code audio/mpeg})
     * @return {@code "wav"}, {@code "mp3"}, or {@code null} when unsupported
     */
    public static String resolveOpenAiInputAudioFormat(String mediaType) {
        if (mediaType == null || mediaType.isBlank()) {
            return null;
        }
        String lower = mediaType.toLowerCase(Locale.ROOT).trim();
        int semi = lower.indexOf(';');
        if (semi >= 0) {
            lower = lower.substring(0, semi).trim();
        }
        // Exact types only — avoid substring false positives such as audio/wavpack.
        if ("audio/wav".equals(lower)
                || "audio/x-wav".equals(lower)
                || "audio/wave".equals(lower)
                || "wav".equals(lower)) {
            return "wav";
        }
        // audio/mpeg is the IANA type for MP3; audio/mp3 is a common alias used by MediaUtils.
        if ("audio/mpeg".equals(lower) || "audio/mp3".equals(lower) || "mp3".equals(lower)) {
            return "mp3";
        }
        return null;
    }

    /**
     * Load a URL or local path into a base64 string via shared {@link MediaUtils} readers.
     *
     * <p>Supports HTTP(S), {@code file://} URIs, and bare local paths — matching Anthropic/OpenAI
     * document media conventions. Does not introduce a second download path.
     *
     * <p>HTTP(S) is matched case-insensitively <em>before</em> {@link MediaUtils#isLocalFile},
     * because that helper only recognizes lowercase {@code http://}/{@code https://} prefixes and
     * would otherwise treat {@code HTTPS://...} as a local path.
     *
     * @param url remote URL, {@code file://} URI, or local filesystem path
     * @return base64-encoded file contents
     * @throws IOException if the resource cannot be read or exceeds the shared size limit
     * @throws IllegalArgumentException if {@code url} is blank or uses an unsupported scheme
     */
    public static String loadUrlToBase64(String url) throws IOException {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("URL cannot be null or empty");
        }
        // Check HTTP(S) before isLocalFile — the latter is case-sensitive on schemes.
        if (url.regionMatches(true, 0, "http://", 0, "http://".length())
                || url.regionMatches(true, 0, "https://", 0, "https://".length())) {
            return MediaUtils.downloadUrlToBase64(url);
        }
        if (url.regionMatches(true, 0, "file:", 0, "file:".length())) {
            Path path = Path.of(URI.create(url));
            return MediaUtils.fileToBase64(path.toString());
        }
        if (MediaUtils.isLocalFile(url)) {
            return MediaUtils.fileToBase64(url);
        }
        throw new IllegalArgumentException(
                "Audio URLs must use HTTP(S) or the file scheme / local path: " + url);
    }

    /**
     * Convert a video source to a URL string.
     *
     * @param source The video source (URLSource or Base64Source)
     * @return The URL string or data URI
     * @throws IllegalArgumentException if source is null or of unknown type
     */
    public static String convertVideoSourceToUrl(Source source) {
        if (source == null) {
            throw new IllegalArgumentException("Video source cannot be null");
        }
        if (source instanceof URLSource urlSource) {
            String url = urlSource.getUrl();
            if (url == null || url.isEmpty()) {
                throw new IllegalArgumentException("URLSource has null or empty URL");
            }
            return url;
        } else if (source instanceof Base64Source b64Source) {
            // Convert base64 data to data URI
            String data = b64Source.getData();
            if (data == null || data.isEmpty()) {
                throw new IllegalArgumentException("Base64Source has null or empty data");
            }
            String mediaType =
                    b64Source.getMediaType() != null ? b64Source.getMediaType() : "video/mp4";
            return "data:" + mediaType + ";base64," + data;
        } else {
            throw new IllegalArgumentException("Unknown source type: " + source.getClass());
        }
    }
}
