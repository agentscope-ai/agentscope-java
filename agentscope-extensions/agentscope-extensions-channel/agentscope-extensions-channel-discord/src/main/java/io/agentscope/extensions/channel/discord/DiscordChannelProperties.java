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

import java.net.URI;
import java.util.Map;
import java.util.Objects;

/** Configuration for a single Discord bot connection. */
public record DiscordChannelProperties(
        String botToken, String applicationId, boolean onlyAtReply, String apiBase) {

    public static final String DEFAULT_API_BASE = "https://discord.com/api/v10";

    public DiscordChannelProperties {
        if (botToken == null || botToken.isBlank()) {
            throw new IllegalArgumentException("discord.botToken is required");
        }
        if (applicationId == null || applicationId.isBlank()) {
            throw new IllegalArgumentException("discord.applicationId is required");
        }
        if (apiBase == null || apiBase.isBlank()) {
            apiBase = DEFAULT_API_BASE;
        }
        apiBase = apiBase.replaceAll("/+$", "");
        URI uri = URI.create(apiBase);
        if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                || uri.getHost() == null
                || uri.getQuery() != null
                || uri.getFragment() != null) {
            throw new IllegalArgumentException("discord.apiBase must be an HTTP(S) API base");
        }
    }

    public static DiscordChannelProperties from(String channelId, Map<String, Object> properties) {
        Objects.requireNonNull(channelId, "channelId");
        Map<String, Object> props = properties != null ? properties : Map.of();
        Object mention =
                props.containsKey("onlyAtReply")
                        ? props.get("onlyAtReply")
                        : props.get("only_at_reply");
        boolean onlyAtReply = true;
        if (mention != null) {
            if (mention instanceof Boolean value) {
                onlyAtReply = value;
            } else if ("true".equalsIgnoreCase(mention.toString())
                    || "false".equalsIgnoreCase(mention.toString())) {
                onlyAtReply = Boolean.parseBoolean(mention.toString());
            } else {
                throw new IllegalArgumentException("discord.onlyAtReply must be a boolean");
            }
        }
        return new DiscordChannelProperties(
                asString(props, "botToken", "bot_token"),
                asString(props, "applicationId", "application_id"),
                onlyAtReply,
                asString(props, "apiBase"));
    }

    private static String asString(Map<String, Object> props, String name, String... aliases) {
        Object value = props.get(name);
        for (String alias : aliases) {
            if (value == null) {
                value = props.get(alias);
            }
        }
        return value == null ? null : value.toString();
    }

    @Override
    public String toString() {
        return "DiscordChannelProperties[applicationId="
                + applicationId
                + ", onlyAtReply="
                + onlyAtReply
                + ", apiBase="
                + apiBase
                + "]";
    }
}
