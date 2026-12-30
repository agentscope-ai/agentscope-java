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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.diagnostics.PromptCacheDiagnostic;
import io.agentscope.core.diagnostics.PromptCacheDiagnostics;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class PromptCacheDiagnosticsHarnessTest {

    private static final String PAD = " earlier conversation detail".repeat(40);

    @TempDir Path workspace;

    @Test
    void inheritedParentAndChildTrackersUseTheirEffectiveThreadIdentities() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("AGENTS.md"), "# workspace\n");
        BlockingQueue<PromptCacheDiagnostic> diagnostics = new LinkedBlockingQueue<>();
        PromptCacheDiagnostics middleware =
                PromptCacheDiagnostics.builder().listener(diagnostics::add).build();
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .name("diagnostics-parent")
                        .model(new ReportingModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .stateStore(new InMemoryAgentStateStore())
                        .middleware(middleware);

        List<SubagentEntry> entries = builder.buildSubagentEntries(workspace);
        HarnessAgent parent = builder.build();
        RuntimeContext parentContext =
                RuntimeContext.builder()
                        .userId("user-1")
                        .sessionId("shared-session")
                        .threadId("parent-thread")
                        .build();
        RuntimeContext childContext =
                RuntimeContext.builder(parentContext).threadId("child-thread").build();
        HarnessAgent child =
                (HarnessAgent)
                        entries.stream()
                                .filter(entry -> "general-purpose".equals(entry.name()))
                                .findFirst()
                                .orElseThrow()
                                .factory()
                                .create(parentContext);

        assertEquals(parentContext.getUserId(), childContext.getUserId());
        assertEquals(parentContext.getSessionId(), childContext.getSessionId());
        assertFalse(parentContext.getThreadId().equals(childContext.getThreadId()));

        parent.call(user("parent turn"), parentContext).block();
        PromptCacheDiagnostic parentFirst = diagnostics.poll(5, TimeUnit.SECONDS);
        assertNotNull(parentFirst);
        assertEquals(
                List.of(PromptCacheDiagnostic.PossibleCause.NO_BASELINE),
                parentFirst.possibleCauses());

        child.call(user("child turn"), childContext).block();
        PromptCacheDiagnostic childFirst = diagnostics.poll(5, TimeUnit.SECONDS);
        assertNotNull(childFirst);
        assertEquals(
                List.of(PromptCacheDiagnostic.PossibleCause.NO_BASELINE),
                childFirst.possibleCauses());
        assertFalse(parentFirst.sessionCorrelationId().equals(childFirst.sessionCorrelationId()));

        parent.call(user("parent follow-up"), parentContext).block();
        PromptCacheDiagnostic parentSecond = diagnostics.poll(5, TimeUnit.SECONDS);
        assertNotNull(parentSecond);
        assertTrue(parentSecond.possibleCauses().isEmpty());
        assertEquals(parentFirst.sessionCorrelationId(), parentSecond.sessionCorrelationId());
    }

    @Test
    void compactionIsObservedAfterHarnessRequestPreparation() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("AGENTS.md"), "# workspace\n");
        BlockingQueue<PromptCacheDiagnostic> diagnostics = new LinkedBlockingQueue<>();
        PromptCacheDiagnostics middleware =
                PromptCacheDiagnostics.builder().listener(diagnostics::add).build();
        CompactionConfig compaction =
                CompactionConfig.builder()
                        .model(new SummaryModel())
                        .triggerMessages(1000)
                        .triggerTokens(1_000_000)
                        .keepMessages(1)
                        .keepTokens(0)
                        .build();
        RuntimeContext context =
                RuntimeContext.builder()
                        .userId("user-1")
                        .sessionId("compaction-session")
                        .threadId("main")
                        .build();

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("diagnostics-compaction")
                        .model(new OverflowOnSecondCallReportingModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .stateStore(new InMemoryAgentStateStore())
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .compaction(compaction)
                        .disableSubagents()
                        .middleware(middleware)
                        .build()) {
            List<PromptCacheDiagnostic> reports = new ArrayList<>();
            List<Msg> initialHistory = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                initialHistory.add(user("prior request " + i + PAD));
                initialHistory.add(
                        Msg.builder()
                                .role(MsgRole.ASSISTANT)
                                .textContent("prior answer " + i + PAD)
                                .build());
            }
            initialHistory.add(user("turn 1" + PAD));
            agent.call(initialHistory, context).block(Duration.ofSeconds(10));
            reports.add(requireDiagnostic(diagnostics));

            agent.call(List.of(user("turn 2" + PAD)), context).block(Duration.ofSeconds(10));
            reports.add(requireDiagnostic(diagnostics));

            PromptCacheDiagnostic compacted = reports.get(1);
            assertTrue(
                    compacted.observedChanges().stream()
                            .anyMatch(change -> change.contains("History shortened")),
                    compacted.format());
        }
    }

    private static PromptCacheDiagnostic requireDiagnostic(
            BlockingQueue<PromptCacheDiagnostic> diagnostics) throws InterruptedException {
        PromptCacheDiagnostic diagnostic = diagnostics.poll(5, TimeUnit.SECONDS);
        assertNotNull(diagnostic);
        return diagnostic;
    }

    private static Msg user(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static final class ReportingModel implements Model {

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("ok").build()))
                            .usage(new ChatUsage(2048, 0, 1500, 0, 0, 0, 0.1))
                            .build());
        }

        @Override
        public String getModelName() {
            return "harness-diagnostics-model";
        }
    }

    private static final class OverflowOnSecondCallReportingModel implements Model {

        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (calls.getAndIncrement() == 1) {
                return Flux.error(new IllegalStateException("context_length_exceeded"));
            }
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("ok").build()))
                            .usage(new ChatUsage(2048, 0, 1500, 0, 0, 0, 0.1))
                            .build());
        }

        @Override
        public String getModelName() {
            return "overflow-diagnostics-model";
        }
    }

    private static final class SummaryModel implements Model {

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("summary").build()))
                            .build());
        }

        @Override
        public String getModelName() {
            return "harness-summary-model";
        }
    }
}
