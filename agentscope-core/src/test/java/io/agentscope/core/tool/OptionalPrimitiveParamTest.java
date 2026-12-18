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
package io.agentscope.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * An optional parameter declared as a Java primitive has no way to express "absent": reflection
 * cannot pass {@code null} for {@code int}. The framework contract ({@link ToolParam#required()})
 * states that an omitted optional parameter reaches the method as its default value, so an omitted
 * (or explicitly null) optional primitive must not fail the call.
 */
class OptionalPrimitiveParamTest {

    /** Tool whose optional primitive parameter is never supplied by the caller. */
    static class RepeatTool {

        Integer observedRepeat;

        @Tool(name = "repeat_text", description = "Repeat text a number of times")
        public String repeatText(
                @ToolParam(name = "text", description = "The text to repeat") String text,
                @ToolParam(
                                name = "repeat",
                                description = "How many times to repeat; defaults to 1",
                                required = false)
                        int repeat) {
            this.observedRepeat = repeat;
            return text.repeat(repeat);
        }
    }

    @Test
    void omittedOptionalPrimitiveReachesTheMethodAsItsDefaultValue() {
        RepeatTool tool = new RepeatTool();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tool);

        ToolResultBlock result = invoke(toolkit, Map.of("text", "ab"));

        assertNotNull(result);
        assertEquals(ToolResultState.RUNNING, result.getState(), describe(result));
        assertEquals(Integer.valueOf(0), tool.observedRepeat, describe(result));
    }

    @Test
    void explicitNullOptionalPrimitiveIsTreatedAsOmitted() {
        RepeatTool tool = new RepeatTool();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tool);

        Map<String, Object> input = new HashMap<>();
        input.put("text", "ab");
        input.put("repeat", null);

        ToolResultBlock result = invoke(toolkit, input);

        assertNotNull(result);
        assertEquals(ToolResultState.RUNNING, result.getState(), describe(result));
        assertEquals(Integer.valueOf(0), tool.observedRepeat, describe(result));
    }

    private static ToolResultBlock invoke(Toolkit toolkit, Map<String, Object> input) {
        ToolUseBlock use =
                ToolUseBlock.builder()
                        .id("call-1")
                        .name("repeat_text")
                        .input(new HashMap<>(input))
                        .build();
        return toolkit.callTool(
                        ToolCallParam.builder()
                                .toolUseBlock(use)
                                .input(new HashMap<>(input))
                                .build())
                .block(Duration.ofSeconds(10));
    }

    private static String describe(ToolResultBlock result) {
        if (result == null) {
            return "<no result>";
        }
        StringBuilder text = new StringBuilder("state=").append(result.getState());
        for (var block : result.getOutput()) {
            if (block instanceof TextBlock textBlock) {
                text.append(" output=").append(textBlock.getText());
            }
        }
        return text.toString();
    }
}
