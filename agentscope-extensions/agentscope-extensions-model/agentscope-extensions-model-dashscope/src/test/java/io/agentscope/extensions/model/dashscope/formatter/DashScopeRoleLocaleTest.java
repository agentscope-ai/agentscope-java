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
package io.agentscope.extensions.model.dashscope.formatter;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.extensions.model.dashscope.DashScopeHttpClient;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

@Tag("unit")
@Isolated("Changes the JVM default locale")
class DashScopeRoleLocaleTest {
    private Locale original;
    private Locale originalDisplay;
    private Locale originalFormat;

    @BeforeEach
    void setTurkishLocale() {
        original = Locale.getDefault();
        originalDisplay = Locale.getDefault(Locale.Category.DISPLAY);
        originalFormat = Locale.getDefault(Locale.Category.FORMAT);
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
    }

    @AfterEach
    void restoreLocale() {
        Locale.setDefault(original);
        Locale.setDefault(Locale.Category.DISPLAY, originalDisplay);
        Locale.setDefault(Locale.Category.FORMAT, originalFormat);
    }

    @Test
    void rendersAssistantRoleUnderTurkishLocale() {
        Msg assistant = Msg.builder().role(MsgRole.ASSISTANT).textContent("Hello").build();
        DashScopeMessageConverter converter = new DashScopeMessageConverter(blocks -> "");

        assertAll(
                () ->
                        assertEquals(
                                "assistant",
                                converter.convertToMessage(assistant, false).getRole(),
                                "simple content"),
                () ->
                        assertEquals(
                                "assistant",
                                converter.convertToMessage(assistant, true).getRole(),
                                "multimodal content"));
    }

    @Test
    void routesModelNamesAndCustomPatternsUnderTurkishLocale() {
        var client =
                DashScopeHttpClient.builder()
                        .apiKey("test")
                        .multimodalModelPatterns(List.of(" VISION ", "image"))
                        .build();

        assertEquals(
                DashScopeHttpClient.TEXT_GENERATION_ENDPOINT,
                client.selectEndpoint("Moonshot-Kimi-K2-Instruct"));
        assertEquals(
                DashScopeHttpClient.TEXT_GENERATION_ENDPOINT,
                client.selectEndpoint("QWEN3.6-MAX-PREVIEW"));
        assertTrue(client.requiresMultimodalApi("custom-vision"));
        assertTrue(client.requiresMultimodalApi("custom-IMAGE"));
    }
}
