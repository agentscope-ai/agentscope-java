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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import io.agentscope.harness.agent.gateway.channel.Peer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Maps ordinary Discord MESSAGE_CREATE events to Harness inbound messages. */
final class DiscordInboundMapper {
    private static final Logger log = LoggerFactory.getLogger(DiscordInboundMapper.class);
    private final String channelId;
    private final DiscordChannelProperties properties;
    private final DiscordRestClient rest;

    DiscordInboundMapper(
            String channelId, DiscordChannelProperties properties, DiscordRestClient rest) {
        this.channelId = channelId;
        this.properties = properties;
        this.rest = rest;
    }

    record Envelope(
            String messageId,
            String senderId,
            String roomId,
            String guildId,
            Set<String> roles,
            String text,
            List<JsonNode> attachments) {
        Peer peer() {
            return guildId == null ? Peer.direct(senderId) : Peer.channel(roomId);
        }
    }

    Optional<Envelope> parse(JsonNode event, String botId) {
        String id = event.path("id").asText(null);
        String sender = event.path("author").path("id").asText(null);
        String room = event.path("channel_id").asText(null);
        String guild = event.path("guild_id").asText(null);
        if (!isSnowflake(id)
                || !isSnowflake(sender)
                || !isSnowflake(room)
                || (guild != null && !isSnowflake(guild))
                || sender.equals(botId)) {
            return Optional.empty();
        }
        if (guild != null && properties.onlyAtReply()) {
            boolean mentioned = false;
            for (JsonNode mention : event.path("mentions")) {
                if (botId.equals(mention.path("id").asText())) {
                    mentioned = true;
                    break;
                }
            }
            if (!mentioned) {
                return Optional.empty();
            }
        }
        String text =
                event.path("content")
                        .asText("")
                        .replace("<@" + botId + ">", "")
                        .replace("<@!" + botId + ">", "")
                        .strip();
        List<JsonNode> attachments = new ArrayList<>();
        event.path("attachments").forEach(attachments::add);
        if (text.isEmpty() && attachments.isEmpty()) {
            return Optional.empty();
        }
        Set<String> roles = new HashSet<>();
        if (guild != null) {
            for (JsonNode role : event.path("member").path("roles")) {
                String roleId = role.asText(null);
                if (isSnowflake(roleId)) {
                    roles.add(roleId);
                }
            }
        }
        return Optional.of(
                new Envelope(
                        id,
                        sender,
                        room,
                        guild,
                        Set.copyOf(roles),
                        text,
                        List.copyOf(attachments)));
    }

    Mono<InboundMessage> map(Envelope event) {
        return Flux.fromIterable(event.attachments())
                .concatMap(this::attachment)
                .collectList()
                .flatMap(
                        content -> {
                            if (!event.text().isEmpty()) {
                                content.add(TextBlock.builder().text(event.text()).build());
                            }
                            if (content.isEmpty()) {
                                return Mono.empty();
                            }
                            Msg msg =
                                    Msg.builder()
                                            .id(event.messageId())
                                            .name(event.senderId())
                                            .role(MsgRole.USER)
                                            .content(content)
                                            .metadata(
                                                    Map.of(
                                                            "discordChannelId", event.roomId(),
                                                            "discordMessageId", event.messageId(),
                                                            "chatType",
                                                                    event.guildId() == null
                                                                            ? "dm"
                                                                            : "guild"))
                                            .build();
                            return Mono.just(
                                    InboundMessage.builder(channelId, event.peer(), List.of(msg))
                                            .accountId(properties.applicationId())
                                            .senderId(event.senderId())
                                            .guild(event.guildId())
                                            .roles(event.roles())
                                            .build());
                        });
    }

    private Mono<ContentBlock> attachment(JsonNode attachment) {
        String url = attachment.path("url").asText(null);
        if (url == null
                || url.isBlank()
                || attachment.path("size").asLong(0) > DiscordRestClient.MAX_ATTACHMENT_BYTES) {
            return Mono.empty();
        }
        String mime = attachment.path("content_type").asText("application/octet-stream");
        mime = mime.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        final String mediaType = mime.isEmpty() ? "application/octet-stream" : mime;
        return rest.download(url)
                .map(
                        bytes -> {
                            Base64Source source =
                                    new Base64Source(
                                            mediaType, Base64.getEncoder().encodeToString(bytes));
                            if (mediaType.startsWith("image/")) {
                                return new ImageBlock(source);
                            }
                            if (mediaType.startsWith("audio/")) {
                                return new AudioBlock(source);
                            }
                            if (mediaType.startsWith("video/")) {
                                return new VideoBlock(source);
                            }
                            return DataBlock.builder()
                                    .id(attachment.path("id").asText(null))
                                    .name(attachment.path("filename").asText(null))
                                    .source(source)
                                    .build();
                        })
                .onErrorResume(
                        error -> {
                            // Match upstream: a failed download must not discard the other content.
                            log.warn("Discord attachment download failed");
                            return Mono.empty();
                        });
    }

    static boolean isSnowflake(String value) {
        return value != null && value.matches("[0-9]+");
    }
}
