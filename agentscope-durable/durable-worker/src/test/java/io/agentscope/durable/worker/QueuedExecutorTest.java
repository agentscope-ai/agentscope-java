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
package io.agentscope.durable.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.AppliedResult;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.ExecutionReconciliation;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.Failure;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.RecoveryPolicy;
import io.agentscope.durable.DurableTypes.RunStepRef;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionSpec;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.ExecutionMessages.Command;
import io.agentscope.durable.ExecutionMessages.Event;
import io.agentscope.durable.ExecutionMessages.ExecuteBatch;
import io.agentscope.durable.ExecutionMessages.Kind;
import io.agentscope.durable.QueuedExecutor;
import io.agentscope.durable.QueuedExecutor.Publication;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.durable.worker.TransactionalExecutionStore.ClaimedPublication;
import io.agentscope.durable.worker.TransactionalExecutionStore.OutboxDispatch;
import io.agentscope.durable.worker.TransactionalExecutionStore.PublicationOutcome;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QueuedExecutorTest {
    private static QueuedExecutor singleQueue(
            String route,
            RecordStore records,
            SessionBackend backend,
            Consumer<Command> send,
            Duration retry) {

        if (mockingDetails(backend).isMock()) stubDelivery(backend, records);
        return new QueuedExecutor(
                route,
                records,
                backend,
                publication -> {
                    var batch = publication.batch();
                    assertEquals(1, batch.requests().size());
                    send.accept(ExecutionMessages.command(Kind.EXECUTE, batch.requests().get(0)));
                },
                send,
                retry,
                retry);
    }

    private static void stubDelivery(SessionBackend backend, RecordStore records) {
        doAnswer(
                        call -> {
                            ThreadKey thread = call.getArgument(0);
                            Function<RecordStore.Transaction, List<Event>> receive =
                                    call.getArgument(1);
                            return records.transaction(
                                    thread.storageKey(),
                                    tx -> {
                                        var accepted = new ArrayList<Event>();
                                        for (var event : receive.apply(tx)) {
                                            String key =
                                                    "test-received:"
                                                            + event.request().executionId()
                                                            + ":"
                                                            + event.sequence();
                                            var digest = DurableJson.hash(event);
                                            var previous = tx.get(key);
                                            if (previous != null) {
                                                if (!digest.equals(previous.asText()))
                                                    throw new DurableException(
                                                            DurableException.Code.CONFLICT,
                                                            "Event changed");
                                                continue;
                                            }
                                            backend.acceptExecutionEvent(event);
                                            tx.put(key, DurableJson.value(digest));
                                            accepted.add(event);
                                        }
                                        return new SessionBackend.ExecutionUpdate(accepted, null);
                                    });
                        })
                .when(backend)
                .acceptExecutionEvents(any(), any());
    }

    @TempDir Path directory;
    private final String postgresUrl = System.getProperty("durable.test.jdbcUrl");
    private final Map<Path, String> schemas = new HashMap<>();

    private JdbcRecordStore open(Path file) {
        if (postgresUrl == null) return JdbcRecordStore.sqlite(file);
        var schema =
                schemas.computeIfAbsent(
                        file,
                        ignored -> {
                            String name =
                                    "durable_queue_"
                                            + UUID.randomUUID().toString().replace("-", "");
                            try (var connection = DriverManager.getConnection(postgresUrl);
                                    var statement = connection.createStatement()) {
                                statement.execute("CREATE SCHEMA " + name);
                            } catch (Exception error) {
                                throw new IllegalStateException(error);
                            }
                            return name;
                        });
        var properties = new Properties();
        properties.setProperty("currentSchema", schema);
        return JdbcRecordStore.postgres(postgresUrl, properties);
    }

    @AfterEach
    void cleanupSchemas() throws Exception {
        if (postgresUrl != null)
            try (var connection = DriverManager.getConnection(postgresUrl);
                    var statement = connection.createStatement()) {
                for (var schema : schemas.values())
                    statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
    }

    final ExecutionRequest request =
            new ExecutionRequest(
                    "execution",
                    new ThreadKey(new SessionKey("tenant", "session"), "main"),
                    "turn",
                    new ToolCall("call", "hands", "echo", DurableJson.value(Map.of("value", 7))));
    final ExecutionResult completed =
            new ExecutionResult(
                    ExecutionState.SUCCEEDED, "execution", DurableJson.value("done"), null);

    @Test
    void persistedQueueStateRequiresAnExplicitNumericFormat() {
        try (var records = open(directory.resolve("format.db"))) {
            var queue =
                    singleQueue(
                            "hands",
                            records,
                            mock(SessionBackend.class),
                            command -> {},
                            Duration.ofSeconds(1));
            queue.startExecution(request);
            assertEquals(ExecutionState.PENDING, queue.query(request, null).state());
            String stateKey = "queued:v6:" + DurableJson.hash("hands") + ":state:execution";
            records.transaction(
                    request.thread().storageKey(),
                    tx -> {
                        var state = assertInstanceOf(ObjectNode.class, tx.get(stateKey).deepCopy());
                        state.remove("format");
                        tx.put(stateKey, state);
                        return null;
                    });
            var error = assertThrows(DurableException.class, () -> queue.query(request, null));
            assertEquals(DurableException.Code.INCOMPATIBLE, error.code());
        }
    }

    private Lease claimTools(SessionBackend backend, List<ToolCall> calls) {
        backend.create(
                new SessionSpec(
                        request.session(),
                        new ThreadBinding("independent-harness", "v1", "1"),
                        DurableJson.value(null)));
        backend.submit(request.thread(), "input", DurableJson.value("input"));
        var brain = backend.claim(request.thread(), "brain", Duration.ofSeconds(30)).orElseThrow();
        backend.commit(
                brain,
                new Commit(
                        "intent",
                        0,
                        DurableJson.value("native-private"),
                        calls,
                        List.of(),
                        List.of(),
                        List.of(),
                        TurnStatus.WAITING,
                        null,
                        null,
                        null));
        return backend.claim(request.thread(), "dispatch", Duration.ofSeconds(30)).orElseThrow();
    }

    @Test
    void exhaustedRecoveryStillDrivesDirectToolsUntilOnlyEventDrivenWorkRemains() {
        try (var records = open(directory.resolve("mixed.db"))) {
            var backend = new TransactionalSessionBackend(records);
            var direct = new ToolCall("other", "direct", "lookup", DurableJson.value(Map.of()));
            var lease = claimTools(backend, List.of(request.call(), direct));
            var tools = backend.frame(lease).tools();
            var remote =
                    tools.stream()
                            .filter(t -> t.request().call().executor().equals("hands"))
                            .findFirst()
                            .orElseThrow()
                            .request();
            var local =
                    tools.stream()
                            .filter(t -> t.request().call().executor().equals("direct"))
                            .findFirst()
                            .orElseThrow()
                            .request();
            var queue =
                    singleQueue("hands", records, backend, ignored -> {}, Duration.ofSeconds(5));
            queue.stageBatch(lease, List.of(remote));
            backend.beginDispatch(lease, local.executionId());
            backend.recordFailure(lease, new Failure(false, "stopped", RecoveryPolicy.defaults()));
            backend.release(lease, Duration.ZERO);
            var stop =
                    backend.claim(request.thread(), "stop", Duration.ofSeconds(30)).orElseThrow();
            queue.stageCancellation(stop, remote);
            backend.release(stop, Duration.ZERO);
            var check =
                    backend.claim(request.thread(), "direct", Duration.ofSeconds(30)).orElseThrow();
            var cancelled = new ExecutionResult(ExecutionState.CANCELLED, null, null, null);
            backend.acceptResult(check, local.executionId(), cancelled);
            backend.release(check, Duration.ZERO);
            assertTrue(backend.dispatchSchedule(request.thread()).isEmpty());
            queue.receive(ExecutionMessages.event(remote, 1, cancelled));
            var finalLease =
                    backend.claim(request.thread(), "settle", Duration.ofSeconds(30)).orElseThrow();
            assertFalse(backend.frame(finalLease).turn().recovery().retryAllowed());
        }
    }

    @Test
    void onlyCommittedCancellationParksTheTurnAndSurvivesALostFirstSend() throws Exception {
        try (var records = open(directory.resolve("cancel.db"))) {
            var backend = new TransactionalSessionBackend(records);
            var brain = claimTools(backend, List.of(request.call()));
            var admitted = backend.frame(brain).tools().get(0).request();
            var sent = new ArrayList<Command>();
            var queue = singleQueue("hands", records, backend, sent::add, Duration.ofMillis(1));
            queue.stageBatch(brain, List.of(admitted));
            backend.release(brain, Duration.ZERO);
            backend.cancel(request.thread(), brain.turnId(), "cancel");
            var stop =
                    backend.claim(request.thread(), "stop", Duration.ofSeconds(30)).orElseThrow();
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            backend.stageExecutionCancellation(
                                    stop,
                                    admitted,
                                    tx -> {
                                        throw new IllegalStateException("rollback");
                                    }));
            backend.release(stop, Duration.ZERO);
            var next =
                    backend.claim(request.thread(), "replacement", Duration.ofSeconds(30))
                            .orElseThrow();
            assertEquals(
                    DurableException.Code.FENCED,
                    assertThrows(
                                    DurableException.class,
                                    () -> queue.stageCancellation(stop, admitted))
                            .code());
            var command = queue.stageCancellation(next, admitted);
            assertEquals(Kind.CANCEL, command.kind());
            backend.release(next, Duration.ZERO);
            assertTrue(backend.dispatchSchedule(request.thread()).isEmpty());
            // Simulate process loss after staging but before publication.
            var replacement =
                    singleQueue("hands", records, backend, sent::add, Duration.ofMillis(1));
            TimeUnit.MILLISECONDS.sleep(10);
            replacement.tick(error -> fail(error));
            assertTrue(sent.contains(command));
            replacement.acknowledgeCancellation(command);
            assertTrue(backend.dispatchSchedule(request.thread()).isEmpty());
        }
    }

    @Test
    void verifiedUnknownOutcomeFlowsThroughTheOriginalOutboxAndResultApplication() {
        try (var records = open(directory.resolve("reconciliation.db"))) {
            var backend = new TransactionalSessionBackend(records);
            var brain = claimTools(backend, List.of(request.call()));
            var admitted = backend.frame(brain).tools().get(0).request();
            backend.beginDispatch(brain, admitted.executionId());
            backend.release(brain, Duration.ZERO);
            var hands = new TransactionalExecutionStore(records, "reconciliation");
            var queue =
                    singleQueue("hands", records, backend, hands::receive, Duration.ofMillis(1));
            queue.startExecution(admitted);
            queue.tick(error -> fail(error));
            var key = hands.keys(null, 1).get(0);
            var original = hands.claim(key, "original", Duration.ofSeconds(30)).orElseThrow();
            hands.begin(original);
            hands.update(original, ExecutionResult.unknown("Provider result was lost"));
            hands.release(original, Duration.ZERO);
            var operator =
                    hands.claim(admitted, "operator:verified", Duration.ofSeconds(30))
                            .orElseThrow();
            var resolution =
                    new ExecutionReconciliation("audit-1", completed, "audit://verified/1");
            var reconciled = hands.reconcile(operator, resolution);
            assertEquals(ExecutionState.SUCCEEDED, reconciled.state());
            assertEquals(reconciled, hands.reconcile(operator, resolution));
            assertEquals(
                    DurableException.Code.FENCED,
                    assertThrows(
                                    DurableException.class,
                                    () ->
                                            hands.update(
                                                    original,
                                                    ExecutionResult.unknown("late owner")))
                            .code());
            assertEquals(
                    DurableException.Code.CONFLICT,
                    assertThrows(
                                    DurableException.class,
                                    () ->
                                            hands.reconcile(
                                                    operator,
                                                    new ExecutionReconciliation(
                                                            "audit-1",
                                                            completed,
                                                            "audit://changed")))
                            .code());
            var reopened = new TransactionalExecutionStore(records, "reconciliation");
            assertEquals(resolution, reopened.reconciliation(admitted, "audit-1").orElseThrow());
            assertTrue(reopened.claim(key, "replacement", Duration.ofSeconds(30)).isEmpty());
            var source = new ArrayList<Event>();
            while (!reopened.pendingEvents(key, 1).isEmpty()) {
                var event = reopened.pendingEvents(key, 1).get(0);
                source.add(event);
                queue.receive(event);
                reopened.published(List.of(event));
            }
            assertEquals(
                    List.of(ExecutionState.UNKNOWN, ExecutionState.SUCCEEDED),
                    source.stream().map(e -> e.result().state()).toList());
            assertEquals(ExecutionState.SUCCEEDED, source.get(source.size() - 1).result().state());
            assertEquals(
                    reconciled,
                    backend.execution(admitted.thread(), admitted.executionId()).result());
            assertEquals(reconciled, queue.query(admitted, null));
            assertTrue(
                    backend.events(admitted.session(), null, 100).events().stream()
                            .noneMatch(event -> event.type().equals("tool.output.gap")));
            var replacement =
                    backend.claim(admitted.thread(), "replacement-brain", Duration.ofSeconds(30))
                            .orElseThrow();
            var frame = backend.frame(replacement);
            backend.commit(
                    replacement,
                    new Commit(
                            "apply",
                            frame.turn().revision(),
                            DurableJson.value("applied-native"),
                            List.of(),
                            List.of(new AppliedResult(admitted.executionId(), null)),
                            List.of(),
                            List.of(),
                            TurnStatus.SUCCEEDED,
                            null,
                            reconciled.result(),
                            null));
            assertEquals(
                    TurnStatus.SUCCEEDED, backend.turn(admitted.thread(), brain.turnId()).status());
            assertTrue(backend.execution(admitted.thread(), admitted.executionId()).applied());
        }
    }

    @Test
    void reconciliationCannotTurnPendingWorkIntoAVerifiedEffect() {
        try (var records = open(directory.resolve("unstarted.db"))) {
            var store = new TransactionalExecutionStore(records);
            store.admit(request);
            var key = store.keys(null, 1).get(0);
            var work = store.claim(key, "operator", Duration.ofSeconds(30)).orElseThrow();
            var resolution = new ExecutionReconciliation("audit", completed, "audit://verified");
            assertEquals(
                    DurableException.Code.CONFLICT,
                    assertThrows(DurableException.class, () -> store.reconcile(work, resolution))
                            .code());
            assertTrue(store.reconciliation(request, "audit").isEmpty());
            assertEquals(ExecutionState.PENDING, store.query(request).state());
            assertThrows(
                    DurableException.class,
                    () ->
                            new ExecutionReconciliation(
                                    "audit",
                                    ExecutionResult.unknown("still unknown"),
                                    "audit://verified"));
            assertThrows(
                    DurableException.class,
                    () -> new ExecutionReconciliation("audit", completed, " "));
        }
    }

    @Test
    void protocolRejectsTamperedIdentityUnknownVersionsAndInvalidEvents() {
        var command = ExecutionMessages.command(Kind.EXECUTE, request);
        ExecutionMessages.validate(command);
        assertEquals(command, DurableJson.convert(DurableJson.value(command), Command.class));
        assertThrows(
                DurableException.class,
                () ->
                        ExecutionMessages.validate(
                                new Command(
                                        "v0",
                                        command.commandId(),
                                        command.requestDigest(),
                                        command.kind(),
                                        request)));
        assertThrows(
                DurableException.class,
                () ->
                        ExecutionMessages.validate(
                                new Command(
                                        command.version(),
                                        "wrong",
                                        command.requestDigest(),
                                        command.kind(),
                                        request)));
        var event = ExecutionMessages.event(request, 1, completed);
        ExecutionMessages.validate(event);
        assertEquals(event, DurableJson.convert(DurableJson.value(event), Event.class));
        assertThrows(
                DurableException.class,
                () -> ExecutionMessages.validate(ExecutionMessages.event(request, 0, completed)));
        assertThrows(
                DurableException.class,
                () ->
                        ExecutionMessages.validate(
                                ExecutionMessages.event(request, 1, ExecutionResult.missing())));
    }

    @Test
    void cancelBeforeExecuteLeavesPersistentTombstoneAndQueriesNeverAdmit() {
        Path file = directory.resolve("worker.db");
        try (var records = open(file)) {
            var store = new TransactionalExecutionStore(records);
            assertEquals(ExecutionState.NOT_FOUND, store.query(request).state());
            assertTrue(store.keys(null, 10).isEmpty());
            store.receive(ExecutionMessages.command(Kind.CANCEL, request));
        }
        try (var records = open(file)) {
            var store = new TransactionalExecutionStore(records);
            store.receive(ExecutionMessages.command(Kind.EXECUTE, request));
            store.receive(ExecutionMessages.command(Kind.EXECUTE, request));
            assertEquals(ExecutionState.CANCELLED, store.query(request).state());
            var key = store.keys(null, 10).get(0);
            assertTrue(store.claim(key, "worker", Duration.ofSeconds(1)).isEmpty());
            var events = store.pendingEvents(key, 16);
            assertEquals(ExecutionState.CANCELLED, events.get(events.size() - 1).result().state());
            store.published(events);
            assertTrue(store.pendingEvents(key, 16).isEmpty());
            var changed =
                    new ExecutionRequest(
                            request.executionId(),
                            request.thread(),
                            request.turnId(),
                            new ToolCall("call", "hands", "echo", DurableJson.value("changed")));
            assertThrows(
                    DurableException.class,
                    () -> store.receive(ExecutionMessages.command(Kind.EXECUTE, changed)));
        }
    }

    @Test
    void publicationReceiptCannotEraseNewOutcome() {
        try (var records = open(directory.resolve("worker.db"))) {
            var store = new TransactionalExecutionStore(records);
            store.receive(ExecutionMessages.command(Kind.EXECUTE, request));
            var key = store.keys(null, 10).get(0);
            var work = store.claim(key, "worker", Duration.ofSeconds(30)).orElseThrow();
            store.begin(work);
            store.update(work, ExecutionResult.unknown("Needs verification"));
            var pending = store.pendingEvents(key, 1).get(0);
            assertTrue(store.update(work, completed));
            var batch = store.pendingEvents(key, 100);
            assertEquals(List.of(pending, batch.get(1)), batch);
            store.published(List.of(batch.get(1)));
            assertEquals(batch, store.pendingEvents(key, 100));
            store.published(List.of(pending));
            var terminal = store.pendingEvents(key, 1).get(0);
            assertTrue(terminal.sequence() > pending.sequence());
            assertEquals(completed, terminal.result());
            store.published(List.of(terminal));
            assertTrue(store.pendingEvents(key, 1).isEmpty());
            assertTrue(store.claim(key, "other", Duration.ofSeconds(30)).isEmpty());
        }
    }

    @Test
    void terminalWriteReservesCommittedContiguousEventsAndSurvivesPublisherLoss() throws Exception {
        try (var records = open(directory.resolve("direct-outbox.db"))) {
            var received = new ArrayList<ClaimedPublication>();
            var observer = new TransactionalExecutionStore(records, "hands");
            var direct =
                    new OutboxDispatch(
                            2,
                            16,
                            Duration.ofMillis(100),
                            count -> {},
                            claim -> {
                                assertEquals(completed, observer.query(request));
                                assertEquals(
                                        observer.pendingEvents(claim.key(), 16),
                                        claim.publication().events());
                                received.add(claim);
                            },
                            key -> fail("submitted slot released by writer"));
            var store = new TransactionalExecutionStore(records, "hands", key -> {}, direct);
            var key = observer.receive(ExecutionMessages.command(Kind.EXECUTE, request)).key();
            var work = store.claim(key, "worker", Duration.ofSeconds(30)).orElseThrow();
            store.begin(work);
            assertTrue(store.update(work, completed));
            assertEquals(1, received.size());
            var first = received.get(0).publication();
            assertEquals(
                    List.of(1L),
                    first.events().stream().map(ExecutionMessages.Event::sequence).toList());
            Thread.sleep(160);
            var next = observer.claimPublication(key, 16, Duration.ofSeconds(30)).orElseThrow();
            assertEquals(first.events(), next.events());
            assertFalse(store.finishPublication(first, true));
            assertEquals(next.events(), observer.pendingEvents(key, 16));
            observer.finishPublication(next, true);
            assertTrue(observer.pendingEvents(key, 16).isEmpty());
        }
    }

    @Test
    void confirmationReservesTheTailFromAnotherWriterWithoutDiscovery() {
        try (var records = open(directory.resolve("outbox-continuation.db"))) {
            var received = new ArrayList<ClaimedPublication>();
            var returned = new AtomicInteger();
            var original =
                    new TransactionalExecutionStore(
                            records,
                            "hands",
                            key -> fail("discovery hint"),
                            new OutboxDispatch(
                                    2,
                                    1,
                                    Duration.ofSeconds(5),
                                    count -> {},
                                    received::add,
                                    returned::addAndGet));
            var other =
                    new TransactionalExecutionStore(
                            records,
                            "hands",
                            key -> fail("discovery hint"),
                            new OutboxDispatch(
                                    2,
                                    1,
                                    Duration.ofSeconds(5),
                                    count -> {},
                                    page -> fail("head already owned"),
                                    returned::addAndGet));
            var key = original.admitBatch(List.of(request, request)).get(0).received().key();
            var work = other.claim(key, "worker", Duration.ofSeconds(30)).orElseThrow();
            other.begin(work);
            original.update(work, ExecutionResult.unknown("Uncertain"));
            assertTrue(other.update(work, completed));
            assertEquals(1, returned.get());
            assertEquals(1, received.size());
            assertTrue(original.pendingPublications(8).isEmpty());
            var first = received.get(0).publication();
            var next =
                    original.finishAndContinue(
                                    List.of(new PublicationOutcome(first, true)),
                                    1,
                                    Duration.ofSeconds(30))
                            .get(0)
                            .orElseThrow();
            assertEquals(2L, next.events().get(0).sequence());
            assertEquals(completed, next.events().get(0).result());
            assertTrue(other.claimPublication(key, 1, Duration.ofSeconds(30)).isEmpty());
            assertEquals(
                    List.of(false, true),
                    original.renewPublications(
                            List.of(received.get(0), new ClaimedPublication(key, next)),
                            Duration.ofSeconds(30)));
            assertFalse(original.finishPublication(first, true));
            assertTrue(
                    original.finishAndContinue(
                                    List.of(new PublicationOutcome(next, true)),
                                    1,
                                    Duration.ofSeconds(30))
                            .get(0)
                            .isEmpty());
            assertTrue(other.pendingEvents(key, 8).isEmpty());
        }
    }

    @Test
    void rolledBackTerminalWriteReleasesLocalSlotWithoutPublishing() {
        try (var records = open(directory.resolve("direct-rollback.db"))) {
            var ledger = new TransactionalExecutionStore(records, "hands");
            var key = ledger.receive(ExecutionMessages.command(Kind.EXECUTE, request)).key();
            var work = ledger.claim(key, "worker", Duration.ofSeconds(30)).orElseThrow();
            ledger.begin(work);
            var broken = mock(RecordStore.class);
            doAnswer(
                            call -> {
                                Function<RecordStore.Transaction, Object> apply =
                                        call.getArgument(1);
                                return records.transaction(
                                        key,
                                        tx -> {
                                            apply.apply(tx);
                                            throw new IllegalStateException(
                                                    "rollback before commit");
                                        });
                            })
                    .when(broken)
                    .transaction(any(), any());
            var releases = new ArrayList<Integer>();
            var direct =
                    new OutboxDispatch(
                            2,
                            16,
                            Duration.ofSeconds(5),
                            count -> {},
                            item -> fail("uncommitted result dispatched"),
                            releases::add);
            var store = new TransactionalExecutionStore(broken, "hands", ignored -> {}, direct);
            assertThrows(IllegalStateException.class, () -> store.update(work, completed));
            assertEquals(List.of(1), releases);
            assertEquals(ExecutionState.PENDING, ledger.query(request).state());
            assertTrue(ledger.update(work, completed));
            assertEquals(
                    1,
                    ledger.claimPublication(key, 16, Duration.ofSeconds(30))
                            .orElseThrow()
                            .events()
                            .size());
        }
    }

    @Test
    void retriedWriteCannotDispatchAPageFromItsRolledBackAttempt() {
        try (var records = open(directory.resolve("outbox-retry.db"))) {
            var ledger = new TransactionalExecutionStore(records, "hands");
            var key = ledger.receive(ExecutionMessages.command(Kind.EXECUTE, request)).key();
            // The retry fixture below re-enters the store several times between claim and
            // update; under -T1C contention on windows-latest that span outlived the previous
            // 5s fixture lease and update was fenced with "Worker lease lost" (#4940, elapsed
            // 14.71s). 30s is the established deflake tier; the lease still expires well
            // before the test's own takeover cases, which use 100ms leases.
            var work = ledger.claim(key, "worker", Duration.ofSeconds(30)).orElseThrow();
            ledger.begin(work);
            ledger.update(work, ExecutionResult.unknown("Uncertain"));
            var retrying = mock(RecordStore.class);
            doAnswer(
                            call -> {
                                Function<RecordStore.Transaction, Object> change =
                                        call.getArgument(1);
                                assertThrows(
                                        IllegalStateException.class,
                                        () ->
                                                records.transaction(
                                                        key,
                                                        tx -> {
                                                            change.apply(tx);
                                                            throw new IllegalStateException(
                                                                    "serialization retry");
                                                        }));
                                assertTrue(
                                        ledger.claimPublication(key, 16, Duration.ofSeconds(30))
                                                .isPresent());
                                return records.transaction(key, change);
                            })
                    .when(retrying)
                    .transaction(any(), any());
            var releases = new ArrayList<Integer>();
            var direct =
                    new OutboxDispatch(
                            2,
                            16,
                            Duration.ofSeconds(5),
                            count -> {},
                            claim -> fail("page from rolled back transaction"),
                            releases::add);
            var store = new TransactionalExecutionStore(retrying, "hands", ignored -> {}, direct);
            assertTrue(store.update(work, completed));
            assertEquals(List.of(1), releases);
            assertEquals(completed, ledger.query(request));
            assertEquals(2, ledger.pendingEvents(key, 16).size());
        }
    }

    @Test
    void unconfirmedPublicationRemainsAvailableForTakeover() throws InterruptedException {
        try (var records = open(directory.resolve("takeover.db"))) {
            var store = new TransactionalExecutionStore(records);
            var key = store.receive(ExecutionMessages.command(Kind.EXECUTE, request)).key();
            var work = store.claim(key, "worker", Duration.ofSeconds(30)).orElseThrow();
            store.update(work, completed);
            var first = store.claimPublication(key, 16, Duration.ofMillis(100)).orElseThrow();
            Thread.sleep(160);
            var recovered = new TransactionalExecutionStore(records);
            var next = recovered.claimPublication(key, 16, Duration.ofSeconds(30)).orElseThrow();
            assertEquals(first.events(), next.events());
            assertFalse(store.finishPublication(first, true));
            assertFalse(store.finishPublication(next, true));
            assertTrue(store.pendingEvents(key, 16).isEmpty());
        }
    }

    @Test
    void orderedDeliveryRollsBackOnFailureAndCanBeRedeliveredAfterRestart() {
        Path file = directory.resolve("brain.db");
        var backend = mock(SessionBackend.class);
        doThrow(new IllegalStateException("Session storage unavailable"))
                .when(backend)
                .acceptExecutionEvent(any());
        try (var records = open(file)) {
            var executor =
                    singleQueue(
                            "hands",
                            records,
                            backend,
                            command -> fail("No send expected"),
                            Duration.ofSeconds(1));
            executor.startExecution(request);
            assertThrows(
                    IllegalStateException.class,
                    () -> executor.receive(ExecutionMessages.event(request, 1, completed)));
            assertEquals(ExecutionState.PENDING, executor.query(request, null).state());
        }
        var recovered = mock(SessionBackend.class);
        try (var records = open(file)) {
            var executor =
                    singleQueue(
                            "hands",
                            records,
                            recovered,
                            command -> fail("Terminal work resent"),
                            Duration.ofSeconds(1));
            assertEquals(ExecutionState.PENDING, executor.query(request, null).state());
            executor.receive(ExecutionMessages.event(request, 1, completed));
            verify(recovered, times(1))
                    .acceptExecutionEvent(ExecutionMessages.event(request, 1, completed));
            executor.receive(
                    ExecutionMessages.event(request, 1, completed)); // duplicate after lost ACK
            verify(recovered, times(1)).acceptExecutionEvent(any());
            assertEquals(completed, executor.query(request, null));
            assertThrows(
                    DurableException.class,
                    () ->
                            executor.receive(
                                    ExecutionMessages.event(
                                            request,
                                            1,
                                            new ExecutionResult(
                                                    ExecutionState.FAILED,
                                                    "execution",
                                                    null,
                                                    "changed"))));
            assertThrows(
                    DurableException.class,
                    () ->
                            executor.receive(
                                    ExecutionMessages.event(
                                            request,
                                            3,
                                            new ExecutionResult(
                                                    ExecutionState.FAILED,
                                                    "execution",
                                                    null,
                                                    "changed"))));
        }
    }

    @Test
    void aBusyRecoveryPublisherLeavesTheCandidateUnreservedForTheNextAvailableSender() {
        try (var records = open(directory.resolve("repair-capacity.db"))) {
            var backend = mock(SessionBackend.class);
            var sent = new ArrayList<Command>();
            var executor = singleQueue("hands", records, backend, sent::add, Duration.ofMinutes(1));
            executor.startExecution(request);
            executor.repairCommands(pending -> false, error -> fail(error));
            executor.tick(error -> fail(error));
            assertEquals(List.of(ExecutionMessages.command(Kind.EXECUTE, request)), sent);
            executor.cancel(request, null);
            executor.repairCancellations(pending -> false, error -> fail(error));
            executor.tick(error -> fail(error));
            assertEquals(
                    List.of(
                            ExecutionMessages.command(Kind.EXECUTE, request),
                            ExecutionMessages.command(Kind.CANCEL, request)),
                    sent);
        }
    }

    @Test
    void failedSendRetriesSameIdentityAcrossRestartUntilHandsResponds() throws Exception {
        Path file = directory.resolve("brain.db");
        var sent = new ArrayList<Command>();
        var failures = new AtomicInteger();
        try (var records = open(file)) {
            var executor =
                    singleQueue(
                            "hands",
                            records,
                            mock(SessionBackend.class),
                            command -> {
                                sent.add(command);
                                throw new IllegalStateException(
                                        "Broker accepted but response lost");
                            },
                            Duration.ofMillis(1));
            assertEquals(ExecutionState.NOT_FOUND, executor.query(request, null).state());
            executor.startExecution(request);
            executor.tick(error -> failures.incrementAndGet());
        }
        Thread.sleep(5);
        try (var records = open(file)) {
            var executor =
                    singleQueue(
                            "hands",
                            records,
                            mock(SessionBackend.class),
                            sent::add,
                            Duration.ofMillis(1));
            executor.tick(error -> fail(error));
            assertEquals(1, failures.get());
            assertEquals(2, sent.size());
            assertEquals(sent.get(0), sent.get(1));
            executor.receive(
                    ExecutionMessages.event(
                            request, 1, ExecutionResult.unknown("operation unavailable")));
            Thread.sleep(5);
            executor.tick(error -> fail(error));
            assertEquals(2, sent.size());
            executor.cancel(request, null);
            executor.tick(error -> fail(error));
            assertEquals(Kind.CANCEL, sent.get(2).kind());
        }
    }

    @Test
    void batchRetryKeepsTheFrozenEnvelopeAcrossBrainReplacement() throws Exception {
        var requests = sameAction();
        var expected = ExecutionMessages.batch(requests);
        var sent = new ArrayList<ExecuteBatch>();
        var file = directory.resolve("batch-restart.db");
        try (var records = open(file)) {
            var queue =
                    new QueuedExecutor(
                            "hands",
                            records,
                            mock(SessionBackend.class),
                            publication -> {
                                sent.add(publication.batch());
                                throw new IllegalStateException("Broker response lost");
                            },
                            command -> fail("Unexpected control"),
                            Duration.ofMillis(1),
                            Duration.ofMillis(1));
            queue.stageBatch(requests);
            queue.tick(
                    requests.get(0),
                    error -> assertEquals("Broker response lost", error.getMessage()));
        }
        Thread.sleep(5);
        try (var records = open(file)) {
            var queue =
                    new QueuedExecutor(
                            "hands",
                            records,
                            mock(SessionBackend.class),
                            publication -> sent.add(publication.batch()),
                            command -> fail("Unexpected control"),
                            Duration.ofMillis(1),
                            Duration.ofMillis(1));
            queue.stageBatch(List.of(requests.get(1), requests.get(0)));
            queue.tick(requests.get(1), error -> fail(error));
        }
        assertEquals(List.of(expected, expected), sent);
    }

    private List<ExecutionRequest> sameAction() {
        var origin = new RunStepRef("run", "step");
        var first =
                new ExecutionRequest(
                        request.executionId(),
                        request.thread(),
                        request.turnId(),
                        request.call().withOrigin(origin));
        var second =
                new ExecutionRequest(
                        "second",
                        request.thread(),
                        request.turnId(),
                        new ToolCall("call-2", "hands", "echo", request.call().arguments())
                                .withOrigin(origin));
        return List.of(first, second);
    }

    @Test
    void cancellationBeforePublicationKeepsTheSiblingDispatchAndSeparateControl() {
        var requests = sameAction();
        var first = requests.get(0);
        var second = requests.get(1);
        var batches = new ArrayList<ExecuteBatch>();
        var controls = new ArrayList<Command>();
        try (var records = open(directory.resolve("batch.db"))) {
            var queue =
                    new QueuedExecutor(
                            "hands",
                            records,
                            mock(SessionBackend.class),
                            publication -> batches.add(publication.batch()),
                            controls::add,
                            Duration.ofSeconds(30),
                            Duration.ofSeconds(30));
            queue.stageBatch(requests);
            queue.cancel(second, null);
            queue.tick(error -> fail(error));
            queue.stageBatch(requests);
            queue.tick(error -> fail(error));
            assertEquals(List.of(ExecutionMessages.batch(List.of(first))), batches);
            assertEquals(List.of(ExecutionMessages.command(Kind.CANCEL, second)), controls);
        }
    }

    @Test
    void confirmedDispatchWaitsForBrokerDeliveryAcrossRestart() throws Exception {
        var publications = new ArrayList<Publication>();
        var controls = new ArrayList<Command>();
        var file = directory.resolve("confirmed-dispatch.db");
        try (var records = open(file)) {
            var queue = confirmedQueue(records, publications, controls);
            queue.startExecution(request);
            queue.tick(error -> fail(error));
            assertEquals(1, publications.size());
            queue.acknowledge(publications.get(0).batch());
        }
        Thread.sleep(260);
        try (var records = open(file)) {
            var replacement = confirmedQueue(records, publications, controls);
            replacement.tick(error -> fail(error));
            assertEquals(1, publications.size());
            assertTrue(controls.isEmpty());
            replacement.receive(ExecutionMessages.event(request, 1, completed));
            assertEquals(completed, replacement.query(request, null));
        }
    }

    @Test
    void cancellationRetriesOnlyUntilBrokerConfirmationAcrossRestart() throws Exception {
        var sent = new ArrayList<Command>();
        var file = directory.resolve("cancel-confirmation.db");
        var cancel = ExecutionMessages.command(Kind.CANCEL, request);
        try (var records = open(file)) {
            var queue =
                    singleQueue(
                            "hands",
                            records,
                            mock(SessionBackend.class),
                            sent::add,
                            Duration.ofMillis(5));
            queue.cancel(request, null);
            queue.tick(error -> fail(error));
            assertEquals(List.of(cancel), sent);
        }
        Thread.sleep(15);
        try (var records = open(file)) {
            var queue =
                    singleQueue(
                            "hands",
                            records,
                            mock(SessionBackend.class),
                            sent::add,
                            Duration.ofMillis(5));
            queue.tick(error -> fail(error));
            assertEquals(List.of(cancel, cancel), sent);
            queue.acknowledgeCancellation(cancel);
        }
        Thread.sleep(15);
        try (var records = open(file)) {
            var queue =
                    singleQueue(
                            "hands",
                            records,
                            mock(SessionBackend.class),
                            sent::add,
                            Duration.ofMillis(5));
            queue.cancel(request, null);
            queue.tick(error -> fail(error));
            assertEquals(List.of(cancel, cancel), sent);
            assertEquals(ExecutionState.PENDING, queue.query(request, null).state());
        }
    }

    @Test
    void lateSendFailureDoesNotReleaseAnotherHostsPublication() {
        var publications = new ArrayList<Publication>();
        var controls = new ArrayList<Command>();
        var file = directory.resolve("publication-lease.db");
        var now = new AtomicLong(1_000);
        try (var database = open(file)) {
            var records = withTransactionClock(database, now);
            var first = confirmedQueue(records, publications, controls);
            first.startExecution(request);
            first.tick(request, error -> fail(error));
            assertEquals(1, publications.size());
            var original = publications.get(0);
            var replacement = confirmedQueue(records, publications, controls);
            now.set(original.deadline() - 1);
            replacement.tick(request, error -> fail(error));
            assertEquals(1, publications.size());

            now.set(original.deadline());
            replacement.tick(request, error -> fail(error));
            assertEquals(2, publications.size());
            var takeover = publications.get(1);
            assertEquals(original.batch(), takeover.batch());
            first.publicationFailed(original);
            now.set(takeover.deadline() - 1);
            replacement.tick(request, error -> fail(error));
            assertEquals(2, publications.size());

            now.set(takeover.deadline());
            replacement.tick(request, error -> fail(error));
            assertEquals(3, publications.size());
            assertEquals(original.batch(), publications.get(2).batch());
        }
    }

    private RecordStore withTransactionClock(RecordStore database, AtomicLong now) {
        var records = mock(RecordStore.class);
        doAnswer(
                        call -> {
                            String scope = call.getArgument(0);
                            Function<RecordStore.Transaction, Object> action = call.getArgument(1);
                            return database.transaction(
                                    scope,
                                    tx -> {
                                        var timed =
                                                mock(
                                                        RecordStore.Transaction.class,
                                                        delegatesTo(tx));
                                        doReturn(now.get()).when(timed).now();
                                        return action.apply(timed);
                                    });
                        })
                .when(records)
                .transaction(any(), any());
        return records;
    }

    private QueuedExecutor confirmedQueue(
            RecordStore records, List<Publication> publications, List<Command> controls) {
        var backend = mock(SessionBackend.class);
        stubDelivery(backend, records);
        return new QueuedExecutor(
                "hands",
                records,
                backend,
                publications::add,
                controls::add,
                Duration.ofMillis(5),
                Duration.ofMillis(250));
    }

    @Test
    void publicationIndexPrefersOlderUnconfirmedPublications() throws Exception {
        try (var records = open(directory.resolve("publication-order.db"))) {
            var store = new TransactionalExecutionStore(records);
            var sibling =
                    new ExecutionRequest(
                            "sibling", request.thread(), request.turnId(), request.call());
            String oldKey = store.receive(ExecutionMessages.command(Kind.EXECUTE, request)).key();
            store.update(
                    store.claim(oldKey, "worker", Duration.ofSeconds(30)).orElseThrow(), completed);
            Thread.sleep(30);
            String newKey = store.receive(ExecutionMessages.command(Kind.EXECUTE, sibling)).key();

            store.update(
                    store.claim(newKey, "worker", Duration.ofSeconds(30)).orElseThrow(), completed);
            assertEquals(oldKey, store.pendingPublications(1).get(0));
            var original = store.claimPublication(oldKey, 16, Duration.ofSeconds(30)).orElseThrow();
            assertFalse(store.finishPublication(original, true));

            assertEquals(newKey, store.pendingPublications(1).get(0));
            assertTrue(store.claimPublication(oldKey, 16, Duration.ofSeconds(30)).isEmpty());
            assertTrue(store.claimPublication(newKey, 16, Duration.ofSeconds(30)).isPresent());
        }
    }

    @Test
    void sessionAcceptanceFailureDoesNotBlockCancellationDelivery() {
        var backend = mock(SessionBackend.class);
        doThrow(new IllegalStateException("Session storage unavailable"))
                .when(backend)
                .acceptExecutionEvent(any());
        var sent = new ArrayList<Command>();
        var errors = new AtomicInteger();
        try (var records = open(directory.resolve("brain.db"))) {
            var executor = singleQueue("hands", records, backend, sent::add, Duration.ofSeconds(1));
            executor.startExecution(request);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            executor.receive(
                                    ExecutionMessages.event(
                                            request,
                                            1,
                                            new ExecutionResult(
                                                    ExecutionState.UNKNOWN,
                                                    "execution",
                                                    null,
                                                    null))));
            executor.cancel(request, null);
            executor.tick(error -> errors.incrementAndGet());
            assertEquals(0, errors.get());
            assertEquals(1, sent.size());
            assertEquals(Kind.CANCEL, sent.get(0).kind());
        }
    }

    @Test
    void displayEventsCannotBlockTerminalDeliveryOrEnterTheBrainLedger() {
        var backend = mock(SessionBackend.class);
        try (var records = open(directory.resolve("decisions.db"))) {
            var queue =
                    singleQueue("hands", records, backend, ignored -> {}, Duration.ofSeconds(1));
            queue.startExecution(request);
            var progress =
                    ExecutionMessages.event(
                            request,
                            1,
                            new ExecutionResult(ExecutionState.RUNNING, "execution", null, null));
            assertThrows(DurableException.class, () -> queue.receive(progress));
            queue.receive(ExecutionMessages.event(request, 1, completed));
            assertEquals(completed, queue.query(request, null));
            verify(backend, times(1)).acceptExecutionEvent(any());
        }
    }

    @Test
    void slowPublicationDoesNotSerializeAnotherThreadOnTheSameRoute() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try (var records = open(directory.resolve("publication.db"))) {
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var other =
                    new ExecutionRequest(
                            "other",
                            new ThreadKey(
                                    new SessionKey(request.session().namespace(), "other"), "main"),
                            request.turnId(),
                            request.call());
            var queue =
                    singleQueue(
                            "hands",
                            records,
                            mock(SessionBackend.class),
                            command -> {
                                if (!request.equals(command.request())) return;
                                started.countDown();
                                try {
                                    assertTrue(release.await(10, TimeUnit.SECONDS));
                                } catch (InterruptedException interrupted) {
                                    Thread.currentThread().interrupt();
                                    throw new AssertionError(interrupted);
                                }
                            },
                            Duration.ofSeconds(30));
            queue.startExecution(request);
            queue.startExecution(other);
            var slow = pool.submit(() -> queue.tick(request, error -> fail(error)));
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                pool.submit(() -> queue.tick(other, error -> fail(error))).get(3, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            slow.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void independentPoolsDoNotConsumeEachOthersLedgerOrAcceptUnsolicitedResults() {
        try (var records = open(directory.resolve("shared.db"))) {
            var a = new TransactionalExecutionStore(records, "hands");
            var b = new TransactionalExecutionStore(records, "browser");
            a.receive(ExecutionMessages.command(Kind.EXECUTE, request));
            assertEquals(1, a.keys(null, 10).size());
            assertTrue(b.keys(null, 10).isEmpty());
            var sent = new ArrayList<Command>();
            var browser =
                    singleQueue(
                            "browser",
                            records,
                            mock(SessionBackend.class),
                            sent::add,
                            Duration.ofSeconds(1));
            assertThrows(DurableException.class, () -> browser.startExecution(request));
            browser.tick(error -> fail(error));
            assertTrue(sent.isEmpty());
            var hands =
                    singleQueue(
                            "hands",
                            records,
                            mock(SessionBackend.class),
                            sent::add,
                            Duration.ofSeconds(1));
            assertThrows(
                    DurableException.class,
                    () -> hands.receive(ExecutionMessages.event(request, 1, completed)));
        }
    }
}
