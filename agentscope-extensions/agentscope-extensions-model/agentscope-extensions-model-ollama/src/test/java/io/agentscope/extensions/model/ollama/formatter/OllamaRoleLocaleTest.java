/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.model.ollama.formatter;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolUseBlock;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

@Tag("unit")
@Isolated("Changes the JVM default locale")
class OllamaRoleLocaleTest {

    @Test
    void rendersAssistantRoleUnderTurkishLocale() {
        Locale original = Locale.getDefault();
        Locale originalDisplay = Locale.getDefault(Locale.Category.DISPLAY);
        Locale originalFormat = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            Msg assistant = Msg.builder().role(MsgRole.ASSISTANT).textContent("Hello").build();
            Msg toolCall =
                    Msg.builder()
                            .role(MsgRole.ASSISTANT)
                            .content(
                                    ToolUseBlock.builder()
                                            .id("call-1")
                                            .name("lookup")
                                            .input(Map.of())
                                            .build())
                            .build();

            OllamaChatFormatter chat = new OllamaChatFormatter();
            OllamaMultiAgentFormatter multiAgent = new OllamaMultiAgentFormatter();
            assertAll(
                    () ->
                            assertEquals(
                                    "assistant",
                                    chat.format(List.of(assistant)).get(0).getRole(),
                                    "chat"),
                    () ->
                            assertEquals(
                                    "assistant",
                                    multiAgent.format(List.of(assistant)).get(0).getRole(),
                                    "single-message shortcut"),
                    () ->
                            assertEquals(
                                    "assistant",
                                    multiAgent.format(List.of(toolCall)).get(0).getRole(),
                                    "tool sequence"));
        } finally {
            Locale.setDefault(original);
            Locale.setDefault(Locale.Category.DISPLAY, originalDisplay);
            Locale.setDefault(Locale.Category.FORMAT, originalFormat);
        }
    }
}
