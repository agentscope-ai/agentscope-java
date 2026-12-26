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
package io.agentscope.extensions.channel.discord;

import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.harness.agent.gateway.channel.OutboundAddress;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Delivers text and Base64-backed file/media blocks in their original order. */
final class DiscordOutboundClient {
    static final int MAX_TEXT_LENGTH = 2000;
    private final String channelId;
    private final DiscordRestClient rest;

    DiscordOutboundClient(String channelId, DiscordRestClient rest) {
        this.channelId = channelId;
        this.rest = rest;
    }

    Mono<Void> send(OutboundAddress address, List<Msg> messages) {
        return Mono.defer(
                () -> {
                    String[] parts = address.to().split(":", 3);
                    if (!channelId.equals(address.channelId())
                            || parts.length != 3
                            || !channelId.equals(parts[0])
                            || !DiscordInboundMapper.isSnowflake(parts[2])) {
                        return Mono.error(
                                new IllegalArgumentException("Invalid Discord outbound address"));
                    }
                    return switch (parts[1]) {
                        case "DIRECT" ->
                                rest.openDirectChannel(parts[2])
                                        .flatMap(room -> sendToChannel(room, messages));
                        case "CHANNEL", "GROUP", "THREAD" -> sendToChannel(parts[2], messages);
                        default ->
                                Mono.error(
                                        new IllegalArgumentException(
                                                "Unsupported Discord peer kind"));
                    };
                });
    }

    Mono<Void> sendToChannel(String room, List<Msg> messages) {
        if (!DiscordInboundMapper.isSnowflake(room)) {
            return Mono.error(new IllegalArgumentException("Invalid Discord channel ID"));
        }
        return Flux.fromIterable(messages)
                .concatMap(
                        message ->
                                Flux.fromIterable(message.getContent())
                                        .concatMap(block -> sendBlock(room, block)))
                .then();
    }

    private Flux<String> sendBlock(String room, ContentBlock block) {
        if (block instanceof TextBlock text) {
            return Flux.fromIterable(split(text.getText()))
                    .concatMap(part -> rest.sendText(room, part));
        }
        Source source;
        String name = null;
        if (block instanceof DataBlock data) {
            source = data.getSource();
            name = data.getName();
        } else if (block instanceof DocumentBlock document) {
            source = document.getSource();
            name = document.getName();
        } else if (block instanceof ImageBlock image) {
            source = image.getSource();
        } else if (block instanceof AudioBlock audio) {
            source = audio.getSource();
        } else if (block instanceof VideoBlock video) {
            source = video.getSource();
        } else {
            return Flux.empty();
        }
        if (!(source instanceof Base64Source base64)) {
            return Flux.empty(); // Like the upstream Discord channel, uploads require bytes.
        }
        String filename =
                name == null || name.isBlank() ? defaultFilename(base64.getMediaType()) : name;
        return Mono.defer(
                        () -> {
                            if (base64.getData().length()
                                    > 4L * ((DiscordRestClient.MAX_ATTACHMENT_BYTES + 2L) / 3L)) {
                                return Mono.error(
                                        new IllegalArgumentException(
                                                "Discord attachment too large"));
                            }
                            byte[] bytes = Base64.getDecoder().decode(base64.getData());
                            return rest.sendFile(room, filename, base64.getMediaType(), bytes);
                        })
                .flux();
    }

    /** Preserves exact text while respecting Discord's limit and never splitting a surrogate pair. */
    static List<String> split(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        List<String> parts = new ArrayList<>();
        for (int start = 0; start < text.length(); ) {
            int end = Math.min(start + MAX_TEXT_LENGTH, text.length());
            if (end < text.length()
                    && Character.isHighSurrogate(text.charAt(end - 1))
                    && Character.isLowSurrogate(text.charAt(end))) {
                end--;
            }
            parts.add(text.substring(start, end));
            start = end;
        }
        return parts;
    }

    private static String defaultFilename(String type) {
        String extension =
                switch (type.toLowerCase(Locale.ROOT)) {
                    case "image/jpeg" -> "jpg";
                    case "image/png" -> "png";
                    case "image/gif" -> "gif";
                    case "image/webp" -> "webp";
                    case "audio/mpeg" -> "mp3";
                    case "audio/wav" -> "wav";
                    case "audio/ogg" -> "ogg";
                    case "video/mp4" -> "mp4";
                    case "application/pdf" -> "pdf";
                    case "text/plain" -> "txt";
                    default -> "bin";
                };
        return "attachment." + extension;
    }
}
