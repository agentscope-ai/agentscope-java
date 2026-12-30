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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.genai.gaos.models.interactions.FunctionCallStep;
import com.google.genai.gaos.models.interactions.FunctionResultStep;
import com.google.genai.gaos.models.interactions.ImageContent;
import com.google.genai.gaos.models.interactions.Step;
import com.google.genai.gaos.models.interactions.TextContent;
import com.google.genai.gaos.models.interactions.ThoughtStep;
import com.google.genai.gaos.models.interactions.UserInputStep;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("unit")
class InteractionsMultiAgentFormatterTest {

    @Test
    void testMergesNamedDialogueWhilePreservingThoughtsToolsAndMidSystemNotes() {
        InteractionsMultiAgentFormatter formatter = new InteractionsMultiAgentFormatter();

        Msg sys = Msg.builder().role(MsgRole.SYSTEM).textContent("Moderator instructions").build();
        Msg alice =
                Msg.builder()
                        .name("Alice")
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        TextBlock.builder().text("Look at this chart").build(),
                                        ImageBlock.builder()
                                                .source(
                                                        Base64Source.builder()
                                                                .mediaType("image/png")
                                                                .data("Y2hhcnQ=")
                                                                .build())
                                                .build()))
                        .build();
        Msg bob =
                Msg.builder()
                        .name("Bob")
                        .role(MsgRole.ASSISTANT)
                        .textContent("Revenue grew 20%")
                        .build();
        Msg midSys =
                Msg.builder()
                        .role(MsgRole.SYSTEM)
                        .textContent("Verify numbers with calculator")
                        .build();
        Msg assistantWithTools =
                Msg.builder()
                        .name("Bob")
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ThinkingBlock.builder()
                                                .metadata(
                                                        Map.of(
                                                                GeminiInteractionsConstants
                                                                        .METADATA_THOUGHTS,
                                                                List.of(
                                                                        Map.of(
                                                                                GeminiInteractionsConstants
                                                                                        .THOUGHT_SIGNATURE_KEY,
                                                                                "sig_ma"))))
                                                .build(),
                                        ToolUseBlock.builder()
                                                .id("calc_1")
                                                .name("calc")
                                                .input(Map.of("expr", "20*1.2"))
                                                .build()))
                        .build();
        Msg toolResult =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                List.of(
                                        ToolResultBlock.of(
                                                "calc_1",
                                                "calc",
                                                TextBlock.builder().text("24").build())))
                        .build();

        InteractionsMultiAgentFormatter.FormattedSteps result =
                formatter.format(List.of(sys, alice, bob, midSys, assistantWithTools, toolResult));

        assertEquals("Moderator instructions", result.systemInstruction());
        List<Step> steps = result.steps();
        assertEquals(4, steps.size());

        UserInputStep mergedDialogue = assertInstanceOf(UserInputStep.class, steps.get(0));
        assertEquals(2, mergedDialogue.content().orElseThrow().size());
        String mergedText =
                assertInstanceOf(TextContent.class, mergedDialogue.content().orElseThrow().get(0))
                        .text()
                        .orElseThrow();
        assertTrue(mergedText.contains("<history>"));
        assertTrue(mergedText.contains("Alice: Look at this chart"));
        assertTrue(mergedText.contains("Bob: Revenue grew 20%"));
        assertTrue(mergedText.contains("SYSTEM: Verify numbers with calculator"));
        assertInstanceOf(ImageContent.class, mergedDialogue.content().orElseThrow().get(1));

        ThoughtStep thought = assertInstanceOf(ThoughtStep.class, steps.get(1));
        assertEquals("sig_ma", thought.signature().orElseThrow());

        FunctionCallStep call = assertInstanceOf(FunctionCallStep.class, steps.get(2));
        assertEquals("calc_1", call.id().orElseThrow());

        FunctionResultStep res = assertInstanceOf(FunctionResultStep.class, steps.get(3));
        assertEquals("calc_1", res.callId().orElseThrow());
    }
}
