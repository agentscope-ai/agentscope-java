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
package io.agentscope.extensions.model.gemini.interactions;

import com.google.genai.gaos.models.interactions.AudioContent;
import com.google.genai.gaos.models.interactions.AudioContentMimeType;
import com.google.genai.gaos.models.interactions.Content;
import com.google.genai.gaos.models.interactions.DocumentContent;
import com.google.genai.gaos.models.interactions.DocumentContentMimeType;
import com.google.genai.gaos.models.interactions.FunctionResultSubcontent;
import com.google.genai.gaos.models.interactions.ImageContent;
import com.google.genai.gaos.models.interactions.ImageContentMimeType;
import com.google.genai.gaos.models.interactions.VideoContent;
import com.google.genai.gaos.models.interactions.VideoContentMimeType;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;

/**
 * Converts AgentScope multimodal {@link ContentBlock}s into Gemini Interactions API {@link Content}
 * and {@link FunctionResultSubcontent} parts.
 */
public final class InteractionsMediaConverter {

    private static final Map<String, String> EXTENSION_TO_MIME =
            Map.ofEntries(
                    Map.entry("png", "image/png"),
                    Map.entry("jpg", "image/jpeg"),
                    Map.entry("jpeg", "image/jpeg"),
                    Map.entry("webp", "image/webp"),
                    Map.entry("heic", "image/heic"),
                    Map.entry("heif", "image/heif"),
                    Map.entry("gif", "image/gif"),
                    Map.entry("bmp", "image/bmp"),
                    Map.entry("tiff", "image/tiff"),
                    Map.entry("tif", "image/tiff"),
                    Map.entry("wav", "audio/wav"),
                    Map.entry("mp3", "audio/mp3"),
                    Map.entry("aiff", "audio/aiff"),
                    Map.entry("aac", "audio/aac"),
                    Map.entry("ogg", "audio/ogg"),
                    Map.entry("flac", "audio/flac"),
                    Map.entry("mpeg", "audio/mpeg"),
                    Map.entry("m4a", "audio/m4a"),
                    Map.entry("opus", "audio/opus"),
                    Map.entry("mp4", "video/mp4"),
                    Map.entry("mpg", "video/mpg"),
                    Map.entry("mov", "video/mov"),
                    Map.entry("avi", "video/avi"),
                    Map.entry("flv", "video/x-flv"),
                    Map.entry("webm", "video/webm"),
                    Map.entry("wmv", "video/wmv"),
                    Map.entry("3gp", "video/3gpp"),
                    Map.entry("3gpp", "video/3gpp"),
                    Map.entry("pdf", "application/pdf"),
                    Map.entry("csv", "text/csv"),
                    Map.entry("doc", "application/msword"),
                    Map.entry(
                            "docx",
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
                    Map.entry("xls", "application/vnd.ms-excel"),
                    Map.entry(
                            "xlsx",
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
                    Map.entry("ppt", "application/vnd.ms-powerpoint"),
                    Map.entry(
                            "pptx",
                            "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
                    Map.entry("odt", "application/vnd.oasis.opendocument.text"),
                    Map.entry("ods", "application/vnd.oasis.opendocument.spreadsheet"),
                    Map.entry("odp", "application/vnd.oasis.opendocument.presentation"));

    private InteractionsMediaConverter() {}

    /**
     * Converts a supported media {@link ContentBlock} ({@link ImageBlock}, {@link AudioBlock},
     * {@link VideoBlock}, {@link DocumentBlock}, or {@link DataBlock}) into an Interactions {@link
     * Content}.
     *
     * @param block the media block to convert
     * @return converted Interactions {@link Content}
     */
    public static Content toContent(ContentBlock block) {
        if (block instanceof ImageBlock imageBlock) {
            return convertMedia(imageBlock.getSource(), null, MediaKind.IMAGE);
        }
        if (block instanceof AudioBlock audioBlock) {
            return convertMedia(audioBlock.getSource(), null, MediaKind.AUDIO);
        }
        if (block instanceof VideoBlock videoBlock) {
            return convertMedia(videoBlock.getSource(), null, MediaKind.VIDEO);
        }
        if (block instanceof DocumentBlock documentBlock) {
            return convertMedia(
                    documentBlock.getSource(), documentBlock.getMimeType(), MediaKind.DOCUMENT);
        }
        if (block instanceof DataBlock dataBlock) {
            return convertDataBlock(dataBlock);
        }
        throw new IllegalArgumentException(
                "Unsupported media content block type: "
                        + (block != null ? block.getClass().getSimpleName() : "null"));
    }

    /**
     * Converts a supported media {@link ContentBlock} into a {@link FunctionResultSubcontent}.
     *
     * @param block the media block to convert
     * @return converted {@link FunctionResultSubcontent}
     */
    public static FunctionResultSubcontent toFunctionResultSubcontent(ContentBlock block) {
        Content content = toContent(block);
        if (content instanceof FunctionResultSubcontent subcontent) {
            return subcontent;
        }
        throw new IllegalArgumentException(
                "Content type cannot be used inside FunctionResultStep: "
                        + content.getClass().getSimpleName());
    }

    private static Content convertDataBlock(DataBlock block) {
        Source source = block.getSource();
        String mimeType = resolveMimeType(source, null, block.getName());
        MediaKind kind = classifyMimeType(mimeType);
        return buildContent(kind, resolvePayload(source), mimeType);
    }

    private static Content convertMedia(Source source, String blockMimeType, MediaKind kind) {
        String mimeType = resolveMimeType(source, blockMimeType, null);
        Payload payload = resolvePayload(source);
        return buildContent(kind, payload, mimeType);
    }

    private static Content buildContent(MediaKind kind, Payload payload, String mimeType) {
        switch (kind) {
            case IMAGE:
                ImageContent.Builder imageBuilder =
                        ImageContent.builder().mimeType(ImageContentMimeType.of(mimeType));
                if (payload.isBase64()) {
                    imageBuilder.data(payload.data);
                } else {
                    imageBuilder.uri(payload.uri);
                }
                return imageBuilder.build();
            case AUDIO:
                AudioContent.Builder audioBuilder =
                        AudioContent.builder().mimeType(AudioContentMimeType.of(mimeType));
                if (payload.isBase64()) {
                    audioBuilder.data(payload.data);
                } else {
                    audioBuilder.uri(payload.uri);
                }
                return audioBuilder.build();
            case VIDEO:
                VideoContent.Builder videoBuilder =
                        VideoContent.builder().mimeType(VideoContentMimeType.of(mimeType));
                if (payload.isBase64()) {
                    videoBuilder.data(payload.data);
                } else {
                    videoBuilder.uri(payload.uri);
                }
                return videoBuilder.build();
            case DOCUMENT:
                DocumentContent.Builder docBuilder =
                        DocumentContent.builder().mimeType(DocumentContentMimeType.of(mimeType));
                if (payload.isBase64()) {
                    docBuilder.data(payload.data);
                } else {
                    docBuilder.uri(payload.uri);
                }
                return docBuilder.build();
        }
        throw new IllegalStateException("Unexpected media kind: " + kind);
    }

    private static Payload resolvePayload(Source source) {
        if (source instanceof Base64Source base64Source) {
            String data = base64Source.getData();
            if (data == null || data.isBlank()) {
                throw new IllegalArgumentException("Base64Source data must not be blank");
            }
            return Payload.ofData(data);
        }
        if (source instanceof URLSource urlSource) {
            String url = urlSource.getUrl();
            if (url == null || url.isBlank()) {
                throw new IllegalArgumentException("URLSource url must not be blank");
            }
            if (isLocalFileReference(url)) {
                return Payload.ofData(readLocalFileAsBase64(url));
            }
            return Payload.ofUri(url);
        }
        if (source instanceof FileIdSource fileIdSource) {
            String provider = fileIdSource.getProvider();
            if ("gemini".equalsIgnoreCase(provider)
                    || "google".equalsIgnoreCase(provider)
                    || GeminiInteractionsConstants.PROVIDER_ID.equalsIgnoreCase(provider)) {
                String fileId = fileIdSource.getFileId();
                if (fileId == null || fileId.isBlank()) {
                    throw new IllegalArgumentException("FileIdSource fileId must not be blank");
                }
                return Payload.ofUri(fileId);
            }
            throw new IllegalArgumentException(
                    "Unsupported FileIdSource provider for Gemini Interactions API: " + provider);
        }
        throw new IllegalArgumentException(
                "Unsupported Source type: "
                        + (source != null ? source.getClass().getSimpleName() : "null"));
    }

    private static String resolveMimeType(Source source, String explicitMimeType, String fileName) {
        if (source instanceof Base64Source base64Source) {
            String mediaType = firstNonBlank(base64Source.getMediaType(), explicitMimeType);
            if (mediaType != null) {
                return mediaType;
            }
            throw new IllegalArgumentException("Base64Source requires a non-blank mediaType");
        }
        if (source instanceof URLSource urlSource) {
            String hint =
                    firstNonBlank(
                            explicitMimeType,
                            urlSource.getMimeType(),
                            inferMimeFromPath(urlSource.getUrl()),
                            inferMimeFromPath(fileName));
            if (hint != null) {
                return hint;
            }
            throw new IllegalArgumentException(
                    "Cannot determine MIME type for URLSource without extension or hint: "
                            + urlSource.getUrl());
        }
        if (source instanceof FileIdSource) {
            String hint = firstNonBlank(explicitMimeType, inferMimeFromPath(fileName));
            if (hint != null) {
                return hint;
            }
            throw new IllegalArgumentException(
                    "FileIdSource requires explicit mimeType on DocumentBlock");
        }
        throw new IllegalArgumentException(
                "Unsupported Source type: "
                        + (source != null ? source.getClass().getSimpleName() : "null"));
    }

    private static String inferMimeFromPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        String clean = rawPath;
        int queryIdx = clean.indexOf('?');
        if (queryIdx >= 0) {
            clean = clean.substring(0, queryIdx);
        }
        int fragmentIdx = clean.indexOf('#');
        if (fragmentIdx >= 0) {
            clean = clean.substring(0, fragmentIdx);
        }
        int slashIdx = clean.lastIndexOf('/');
        String leaf = slashIdx >= 0 ? clean.substring(slashIdx + 1) : clean;
        int dotIdx = leaf.lastIndexOf('.');
        if (dotIdx < 0 || dotIdx == leaf.length() - 1) {
            return null;
        }
        String ext = leaf.substring(dotIdx + 1).toLowerCase(Locale.ROOT);
        return EXTENSION_TO_MIME.get(ext);
    }

    private static MediaKind classifyMimeType(String mimeType) {
        String normalized = mimeType.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("image/")) {
            return MediaKind.IMAGE;
        }
        if (normalized.startsWith("audio/")) {
            return MediaKind.AUDIO;
        }
        if (normalized.startsWith("video/")) {
            return MediaKind.VIDEO;
        }
        return MediaKind.DOCUMENT;
    }

    private static boolean isLocalFileReference(String url) {
        if (url.startsWith("file:")) {
            return true;
        }
        return !url.contains("://");
    }

    private static String readLocalFileAsBase64(String url) {
        try {
            Path path = url.startsWith("file:") ? Path.of(URI.create(url)) : Path.of(url);
            if (!Files.exists(path) || !Files.isRegularFile(path)) {
                throw new IllegalArgumentException("Media file does not exist: " + path);
            }
            byte[] bytes = Files.readAllBytes(path);
            return Base64.getEncoder().encodeToString(bytes);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException | SecurityException e) {
            throw new IllegalArgumentException("Failed to read local media file: " + url, e);
        }
    }

    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate.trim();
            }
        }
        return null;
    }

    private enum MediaKind {
        IMAGE,
        AUDIO,
        VIDEO,
        DOCUMENT
    }

    private static final class Payload {
        private final String data;
        private final String uri;

        private Payload(String data, String uri) {
            this.data = data;
            this.uri = uri;
        }

        private static Payload ofData(String data) {
            return new Payload(data, null);
        }

        private static Payload ofUri(String uri) {
            return new Payload(null, uri);
        }

        private boolean isBase64() {
            return data != null;
        }
    }
}
