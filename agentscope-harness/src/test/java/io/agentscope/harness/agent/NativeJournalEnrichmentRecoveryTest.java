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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.journal.ThreadCheckpoints;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.rag.GenericRAGHook;
import io.agentscope.core.rag.Knowledge;
import io.agentscope.core.rag.model.Document;
import io.agentscope.core.rag.model.DocumentMetadata;
import io.agentscope.core.rag.model.RetrieveConfig;
import io.agentscope.core.shutdown.GracefulShutdownConfig;
import io.agentscope.core.shutdown.GracefulShutdownManager;
import io.agentscope.core.shutdown.PartialReasoningPolicy;
import io.agentscope.core.state.AgentState;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.journal.WorkspaceThreadJournalStore;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@SuppressWarnings("removal")
class NativeJournalEnrichmentRecoveryTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void replaysOnlyNewEnrichment(boolean stream, boolean freshCaller, @TempDir Path directory)
            throws Exception {
        var manager = GracefulShutdownManager.getInstance();
        manager.resetForTesting();
        manager.setConfig(
                new GracefulShutdownConfig(Duration.ofMillis(100), PartialReasoningPolicy.SAVE));
        var reached = new CompletableFuture<Void>();
        var captured = new CompletableFuture<AgentState>();
        var capture =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PreCallEvent pre) {
                            captured.complete(pre.getRuntimeContext().getAgentState());
                        }
                        return Mono.just(event);
                    }
                };
        var sourceModel =
                new MockModel("unused") {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.defer(
                                () -> {
                                    reached.complete(null);
                                    return Flux.never();
                                });
                    }
                };
        var initial = caller("request", "REQUEST");
        var document =
                new Document(
                        new DocumentMetadata(
                                new ImageBlock(
                                        new URLSource("https://example.invalid/fixture.png")),
                                "doc",
                                "chunk"));
        Knowledge knowledge =
                new Knowledge() {
                    @Override
                    public Mono<Void> addDocuments(List<Document> documents) {
                        return Mono.empty();
                    }

                    @Override
                    public Mono<List<Document>> retrieve(String query, RetrieveConfig config) {
                        return Mono.just(List.of(document));
                    }
                };
        var writerStore = new WorkspaceThreadJournalStore(new LocalFilesystem(directory));
        try (var original =
                ReActAgent.builder()
                        .name("journal-probe")
                        .model(sourceModel)
                        .threadJournalStore(writerStore)
                        .hook(new GenericRAGHook(knowledge))
                        .hook(capture)
                        .build()) {
            var runtime = context();
            ThreadKey key = original.threadKey(runtime);
            var task = original.call(List.of(initial), runtime).subscribe(x -> {}, x -> {});
            try {
                reached.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertTrue(manager.performGracefulShutdown());
                var live = captured.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                await(live::isShutdownInterrupted);
                task.dispose();
                await(() -> manager.getActiveRequestCount() == 0);
                var journal =
                        new WorkspaceThreadJournalStore(new LocalFilesystem(directory))
                                .open(key, context());
                await(() -> journal.head().owner() == null);
                var checkpoint = ThreadCheckpoints.exportState(journal);
                assertEquals(0, manager.getActiveRequestCount());
                assertTrue(checkpoint.isShutdownInterrupted());
                assertEquals(1, images(checkpoint.getContext()));
            } finally {
                task.dispose();
            }
        } finally {
            manager.resetForTesting();
        }
        var reopened = new WorkspaceThreadJournalStore(new LocalFilesystem(directory));
        var model = new MockModel("OK");
        ThreadKey key;
        try (var replacement =
                ReActAgent.builder()
                        .name("journal-probe")
                        .model(model)
                        .threadJournalStore(reopened)
                        .hook(new GenericRAGHook(knowledge))
                        .build()) {
            var runtime = context();
            key = replacement.threadKey(runtime);
            var retry = List.of(freshCaller ? caller("other-request", "NEW REQUEST") : initial);
            assertNotNull(
                    stream
                            ? replacement.streamEvents(retry, runtime).collectList().block(TIMEOUT)
                            : replacement.call(retry, runtime).block(TIMEOUT));
        }
        var finalJournal =
                new WorkspaceThreadJournalStore(new LocalFilesystem(directory))
                        .open(key, context());
        await(() -> finalJournal.head().owner() == null);
        var readBack = ThreadCheckpoints.exportState(finalJournal);
        assertEquals(freshCaller ? 2 : 1, images(model.getLastMessages()));
        assertEquals(freshCaller ? 2 : 1, images(readBack.getContext()));
    }

    private static void await(java.util.function.BooleanSupplier ready)
            throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(ready.getAsBoolean(), "expected shutdown checkpoint condition did not occur");
    }

    private static RuntimeContext context() {
        return RuntimeContext.builder().userId("owner").sessionId("native-image-session").build();
    }

    private static Msg caller(String id, String text) {
        return Msg.builder()
                .id(id)
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static long images(List<Msg> history) {
        return history.stream().filter(m -> m.hasContentBlocks(ImageBlock.class)).count();
    }
}
