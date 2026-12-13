/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package io.agentscope.core.chat.completions;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentscope.core.chat.completions.builder.ChatCompletionsResponseBuilder;
import io.agentscope.core.chat.completions.converter.ChatMessageConverter;
import io.agentscope.core.chat.completions.model.ChatMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Isolated("Changes the JVM default locale")
class ChatRoleLocaleTest {

    @ParameterizedTest
    @CsvSource({
        "tr-TR, USER, user, UsEr",
        "tr-TR, ASSISTANT, assistant, AsSiStAnT",
        "tr-TR, SYSTEM, system, SyStEm",
        "tr-TR, TOOL, tool, ToOl",
        "az-AZ, USER, user, UsEr",
        "az-AZ, ASSISTANT, assistant, AsSiStAnT",
        "az-AZ, SYSTEM, system, SyStEm",
        "az-AZ, TOOL, tool, ToOl"
    })
    void rolesUseProtocolSpellingRegardlessOfJvmLocale(
            String languageTag, MsgRole role, String wireRole, String mixedCase) {
        Locale original = Locale.getDefault();
        Locale originalDisplay = Locale.getDefault(Locale.Category.DISPLAY);
        Locale originalFormat = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.forLanguageTag(languageTag));
            var converter = new ChatMessageConverter();
            var builder = new ChatCompletionsResponseBuilder();
            var reply = Msg.builder().role(role).textContent("Hello").build();

            assertAll(
                    "Chat Completions role " + wireRole,
                    () ->
                            assertRequestRoles(
                                    converter, role, List.of(wireRole, role.name(), mixedCase)),
                    () -> assertEquals(wireRole, builder.convertMsgToChatMessage(reply).getRole()));
        } finally {
            Locale.setDefault(original);
            Locale.setDefault(Locale.Category.DISPLAY, originalDisplay);
            Locale.setDefault(Locale.Category.FORMAT, originalFormat);
        }
    }

    private static void assertRequestRoles(
            ChatMessageConverter converter, MsgRole expected, List<String> spellings) {
        for (String spelling : spellings) {
            var request = new ChatMessage(spelling, "Hello");
            if (expected == MsgRole.TOOL) {
                request.setToolCallId("call-1");
            }
            assertEquals(
                    expected,
                    converter.convertMessages(List.of(request)).get(0).getRole(),
                    spelling);
        }
    }
}
