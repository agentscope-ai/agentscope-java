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
package io.agentscope.harness.agent.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.AtomicThreadJournal;
import io.agentscope.core.journal.JournalProjection;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class SqliteRecoveryTest {
    @Test
    void reopenedAgentUsesCommittedCheckpointWithoutLoadingThePrefix(@TempDir Path root) {
        Model model =
                new Model() {
                    public String getModelName() {
                        return "stub";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(List.of(TextBlock.builder().text("reply").build()))
                                        .build());
                    }
                };
        var context = RuntimeContext.builder().userId("user").sessionId("session").build();
        var storage = new SqliteJournalStorage(root);
        try (var agent =
                ReActAgent.builder()
                        .name("agent")
                        .model(model)
                        .threadJournalStore((key, rc) -> new AtomicThreadJournal(storage, "thread"))
                        .build()) {
            for (int i = 0; i < 6; i++)
                agent.call(List.of(new UserMessage("input " + i)), context)
                        .block(Duration.ofSeconds(30));
        }
        assertFalse(storage.listPaths("thread/recovery-").isEmpty());
        var reopened = spy(new SqliteJournalStorage(root));
        try (var agent =
                ReActAgent.builder()
                        .name("agent")
                        .model(model)
                        .threadJournalStore(
                                (key, rc) -> new AtomicThreadJournal(reopened, "thread"))
                        .build()) {
            assertEquals(12, agent.getAgentState(context).getContext().size());
            agent.call(List.of(new UserMessage("resume")), context).block(Duration.ofSeconds(30));
            var state = agent.getAgentState(context);
            assertEquals(14, state.getContext().size());
            assertTrue(state.toJson().contains("resume"));
            assertEquals(
                    JournalProjection.read(new AtomicThreadJournal(storage, "thread"), event -> {})
                            .restore()
                            .toJson(),
                    state.toJson());
        }
        verify(reopened, never()).listPaths(anyString());
    }

    @Test
    void streamingCallsKeepSqliteRecoveryBoundedWithoutListing(@TempDir Path root) {
        var callIndex = new AtomicInteger();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "streaming-stub";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        int call = callIndex.incrementAndGet();
                        return Flux.range(0, 150)
                                .map(
                                        chunk ->
                                                ChatResponse.builder()
                                                        .id("reply-" + call)
                                                        .content(
                                                                List.of(
                                                                        TextBlock.builder()
                                                                                .text(
                                                                                        "chunk-"
                                                                                                + chunk
                                                                                                + " ")
                                                                                .build()))
                                                        .build());
                    }
                };
        var context = RuntimeContext.builder().userId("user").sessionId("session").build();
        var storage = new SqliteJournalStorage(root);
        try (var agent =
                ReActAgent.builder()
                        .name("agent")
                        .model(model)
                        .threadJournalStore((key, rc) -> new AtomicThreadJournal(storage, "thread"))
                        .build()) {
            for (int i = 0; i < 4; i++) {
                agent.call(List.of(new UserMessage("input " + i)), context)
                        .block(Duration.ofSeconds(30));
            }
        }
        assertFalse(storage.listPaths("thread/recovery-").isEmpty());
        var reopened = spy(new SqliteJournalStorage(root));
        try (var agent =
                ReActAgent.builder()
                        .name("agent")
                        .model(model)
                        .threadJournalStore(
                                (key, rc) -> new AtomicThreadJournal(reopened, "thread"))
                        .build()) {
            assertEquals(8, agent.getAgentState(context).getContext().size());
            for (int i = 4; i < 6; i++) {
                agent.call(List.of(new UserMessage("resume " + i)), context)
                        .block(Duration.ofSeconds(30));
                assertEquals(2 * (i + 1), agent.getAgentState(context).getContext().size());
            }
            var state = agent.getAgentState(context);
            assertEquals(12, state.getContext().size());
            assertTrue(state.toJson().contains("resume 5"));
            assertEquals(
                    JournalProjection.read(new AtomicThreadJournal(storage, "thread"), event -> {})
                            .restore()
                            .toJson(),
                    state.toJson());
        }
        verify(reopened, never()).listPaths(anyString());
    }
}
