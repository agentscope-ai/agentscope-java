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
package io.agentscope.harness.agent.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.AtomicTextFile;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.agentscope.harness.agent.middleware.MemoryFlushMiddleware;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

class JournalMemoryFlushTest {
    @TempDir Path directory;
    final RuntimeContext rc = RuntimeContext.builder().userId("user").sessionId("session").build();
    final ThreadKey key = new ThreadKey("user", "agent", "session", "main");
    final InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
    final RecordingModel model = new RecordingModel();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void harnessConfigurationAppliesAdmissionToNativeAndLegacyExtraction(boolean nativeJournal) {
        var judgments = new java.util.concurrent.atomic.AtomicInteger();
        Model routing =
                new Model() {
                    public String getModelName() {
                        return "harness-admission";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text(
                                                                        tools == null
                                                                                        || tools
                                                                                                .isEmpty()
                                                                                ? "- durable fact"
                                                                                : "done")
                                                                .build()))
                                        .build());
                    }
                };
        try (var agent =
                HarnessAgent.builder()
                        .name("agent")
                        .model(routing)
                        .workspace(directory)
                        .threadJournalStore(store)
                        .journalEnabled(nativeJournal)
                        .memory(
                                MemoryConfig.builder()
                                        .admission(
                                                input -> {
                                                    judgments.incrementAndGet();
                                                    return Mono.just(
                                                            new MemoryAdmission.Decision(
                                                                    false, "test", Map.of()));
                                                })
                                        .build())
                        .build()) {
            agent.call(List.of(message("Remember this project rule")), rc).block();
        }
        assertEquals(1, judgments.get());
        assertFalse(Files.exists(directory.resolve("memory/" + java.time.LocalDate.now() + ".md")));
        try (var workspace = new WorkspaceManager(directory)) {
            assertEquals(
                    "",
                    workspace.readMemoryFileUtf8(
                            rc, "memory/" + java.time.LocalDate.now() + ".md"));
        }
    }

    @Test
    void recreatedHarnessResumesJournalAndIncludesFinalReply() {
        Model routing =
                new Model() {
                    public String getModelName() {
                        return "harness-memory";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        if (messages.stream()
                                .anyMatch(
                                        m ->
                                                m.getTextContent() != null
                                                        && m.getTextContent()
                                                                .contains(
                                                                        "Extract NEW memories from"
                                                                                + " these original"
                                                                                + " messages:")))
                            return model.stream(messages, tools, options);
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("final reply")
                                                                .build()))
                                        .build());
                    }
                };
        for (String text : List.of("first request", "second request")) {
            try (HarnessAgent agent =
                    HarnessAgent.builder()
                            .name("agent")
                            .agentId("agent")
                            .model(routing)
                            .workspace(directory)
                            .threadJournalStore(store)
                            // Long-term memory is opt-in; this test records the inline flush.
                            .enableLongTermMemory()
                            .build()) {
                agent.call(List.of(message(text)), rc).block();
            }
        }
        assertEquals(2, model.inputs.size());
        assertTrue(model.inputs.get(0).contains("first request"));
        assertTrue(model.inputs.get(0).contains("final reply"));
        assertTrue(model.inputs.get(1).contains("second request"));
        assertFalse(model.inputs.get(1).contains("first request"));
    }

    @Test
    void recreatedManagerOnlyExtractsNewMessagesAndThreadsHaveIndependentProgress() {
        ThreadJournal journal = store.open(key, rc);
        append(journal, "first original");
        flush(journal, key);
        append(journal, "second original");
        flush(journal, key);
        flush(journal, key);
        ThreadKey other = new ThreadKey("user", "agent", "session", "branch");
        ThreadJournal branch = store.open(other, rc);
        append(branch, "branch original");
        flush(branch, other);
        assertEquals(3, model.inputs.size());
        assertTrue(model.inputs.get(1).contains("second original"));
        assertFalse(model.inputs.get(1).contains("first original"));
        assertTrue(model.inputs.get(2).contains("branch original"));
    }

    @Test
    void modelFailureLeavesPositionForNextTrigger() {
        ThreadJournal journal = store.open(key, rc);
        append(journal, "retry original");
        model.fail.set(true);
        assertThrows(IllegalStateException.class, () -> flush(journal, key));
        model.fail.set(false);
        flush(journal, key);
        flush(journal, key);
        assertEquals(2, model.inputs.size());
        assertEquals(model.inputs.get(0), model.inputs.get(1));
    }

    @Test
    void proseWithoutBulletsIsJudgedAndConsumedForBothDecisions() {
        model.output = "The project uses Java 17.\nThe user prefers Chinese.";
        for (boolean accepted : List.of(true, false)) {
            ThreadKey thread = new ThreadKey("user", "agent", "session", "prose-" + accepted);
            ThreadJournal journal = store.open(thread, rc);
            append(journal, "project and preference source");
            List<MemoryAdmission.Input> inputs = new ArrayList<>();
            try (WorkspaceManager workspace =
                    new WorkspaceManager(directory.resolve("prose-" + accepted))) {
                var manager =
                        new MemoryFlushManager(
                                workspace,
                                model,
                                null,
                                input -> {
                                    inputs.add(input);
                                    return Mono.just(
                                            new MemoryAdmission.Decision(
                                                    accepted, "test", Map.of()));
                                });
                manager.flushJournal(rc, thread, journal).block();
                manager.flushJournal(rc, thread, journal).block();
                assertEquals(1, inputs.size());
                assertEquals("- " + model.output, inputs.get(0).candidate());
                String daily =
                        workspace.readMemoryFileUtf8(
                                rc, "memory/" + java.time.LocalDate.now() + ".md");
                assertEquals(accepted, daily.contains(model.output));
            }
        }
        assertEquals(2, model.inputs.size());
    }

    @Test
    void unsupportedBackendReportsItsCapabilityBeforeCallingTheModel() {
        ThreadJournal journal = store.open(key, rc);
        append(journal, "retained original");
        var filesystem =
                new LocalFilesystem(directory) {
                    @Override
                    public AtomicTextFile atomicTextFile(
                            RuntimeContext context, String path, boolean inherit) {
                        throw new UnsupportedOperationException("conditional writes unavailable");
                    }
                };
        try (WorkspaceManager workspace = new WorkspaceManager(directory, filesystem, null)) {
            var manager = new MemoryFlushManager(workspace, model);
            var failure =
                    assertThrows(
                            UnsupportedOperationException.class,
                            () -> manager.flushJournal(rc, key, journal).block());
            assertTrue(failure.getMessage().contains(filesystem.getClass().getName()));
            assertTrue(failure.getMessage().contains("atomicTextFile"));
            assertTrue(model.inputs.isEmpty());
        }
        flush(journal, key);
        assertTrue(model.inputs.get(0).contains("retained original"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hangingExtractionOrAdmissionTimesOutAndRetriesItsSource(boolean duringAdmission) {
        ThreadJournal journal = store.open(key, rc);
        append(journal, "retry after timeout");
        model.output = "- durable fact";
        if (!duringAdmission) model.hangOnCall = 1;
        AtomicBoolean stalled = new AtomicBoolean(true);
        MemoryAdmission admission =
                duringAdmission
                        ? input ->
                                stalled.get()
                                        ? Mono.never()
                                        : Mono.just(
                                                new MemoryAdmission.Decision(
                                                        true, "test", Map.of()))
                        : null;
        try (WorkspaceManager workspace = new WorkspaceManager(directory)) {
            var manager =
                    new MemoryFlushManager(
                            workspace, model, null, admission, Duration.ofSeconds(1));
            StepVerifier.create(manager.flushJournal(rc, key, journal))
                    .expectErrorSatisfies(
                            error -> {
                                assertTrue(error instanceof TimeoutException);
                                assertTrue(
                                        error.getMessage().contains("timed out without progress"));
                                assertTrue(error.getMessage().contains("startAfter=0"));
                                assertTrue(error.getMessage().contains("offset=0"));
                                assertTrue(error.getMessage().contains("through="));
                                assertTrue(
                                        error.getMessage()
                                                .contains(
                                                        "increase flushTimeout or reduce admission"
                                                                + " budget"));
                            })
                    .verify(Duration.ofSeconds(10));
            stalled.set(false);
            manager.flushJournal(rc, key, journal).block(Duration.ofSeconds(10));
            manager.flushJournal(rc, key, journal).block(Duration.ofSeconds(10));
        }
        assertEquals(2, model.inputs.size());
        assertEquals(model.inputs.get(0), model.inputs.get(1));
    }

    @Test
    void timeoutKeepsEarlierBatchProgress() {
        ThreadJournal journal = store.open(key, rc);
        append(journal, "abc😀中".repeat(3000));
        model.hangOnCall = 2;
        try (WorkspaceManager workspace = new WorkspaceManager(directory)) {
            var manager =
                    new MemoryFlushManager(workspace, model, null, null, Duration.ofSeconds(1));
            StepVerifier.create(manager.flushJournal(rc, key, journal))
                    .expectErrorSatisfies(
                            error -> {
                                assertTrue(error instanceof TimeoutException);
                                assertTrue(error.getMessage().contains("after partial progress"));
                                assertTrue(error.getMessage().contains("after=0"));
                                assertFalse(error.getMessage().contains(", offset=0,"));
                            })
                    .verify(Duration.ofSeconds(10));
            assertEquals(2, model.inputs.size());
            new MemoryFlushManager(workspace, model).flushJournal(rc, key, journal).block();
            assertEquals(model.inputs.get(1), model.inputs.get(2));
            assertFalse(model.inputs.get(0).equals(model.inputs.get(2)));
        }
    }

    @Test
    void inlineAdmissionReadsCompletedDecisionsOncePerBatch() {
        ThreadJournal journal = spy(store.open(key, rc));
        append(journal, "source facts");
        model.output =
                java.util.stream.IntStream.range(0, 20)
                        .mapToObj(i -> "- fact " + i)
                        .collect(java.util.stream.Collectors.joining("\n"));
        InvocationRecorder invocation = recorder(journal);
        rc.put(InvocationRecorder.CONTEXT_KEY, invocation);
        rc.put(MemoryFlushMiddleware.INLINE_CONTEXT_KEY, true);
        clearInvocations(journal);
        try (WorkspaceManager workspace = new WorkspaceManager(directory)) {
            new MemoryFlushManager(
                            workspace,
                            model,
                            null,
                            input ->
                                    Mono.just(new MemoryAdmission.Decision(true, "test", Map.of())))
                    .flushJournal(rc, key, journal)
                    .block();
            verify(journal, times(4)).scanMetadata(anyLong(), anyLong());
        } finally {
            invocation.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hostedReplayLookupsDoNotPageThroughTheSettledBacklog(boolean enabled) {
        ThreadJournal journal = spy(store.open(key, rc));
        try (var workspace = new WorkspaceManager(directory)) {
            InvocationRecorder seed = recorder(journal);
            try {
                List<Msg> messages = new ArrayList<>();
                for (int i = 0; i < 32_768; i++) messages.add(message("source-" + i));
                seed.captureMessages(messages);
                seed.flushNow();
            } finally {
                seed.close();
            }
            long recoveryPosition = journal.head().seq();
            append(journal, "current invocation");
            AtomicInteger oldEnvelopes = new AtomicInteger();
            model.contextWindow = 0;
            model.output = "- a fact requiring admission";
            withInlineRecorder(
                    journal,
                    recoveryPosition,
                    () -> {
                        doAnswer(
                                        call -> {
                                            @SuppressWarnings("unchecked")
                                            var events =
                                                    (Iterable<JournalEvent>) call.callRealMethod();
                                            return (Iterable<JournalEvent>)
                                                    () ->
                                                            StreamSupport.stream(
                                                                            events.spliterator(),
                                                                            false)
                                                                    .peek(
                                                                            event -> {
                                                                                if (event.seq()
                                                                                        <= recoveryPosition)
                                                                                    oldEnvelopes
                                                                                            .incrementAndGet();
                                                                            })
                                                                    .iterator();
                                        })
                                .when(journal)
                                .scanMetadata(anyLong(), anyLong());
                        new MemoryFlushManager(
                                        workspace,
                                        model,
                                        null,
                                        input ->
                                                Mono.just(
                                                        new MemoryAdmission.Decision(
                                                                true, "test", Map.of())))
                                .flushJournal(rc, key, journal, enabled)
                                .block(Duration.ofSeconds(10));
                    });

            // Only source selection and the batch read may scan the settled history.
            assertEquals(enabled ? 512 : 0, oldEnvelopes.get());
            assertEquals(enabled ? 1 : 0, model.inputs.size());
            if (enabled) {
                assertTrue(model.inputs.get(0).contains("source-255"));
                assertFalse(model.inputs.get(0).contains("source-256"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hostedReplayKeepsTheOriginalCutoffWhenTheGateChanges(boolean originallyEnabled) {
        ThreadJournal journal = spy(store.open(key, rc));
        append(journal, "settled source ".repeat(3000));
        long recoveryPosition = journal.head().seq();
        append(journal, "original invocation source");
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC));
        model.failOnCall = 2;
        try (var workspace = new WorkspaceManager(directory)) {
            var manager = new MemoryFlushManager(workspace, model);
            withInlineRecorder(
                    journal,
                    recoveryPosition,
                    () -> {
                        var flush = manager.flushJournal(rc, key, journal, originallyEnabled);
                        if (originallyEnabled) {
                            assertThrows(IllegalStateException.class, flush::block);
                        } else {
                            flush.block();
                        }
                    });
            assertEquals(originallyEnabled ? 2 : 0, model.inputs.size());
            append(journal, "not in the original cutoff");
            withInlineRecorder(
                    journal,
                    recoveryPosition,
                    () -> manager.flushJournal(rc, key, journal, !originallyEnabled).block());
            if (originallyEnabled) {
                assertTrue(model.inputs.size() > 2);
                assertEquals(model.inputs.get(1), model.inputs.get(2));
                assertTrue(model.inputs.stream().anyMatch(s -> s.contains("original invocation")));
                assertTrue(model.inputs.stream().noneMatch(s -> s.contains("not in the original")));
            } else {
                assertTrue(model.inputs.isEmpty());
            }
        }
    }

    @Test
    void metadataOnlyHistoryIsTraversedInBoundedPages() {
        ThreadJournal journal = store.open(key, rc);
        InvocationRecorder seed = recorder(journal);
        try {
            for (int i = 0; i < 4096; i++) seed.append("test/metadata", Map.of(), false);
            seed.captureMessages(List.of(message("source after metadata backlog")));
            seed.flushNow();
        } finally {
            seed.close();
        }
        flush(journal, key);
        assertTrue(model.inputs.isEmpty(), "a trigger must stop at the envelope budget");
        flush(journal, key);
        assertEquals(1, model.inputs.size());
        assertTrue(model.inputs.get(0).contains("source after metadata backlog"));
    }

    @Test
    void flushTimeoutIncludesSourceSelection() {
        ThreadJournal journal = spy(store.open(key, rc));
        append(journal, "source behind a slow journal read");
        append(journal, "another source");
        long head = journal.head().seq();
        CountDownLatch selecting = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(
                        call -> {
                            selecting.countDown();
                            resume.await(5, TimeUnit.SECONDS);
                            return call.callRealMethod();
                        })
                .when(journal)
                .scanMetadata(0, head);
        try (var workspace = new WorkspaceManager(directory)) {
            var manager =
                    new MemoryFlushManager(workspace, model, null, null, Duration.ofSeconds(1));
            StepVerifier.create(manager.flushJournal(rc, key, journal))
                    .then(
                            () -> {
                                try {
                                    assertTrue(selecting.await(3, TimeUnit.SECONDS));
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new AssertionError(e);
                                }
                            })
                    .expectErrorSatisfies(error -> assertTrue(error instanceof TimeoutException))
                    .verify(Duration.ofSeconds(3));
            assertTrue(model.inputs.isEmpty());
        } finally {
            resume.countDown();
        }
    }

    private void withInlineRecorder(ThreadJournal journal, long recoveryPosition, Runnable flush) {
        InvocationRecorder invocation = recorder(journal);
        // The in-memory fixture does not write the Durable recovery baseline.
        doReturn(recoveryPosition).when(journal).recoveryPosition();
        rc.put(InvocationRecorder.CONTEXT_KEY, invocation);
        rc.put(MemoryFlushMiddleware.INLINE_CONTEXT_KEY, true);
        try {
            flush.run();
        } finally {
            doReturn(0L).when(journal).recoveryPosition();
            invocation.close();
        }
    }

    @Test
    void admissionFiltersPreambleAndRetainsUserIdentityAcrossSessions() {
        ThreadJournal journal = store.open(key, rc);
        append(journal, "user source");
        model.output = "Here are the memories:\n- persistent\n- ephemeral\nThat is all.";
        List<MemoryAdmission.Input> inputs = new ArrayList<>();
        MemoryAdmission admission =
                input -> {
                    inputs.add(input);
                    return Mono.just(
                            new MemoryAdmission.Decision(
                                    input.candidate().equals("- persistent"), "test", Map.of()));
                };
        try (WorkspaceManager workspace = new WorkspaceManager(directory)) {
            for (String session : List.of("first-session", "second-session")) {
                RuntimeContext context =
                        RuntimeContext.builder().userId("user").sessionId(session).build();
                new MemoryFlushManager(workspace, model, null, admission)
                        .flushJournal(
                                context, new ThreadKey("user", "agent", session, "main"), journal)
                        .block();
            }
            String daily =
                    workspace.readMemoryFileUtf8(rc, "memory/" + java.time.LocalDate.now() + ".md");
            assertTrue(daily.contains("- persistent"));
            assertFalse(daily.contains("- ephemeral"));
        }
        assertEquals(4, inputs.size());
        assertTrue(
                inputs.stream()
                        .allMatch(
                                input ->
                                        input.owner().equals("user")
                                                && input.source().contains("user source")));
        assertTrue(inputs.get(1).existing().contains("- persistent"));
    }

    @Test
    void admissionFailureLeavesWholeBatchRetryableAndRejectionIsConsumed() {
        ThreadJournal journal = store.open(key, rc);
        append(journal, "original fact");
        model.output = "- one\n- two";
        AtomicBoolean unavailable = new AtomicBoolean(true);
        MemoryAdmission admission =
                input -> {
                    if (unavailable.get() && input.candidate().equals("- two"))
                        return Mono.error(new IllegalStateException("judge unavailable"));
                    return Mono.just(
                            new MemoryAdmission.Decision(!unavailable.get(), "test", Map.of()));
                };
        try (WorkspaceManager workspace = new WorkspaceManager(directory)) {
            var manager = new MemoryFlushManager(workspace, model, null, admission);
            assertThrows(
                    IllegalStateException.class,
                    () -> manager.flushJournal(rc, key, journal).block());
            assertEquals(
                    "",
                    workspace.readMemoryFileUtf8(
                            rc, "memory/" + java.time.LocalDate.now() + ".md"));
            unavailable.set(false);
            new MemoryFlushManager(workspace, model, null, admission)
                    .flushJournal(rc, key, journal)
                    .block();
            assertEquals(2, model.inputs.size());
            append(journal, "rejected fact");
            var rejecting =
                    new MemoryFlushManager(
                            workspace,
                            model,
                            null,
                            input ->
                                    Mono.just(
                                            new MemoryAdmission.Decision(false, "test", Map.of())));
            rejecting.flushJournal(rc, key, journal).block();
            rejecting.flushJournal(rc, key, journal).block();
            assertEquals(3, model.inputs.size());
        }
    }

    @Test
    void resumedExtractionValidatesTheConsumedEventWithoutReadingTheJournalStart() {
        ThreadJournal journal = store.open(key, rc);
        for (int i = 0; i < 10; i++) append(journal, "original " + i);
        flush(journal, key);
        long consumed = journal.head().seq();
        append(journal, "new original");
        ThreadJournal observed = spy(journal);
        flush(observed, key);
        verify(observed).readMetadataAfter(consumed - 1, 1);
        verify(observed, never()).readMetadataAfter(0, 1);
        assertTrue(model.inputs.get(1).contains("new original"));
        assertFalse(model.inputs.get(1).contains("original 0"));
    }

    @Test
    void failureAfterASplitMessageResumesWithoutReextractingTheSuccessfulPrefix() {
        ThreadJournal journal = store.open(key, rc);
        String original = "abc😀中".repeat(3000);
        append(journal, original);
        model.failOnCall = 2;
        assertThrows(IllegalStateException.class, () -> flush(journal, key));
        String failedInput = model.inputs.get(1);
        model.failOnCall = 0;
        flush(journal, key);
        assertEquals(failedInput, model.inputs.get(2));
        model.inputs.remove(1);
        String reconstructed =
                model.inputs.stream()
                        .map(
                                text ->
                                        text.substring(
                                                text.indexOf("original messages:\n")
                                                        + "original messages:\n".length()))
                        .reduce("", String::concat)
                        .replace("\n", "");
        assertEquals("[USER]: " + original, reconstructed);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "incomplete",
                "failed",
                "error",
                "ERROR",
                "cancelled",
                "content_filter",
                "refusalMetadata",
                "cancelledMetadata"
            })
    void rejectedTextDoesNotAdvanceJournalProgress(String reason) throws Exception {
        ThreadJournal journal = store.open(key, rc);
        append(journal, "Remember the original decision");
        model.finishReason = reason.endsWith("Metadata") ? "stop" : reason;
        model.metadata =
                switch (reason) {
                    case "refusalMetadata" -> Map.of("openai.refusal", true);
                    case "cancelledMetadata" -> Map.of("openai.response.status", "cancelled");
                    default -> Map.of();
                };
        model.output = "- rejected partial text";
        assertThrows(IllegalStateException.class, () -> flush(journal, key));
        try (var files = java.nio.file.Files.walk(directory)) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".md")));
        }
        model.finishReason = "stop";
        model.metadata = Map.of();
        model.output = "- accepted fact";
        flush(store.open(key, rc), key);
        assertEquals(2, model.inputs.size());
        assertEquals(model.inputs.get(0), model.inputs.get(1));
        try (var files = java.nio.file.Files.walk(directory)) {
            var ledger =
                    files.filter(path -> path.getFileName().toString().endsWith(".md"))
                            .findFirst()
                            .orElseThrow();
            String content = java.nio.file.Files.readString(ledger);
            assertTrue(content.contains("- accepted fact"));
            assertFalse(content.contains("- rejected partial text"));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "SAFETY",
                "OTHER",
                "BLOCKLIST",
                "PROHIBITED_CONTENT",
                "IMAGE_SAFETY",
                "MODEL_ARMOR"
            })
    void blockedEmptyPromptRemainsRetryableAfterReopening(String reason) throws Exception {
        ThreadJournal journal = store.open(key, rc);
        append(journal, "Remember the original decision");
        model.finishReason = reason;
        model.metadata = Map.of("gemini.promptFeedback.blockReason", reason);
        model.output = "";
        assertThrows(IllegalStateException.class, () -> flush(journal, key));
        assertEquals(1, model.inputs.size());
        try (var files = java.nio.file.Files.walk(directory)) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".md")));
        }
        model.finishReason = "stop";
        model.metadata = Map.of();
        model.output = "NO_REPLY";
        flush(store.open(key, rc), key);
        flush(store.open(key, rc), key);
        assertEquals(2, model.inputs.size());
        assertEquals(model.inputs.get(0), model.inputs.get(1));
    }

    @Test
    void journalUsesTheModelsOutputLimitField() {
        ThreadJournal journal = store.open(key, rc);
        append(journal, "Remember the output limit");
        flush(journal, key);
        assertNotNull(model.options.get(0).getMaxCompletionTokens());
        assertTrue(model.options.get(0).getMaxCompletionTokens() > 0);
        assertEquals(null, model.options.get(0).getMaxTokens());
    }

    @Test
    void outputLimitRemainsRetryableButEmptySuccessIsConsumed() {
        ThreadJournal journal = store.open(key, rc);
        append(journal, "original");
        model.finishReason = "length";
        assertThrows(IllegalStateException.class, () -> flush(journal, key));
        model.finishReason = "stop";
        model.output = "";
        flush(journal, key);
        flush(journal, key);
        assertEquals(2, model.inputs.size());
    }

    @ParameterizedTest
    @CsvSource({
        "legacy, ''",
        "legacy, NO_REPLY",
        "stop, ''",
        "stop, NO_REPLY",
        "completed, ''",
        "completed, NO_REPLY"
    })
    void successfulNoopStillConsumesTheJournal(String status, String output) {
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-11-13T00:00:00Z"), ZoneOffset.UTC));
        ThreadJournal journal = store.open(key, rc);
        append(journal, "No new durable fact");
        model.finishReason = status.equals("legacy") ? null : status;
        model.metadata =
                status.equals("completed") ? Map.of("openai.response.status", status) : Map.of();
        model.output = output;
        flush(journal, key);
        flush(store.open(key, rc), key);
        assertEquals(1, model.inputs.size());
        assertFalse(Files.exists(directory.resolve("memory/2026-11-13.md")));
    }

    @ParameterizedTest
    @ValueSource(ints = {4096, 0})
    void truncatedPageShrinksTheBatchAndKeepsProgress(int window) throws Exception {
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-11-13T00:00:00Z"), ZoneOffset.UTC));
        ThreadJournal journal = store.open(key, rc);
        InvocationRecorder recorder = recorder(journal);
        try {
            List<Msg> messages = new ArrayList<>();
            for (int i = 0; i < 24; i++) messages.add(message("fact-" + i + " " + "x".repeat(300)));
            recorder.captureMessages(messages);
            recorder.flush().block();
        } finally {
            recorder.close();
        }
        List<Integer> prompts = new ArrayList<>();
        Model truncatesOnce =
                new Model() {
                    public int getContextWindowSize() {
                        return window;
                    }

                    public String getModelName() {
                        return "truncate-once";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        prompts.add(messages.get(messages.size() - 1).getTextContent().length());
                        boolean first = prompts.size() == 1;
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text(
                                                                        first
                                                                                ? "- partial"
                                                                                : "- recovered"
                                                                                        + " fact")
                                                                .build()))
                                        .finishReason(first ? "length" : "stop")
                                        .build());
                    }
                };
        try (WorkspaceManager workspace = new WorkspaceManager(directory)) {
            new MemoryFlushManager(workspace, truncatesOnce).flushJournal(rc, key, journal).block();
        }
        assertTrue(prompts.size() > 1, "the truncated page must be retried");
        assertTrue(
                prompts.get(1) < prompts.get(0),
                "the retry must send a smaller page than the truncated one");
        String ledger =
                java.nio.file.Files.readString(
                        directory.resolve("memory/2026-11-13.md"),
                        java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(ledger.contains("- recovered fact"));
        assertFalse(ledger.contains("- partial"), "a truncated page must never be appended");
        int afterFirstFlush = prompts.size();
        try (WorkspaceManager workspace = new WorkspaceManager(directory)) {
            new MemoryFlushManager(workspace, truncatesOnce).flushJournal(rc, key, journal).block();
        }
        assertEquals(afterFirstFlush, prompts.size(), "the consumed page must stay consumed");
    }

    @Test
    void reasoningBlocksAreIgnoredWhileFinalTextIsDelivered() throws Exception {
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-11-13T00:00:00Z"), ZoneOffset.UTC));
        ThreadJournal journal = store.open(key, rc);
        append(journal, "one fact");
        model.thinking = true;
        model.output = "- final fact";
        flush(journal, key);
        flush(journal, key);
        assertEquals(1, model.inputs.size());
        String ledger =
                java.nio.file.Files.readString(
                        directory.resolve("memory/2026-11-13.md"),
                        java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(ledger.contains("- final fact"));
        assertFalse(ledger.contains("private reasoning"));
    }

    @Test
    void longUnicodeMessageIsSplitWithoutLosingOrBreakingCharacters() {
        ThreadJournal journal = store.open(key, rc);
        String original = "abc😀中".repeat(3000);
        append(journal, original);
        flush(journal, key);
        assertTrue(model.inputs.size() > 1);
        String reconstructed =
                model.inputs.stream()
                        .map(
                                text ->
                                        text.substring(
                                                text.indexOf("original messages:\n")
                                                        + "original messages:\n".length()))
                        .reduce("", String::concat)
                        .replace("\n", "");
        assertEquals("[USER]: " + original, reconstructed);
    }

    @Test
    void telemetryDoesNotConsumeTheSourceMessageLimit() {
        ThreadJournal journal = store.open(key, rc);
        InvocationRecorder recorder = recorder(journal);
        try {
            for (int i = 0; i < 300; i++)
                recorder.append("test/metadata", java.util.Map.of(), false);
            recorder.captureMessages(List.of(message("after first page")));
            recorder.flush().block();
        } finally {
            recorder.close();
        }
        flush(journal, key);
        assertEquals(1, model.inputs.size());
        assertTrue(model.inputs.get(0).contains("after first page"));
        flush(journal, key);
        assertEquals(1, model.inputs.size());
    }

    @Test
    void sourceMessageLimitRetainsRemainderForNextTrigger() {
        ThreadJournal journal = store.open(key, rc);
        InvocationRecorder recorder = recorder(journal);
        try {
            List<Msg> messages = new ArrayList<>();
            for (int i = 0; i < 300; i++) messages.add(message("source-" + i));
            recorder.captureMessages(messages);
            recorder.flush().block();
        } finally {
            recorder.close();
        }
        flush(journal, key);
        assertEquals(1, model.inputs.size());
        assertTrue(model.inputs.get(0).contains("source-255"));
        assertFalse(model.inputs.get(0).contains("source-256"));
        flush(journal, key);
        assertEquals(2, model.inputs.size());
        assertTrue(model.inputs.get(1).contains("source-299"));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void deliveredSplitBatchResumesItsRecordedEndWhenPositionWriteFails(
            boolean retryNoReply, boolean legacyMarkerOnly) throws Exception {
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-11-13T00:00:00Z"), ZoneOffset.UTC));
        ThreadJournal journal = store.open(key, rc);
        append(journal, "abc😀中".repeat(3000));
        model.output =
                java.util.stream.IntStream.range(0, 40)
                        .mapToObj(i -> "- fact-" + i + " " + "y".repeat(20))
                        .collect(java.util.stream.Collectors.joining("\n"));
        String controlLedger;
        try (WorkspaceManager control = new WorkspaceManager(directory.resolve("control"))) {
            new MemoryFlushManager(control, model).flushJournal(rc, key, journal).block();
            controlLedger = control.readMemoryFileUtf8(rc, "memory/2026-11-13.md");
        }
        List<String> controlInputs = List.copyOf(model.inputs);
        assertTrue(controlInputs.size() > 1);
        model.inputs.clear();
        AtomicBoolean fail = new AtomicBoolean(true);
        try (WorkspaceManager workspace =
                new WorkspaceManager(directory) {
                    @Override
                    public AtomicTextFile atomicMemoryFile(RuntimeContext context, String path) {
                        AtomicTextFile delegate = super.atomicMemoryFile(context, path);
                        if (!path.equals("memory/2026-11-13.md")) return delegate;
                        return new AtomicTextFile() {
                            public String read() {
                                return delegate.read();
                            }

                            public boolean compareAndSet(String expected, String updated) {
                                boolean changed = delegate.compareAndSet(expected, updated);
                                if (changed && fail.getAndSet(false))
                                    throw new IllegalStateException("write unavailable");
                                return changed;
                            }
                        };
                    }
                }) {
            MemoryFlushManager manager = new MemoryFlushManager(workspace, model);
            assertThrows(
                    IllegalStateException.class,
                    () -> manager.flushJournal(rc, key, journal).block());
            if (legacyMarkerOnly) {
                // An older writer left the ledger marker without a pending cursor.
                try (var files = Files.list(directory.resolve("memory/.flush-state"))) {
                    Files.delete(files.filter(Files::isRegularFile).findFirst().orElseThrow());
                }
            }
            if (retryNoReply) model.output = "NO_REPLY";
            manager.flushJournal(rc, key, journal).block();
            String ledger = workspace.readMemoryFileUtf8(rc, "memory/2026-11-13.md");
            assertEquals(controlInputs.get(1), model.inputs.get(1));
            if (retryNoReply) assertEquals(1, ledger.split("## Memory Flush", -1).length - 1);
            else {
                assertEquals(controlInputs, model.inputs);
                assertEquals(controlLedger, ledger);
            }
            int calls = model.inputs.size();
            manager.flushJournal(rc, key, journal).block();
            assertEquals(calls, model.inputs.size());
        }
    }

    @Test
    void disabledRetryPublishesTheClaimedBatchWithoutReplayingAdmission() throws Exception {
        String originalDay = "memory/2026-11-13.md";
        String nextDay = "memory/2026-11-14.md";
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-11-13T23:59:59Z"), ZoneOffset.UTC));
        ThreadJournal journal = store.open(key, rc);
        append(journal, "remember this");
        long claimedThrough = journal.head().seq();
        model.output = "- committed fact";
        AtomicInteger judgments = new AtomicInteger();
        MemoryAdmission admission =
                input -> {
                    judgments.incrementAndGet();
                    return Mono.just(new MemoryAdmission.Decision(true, "accepted", Map.of()));
                };
        try (WorkspaceManager interrupted =
                new WorkspaceManager(directory) {
                    @Override
                    public AtomicTextFile atomicMemoryFile(RuntimeContext context, String path) {
                        AtomicTextFile delegate = super.atomicMemoryFile(context, path);
                        if (!path.equals(originalDay)) return delegate;
                        return new AtomicTextFile() {
                            public String read() {
                                return delegate.read();
                            }

                            public boolean compareAndSet(String expected, String updated) {
                                throw new IllegalStateException("ledger write unavailable");
                            }
                        };
                    }
                }) {
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            new MemoryFlushManager(interrupted, model, null, admission)
                                    .flushJournal(rc, key, journal)
                                    .block());
            assertFalse(Files.exists(directory.resolve(originalDay)));
            assertEquals(1, model.inputs.size());
            assertEquals(1, judgments.get());
        }

        append(journal, "later source must wait until extraction is enabled");
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-11-14T00:00:01Z"), ZoneOffset.UTC));
        RecordingModel retry = new RecordingModel();
        retry.output = "- must not be extracted while disabled";
        try (WorkspaceManager reopened = new WorkspaceManager(directory)) {
            var manager =
                    new MemoryFlushManager(
                            reopened,
                            retry,
                            null,
                            input -> Mono.error(new AssertionError("Must not rerun admission")));
            manager.flushJournal(rc, key, journal, false).block();
            assertTrue(retry.inputs.isEmpty(), "Retry must reuse the durable decision");
            String ledger = reopened.readMemoryFileUtf8(rc, originalDay);
            assertEquals(1, ledger.split("- committed fact", -1).length - 1);
            assertFalse(Files.exists(directory.resolve(nextDay)));
            manager.flushJournal(rc, key, journal, false).block();
            assertEquals(ledger, reopened.readMemoryFileUtf8(rc, originalDay));
            assertTrue(retry.inputs.isEmpty());
            try (var files = Files.list(directory.resolve("memory/.flush-state"))) {
                String confirmed =
                        Files.readString(
                                files.filter(Files::isRegularFile).findFirst().orElseThrow());
                var codec = JsonUtils.getJsonCodec();
                var legacy = codec.fromJson(confirmed, JournalMemoryFlush.Position.class);
                assertEquals(claimedThrough, legacy.after());
                assertEquals(
                        codec.toJson(legacy),
                        confirmed,
                        "Confirmed cursor keeps its original JSON shape");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void firstSplitMessageSurvivesAnInitiallyEmptyAnchorButRejectsReplacement(boolean replace) {
        ThreadJournal journal = spy(store.open(key, rc));
        append(journal, "abc😀中".repeat(3000));
        if (!replace) doReturn(List.of()).doCallRealMethod().when(journal).readMetadataAfter(0, 1);
        model.failOnCall = 2;
        assertThrows(IllegalStateException.class, () -> flush(journal, key));
        assertEquals(2, model.inputs.size());
        model.failOnCall = 0;
        if (replace) {
            ThreadJournal replacement = new InMemoryThreadJournalStore().open(key, rc);
            append(replacement, "abc😀中".repeat(3000));
            assertThrows(IllegalStateException.class, () -> flush(replacement, key));
            assertEquals(2, model.inputs.size());
        } else {
            flush(journal, key);
            int calls = model.inputs.size();
            assertTrue(calls > 2);
            flush(journal, key);
            assertEquals(calls, model.inputs.size());
        }
    }

    @Test
    void concurrentManagersKeepTheWinningPositionAndAppendTheBatchOnce() throws Exception {
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-11-13T00:00:00Z"), ZoneOffset.UTC));
        ThreadJournal journal = store.open(key, rc);
        append(journal, "one fact");
        CountDownLatch extracting = new CountDownLatch(2);
        Model concurrent =
                new Model() {
                    public String getModelName() {
                        return "concurrent-memory";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        extracting.countDown();
                        try {
                            if (!extracting.await(5, TimeUnit.SECONDS))
                                return Flux.error(
                                        new IllegalStateException(
                                                "Concurrent extraction did not start"));
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            return Flux.error(interrupted);
                        }
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("- one fact")
                                                                .build()))
                                        .build());
                    }
                };
        try (WorkspaceManager workspace = new WorkspaceManager(directory)) {
            var first =
                    new MemoryFlushManager(workspace, concurrent).flushJournal(rc, key, journal);
            var second =
                    new MemoryFlushManager(workspace, concurrent).flushJournal(rc, key, journal);
            var outcomes =
                    Flux.merge(first.materialize(), second.materialize()).collectList().block();
            assertEquals(1, outcomes.stream().filter(signal -> signal.isOnComplete()).count());
            Throwable failure =
                    outcomes.stream()
                            .filter(signal -> signal.isOnError())
                            .findFirst()
                            .orElseThrow()
                            .getThrowable();
            assertEquals(
                    "Concurrent memory extraction; retry on the next trigger",
                    failure.getMessage());
            String ledger = workspace.readMemoryFileUtf8(rc, "memory/2026-11-13.md");
            assertEquals(1, ledger.split("- one fact", -1).length - 1);
            new MemoryFlushManager(workspace, model).flushJournal(rc, key, journal).block();
            assertTrue(
                    model.inputs.isEmpty(),
                    "The winning position must survive the conflicting writer");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void publisherCannotRepeatDeliveryAfterAnotherHelperConfirms(boolean pauseAfterAppend)
            throws Exception {
        String daily = "memory/2026-11-13.md";
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-11-13T00:00:00Z"), ZoneOffset.UTC));
        ThreadJournal journal = store.open(key, rc);
        append(journal, "one fact");
        model.output = "- published once";
        CountDownLatch paused = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger publishes = new AtomicInteger();
        try (WorkspaceManager first =
                        new WorkspaceManager(directory) {
                            @Override
                            public AtomicTextFile atomicMemoryFile(
                                    RuntimeContext context, String path) {
                                AtomicTextFile delegate = super.atomicMemoryFile(context, path);
                                if (!path.equals(daily)) return delegate;
                                return new AtomicTextFile() {
                                    public String read() {
                                        return delegate.read();
                                    }

                                    public boolean compareAndSet(String expected, String updated) {
                                        publishes.incrementAndGet();
                                        boolean changed =
                                                pauseAfterAppend
                                                        && delegate.compareAndSet(
                                                                expected, updated);
                                        paused.countDown();
                                        try {
                                            if (!release.await(5, TimeUnit.SECONDS))
                                                throw new AssertionError(
                                                        "Publisher was not released");
                                        } catch (InterruptedException interrupted) {
                                            Thread.currentThread().interrupt();
                                            throw new AssertionError(interrupted);
                                        }
                                        return pauseAfterAppend
                                                ? changed
                                                : delegate.compareAndSet(expected, updated);
                                    }
                                };
                            }
                        };
                WorkspaceManager helper = new WorkspaceManager(directory)) {
            var publisher =
                    new MemoryFlushManager(first, model)
                            .flushJournal(rc, key, journal)
                            .materialize()
                            .toFuture();
            try {
                assertTrue(paused.await(5, TimeUnit.SECONDS));
                assertEquals(pauseAfterAppend, Files.exists(directory.resolve(daily)));
                RecordingModel retry = new RecordingModel();
                var recovery = new MemoryFlushManager(helper, retry);
                recovery.flushJournal(rc, key, journal, false).block();
                assertTrue(retry.inputs.isEmpty());
                String delivered = helper.readMemoryFileUtf8(rc, daily);
                assertEquals(1, delivered.split("- published once", -1).length - 1);

                release.countDown();
                assertTrue(publisher.get(5, TimeUnit.SECONDS).isOnError());
                assertEquals(1, publishes.get());
                assertEquals(delivered, helper.readMemoryFileUtf8(rc, daily));
                recovery.flushJournal(rc, key, journal).block();
                assertTrue(retry.inputs.isEmpty());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void staleNonemptyBatchCannotPublishAfterShorterNoReplyBatchWins() throws Exception {
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-11-13T00:00:00Z"), ZoneOffset.UTC));
        ThreadJournal journal = store.open(key, rc);
        append(journal, "earlier source");
        RecordingModel winner = new RecordingModel();
        winner.release = Sinks.one();
        RecordingModel stale = new RecordingModel();
        stale.output = "- stale fact";
        stale.release = Sinks.one();
        Path ledger = directory.resolve("memory/2026-11-13.md");
        try (WorkspaceManager first = new WorkspaceManager(directory);
                WorkspaceManager second = new WorkspaceManager(directory)) {
            var noReply =
                    new MemoryFlushManager(first, winner).flushJournal(rc, key, journal).toFuture();
            try {
                assertTrue(winner.started.await(5, TimeUnit.SECONDS));
                append(journal, "later source");
                var late =
                        new MemoryFlushManager(second, stale)
                                .flushJournal(rc, key, journal)
                                .materialize()
                                .toFuture();
                assertTrue(stale.started.await(5, TimeUnit.SECONDS));
                assertFalse(winner.inputs.get(0).contains("later source"));
                assertTrue(stale.inputs.get(0).contains("later source"));
                winner.release.tryEmitEmpty();
                noReply.get(5, TimeUnit.SECONDS);
                assertFalse(Files.exists(ledger), "NO_REPLY must not create a ledger");
                stale.release.tryEmitEmpty();
                assertTrue(late.get(5, TimeUnit.SECONDS).isOnError());
                assertFalse(Files.exists(ledger), "Stale output must not reach the ledger");

                model.output = "- later fact";
                flush(journal, key);
                assertEquals(1, model.inputs.size());
                assertFalse(model.inputs.get(0).contains("earlier source"));
                assertTrue(model.inputs.get(0).contains("later source"));
                assertEquals(1, Files.readString(ledger).split("- later fact", -1).length - 1);
            } finally {
                winner.release.tryEmitEmpty();
                stale.release.tryEmitEmpty();
            }
        }
    }

    @Test
    void sourceReplacementIsRejected() {
        ThreadJournal journal = store.open(key, rc);
        append(journal, "original");
        flush(journal, key);
        ThreadJournal replacement = new InMemoryThreadJournalStore().open(key, rc);
        append(replacement, "replacement");
        assertThrows(IllegalStateException.class, () -> flush(replacement, key));
    }

    @Test
    void compactionRetainsOriginalsWithoutASecondExtraction() {
        // The summary template alone nearly fills a 4K window for this fixture.
        model.contextWindow = 8192;
        ThreadJournal journal = store.open(key, rc);
        InvocationRecorder recorder = recorder(journal);
        rc.put(InvocationRecorder.CONTEXT_KEY, recorder);
        List<Msg> originals =
                List.of(
                        message("original prefix " + "x".repeat(2000)),
                        message("original middle " + "y".repeat(2000)),
                        message("original tail"));
        try (WorkspaceManager workspace = new WorkspaceManager(directory)) {
            MemoryFlushManager manager = new MemoryFlushManager(workspace, model);
            var compacted =
                    new ConversationCompactor(model, manager)
                            .compactIfNeeded(
                                    rc,
                                    originals,
                                    CompactionConfig.builder()
                                            .triggerMessages(2)
                                            .keepTokens(0)
                                            .keepMessages(1)
                                            .build(),
                                    "agent",
                                    "session")
                            .block()
                            .orElseThrow();
            assertEquals(1, model.inputs.size(), "Compaction only calls its summary model");
            model.inputs.clear();
            manager.flushJournal(rc, key, journal).block();
            manager.flushJournal(rc, key, journal).block();
            assertEquals(1, model.inputs.size());
            assertTrue(model.inputs.get(0).contains("original prefix"));
            assertTrue(model.inputs.get(0).contains("original middle"));
            assertTrue(model.inputs.get(0).contains("original tail"));
            assertTrue(compacted.size() < originals.size());
        } finally {
            recorder.close();
        }
    }

    @Test
    void lightweightTruncationRetainsOriginalArgumentsForExtraction() {
        ThreadJournal journal = store.open(key, rc);
        InvocationRecorder recorder = recorder(journal);
        rc.put(InvocationRecorder.CONTEXT_KEY, recorder);
        Msg toolCall =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                ToolUseBlock.builder()
                                        .id("call")
                                        .name("write_file")
                                        .input(
                                                Map.of(
                                                        "content",
                                                        "x".repeat(80) + "retained original fact"))
                                        .build())
                        .build();
        try (WorkspaceManager workspace = new WorkspaceManager(directory)) {
            MemoryFlushManager manager = new MemoryFlushManager(workspace, model);
            List<Msg> reduced =
                    new ConversationCompactor(model, manager)
                            .compactIfNeeded(
                                    rc,
                                    List.of(toolCall, message("tail")),
                                    CompactionConfig.builder()
                                            .triggerMessages(1000)
                                            .triggerTokens(0)
                                            .truncateArgs(
                                                    CompactionConfig.TruncateArgsConfig.builder()
                                                            .triggerMessages(1)
                                                            .keepTokens(0)
                                                            .keepMessages(1)
                                                            .maxArgLength(20)
                                                            .build())
                                            .build(),
                                    "agent",
                                    "session")
                            .block()
                            .orElseThrow();
            assertFalse(
                    reduced.get(0)
                            .getContentBlocks(ToolUseBlock.class)
                            .get(0)
                            .getInput()
                            .get("content")
                            .toString()
                            .contains("retained original fact"));
            assertTrue(model.inputs.isEmpty(), "Lightweight truncation needs no model call");
            recorder.flush().block();
            manager.flushJournal(rc, key, journal).block();
            assertTrue(model.inputs.get(0).contains("retained original fact"));
        } finally {
            recorder.close();
        }
    }

    private void flush(ThreadJournal journal, ThreadKey thread) {
        try (WorkspaceManager workspace = new WorkspaceManager(directory)) {
            new MemoryFlushManager(workspace, model).flushJournal(rc, thread, journal).block();
        }
    }

    private static void append(ThreadJournal journal, String text) {
        InvocationRecorder recorder = recorder(journal);
        try {
            recorder.captureMessages(List.of(message(text)));
            recorder.flush().block();
        } finally {
            recorder.close();
        }
    }

    private static InvocationRecorder recorder(ThreadJournal journal) {
        return new InvocationRecorder(journal, "turn", UUID.randomUUID().toString(), null);
    }

    private static Msg message(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static final class RecordingModel implements Model {
        final List<String> inputs = new ArrayList<>();
        final List<GenerateOptions> options = new ArrayList<>();
        final AtomicBoolean fail = new AtomicBoolean();
        String output = "NO_REPLY";
        String finishReason;
        Map<String, Object> metadata = Map.of();
        boolean thinking;
        int failOnCall;
        int hangOnCall;
        int contextWindow = 4096;
        final CountDownLatch started = new CountDownLatch(1);
        Sinks.One<Void> release;

        public int getContextWindowSize() {
            return contextWindow;
        }

        public String getModelName() {
            return "memory-test";
        }

        @Override
        public GenerateOptions.Builder outputLimitOptions(int limit) {
            return GenerateOptions.builder().maxCompletionTokens(limit);
        }

        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            inputs.add(messages.get(messages.size() - 1).getTextContent());
            this.options.add(options);
            if (inputs.size() == hangOnCall) return Flux.never();
            if (fail.get() || inputs.size() == failOnCall)
                return Flux.error(new IllegalStateException("model unavailable"));
            Flux<ChatResponse> response =
                    Flux.just(
                            ChatResponse.builder()
                                    .finishReason(finishReason)
                                    .metadata(metadata)
                                    .content(
                                            thinking
                                                    ? List.of(
                                                            ThinkingBlock.builder()
                                                                    .thinking("private reasoning")
                                                                    .build(),
                                                            TextBlock.builder()
                                                                    .text(output)
                                                                    .build())
                                                    : List.of(
                                                            TextBlock.builder()
                                                                    .text(output)
                                                                    .build()))
                                    .build());
            started.countDown();
            return release == null ? response : release.asMono().thenMany(response);
        }
    }
}
