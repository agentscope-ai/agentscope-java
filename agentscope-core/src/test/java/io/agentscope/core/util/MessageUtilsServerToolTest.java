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
package io.agentscope.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class MessageUtilsServerToolTest {

    @Test
    void shouldReturnOnlyInlineServerToolResultIds() {
        ToolResultBlock serverResult =
                ToolResultBlock.builder()
                        .id("srvtoolu_01")
                        .name("web_search")
                        .output(TextBlock.builder().text("Result").build())
                        .metadata(Map.of(ToolResultBlock.METADATA_SERVER_TOOL, true))
                        .state(ToolResultState.SUCCESS)
                        .build();
        ToolResultBlock localResult =
                ToolResultBlock.builder()
                        .id("call_local")
                        .name("weather")
                        .output(TextBlock.builder().text("Sunny").build())
                        .build();
        Msg message =
                AssistantMessage.builder()
                        .name("assistant")
                        .content(List.of(serverResult, localResult))
                        .build();

        Set<String> resultIds = MessageUtils.inlineServerToolResultIds(message);

        assertEquals(Set.of("srvtoolu_01"), resultIds);
    }

    @Test
    void shouldExcludeRunningServerToolResultIds() {
        ToolResultBlock runningResult =
                ToolResultBlock.builder()
                        .id("srvtoolu_02")
                        .name("image_generation")
                        .output(TextBlock.builder().text("partial").build())
                        .metadata(Map.of(ToolResultBlock.METADATA_SERVER_TOOL, true))
                        .state(ToolResultState.RUNNING)
                        .build();
        Msg message =
                AssistantMessage.builder()
                        .name("assistant")
                        .content(List.of(runningResult))
                        .build();

        Set<String> resultIds = MessageUtils.inlineServerToolResultIds(message);

        assertEquals(Set.of(), resultIds);
    }

    @Test
    void shouldReturnEmptySetForNullMessage() {
        assertEquals(Set.of(), MessageUtils.inlineServerToolResultIds(null));
    }

    private static ToolResultBlock result(String id) {
        return ToolResultBlock.builder()
                .id(id)
                .name("confirm")
                .output(TextBlock.builder().text("ok").build())
                .build();
    }

    private static Msg msgWith(ToolResultBlock... results) {
        return AssistantMessage.builder().name("tool").content(List.of(results)).build();
    }

    @Test
    void newlyProvidedToolResultsShouldSkipResultsAlreadyInContext() {
        // A resent transcript carries the first turn's result (call_a, already consumed)
        // alongside the reply to the pending call (call_b).
        List<Msg> context = List.of(msgWith(result("call_a")));
        List<Msg> transcript = List.of(msgWith(result("call_a")), msgWith(result("call_b")));

        List<ToolResultBlock> provided = MessageUtils.newlyProvidedToolResults(transcript, context);

        assertEquals(
                Set.of("call_b"),
                provided.stream().map(ToolResultBlock::getId).collect(Collectors.toSet()));
        assertEquals(Set.of("call_a"), MessageUtils.resolvedToolUseIds(context));
    }

    @Test
    void newlyProvidedToolResultsShouldKeepUnknownAndDuplicateIdsForValidation() {
        List<Msg> context = List.of(msgWith(result("call_a")));
        List<Msg> transcript =
                List.of(msgWith(result("call_a")), msgWith(result("forged"), result("forged")));

        List<ToolResultBlock> provided =
                MessageUtils.newlyProvidedToolResults(transcript, context);

        // Forged/duplicate IDs stay visible so pending validation can still reject them.
        assertEquals(2, provided.size());
        assertEquals(
                Set.of("forged"),
                MessageUtils.resolvedToolUseIds(transcript).stream()
                        .filter(id -> !id.equals("call_a"))
                        .collect(Collectors.toSet()));
    }

    @Test
    void newlyProvidedToolResultsShouldHandleNullAndEmptyInput() {
        assertEquals(List.of(), MessageUtils.newlyProvidedToolResults(null, null));
        assertEquals(List.of(), MessageUtils.newlyProvidedToolResults(List.of(), null));
        assertEquals(Set.of(), MessageUtils.resolvedToolUseIds(null));
    }
}
