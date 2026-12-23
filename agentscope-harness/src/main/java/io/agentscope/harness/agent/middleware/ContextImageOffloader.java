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
package io.agentscope.harness.agent.middleware;

import io.agentscope.core.agent.AgentExecutionHost;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.formatter.MediaUtils;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.util.ExceptionUtils;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Builds a replacement history only after all requested workspace uploads succeed. */
final class ContextImageOffloader {
    private static final Logger log = LoggerFactory.getLogger(ContextImageOffloader.class);

    // This prefix is already routed to the scoped workspace by ProjectAwareOverlay.
    private static final String DIRECTORY =
            ToolResultEvictionConfig.DEFAULT_EVICTION_PATH + "/context-images/";
    private static final String REMOVED =
            "<system-reminder>An older image was removed to free context space.</system-reminder>";

    private ContextImageOffloader() {}

    /** Ordinary offload failures return the original messages for normal compaction. */
    static Mono<List<Msg>> cap(
            List<Msg> conversation,
            int maxImages,
            AbstractFilesystem filesystem,
            RuntimeContext rc) {
        if (maxImages == 0) {
            return Mono.just(conversation);
        }
        List<Source> images = new ArrayList<>();
        for (Msg message : conversation) {
            collectImages(message.getContent(), images);
        }
        int excess = images.size() - maxImages;
        if (excess <= 0) {
            return Mono.just(conversation);
        }

        List<Source> older = images.subList(0, excess);
        Callable<List<Msg>> replace = () -> replaceExcess(conversation, older, filesystem, rc);
        if (filesystem == null || older.stream().noneMatch(Base64Source.class::isInstance)) {
            return Mono.fromCallable(replace);
        }
        // An asynchronous context source may emit on a non-blocking worker.
        var host = rc.get(AgentExecutionHost.class);
        return host == null
                ? Mono.fromCallable(replace).subscribeOn(Schedulers.boundedElastic())
                : host.blockingPreparation("context.images.offload.queue", replace);
    }

    private static List<Msg> replaceExcess(
            List<Msg> conversation,
            List<Source> older,
            AbstractFilesystem filesystem,
            RuntimeContext rc) {
        Set<String> uploaded = new HashSet<>();
        List<TextBlock> replacements = new ArrayList<>(older.size());
        try {
            checkInterrupted();
            for (Source source : older) {
                String reminder = REMOVED;
                // Never resolve file:// sources on the host or fetch arbitrary remote URLs.
                if (filesystem != null && source instanceof Base64Source inline) {
                    byte[] bytes = Base64.getDecoder().decode(inline.getData());
                    String path = DIRECTORY + digest(bytes) + extension(inline.getMediaType());
                    if (uploaded.add(path)) {
                        List<FileUploadResponse> results =
                                filesystem.uploadFiles(rc, List.of(Map.entry(path, bytes)));
                        checkInterrupted();
                        if (results.size() != 1 || !results.get(0).isSuccess()) {
                            log.warn(
                                    "Could not offload all context images; keeping original"
                                            + " history");
                            return conversation;
                        }
                    }
                    reminder =
                            "<system-reminder>An older image was saved to workspace path "
                                    + path
                                    + ".</system-reminder>";
                }
                replacements.add(TextBlock.builder().text(reminder).build());
            }
            checkInterrupted();
        } catch (RuntimeException error) {
            if (ExceptionUtils.containsInterruptedException(error)
                    || JournalException.causedBy(error)) {
                throw error;
            }
            // Storage errors may contain absolute paths or image data; do not log them here.
            log.warn("Could not offload context images; keeping original history");
            return conversation;
        }

        Iterator<TextBlock> remaining = replacements.iterator();
        List<Msg> capped = new ArrayList<>(conversation.size());
        for (Msg message : conversation) {
            List<ContentBlock> content = replaceImages(message.getContent(), remaining);
            capped.add(content == message.getContent() ? message : message.withContent(content));
        }
        return capped;
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw Exceptions.propagate(
                    new InterruptedException("Context image offload interrupted"));
        }
    }

    private static void collectImages(List<ContentBlock> blocks, List<Source> images) {
        for (ContentBlock block : blocks) {
            if (block instanceof ToolResultBlock tool) {
                collectImages(tool.getOutput(), images);
            } else {
                Source source = imageSource(block);
                if (source != null) {
                    images.add(source);
                }
            }
        }
    }

    private static List<ContentBlock> replaceImages(
            List<ContentBlock> blocks, Iterator<TextBlock> remaining) {
        List<ContentBlock> replacement = null;
        for (int i = 0; i < blocks.size() && remaining.hasNext(); i++) {
            ContentBlock block = blocks.get(i);
            ContentBlock updated = block;
            if (block instanceof ToolResultBlock tool) {
                List<ContentBlock> output = replaceImages(tool.getOutput(), remaining);
                if (output != tool.getOutput()) {
                    updated =
                            new ToolResultBlock(
                                    tool.getId(),
                                    tool.getName(),
                                    output,
                                    tool.getMetadata(),
                                    tool.getState(),
                                    tool.getExecutionDetails());
                }
            } else if (imageSource(block) != null) {
                updated = remaining.next();
            }
            if (updated != block) {
                if (replacement == null) {
                    replacement = new ArrayList<>(blocks);
                }
                replacement.set(i, updated);
            }
        }
        return replacement == null ? blocks : replacement;
    }

    private static Source imageSource(ContentBlock block) {
        if (block instanceof ImageBlock image) {
            return image.getSource();
        }
        if (block instanceof DataBlock data) {
            Source source = data.getSource();
            String mime =
                    source instanceof Base64Source inline
                            ? inline.getMediaType()
                            : source instanceof URLSource url ? urlMimeType(url) : null;
            if (mime != null && mime.regionMatches(true, 0, "image/", 0, 6)) {
                return source;
            }
        }
        return null;
    }

    private static String urlMimeType(URLSource source) {
        String mime = source.getMimeType();
        if (mime != null && !mime.isBlank()) {
            return mime;
        }
        // Use the core extension-to-MIME mapping without passing a private URL to its logger.
        try {
            String url = source.getUrl();
            String path = MediaUtils.isLocalFile(url) ? url : URI.create(url).normalize().getPath();
            if (path == null) {
                return null;
            }
            int dot = path.lastIndexOf('.');
            if (dot <= Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'))) {
                return null;
            }
            String suffix = path.substring(dot + 1);
            return suffix.matches("[a-zA-Z0-9]+")
                    ? MediaUtils.determineMediaType("file." + suffix)
                    : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String extension(String mime) {
        return switch (mime.toLowerCase(Locale.ROOT)) {
            case "image/png" -> ".png";
            case "image/jpeg" -> ".jpg";
            case "image/gif" -> ".gif";
            case "image/webp" -> ".webp";
            case "image/bmp" -> ".bmp";
            case "image/tiff" -> ".tiff";
            default -> ".bin";
        };
    }
}
