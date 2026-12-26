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
package io.agentscope.core.formatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolHistoryTest {
    private ToolUseBlock call(String id) {
        return ToolUseBlock.builder().id(id).name("search").input(Map.of()).build();
    }

    private final Msg request =
            Msg.builder().role(MsgRole.ASSISTANT).content(call("a"), call("b")).build();
    private final Msg next = new UserMessage("continue");

    @Test
    void keepsParallelResultsInArrivalOrder() {
        List<Msg> history =
                List.of(
                        request,
                        new ToolResultMessage("b", "search", "B"),
                        new ToolResultMessage("a", "search", "A"),
                        next);
        assertSame(history, ToolHistory.normalize(history));
    }

    @Test
    void closesOnlyMissingCallsAndIgnoresLateOrDuplicateResults() {
        var batch =
                ToolResultMessage.builder()
                        .result("b", "search", "B")
                        .result("b", "search", "duplicate")
                        .result("unknown", "search", "other")
                        .build();
        var history = List.of(request, batch, next, new ToolResultMessage("a", "search", "late"));
        var result = ToolHistory.normalize(history);
        assertEquals(4, result.size());
        assertSame(request, result.get(0));
        assertEquals(List.of(batch.getContent().get(0)), result.get(1).getContent());
        var recovery = result.get(2).getFirstContentBlock(ToolResultBlock.class);
        assertEquals("a", recovery.getId());
        assertEquals(ToolResultState.INTERRUPTED, recovery.getState());
        assertSame(next, result.get(3));
        assertEquals(3, batch.getContent().size());
        assertSame(result, ToolHistory.normalize(result));
    }

    @Test
    void preservesPartialAndStandaloneInputs() {
        List<Msg> partial = List.of(next, request);
        assertSame(partial, ToolHistory.normalize(partial));
        List<Msg> fragments =
                List.of(
                        new ToolResultMessage("a", "search", "A"),
                        new ToolResultMessage("b", "search", "B"));
        assertSame(fragments, ToolHistory.normalize(fragments));
    }

    @Test
    void adjacentAssistantCallsShareTheFollowingResultBatch() {
        var history =
                List.of(
                        request.withContent(List.of(call("a"))),
                        request.withContent(List.of(call("b"))),
                        new ToolResultMessage("b", "search", "B"),
                        new ToolResultMessage("a", "search", "A"),
                        next);
        assertSame(history, ToolHistory.normalize(history));
    }

    @Test
    void providerManagedCallsDoNotNeedClientResults() {
        var server =
                ToolUseBlock.builder()
                        .id("remote")
                        .name("lookup")
                        .input(Map.of())
                        .metadata(Map.of(ToolUseBlock.METADATA_SERVER_TOOL, true))
                        .build();
        var history = List.of(request.withContent(List.of(server)), next);
        assertSame(history, ToolHistory.normalize(history));
    }
}
