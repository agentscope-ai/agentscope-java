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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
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
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.OutputPage;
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
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.store.RecordStore;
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
        return singleQueue(route, records, backend, send, retry, Duration.ofSeconds(30));
    }

    private static QueuedExecutor singleQueue(
            String route,
            RecordStore records,
            SessionBackend backend,
            Consumer<Command> send,
            Duration retry,
            Duration response) {
        return singleQueue(route, records, backend, send, retry, response, LiveEvents.none());
    }

    private static QueuedExecutor singleQueue(
            String route,
            RecordStore records,
            SessionBackend backend,
            Consumer<Command> send,
            Duration retry,
            Duration response,
            LiveEvents live) {
        if (mockingDetails(backend).isMock()) stubDelivery(backend, records);
        return new QueuedExecutor(
                route,
                records,
                backend,
                batch -> {
                    assertEquals(1, batch.requests().size());
                    send.accept(ExecutionMessages.command(Kind.EXECUTE, batch.requests().get(0)));
                },
                send,
                retry,
                response,
                live);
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
                                            if (event.output() != null) {
                                                String output =
                                                        "test-output:"
                                                                + event.request().executionId()
                                                                + ":";
                                                tx.put(
                                                        output + event.output().offset(),
                                                        DurableJson.value(event.output()));
                                                if (event.output().terminal())
                                                    tx.put(
                                                            output + event.output().nextOffset(),
                                                            DurableJson.value(
                                                                    new OutputPage(
                                                                            event.output()
                                                                                    .nextOffset(),
                                                                            event.output()
                                                                                    .nextOffset(),
                                                                            "",
                                                                            event.output()
                                                                                    .nextOffset(),
                                                                            true,
                                                                            null)));
                                            }
                                            accepted.add(event);
                                        }
                                        return new SessionBackend.ExecutionUpdate(accepted, null);
                                    });
                        })
                .when(backend)
                .acceptExecutionEvents(any(), any());
        doAnswer(
                        call -> {
                            ThreadKey thread = call.getArgument(0);
                            return records.snapshot(
                                    thread.storageKey(),
                                    tx ->
                                            DurableJson.convert(
                                                    tx.get(
                                                            "test-output:"
                                                                    + call.getArgument(2)
                                                                    + ":"
                                                                    + call.getArgument(3)),
                                                    OutputPage.class));
                        })
                .when(backend)
                .toolOutput(any(), any(), any(), anyLong());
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
            String stateKey = "queued:v5:" + DurableJson.hash("hands") + ":state:execution";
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

    @Test
    void verifiedUnknownOutcomeFlowsThroughTheOriginalOutboxAndResultApplication() {
        try (var records = open(directory.resolve("reconciliation.db"))) {
            var backend = new TransactionalSessionBackend(records);
            backend.create(
                    new SessionSpec(
                            request.session(),
                            new ThreadBinding("independent-harness", "v1", "1"),
                            DurableJson.value(null)));
            var turn = backend.submit(request.thread(), "input", DurableJson.value("input"));
            var brain =
                    backend.claim(request.thread(), "brain", Duration.ofSeconds(30)).orElseThrow();
            backend.commit(
                    brain,
                    new Commit(
                            "intent",
                            0,
                            DurableJson.value("native-private"),
                            List.of(request.call()),
                            List.of(),
                            List.of(),
                            List.of(),
                            TurnStatus.WAITING,
                            null,
                            null,
                            null));
            brain =
                    backend.claim(request.thread(), "dispatch", Duration.ofSeconds(30))
                            .orElseThrow();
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
            hands.begin(original, true);
            hands.appendOutput(original, new OutputPage(0, 3, "YWJj", 3, false, null));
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
            assertTrue(source.get(source.size() - 2).output().terminal());
            assertEquals(
                    "Output unavailable after external reconciliation",
                    source.get(source.size() - 2).output().gap());
            assertEquals(ExecutionState.SUCCEEDED, source.get(source.size() - 1).result().state());
            assertEquals(
                    reconciled,
                    backend.execution(admitted.thread(), admitted.executionId()).result());
            assertEquals(reconciled, queue.query(admitted, null));
            assertTrue(
                    backend.events(admitted.session(), null, 100).events().stream()
                            .anyMatch(event -> event.type().equals("tool.output.gap")));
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
                    TurnStatus.SUCCEEDED, backend.turn(admitted.thread(), turn.turnId()).status());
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
            assertThrows(
                    DurableException.class,
                    () -> store.receive(ExecutionMessages.command(Kind.QUERY, request)));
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
            store.published(store.pendingEvents(key, 1));
            assertEquals(
                    ExecutionState.CANCELLED, store.pendingEvents(key, 1).get(0).result().state());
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
    void publicationReceiptCannotEraseNewOutcomeAndQueryRepublishesWithoutReexecution() {
        try (var records = open(directory.resolve("worker.db"))) {
            var store = new TransactionalExecutionStore(records);
            store.receive(ExecutionMessages.command(Kind.EXECUTE, request));
            var key = store.keys(null, 10).get(0);
            var pending = store.pendingEvents(key, 1).get(0);
            var work = store.claim(key, "worker", Duration.ofSeconds(5)).orElseThrow();
            store.begin(work, false);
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
            store.receive(ExecutionMessages.command(Kind.QUERY, request, terminal.sequence() - 1));
            assertEquals(terminal, store.pendingEvents(key, 1).get(0));
            assertTrue(store.claim(key, "other", Duration.ofSeconds(5)).isEmpty());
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
    void failedSendRetriesSameIdentityAcrossRestartThenQueriesAcceptedWork() throws Exception {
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
                            Duration.ofMillis(1),
                            Duration.ofMillis(1));
            executor.tick(error -> fail(error));
            assertEquals(1, failures.get());
            assertEquals(2, sent.size());
            assertEquals(sent.get(0), sent.get(1));
            executor.receive(
                    ExecutionMessages.event(
                            request,
                            1,
                            new ExecutionResult(ExecutionState.RUNNING, "execution", null, null)));
            Thread.sleep(5);
            executor.tick(error -> fail(error));
            assertEquals(Kind.QUERY, sent.get(2).kind());
            executor.cancel(request, null);
            executor.tick(error -> fail(error));
            assertEquals(Kind.CANCEL, sent.get(3).kind());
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
                            batch -> {
                                sent.add(batch);
                                throw new IllegalStateException("Broker response lost");
                            },
                            command -> fail("Unexpected control"),
                            Duration.ofMillis(1),
                            Duration.ofSeconds(30),
                            LiveEvents.none());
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
                            sent::add,
                            command -> fail("Unexpected control"),
                            Duration.ofMillis(1),
                            Duration.ofSeconds(30),
                            LiveEvents.none());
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
                            batches::add,
                            controls::add,
                            Duration.ofSeconds(30),
                            Duration.ofSeconds(30),
                            LiveEvents.none());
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
    void progressWaitsForItsResponseDeadlineButAKnownSequenceGapQueriesImmediately() {
        var sent = new ArrayList<Command>();
        var running = new ExecutionResult(ExecutionState.RUNNING, "external", null, null);
        try (var records = open(directory.resolve("response.db"))) {
            var executor =
                    singleQueue(
                            "hands",
                            records,
                            mock(SessionBackend.class),
                            sent::add,
                            Duration.ofMillis(1),
                            Duration.ofMinutes(1));
            executor.startExecution(request);
            executor.tick(error -> fail(error));
            assertEquals(Kind.EXECUTE, sent.get(0).kind());
            executor.receive(ExecutionMessages.event(request, 1, running));
            executor.tick(error -> fail(error));
            assertEquals(1, sent.size());
            executor.receive(ExecutionMessages.event(request, 3, completed));
            executor.tick(error -> fail(error));
            assertEquals(Kind.QUERY, sent.get(1).kind());
            assertEquals(1, sent.get(1).afterSequence());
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
                                                    ExecutionState.RUNNING,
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
    void outOfOrderOutputWaitsForPrefixAndTerminalSealThenSurvivesRestart() throws Exception {
        Path file = directory.resolve("ordered.db");
        var backend = mock(SessionBackend.class);
        var sent = new ArrayList<Command>();
        var pending =
                ExecutionMessages.event(
                        request,
                        1,
                        new ExecutionResult(ExecutionState.RUNNING, "execution", null, null));
        var output =
                ExecutionMessages.event(
                        request, 2, null, new OutputPage(0, 3, "YWJj", 3, true, null));
        var terminal = ExecutionMessages.event(request, 3, completed);
        var previews = new ArrayList<LiveEvent>();
        var live = LiveEvents.local();
        try (var subscription = live.subscribe(previews::add);
                var records = open(file)) {
            var executor =
                    singleQueue(
                            "hands",
                            records,
                            backend,
                            sent::add,
                            Duration.ofSeconds(1),
                            Duration.ofSeconds(30),
                            live);
            executor.startExecution(request);
            executor.receive(terminal);
            executor.receive(output);
            assertTrue(previews.isEmpty());
            assertEquals(ExecutionState.PENDING, executor.query(request, null).state());
            verify(backend, times(0)).acceptExecutionEvent(any());
            executor.tick(error -> fail(error));
            assertEquals(Kind.QUERY, sent.get(0).kind());
            assertEquals(0, sent.get(0).afterSequence());
            executor.receive(pending);
            executor.receive(output);
            verify(backend, times(3)).acceptExecutionEvent(any());
            assertEquals(completed, executor.query(request, null));
            assertEquals(1, previews.size());
            assertEquals("tool.output.delta", previews.get(0).type());
            assertEquals("YWJj", previews.get(0).data().path("data").asText());
        }
        try (var records = open(file)) {
            var executor = singleQueue("hands", records, backend, sent::add, Duration.ofSeconds(1));
            assertEquals("YWJj", executor.output(request, 0).data());
            assertTrue(executor.output(request, 3).terminal());
            executor.tick(error -> fail(error));
            verify(backend, times(3)).acceptExecutionEvent(any());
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
