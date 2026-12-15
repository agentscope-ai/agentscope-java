/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.agui.converter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import io.agentscope.core.agui.model.AguiMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.util.JsonUtils;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated("Changes the JVM default locale")
class AguiMessageRoleLocaleTest {

    private Locale originalLocale;
    private Locale originalDisplay;
    private Locale originalFormat;

    @BeforeEach
    void setTurkishLocale() {
        originalLocale = Locale.getDefault();
        originalDisplay = Locale.getDefault(Locale.Category.DISPLAY);
        originalFormat = Locale.getDefault(Locale.Category.FORMAT);
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
    }

    @AfterEach
    void restoreLocale() {
        Locale.setDefault(originalLocale);
        Locale.setDefault(Locale.Category.DISPLAY, originalDisplay);
        Locale.setDefault(Locale.Category.FORMAT, originalFormat);
    }

    @Test
    void uppercaseAssistantRemainsAssistant() {
        Msg msg = readMessage("{\"id\":\"m1\",\"role\":\"ASSISTANT\",\"content\":\"Hello\"}");

        assertEquals(MsgRole.ASSISTANT, msg.getRole());
        assertEquals("Hello", msg.getTextContent());
    }

    @Test
    void uppercaseReasoningProducesAssistantThinkingBlock() {
        Msg msg = readMessage("{\"id\":\"m2\",\"role\":\"REASONING\",\"content\":\"Inspect\"}");

        assertEquals(MsgRole.ASSISTANT, msg.getRole());
        ThinkingBlock block = assertInstanceOf(ThinkingBlock.class, msg.getContent().get(0));
        assertEquals("Inspect", block.getThinking());
    }

    private Msg readMessage(String json) {
        AguiMessage message = JsonUtils.getJsonCodec().fromJson(json, AguiMessage.class);
        return new AguiMessageConverter().toMsg(message);
    }
}
