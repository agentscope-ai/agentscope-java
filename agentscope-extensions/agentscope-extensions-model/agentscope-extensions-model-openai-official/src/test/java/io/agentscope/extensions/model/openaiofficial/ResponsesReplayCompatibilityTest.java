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
package io.agentscope.extensions.model.openaiofficial;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseReasoningItem;
import io.agentscope.core.memory.InMemoryMemory;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.state.JsonFileAgentStateStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Compatibility coverage for persisted legacy and current message formats. */
class ResponsesReplayCompatibilityTest {
    @TempDir Path directory;

    private static ResponseOutputItem reasoning(String id, String encrypted) {
        return ResponseOutputItem.ofReasoning(
                ResponseReasoningItem.builder()
                        .id(id)
                        .summary(List.of())
                        .encryptedContent(encrypted)
                        .build());
    }

    @Test
    @SuppressWarnings("removal")
    void legacyMemoryApiRestoresMixedMessagesForBothHistoryRoutes() {
        var legacy =
                AssistantMessage.builder()
                        .content(
                                ThinkingBlock.builder()
                                        .thinking("old summary")
                                        .metadata(
                                                Map.of(
                                                        OpenAIOfficialConstants
                                                                .MD_REASONING_ENCRYPTED_CONTENT,
                                                        "old opaque"))
                                        .build(),
                                TextBlock.builder().text("old answer").build())
                        .build();
        var parsed =
                ResponsesResponseParser.parse(
                        TestSdkFixtures.completedResponse(
                                List.of(
                                        reasoning("rs_a", "opaque a"),
                                        reasoning("rs_b", "opaque b"),
                                        TestSdkFixtures.messageItem("new answer"))),
                        "test",
                        Instant.now());
        var current =
                AssistantMessage.builder()
                        .content(parsed.getContent())
                        .metadata(parsed.getMetadata())
                        .build();
        var memory = new InMemoryMemory();
        memory.addMessage(legacy);
        memory.addMessage(current);
        memory.addMessage(new AssistantMessage("plain answer"));
        memory.saveTo(new JsonFileAgentStateStore(directory), null, "mixed");

        var restarted = new InMemoryMemory();
        restarted.loadFrom(new JsonFileAgentStateStore(directory), null, "mixed");
        List<Msg> restored = restarted.getMessages();
        assertEquals(3, restored.size());
        assertFalse(ResponsesReplay.hasSnapshot(restored.get(0)));
        assertTrue(ResponsesReplay.hasSnapshot(restored.get(1)));
        for (List<ResponseInputItem> history :
                List.of(
                        ResponsesRequestMapper.mapHistory(restored),
                        new ResponsesMultiAgentFormatter().formatHistory(restored))) {
            assertEquals(
                    List.of("old opaque", "opaque a", "opaque b"),
                    history.stream()
                            .filter(ResponseInputItem::isReasoning)
                            .map(item -> item.asReasoning().encryptedContent().orElseThrow())
                            .toList());
        }
    }
}
