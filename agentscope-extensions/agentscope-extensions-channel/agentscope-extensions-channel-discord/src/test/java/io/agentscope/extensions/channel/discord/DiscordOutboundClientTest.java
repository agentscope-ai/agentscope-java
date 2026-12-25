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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DiscordOutboundClientTest {
    @Test
    void splitsExactLimitAndPreservesEveryCharacter() {
        assertEquals(List.of(), DiscordOutboundClient.split(""));
        assertEquals(List.of("a".repeat(2000)), DiscordOutboundClient.split("a".repeat(2000)));
        String text = "a".repeat(1999) + "😀" + "z".repeat(3000);
        List<String> chunks = DiscordOutboundClient.split(text);
        assertEquals(text, String.join("", chunks));
        assertTrue(chunks.stream().allMatch(chunk -> chunk.length() <= 2000));
        assertFalse(
                chunks.stream()
                        .anyMatch(
                                chunk ->
                                        Character.isHighSurrogate(chunk.charAt(chunk.length() - 1))
                                                || Character.isLowSurrogate(chunk.charAt(0))));
    }

    @Test
    void defaultsMentionFilteringAndParsesBothPropertySpellings() {
        Map<String, Object> minimal = Map.of("botToken", "fixture-token", "applicationId", "901");
        DiscordChannelProperties defaults = DiscordChannelProperties.from("discord", minimal);
        assertTrue(defaults.onlyAtReply());
        assertEquals(DiscordChannelProperties.DEFAULT_API_BASE, defaults.apiBase());
        assertFalse(defaults.toString().contains("fixture-token"));
        assertFalse(
                DiscordChannelProperties.from(
                                "discord",
                                Map.of(
                                        "botToken",
                                        "fixture-token",
                                        "applicationId",
                                        "901",
                                        "onlyAtReply",
                                        false))
                        .onlyAtReply());
        assertFalse(
                DiscordChannelProperties.from(
                                "discord",
                                Map.of(
                                        "botToken",
                                        "fixture-token",
                                        "applicationId",
                                        "901",
                                        "only_at_reply",
                                        "false"))
                        .onlyAtReply());
        DiscordChannelProperties upstream =
                DiscordChannelProperties.from(
                        "discord", Map.of("bot_token", "fixture-token", "application_id", "901"));
        assertEquals("fixture-token", upstream.botToken());
        assertEquals("901", upstream.applicationId());
        assertThrows(
                IllegalArgumentException.class,
                () -> DiscordChannelProperties.from("discord", Map.of("applicationId", "901")));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        DiscordChannelProperties.from(
                                "discord", Map.of("botToken", "fixture-token")));
    }
}
