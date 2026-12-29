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
import static io.agentscope.core.sop.SopAgentResumeTest.externalLookup;
import static io.agentscope.core.sop.SopAgentResumeTest.model;
import static io.agentscope.core.sop.SopAgentResumeTest.report;
import static io.agentscope.core.sop.SopAgentResumeTest.storedReader;
import static io.agentscope.core.sop.state.SopPhase.AWAITING;
import static io.agentscope.core.sop.state.SopPhase.COMPLETED;
import static io.agentscope.core.sop.state.SopPhase.PENDING;
import static io.agentscope.core.sop.state.SopPhase.RUNNING;
import static io.agentscope.core.state.AgentStateStore.UNVERSIONED;
import static io.agentscope.core.state.ConflictPolicy.APPEND_MERGE;
import static io.agentscope.core.state.ConflictPolicy.FAIL;
import static io.agentscope.core.state.ConflictPolicy.OVERWRITE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.sop.state.SopRunState;
import io.agentscope.core.sop.state.SopRunState.Owner;
import io.agentscope.core.sop.state.SopStepRunState;
import io.agentscope.core.sop.state.SopStepRunState.PendingReply;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.state.VersionedState;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.test.StepVerifier;

class SopStateStoreTest {
    private final RuntimeContext context =
            RuntimeContext.builder().userId("alice").sessionId("report").build();
    private final InMemoryAgentStateStore memory = new InMemoryAgentStateStore();
    private final SopStateStore store = new SopStateStore(memory, FAIL);
    private final SopStepRunState step = new SopStepRunState();
    private final SopRunState run =
            new SopRunState(List.of(new UserMessage("Read a record")), List.of(step));

    @Test
    void aNewAgentAndEngineResumeFromSeparateFileStores(@TempDir Path root) {
        Path agentFiles = root.resolve("agent");
        Path runFiles = root.resolve("runs");
        String runId;
        SopInput reply;
        try (var reader = storedReader(agentFiles, externalLookup(), model(false))) {
            var engine = new SopEngine(report(reader));
            var events =
                    engine.streamEvents(new SopInput.Messages(run.inputs()), context)
                            .collectList()
                            .block(Duration.ofSeconds(10));
            assertEquals(AWAITING, engine.phase());
            reply = answerRequest(events, false, "record");
            runId = engine.state().id();
            var files = new SopStateStore(new JsonFileAgentStateStore(runFiles), OVERWRITE);
            StepVerifier.create(files.save(engine.state(), 0, context))
                    .expectNext(UNVERSIONED)
                    .verifyComplete();
        }

        var files = new SopStateStore(new JsonFileAgentStateStore(runFiles), OVERWRITE);
        var loaded = files.load(runId, context).block();
        assertEquals(UNVERSIONED, loaded.version());
        assertEquals(AWAITING, loaded.value().phase());
        try (var reader = storedReader(agentFiles, externalLookup(), model(false))) {
            var restored = new SopEngine(report(reader), loaded.value());
            StepVerifier.create(restored.streamEvents(reply, context).then()).verifyComplete();
            assertEquals(COMPLETED, restored.phase());
            assertEquals(
                    List.of(TextBlock.builder().text("record").build()),
                    restored.state().steps().get(0).getSubmission());
            files.save(restored.state(), loaded.version(), context).block();
            assertEquals(COMPLETED, files.load(runId, context).block().value().phase());
        }
    }

    @Test
    void capturesAtSaveTimeAndIsolatesBothSidesOfAnInMemoryCheckpoint() {
        var write = store.save(run, 0, context);
        step.setPhase(COMPLETED);
        run.inputs().get(0).getMetadata().put("later", true);
        StepVerifier.create(store.load(run.id(), context))
                .verifyError(NoSuchElementException.class);
        StepVerifier.create(write).expectNext(1L).verifyComplete();

        var first = store.load(run.id(), context).block().value();
        assertEquals(PENDING, first.phase());
        assertNull(first.inputs().get(0).getMetadata().get("later"));
        first.steps().get(0).setPhase(RUNNING);
        first.inputs().get(0).getMetadata().put("edited", true);
        var second = store.load(run.id(), context).block().value();
        assertEquals(PENDING, second.phase());
        assertNull(second.inputs().get(0).getMetadata().get("edited"));
        assertNull(second.owner());
    }

    @Test
    void refusesStaleWritersAndReturnsTheVersionOfEachWrite() {
        assertEquals(1L, store.save(run, 0, context).block());
        var other = new SopStateStore(memory, FAIL);
        var stale = other.load(run.id(), context).block();
        step.setPhase(COMPLETED);
        assertEquals(2L, store.save(run, stale.version(), context).block());

        StepVerifier.create(other.save(stale.value(), stale.version(), context))
                .verifyError(ConcurrentSessionModificationException.class);
        StepVerifier.create(other.save(stale.value(), 0, context))
                .verifyError(ConcurrentSessionModificationException.class);
        assertEquals(new VersionedState<>(run, 2L), store.load(run.id(), context).block());

        var singleWriter = new SopStateStore(memory, OVERWRITE);
        assertEquals(3L, singleWriter.save(stale.value(), stale.version(), context).block());
        assertEquals(PENDING, store.load(run.id(), context).block().value().phase());
    }

    @Test
    void rejectsUnsafeConflictPoliciesAndUnconditionalWritesInFailMode(@TempDir Path root) {
        assertThrows(IllegalArgumentException.class, () -> new SopStateStore(memory, APPEND_MERGE));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SopStateStore(new JsonFileAgentStateStore(root), FAIL));
        assertThrows(IllegalArgumentException.class, () -> store.save(run, UNVERSIONED, context));
    }

    @Test
    void checkpointsBetweenStepsButNeverWhileAStepIsRunning() {
        step.setPhase(COMPLETED);
        var next = new SopEngineTest.NoteState();
        next.note = "ready";
        var between = new SopRunState(run.inputs(), List.of(step, next));
        assertEquals(RUNNING, between.phase());
        store.save(between, 0, context).block();
        assertEquals(between, store.load(between.id(), context).block().value());
        next.setPhase(RUNNING);
        assertThrows(IllegalStateException.class, () -> store.save(between, 1, context));
        assertEquals(
                PENDING,
                store.load(between.id(), context).block().value().steps().get(1).getPhase());
    }

    @ParameterizedTest
    @CsvSource({"bob,report,main", "alice,other,main", "alice,report,other"})
    void scopesEachRunToItsUserSessionAndThread(String user, String session, String thread) {
        var other =
                RuntimeContext.builder().userId(user).sessionId(session).threadId(thread).build();
        var owned =
                new SopRunState(
                        run.id(),
                        run.inputs(),
                        run.steps(),
                        run.createdAt(),
                        new Owner("alice", "report", "main"));
        store.save(owned, 0, context).block();
        StepVerifier.create(store.load(run.id(), other)).verifyError(NoSuchElementException.class);
        assertThrows(IllegalStateException.class, () -> store.save(owned, 0, other));
        step.setPhase(AWAITING);
        step.setPendingReply(new PendingReply("reply", true, "alice", "report", "main"));
        assertThrows(IllegalStateException.class, () -> store.save(run, 0, other));
        assertEquals(PENDING, store.load(run.id(), context).block().value().phase());
    }

    @Test
    void rejectsMismatchedStoredIdentityAndPropagatesStorageErrors() {
        var backend = mock(AgentStateStore.class);
        var files = new SopStateStore(backend, OVERWRITE);
        var foreign =
                new SopRunState(
                        run.id(),
                        run.inputs(),
                        run.steps(),
                        run.createdAt(),
                        new Owner("bob", "report", "main"));
        when(backend.getVersioned(eq("alice"), eq("report"), anyString(), eq(SopRunState.class)))
                .thenReturn(new VersionedState<>(run, 1))
                .thenReturn(new VersionedState<>(foreign, 2))
                .thenThrow(new IllegalStateException("unavailable"));
        StepVerifier.create(files.load("other", context)).verifyError(IllegalStateException.class);
        StepVerifier.create(files.load(run.id(), context)).verifyError(IllegalStateException.class);
        StepVerifier.create(files.load(run.id(), context)).verifyErrorMessage("unavailable");
        when(backend.saveIfVersion(
                        eq("alice"),
                        eq("report"),
                        anyString(),
                        any(SopRunState.class),
                        eq(UNVERSIONED)))
                .thenThrow(new IllegalStateException("write failed"));
        StepVerifier.create(files.save(run, 0, context)).verifyErrorMessage("write failed");
    }

    @Test
    void fileCheckpointsStaySeparateWhenSessionDirectoryNamesCoincide(@TempDir Path root) {
        var files = new SopStateStore(new JsonFileAgentStateStore(root), OVERWRITE);
        var original = RuntimeContext.builder().sessionId("a/b").build();
        var other = RuntimeContext.builder().sessionId("YS9i").build();
        files.save(run, 0, original).block();
        StepVerifier.create(files.load(run.id(), other)).verifyError(NoSuchElementException.class);
        step.setPhase(COMPLETED);
        files.save(run, 0, other).block();
        assertEquals(PENDING, files.load(run.id(), original).block().value().phase());
        assertEquals(COMPLETED, files.load(run.id(), other).block().value().phase());
    }

    @Test
    void fileKeysKeepDistinctCustomRunIdsInOneAnonymousSession(@TempDir Path root) {
        var files = new SopStateStore(new JsonFileAgentStateStore(root), OVERWRITE);
        var anonymous = RuntimeContext.builder().sessionId("s").build();
        var custom = new SopRunState("../".repeat(100) + "报告", run.inputs(), run.steps(), "then");
        files.save(custom, 0, anonymous).block();
        files.save(run, 0, anonymous).block();
        assertEquals(custom, files.load(custom.id(), anonymous).block().value());
        assertEquals(run, files.load(run.id(), anonymous).block().value());
    }
}
