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
package io.agentscope.core.sop;

import static io.agentscope.core.sop.SopAgentResumeTest.answerRequest;
import static io.agentscope.core.sop.SopAgentResumeTest.awaitSavedDecision;
import static io.agentscope.core.sop.SopAgentResumeTest.externalLookup;
import static io.agentscope.core.sop.SopAgentResumeTest.localLookup;
import static io.agentscope.core.sop.SopAgentResumeTest.model;
import static io.agentscope.core.sop.SopAgentResumeTest.report;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.ThreadInteractions;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.journal.ThreadJournalStore;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.state.State;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatcher;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class SopPersistenceTest {
    private final RuntimeContext context =
            RuntimeContext.builder().userId("alice").sessionId("report").build();
    private final SopInput request =
            new SopInput.Messages(List.of(new UserMessage("Read a record")));
    private final AtomicInteger lookups = new AtomicInteger();
    private final IllegalStateException failure = new IllegalStateException("Storage unavailable");
    @TempDir Path root;
    private volatile int failuresRemaining;

    @Test
    void failedExternalPromptCommitLeavesTheStepRetryable() {
        var log = failingJournal("interaction/requested");
        try (var agent = reader(false).threadJournalStore(log).build()) {
            var engine = new SopEngine(report(agent));
            expectStorageFailure(engine.streamEvents(request, context));
            assertEquals(SopPhase.PENDING, engine.phase());
            assertNull(engine.state().steps().get(0).getPendingReply());
            agent.clearStateCache();
            var events = engine.streamEvents(context).collectList().block(Duration.ofSeconds(10));
            if (engine.phase() == SopPhase.AWAITING) {
                var reply = answerRequest(events, false, "record");
                StepVerifier.create(engine.streamEvents(reply, context).then()).verifyComplete();
            }
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertTrue(ThreadInteractions.pending(agent.threadJournal(context)).isEmpty());
        }
    }

    @Test
    void actingFailurePreservesTheCompletedLookupAcrossRetries() {
        var middleware =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onActing(
                            Agent agent,
                            RuntimeContext ctx,
                            ActingInput input,
                            Function<ActingInput, Flux<AgentEvent>> next) {
                        if (lookups.get() > 0) return next.apply(input);
                        return next.apply(input).concatWith(Flux.error(failure));
                    }
                };
        try (var agent =
                ReActAgent.builder()
                        .name("reader")
                        .model(model(false))
                        .toolkit(localLookup(false, false, lookups))
                        .middleware(middleware)
                        .stateStore(files())
                        .build()) {
            var engine = new SopEngine(report(agent));
            expectStorageFailure(engine.streamEvents(request, context));
            assertEquals(1, lookups.get());
            assertEquals(SopPhase.PENDING, engine.phase());
            agent.clearStateCache();
            StepVerifier.create(engine.streamEvents(context).then()).verifyComplete();
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(
                    List.of(TextBlock.builder().text("local record").build()),
                    engine.state().steps().get(0).getSubmission());
            assertEquals(1, lookups.get());
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void uncommittedReplyCanBeResubmittedAfterRecovery(boolean local, boolean journal) {
        var builder = reader(local);
        if (journal) {
            builder.threadJournalStore(failingJournal("interaction/resolved"));
        } else {
            builder.stateStore(files());
        }
        try (var agent = builder.build()) {
            var engine = new SopEngine(report(agent));
            var reply = start(engine, local);
            var pending = engine.state().steps().get(0).getPendingReply();
            // Fail both the write of the decision and the error handler's backup write.
            if (!journal) failuresRemaining = 2;
            expectStorageFailure(engine.streamEvents(reply, context));
            assertEquals(pending, engine.state().steps().get(0).getPendingReply());
            resume(agent, engine, reply, local);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "true,true,true", "true,true,false", "true,false,true", "true,false,false",
        "false,true,true", "false,true,false", "false,false,true", "false,false,false"
    })
    void cancelledWriteFailureKeepsTheOriginalRequest(
            boolean journal, boolean local, boolean abandon) throws Exception {
        var subscription = new CompletableFuture<Disposable>();
        var finished = new CountDownLatch(2);
        var builder = reader(local);
        if (journal) {
            var log = journal();
            doAnswer(
                            call -> {
                                subscription.orTimeout(5, TimeUnit.SECONDS).join().dispose();
                                throw failure;
                            })
                    .doCallRealMethod()
                    .when(log)
                    .commit(
                            any(),
                            anyString(),
                            anyLong(),
                            argThat(contains("interaction/resolved")));
            // The first release belongs to the initial tool request.
            doAnswer(
                            call -> {
                                call.callRealMethod();
                                finished.countDown();
                                return null;
                            })
                    .when(log)
                    .release(any());
            builder.threadJournalStore((key, ctx) -> log);
        } else {
            builder.stateStore(
                    files(
                            () -> {
                                subscription.orTimeout(5, TimeUnit.SECONDS).join().dispose();
                                finished.countDown();
                            }));
        }
        try (var agent = builder.build()) {
            var engine = new SopEngine(report(agent));
            var reply = start(engine, local);
            var pending = engine.state().steps().get(0).getPendingReply();
            if (!journal) failuresRemaining = 2;
            var decision = abandon ? new SopInput.Interrupt(pending.replyId()) : reply;
            // Wait for the entire subscription to be attached before disconnecting in save().
            subscription.complete(engine.streamEvents(decision, context).subscribe());
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            assertEquals(pending, engine.state().steps().get(0).getPendingReply());
            if (!abandon) {
                resume(agent, engine, reply, local);
            } else {
                agent.clearStateCache();
                var restored = new SopEngine(report(agent), engine.state());
                StepVerifier.create(restored.streamEvents(decision, context).then())
                        .verifyComplete();
                assertEquals(SopPhase.PENDING, restored.phase());
                assertNull(restored.state().steps().get(0).getPendingReply());
                assertEquals(0, lookups.get());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
        "true,true,false", "true,false,false",
        "true,true,true", "true,false,true",
        "false,true,true", "false,false,true"
    })
    void cancellationCannotReopenACommittedDecision(
            boolean journal, boolean abandon, boolean failCleanup) throws Exception {
        var subscription = new CompletableFuture<Disposable>();
        var builder = reader(true);
        var files = spy(new JsonFileAgentStateStore(root));
        var log = journal();
        var cleanup = new CountDownLatch(1);
        if (journal) builder.threadJournalStore((key, ctx) -> log);
        else builder.stateStore(files);
        try (var agent = builder.build()) {
            var engine = new SopEngine(report(agent));
            var reply = start(engine, true);
            if (journal) {
                doAnswer(
                                call -> {
                                    subscription.orTimeout(5, TimeUnit.SECONDS).join().dispose();
                                    return call.callRealMethod();
                                })
                        .doCallRealMethod()
                        .when(log)
                        .commit(
                                any(),
                                anyString(),
                                anyLong(),
                                argThat(contains("interaction/resolved")));
                doAnswer(
                                call -> {
                                    cleanup.countDown();
                                    if (failCleanup) throw failure;
                                    return call.callRealMethod();
                                })
                        .doCallRealMethod()
                        .when(log)
                        .commit(any(), anyString(), anyLong(), argThat(contains("run/end")));
            } else {
                // The first save succeeds, but cancellation's follow-up write fails.
                doAnswer(
                                call -> {
                                    call.callRealMethod();
                                    subscription.orTimeout(5, TimeUnit.SECONDS).join().dispose();
                                    return null;
                                })
                        .doAnswer(
                                call -> {
                                    cleanup.countDown();
                                    throw failure;
                                })
                        .doCallRealMethod()
                        .when(files)
                        .save(anyString(), anyString(), anyString(), any(State.class));
            }
            var decision = abandon ? new SopInput.Interrupt() : reply;
            subscription.complete(engine.streamEvents(decision, context).subscribe());
            assertTrue(cleanup.await(5, TimeUnit.SECONDS));
            awaitSavedDecision(engine);
            assertTrue(subscription.join().isDisposed());
            assertNull(engine.state().steps().get(0).getPendingReply());
            if (journal) assertTrue(ThreadInteractions.pending(log).isEmpty());
            agent.clearStateCache();
            StepVerifier.create(engine.streamEvents(reply, context).then())
                    .verifyError(IllegalStateException.class);
            assertEquals(0, lookups.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void committedPromptSurvivesAMirrorFailure(boolean local) {
        try (var agent = mirroredReader(local)) {
            var engine = new SopEngine(report(agent));
            var events = new ArrayList<AgentEvent>();
            failuresRemaining = 1;
            expectStorageFailure(engine.streamEvents(request, context).doOnNext(events::add));
            resume(agent, engine, answerRequest(events, local, "record"), local);
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void mirrorFailureCannotReopenAResolvedRequest(boolean local, boolean abandon) {
        try (var agent = mirroredReader(local)) {
            var engine = new SopEngine(report(agent));
            var reply = start(engine, local);
            failuresRemaining = 1;
            var decision = abandon ? new SopInput.Interrupt() : reply;
            expectStorageFailure(engine.streamEvents(decision, context));
            assertEquals(SopPhase.PENDING, engine.phase());
            var step = engine.state().steps().get(0);
            assertNull(step.getPendingReply());
            assertTrue(step.getVerifications().isEmpty());
            agent.clearStateCache();
            assertTrue(ThreadInteractions.pending(agent.threadJournal(context)).isEmpty());
            StepVerifier.create(engine.streamEvents(reply, context).then())
                    .verifyError(IllegalStateException.class);
            StepVerifier.create(engine.streamEvents(context).then()).verifyComplete();
            assertEquals(SopPhase.COMPLETED, engine.phase());
            assertEquals(0, lookups.get());
        }
    }

    private SopInput start(SopEngine engine, boolean local) {
        var events =
                engine.streamEvents(request, context).collectList().block(Duration.ofSeconds(10));
        return answerRequest(events, local, "record");
    }

    private void resume(ReActAgent agent, SopEngine engine, SopInput reply, boolean local) {
        assertEquals(SopPhase.AWAITING, engine.phase());
        assertEquals(0, lookups.get());
        agent.clearStateCache();
        var restored = new SopEngine(report(agent), engine.state());
        StepVerifier.create(restored.streamEvents(reply, context).then()).verifyComplete();
        assertEquals(SopPhase.COMPLETED, restored.phase());
        assertEquals(
                List.of(TextBlock.builder().text(local ? "local record" : "record").build()),
                restored.state().steps().get(0).getSubmission());
        assertEquals(local ? 1 : 0, lookups.get());
    }

    private void expectStorageFailure(Flux<AgentEvent> events) {
        StepVerifier.create(events.then())
                .expectErrorSatisfies(
                        error -> {
                            while (error.getCause() != null) error = error.getCause();
                            assertSame(failure, error);
                        })
                .verify();
    }

    private ReActAgent.Builder reader(boolean local) {
        return ReActAgent.builder()
                .name("reader")
                .model(model(false))
                .toolkit(local ? localLookup(true, false, lookups) : externalLookup());
    }

    private ReActAgent mirroredReader(boolean local) {
        return reader(local)
                .threadJournalStore(new InMemoryThreadJournalStore())
                .stateStore(files())
                .build();
    }

    private ThreadJournal journal() {
        var key = new ThreadKey("alice", "reader", "report", "main");
        return spy(new InMemoryThreadJournalStore().open(key, context));
    }

    private static ArgumentMatcher<List<JournalEvent>> contains(String eventType) {
        return batch -> batch.stream().anyMatch(e -> e.type().equals(eventType));
    }

    private ThreadJournalStore failingJournal(String eventType) {
        var log = journal();
        doThrow(failure)
                .doCallRealMethod()
                .when(log)
                .commit(any(), anyString(), anyLong(), argThat(contains(eventType)));
        return (ignored, ctx) -> log;
    }

    private JsonFileAgentStateStore files() {
        return files(() -> {});
    }

    private JsonFileAgentStateStore files(Runnable beforeFailure) {
        return new JsonFileAgentStateStore(root) {
            @Override
            public void save(String userId, String sessionId, String key, State value) {
                if (failuresRemaining > 0) {
                    failuresRemaining--;
                    beforeFailure.run();
                    throw failure;
                }
                super.save(userId, sessionId, key, value);
            }
        };
    }
}
