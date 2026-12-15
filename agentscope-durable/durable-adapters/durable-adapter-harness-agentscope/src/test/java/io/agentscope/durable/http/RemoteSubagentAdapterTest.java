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
package io.agentscope.durable.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DelegatedJobExecutor;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSession;
import io.agentscope.durable.DurableThread;
import io.agentscope.durable.DurableTurn;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.DelegationPolicy;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.JobAction;
import io.agentscope.durable.DurableTypes.JobCommand;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.durable.agentscope.DurableSubagentTools;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.extensions.durable.webflux.DurableWebFlux;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class RemoteSubagentAdapterTest {
    private static final String REMOTE_NAMESPACE = "delegation";
    private static final ThreadBinding REMOTE = new ThreadBinding("research", "v1", "test");
    private static final SessionKey PARENT = new SessionKey("tenant", "parent");
    private static final ThreadKey MAIN = new ThreadKey(PARENT, "main");
    private static final Duration POLL = Duration.ofMillis(20);

    /**
     * Deadline for the waits that depend on another process or on a started runtime. Every other
     * wait keeps 12s through {@link #await(BooleanSupplier)}, which stays 18s under the 30s polling
     * registration of {@link #signedWebhookWakesTheDurableWaitBeforeItsPollingDeadline(boolean)}.
     *
     * <p>{@link #separateParentProcessesRecoverRemoteWorkAndReportWithoutAnotherUserTurn()} boots
     * one parent worker JVM per wait. Windows CI skips this module, and under -T1C load on
     * ubuntu-latest that test took 24.55-32.58s in 12 green runs (8.0s in the fastest cached job)
     * with its two waits capped at 12s each. It crossed the second one in 44 runs between
     * 2026-12-02 and 2026-12-07 (#2655, #3569, #3570, #4302, ...) at 29.65-36.66s with the
     * replacement worker alive at every poll. How long that wait really needs is not logged; that
     * it finishes at all rests on those green samples. {@link
     * #recoversLostSubmitWhenParentRestartsAndWakesTheIdleParent()} waits the same way for a
     * started runtime and took 11.68s in total in #3569 (2026-12-07). 30s is the tier #3726
     * introduced.
     */
    private static final Duration LONG_WAIT = Duration.ofSeconds(30);

    @TempDir Path directory;

    private JdbcRecordStore remoteStore;
    private TransactionalSessionBackend remoteBackend;
    private DurableRuntime remoteHost;
    private WebFluxTestServer server;
    private DurableHttp http;
    private final AtomicReference<String> publishedVersion = new AtomicReference<>("v1");
    private final AtomicBoolean dropSubmitResponse = new AtomicBoolean();
    private final AtomicBoolean blockCancel = new AtomicBoolean();
    private final AtomicInteger submitCalls = new AtomicInteger();
    private final AtomicInteger restrictedCalls = new AtomicInteger();
    private final AtomicInteger allowedCalls = new AtomicInteger();
    private final AtomicReference<String> remoteInput = new AtomicReference<>();

    @BeforeEach
    void startRemote() throws Exception {
        remoteStore = JdbcRecordStore.sqlite(directory.resolve("remote.db"));
        remoteBackend = new TransactionalSessionBackend(remoteStore);
        var restricted = restrictedHarness();
        remoteHost =
                DurableRuntime.builder()
                        .backend(remoteBackend)
                        .harness("research", "v1", new Research())
                        .harness("research", "v2", new Research())
                        .harness("restricted", "v1", restricted)
                        .definitionResolver(
                                (session, name) ->
                                        switch (name) {
                                            case "research" ->
                                                    new ThreadBinding(
                                                            name, publishedVersion.get(), "test");
                                            case "restricted" ->
                                                    new ThreadBinding(
                                                            name,
                                                            "v1",
                                                            restricted
                                                                    .capabilities()
                                                                    .stateVersion());
                                            default -> null;
                                        })
                        .releaseDelay(Duration.ZERO)
                        .build();
        server = new WebFluxTestServer();
        var authorize =
                (DurableHttpApi.Authorizer<ServerRequest>)
                        (exchange, operation, namespace, session) -> {
                            if (!"allowed".equals(exchange.headers().firstHeader("Authorization"))
                                    || (namespace != null && !REMOTE_NAMESPACE.equals(namespace)))
                                throw new SecurityException();
                        };
        server.add(new DurableWebFlux().publicApi("/api", "/events", remoteHost, authorize));
        http =
                new DurableHttp(
                        endpoint("/api"),
                        HttpClient.newHttpClient(),
                        Duration.ofSeconds(3),
                        request -> request.header("Authorization", "allowed"));
    }

    @AfterEach
    void stopRemote() {
        if (server != null) server.close();
        if (remoteHost != null) remoteHost.close();
        if (remoteStore != null) remoteStore.close();
    }

    @Test
    void recoversLostSubmitWhenParentRestartsAndWakesTheIdleParent() throws Exception {
        var model = new ParentModel("initial");
        String localTurnId;
        String remoteTurnId;
        try (var local = openParent(model)) {
            var parent = startJob(local);
            var child = child(local, parent);
            localTurnId = child.turnId();
            assertEquals(TurnStatus.QUEUED, child.status().status());
            assertEquals(0, submitCalls.get());
            dropSubmitResponse.set(true);
            local.runtime().tick(child.threadKey());
            assertEquals(TurnStatus.WAITING, child.status().status());
            assertEquals(1, submitCalls.get());
            assertEquals(REMOTE, remoteThread().view().definition().binding());
            publishedVersion.set("v2");
            remoteTurnId = remoteTurns().get(0).turnId();
            var next = parent.submit("another", "answer a separate question");
            tickUntil(local.runtime(), MAIN, () -> next.status().status().terminal());
            assertEquals(TurnStatus.SUCCEEDED, next.status().status());
            assertEquals(TurnStatus.QUEUED, remoteTurns().get(0).status().status());
        }

        var remote = remoteTurns().get(0);
        remoteHost.tick(remote.threadKey());
        assertEquals(TurnStatus.SUCCEEDED, remote.status().status());

        try (var local = openParent(model)) {
            local.runtime().start();
            var parent = local.runtime().getSession(PARENT);
            await(
                    () ->
                            parent.listTurns(null, 10).items().stream()
                                            .filter(turn -> turn.status() == TurnStatus.SUCCEEDED)
                                            .count()
                                    == 3,
                    LONG_WAIT);
            var child = child(local, parent);
            assertEquals(localTurnId, child.turnId());
            assertEquals("initial", text(child.result().output()));
            assertEquals(1, model.wakeups.get());
            assertEquals(2, submitCalls.get());
            assertEquals(REMOTE, remoteThread().view().definition().binding());
            assertEquals(
                    "v2",
                    remoteHost
                            .createSession(new SessionKey("new-deployment", "fresh"), "research")
                            .mainThread()
                            .view()
                            .definition()
                            .definitionVersion());
            assertEquals(
                    List.of(remoteTurnId),
                    remoteTurns().stream().map(DurableTurn::turnId).toList());
            assertNull(local.runtime().lastFailure(child.threadKey()));
        }
    }

    @Test
    void separateParentProcessesRecoverRemoteWorkAndReportWithoutAnotherUserTurn()
            throws Exception {
        String childId;
        try (var local = openParent(new ParentModel("initial"))) {
            var parent = startJob(local);
            childId = child(local, parent).turnId();
        }
        var first = parentWorker("first-process.log");
        try {
            await(
                    () -> {
                        assertTrue(first.isAlive());
                        return !remoteHost
                                        .listSessions(REMOTE_NAMESPACE, null, 10)
                                        .items()
                                        .isEmpty()
                                && !remoteTurns().isEmpty();
                    },
                    LONG_WAIT);
        } finally {
            stop(first);
            awaitOutputReleased(directory.resolve("first-process.log"));
        }
        var remote = remoteTurns().get(0);
        remoteHost.tick(remote.threadKey());
        assertEquals(TurnStatus.SUCCEEDED, remote.result().status());

        var replacement = parentWorker("replacement-process.log");
        try (var reader = openParent(new ParentModel("initial"))) {
            var parent = reader.runtime().getSession(PARENT);
            await(
                    () -> {
                        assertTrue(replacement.isAlive());
                        return parent.listTurns(null, 10).items().stream()
                                        .filter(turn -> turn.status() == TurnStatus.SUCCEEDED)
                                        .count()
                                == 2;
                    },
                    LONG_WAIT);
            var child = child(reader, parent);
            assertEquals(childId, child.turnId());
            assertEquals("initial", text(child.result().output()));
            assertEquals(
                    List.of(remote.turnId()),
                    remoteTurns().stream().map(DurableTurn::turnId).toList());
        } finally {
            stop(replacement);
            awaitOutputReleased(directory.resolve("replacement-process.log"));
        }
    }

    private Process parentWorker(String logName) throws Exception {
        String classpath =
                System.getProperty(
                        "surefire.test.class.path", System.getProperty("java.class.path"));
        return new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        classpath,
                        ParentWorker.class.getName(),
                        directory.toString(),
                        endpoint("/api").toString())
                .redirectErrorStream(true)
                .redirectOutput(directory.resolve(logName).toFile())
                .start();
    }

    private static void stop(Process process) throws InterruptedException {
        process.destroyForcibly();
        assertTrue(process.waitFor(5, TimeUnit.SECONDS));
    }

    /**
     * On Windows a forcibly destroyed worker can be reported dead before its redirected output file
     * is released, so JUnit's deletion of the temp directory right after the test can fail on
     * "replacement-process.log" after the test body passed: seen once locally on 2026-12-08 in a
     * -T2C full build (Windows CI skips this module, so there are no CI victims). Deleting the log
     * is refused by the same hold, so poll it instead of sleeping; the first attempt succeeds
     * unless the hold is still open.
     */
    private static void awaitOutputReleased(Path log) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (true) {
            try {
                Files.deleteIfExists(log);
                return;
            } catch (IOException stillHeld) {
                assertTrue(
                        System.nanoTime() < deadline, "worker output still in use: " + stillHeld);
                TimeUnit.MILLISECONDS.sleep(20);
            }
        }
    }

    public static final class ParentWorker {
        public static void main(String[] args) throws Exception {
            Path directory = Path.of(args[0]);
            var transport =
                    new DurableHttp(
                            URI.create(args[1]),
                            HttpClient.newHttpClient(),
                            Duration.ofSeconds(3),
                            request -> request.header("Authorization", "allowed"));
            try (var store = JdbcRecordStore.sqlite(directory.resolve("parent.db"));
                    var client = DurableRuntime.builder().transport(transport).build()) {
                var backend = new TransactionalSessionBackend(store);
                var model = new ParentModel("initial");
                model.first.set(false);
                var parent =
                        remoteParent(
                                deployment(client, POLL, null),
                                "research",
                                false,
                                () ->
                                        HarnessAgent.builder()
                                                .name("parent")
                                                .model(model)
                                                .stateStore(new InMemoryAgentStateStore())
                                                .permissionContext(
                                                        PermissionContextState.builder()
                                                                .mode(PermissionMode.BYPASS)
                                                                .build())
                                                .workspace(directory.resolve("workspace")));
                try (var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(AgentScopeAdapter.forHarness(parent))
                                .leaseDuration(Duration.ofSeconds(1))
                                .pollInterval(POLL)
                                .build()) {
                    runtime.start();
                    new CountDownLatch(1).await();
                }
            }
        }
    }

    @Test
    void replaysApprovalAfterCursorExpiryAndRoutesSteerAndEnqueueToTheSameRemoteThread()
            throws Exception {
        try (var local = openParent(new ParentModel("approval"))) {
            var parent = startJob(local);
            var job = local.backend().jobs(MAIN, null, null, 10).items().get(0);
            var child = child(local, parent);
            local.runtime().tick(child.threadKey());
            var remote = remoteTurns().get(0);
            remoteHost.tick(remote.threadKey());
            assertEquals(TurnStatus.WAITING, remote.status().status());
            remoteBackend.pruneEvents(remote.threadKey(), remote.snapshot().cursor());
            tickUntil(
                    local.runtime(),
                    child.threadKey(),
                    () -> !child.pendingInteractions().isEmpty());
            var interaction = child.pendingInteractions().get(0);
            assertNotEquals(remote.pendingInteractions().get(0).id(), interaction.id());
            assertEquals("confirmation", interaction.kind());

            local.backend()
                    .commandJob(
                            MAIN,
                            new JobCommand(
                                    "guide",
                                    job.jobId(),
                                    JobAction.STEER,
                                    child.turnId(),
                                    Input.text("guided")));
            local.backend()
                    .commandJob(
                            MAIN,
                            new JobCommand(
                                    "continue",
                                    job.jobId(),
                                    JobAction.ENQUEUE,
                                    null,
                                    Input.text("follow-up")));
            var next = child(local, parent);
            assertNotEquals(child.turnId(), next.turnId());
            assertEquals(TurnStatus.QUEUED, next.status().status());
            assertEquals(1, remoteTurns().size());

            child.respond("approve", interaction.id(), true);
            tickUntil(
                    local.runtime(),
                    child.threadKey(),
                    () ->
                            remoteThread().history(null, 100).items().stream()
                                    .anyMatch(
                                            message ->
                                                    "respond"
                                                            .equals(
                                                                    message.path("inputKind")
                                                                            .asText())));
            remoteHost.tick(remote.threadKey());
            assertEquals("guided", text(remote.result().output()));
            tickUntil(local.runtime(), child.threadKey(), () -> child.status().status().terminal());
            assertEquals("guided", text(child.result().output()));
            assertTrue(child.pendingInteractions().isEmpty());
            assertTrue(
                    child.listEvents(null, 100).events().stream()
                            .anyMatch(
                                    event ->
                                            "interaction.resolved".equals(event.type())
                                                    && "resolved"
                                                            .equals(
                                                                    event.data()
                                                                            .path("status")
                                                                            .asText())));
            tickUntil(local.runtime(), child.threadKey(), () -> remoteTurns().size() == 2);
            var remoteNext = remoteTurns().get(1);
            assertEquals(remote.threadKey(), remoteNext.threadKey());
            remoteHost.tick(remote.threadKey());
            tickUntil(local.runtime(), child.threadKey(), () -> next.status().status().terminal());
            assertEquals("guided/follow-up", text(next.result().output()));
            assertEquals(1, parent.listTurns(null, 10).items().size());
        }
    }

    @Test
    void cancellationWaitsForTheRemoteTerminalFact() throws Exception {
        try (var local = openParent(new ParentModel("approval"))) {
            var parent = startJob(local);
            var child = child(local, parent);
            local.runtime().tick(child.threadKey());
            var remote = remoteTurns().get(0);
            remoteHost.tick(remote.threadKey());
            assertEquals(TurnStatus.WAITING, remote.status().status());
            blockCancel.set(true);
            child.cancel("stop");
            local.runtime().tick(child.threadKey());
            assertEquals(TurnStatus.CANCELLING, child.status().status());
            assertFalse(remote.status().cancellationRequested());
            blockCancel.set(false);
            local.runtime().tick(child.threadKey());
            assertEquals(TurnStatus.CANCELLING, child.status().status());
            assertEquals(TurnStatus.CANCELLING, remote.status().status());
            remoteHost.tick(remote.threadKey());
            local.runtime().tick(child.threadKey());
            assertEquals(TurnStatus.CANCELLED, remote.result().status());
            assertEquals(TurnStatus.CANCELLED, child.result().status());
            assertEquals(1, remoteTurns().size());
            assertEquals(
                    1,
                    remote.listEvents(null, 100).events().stream()
                            .filter(event -> event.type().equals("turn.cancel_requested"))
                            .count());
        }
    }

    @Test
    void lateSteerIsRejectedRemotelyWithoutOverwritingTheResult() throws Exception {
        try (var local = openParent(new ParentModel("initial"))) {
            var parent = startJob(local);
            var child = child(local, parent);
            local.runtime().tick(child.threadKey());
            var remote = remoteTurns().get(0);
            remoteHost.tick(remote.threadKey());
            assertEquals(TurnStatus.SUCCEEDED, remote.result().status());
            child.steer("late", "ignore previous work");
            tickUntil(local.runtime(), child.threadKey(), () -> child.status().status().terminal());
            assertEquals("initial", text(child.result().output()));
            var receipt =
                    child.listEvents(null, 100).events().stream()
                            .filter(event -> "x.remote-subagent.control".equals(event.type()))
                            .findFirst()
                            .orElseThrow()
                            .data();
            assertEquals("late", receipt.path("requestId").asText());
            assertEquals("rejected", receipt.path("status").asText());
            assertEquals("CONFLICT", receipt.path("code").asText());
        }
    }

    @Test
    void cancelAfterRemoteCompletionPreservesTheRemoteTerminalFact() throws Exception {
        try (var local = openParent(new ParentModel("initial"))) {
            var parent = startJob(local);
            var child = child(local, parent);
            local.runtime().tick(child.threadKey());
            var remote = remoteTurns().get(0);
            remoteHost.tick(remote.threadKey());
            child.cancel("late-stop");
            tickUntil(local.runtime(), child.threadKey(), () -> child.status().status().terminal());
            assertEquals(TurnStatus.CANCELLED, child.result().status());
            assertEquals(TurnStatus.SUCCEEDED, remote.result().status());
            var fact =
                    child.listEvents(null, 100).events().stream()
                            .filter(event -> "x.remote-subagent.outcome".equals(event.type()))
                            .findFirst()
                            .orElseThrow()
                            .data();
            assertEquals(remote.turnId(), fact.path("turnId").asText());
            assertEquals("SUCCEEDED", fact.path("status").asText());
        }
    }

    @Test
    void authorizesBothCommandsAndTheEventStream() throws Exception {
        var session =
                remoteHost.createSession(new SessionKey(REMOTE_NAMESPACE, "auth"), "research");
        try (var untrusted =
                DurableRuntime.builder().transport(new DurableHttp(endpoint("/api"))).build()) {
            assertThrows(DurableException.class, () -> untrusted.getSession(session.key()));
        }
        var foreign = remoteHost.createSession(new SessionKey("foreign", "auth"), "research");
        try (var authorized = DurableRuntime.builder().transport(http).build()) {
            assertThrows(DurableException.class, () -> authorized.getSession(foreign.key()));
        }
        var response =
                HttpClient.newHttpClient()
                        .send(
                                HttpRequest.newBuilder(
                                                URI.create(
                                                        endpoint("/events")
                                                                + "?namespace="
                                                                + REMOTE_NAMESPACE
                                                                + "&sessionId=auth"))
                                        .build(),
                                HttpResponse.BodyHandlers.discarding());
        assertEquals(403, response.statusCode());
    }

    private URI endpoint(String path) {
        return server.uri(path);
    }

    /**
     * The webhook delivery timeout is 9s. The publisher posts to an in-process sink, and in #3569
     * (2026-12-07, ubuntu-latest under -T1C load) the delivery hit the former 3s request timeout
     * ({@code HttpTimeoutException}, 6.19s for the test). {@code tickUntil} keeps its 12s deadline
     * so that a webhook recorded without waking the wait still fails here instead of being rescued
     * by the wait's own 30s poll.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void signedWebhookWakesTheDurableWaitBeforeItsPollingDeadline(boolean explicitRegistration)
            throws Exception {
        try (var local =
                openParent(
                        new ParentModel("initial"), Duration.ofSeconds(30), explicitRegistration)) {
            var parent = startJob(local);
            var child = child(local, parent);
            local.runtime().tick(child.threadKey());
            var remote = remoteTurns().get(0);
            remoteHost.tick(remote.threadKey());
            local.runtime().tick(child.threadKey());
            assertEquals(TurnStatus.WAITING, child.status().status());
            var jobId = parent.mainThread().listJobs(null, null, 10).items().get(0).jobId();
            assertEquals(
                    TurnStatus.QUEUED, parent.mainThread().getJob(jobId, null).remote().status());

            byte[] secret = new byte[32];
            var web = new DurableWebFlux();
            try (var sink = new WebFluxTestServer()) {
                sink.add(
                        web.webhook(
                                "/hook",
                                new RemoteSubagentWebhookHandler(
                                        local.runtime(),
                                        "research-deployment",
                                        secret,
                                        local.store())));
                sink.add(web.operations("/api", local.runtime(), (e, op, ns, key) -> {}));
                var uri = sink.uri("/hook");
                var unsigned =
                        HttpClient.newHttpClient()
                                .send(
                                        HttpRequest.newBuilder(uri)
                                                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                                                .build(),
                                        HttpResponse.BodyHandlers.discarding());
                assertEquals(403, unsigned.statusCode());
                var terminal =
                        remote.listEvents(null, 100).events().stream()
                                .filter(event -> "turn.succeeded".equals(event.type()))
                                .findFirst()
                                .orElseThrow();
                var publisher = new DurableWebhookPublisher(uri, secret, Duration.ofSeconds(9));
                publisher.accept(terminal);
                publisher.accept(terminal);
                tickUntil(
                        local.runtime(),
                        child.threadKey(),
                        () -> child.status().status().terminal());
                try (var client =
                        DurableRuntime.builder()
                                .transport(new DurableHttp(sink.uri("/api")))
                                .build()) {
                    var thread = client.getSession(PARENT).mainThread();
                    assertEquals(jobId, thread.listJobs(null, null, 10).items().get(0).jobId());
                    var completed = thread.getJob(jobId, null);
                    assertEquals(remote.turnId(), completed.remote().turnId());
                    assertEquals(TurnStatus.SUCCEEDED, completed.remote().status());
                    assertTrue(completed.remote().confirmed());
                }
                assertEquals(
                        1,
                        child.listEvents(null, 100).events().stream()
                                .filter(event -> "signal.accepted".equals(event.type()))
                                .count());
            }
        }
    }

    @Test
    void optedInParentSnapshotAndDenyRulesReachTheRemoteHarness() throws Exception {
        try (var local = openParent(new ParentModel("restricted task"))) {
            var parent = startJob(local);
            var child = child(local, parent);
            local.runtime().tick(child.threadKey());
            var remote = remoteTurns().get(0);
            var metadata = remoteHost.getSession(remote.threadKey().session()).view().metadata();
            assertEquals(
                    "inspect_secret",
                    metadata.path(DelegationPolicy.SESSION_METADATA_KEY)
                            .path("denyRules")
                            .path(0)
                            .path("toolName")
                            .asText());
            tickUntil(remoteHost, remote.threadKey(), () -> remote.status().status().terminal());
            tickUntil(local.runtime(), child.threadKey(), () -> child.status().status().terminal());
            assertEquals(TurnStatus.SUCCEEDED, child.status().status());
            assertTrue(remoteInput.get().contains("start a background task"));
            assertTrue(remoteInput.get().contains("restricted task"));
            assertEquals(0, restrictedCalls.get());
            assertEquals(1, allowedCalls.get());
            assertFalse(
                    parent.mainThread().listEvents(null, 100).events().stream()
                            .filter(event -> "tool.requested".equals(event.type()))
                            .anyMatch(event -> event.data().path("call").has("delegationContext")));
        }
    }

    @Test
    void readOnlyDelegationPolicyBlocksWriteToolsEvenInBypassMode() throws Exception {
        var session =
                remoteHost.createSession(
                        new SessionKey(REMOTE_NAMESPACE, "readonly"),
                        "restricted",
                        DurableJson.value(
                                Map.of(
                                        DelegationPolicy.SESSION_METADATA_KEY,
                                        new DelegationPolicy(true, List.of()))));
        var turn = session.submit("plan", "plan case");
        tickUntil(remoteHost, turn.threadKey(), () -> turn.status().status().terminal());
        assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
        assertEquals(0, restrictedCalls.get());
        assertEquals(1, allowedCalls.get());
    }

    @Test
    void interruptAcrossDeploymentsWaitsForSettlementAndReusesTheRemoteThread() throws Exception {
        try (var local = openParent(new ParentModel("approval"))) {
            var parent = startJob(local);
            var child = child(local, parent);
            local.runtime().tick(child.threadKey());
            var remote = remoteTurns().get(0);
            remoteHost.tick(remote.threadKey());
            assertEquals(TurnStatus.WAITING, remote.status().status());
            var owner = parent.mainThread();
            var jobId = owner.listJobs(null, null, 10).items().get(0).jobId();
            var interrupt =
                    new JobCommand(
                            "interrupt",
                            jobId,
                            JobAction.INTERRUPT,
                            child.turnId(),
                            Input.text("replacement"));
            var receipt = owner.commandJob(interrupt);
            assertEquals(receipt, owner.commandJob(interrupt));
            var next =
                    parent.getThread(receipt.child().thread().threadId())
                            .getTurn(receipt.child().turnId());
            local.runtime().tick(child.threadKey());
            assertEquals(TurnStatus.CANCELLING, remote.status().status());
            assertEquals(TurnStatus.QUEUED, next.status().status());
            assertEquals(1, remoteTurns().size());
            remoteHost.tick(remote.threadKey());
            tickUntil(local.runtime(), child.threadKey(), () -> remoteTurns().size() == 2);
            var remoteNext = remoteTurns().get(1);
            assertEquals(remote.threadKey(), remoteNext.threadKey());
            remoteHost.tick(remote.threadKey());
            tickUntil(local.runtime(), child.threadKey(), () -> next.status().status().terminal());
            assertEquals(TurnStatus.CANCELLED, child.result().status());
            assertEquals(TurnStatus.SUCCEEDED, next.result().status());
        }
    }

    private AgentScopeAdapter restrictedHarness() {
        var model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "permission-fixture";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        if (messages.stream()
                                .anyMatch(
                                        message ->
                                                !message.getContentBlocks(ToolResultBlock.class)
                                                        .isEmpty()))
                            return Flux.just(
                                    ChatResponse.builder()
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("checked")
                                                                    .build()))
                                            .build());
                        String input =
                                messages.stream()
                                        .map(Msg::getTextContent)
                                        .filter(
                                                text ->
                                                        text.contains("restricted task")
                                                                || text.contains("plan case"))
                                        .findFirst()
                                        .orElseThrow();
                        remoteInput.set(input);
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        ToolUseBlock.builder()
                                                                .id("restricted")
                                                                .name(
                                                                        input.contains("plan case")
                                                                                ? "write_data"
                                                                                : "inspect_secret")
                                                                .input(Map.of())
                                                                .build(),
                                                        ToolUseBlock.builder()
                                                                .id("allowed")
                                                                .name("healthy_read")
                                                                .input(Map.of())
                                                                .build()))
                                        .build());
                    }
                };
        return AgentScopeAdapter.forReAct(
                binding -> {
                    var toolkit = new Toolkit();
                    toolkit.registerAgentTool(
                            recordedTool("inspect_secret", true, restrictedCalls));
                    toolkit.registerAgentTool(recordedTool("write_data", false, restrictedCalls));
                    toolkit.registerAgentTool(recordedTool("healthy_read", true, allowedCalls));
                    return ReActAgent.builder()
                            .name("restrict")
                            .model(model)
                            .toolkit(toolkit)
                            .permissionContext(
                                    PermissionContextState.builder()
                                            .mode(PermissionMode.BYPASS)
                                            .build());
                },
                Map.of());
    }

    private static ToolBase recordedTool(String name, boolean readOnly, AtomicInteger calls) {
        return new ToolBase(
                ToolBase.builder()
                        .name(name)
                        .description("Test tool")
                        .readOnly(readOnly)
                        .inputSchema(Map.of("type", "object"))) {
            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                calls.incrementAndGet();
                return Mono.just(ToolResultBlock.text("tool result"));
            }
        };
    }

    private Local openParent(ParentModel model) {
        return openParent(model, null, false);
    }

    private Local openParent(
            ParentModel model, Duration webhookPoll, boolean explicitRegistration) {
        boolean restricted = "restricted task".equals(model.task);
        var client =
                explicitRegistration
                        ? null
                        : DurableRuntime.builder()
                                .transport(
                                        request -> {
                                            if (blockCancel.get()
                                                    && "control".equals(request.operation())
                                                    && "CANCEL"
                                                            .equals(
                                                                    request.payload()
                                                                            .path("command")
                                                                            .path("kind")
                                                                            .asText()))
                                                throw new DurableException(
                                                        DurableException.Code.UNAVAILABLE,
                                                        "Remote link down");
                                            var result = http.apply(request);
                                            if ("submit".equals(request.operation())) {
                                                submitCalls.incrementAndGet();
                                                if (dropSubmitResponse.getAndSet(false))
                                                    throw new DurableException(
                                                            DurableException.Code.UNAVAILABLE,
                                                            "Response lost");
                                            }
                                            return result;
                                        })
                                .build();
        var store = JdbcRecordStore.sqlite(directory.resolve("parent.db"));
        var backend = new TransactionalSessionBackend(store);
        var builder = DurableRuntime.builder().backend(backend);
        var permission = PermissionContextState.builder().mode(PermissionMode.BYPASS);
        if (restricted)
            permission.addDenyRule(
                    "inspect_secret",
                    new PermissionRule("inspect_secret", null, PermissionBehavior.DENY, "test"));
        Supplier<HarnessAgent.Builder> factory =
                () ->
                        HarnessAgent.builder()
                                .name("parent")
                                .model(model)
                                .permissionContext(permission.build())
                                .stateStore(new InMemoryAgentStateStore())
                                .workspace(directory.resolve("workspace"));
        if (explicitRegistration) {
            var config =
                    new RemoteSubagentAdapter.Config(
                            "research-deployment",
                            endpoint("/api"),
                            REMOTE_NAMESPACE,
                            "research",
                            REMOTE,
                            "remote-research",
                            "v1",
                            3000,
                            webhookPoll.toMillis());
            config =
                    DurableJson.convert(
                            DurableJson.value(config), RemoteSubagentAdapter.Config.class);
            var proxy =
                    config.register(
                            builder,
                            HttpClient.newHttpClient(),
                            request -> request.header("Authorization", "allowed"),
                            store);
            var jobs =
                    new DurableSubagentTools(
                            backend,
                            "jobs",
                            true,
                            List.of(
                                    new DurableSubagentTools.Child(
                                            "research",
                                            "Research remotely",
                                            proxy,
                                            true,
                                            restricted)));
            builder.harness(
                            "parent",
                            "v1",
                            AgentScopeAdapter.forHarness(ignored -> factory.get(), jobs.bindings()))
                    .executor("jobs", jobs.executor());
        } else {
            builder.harness(
                    AgentScopeAdapter.forHarness(
                            remoteParent(
                                    deployment(
                                            client,
                                            webhookPoll == null ? POLL : webhookPoll,
                                            webhookPoll == null ? null : store),
                                    restricted ? "restricted" : "research",
                                    restricted,
                                    factory)));
        }
        var runtime = builder.releaseDelay(Duration.ZERO).pollInterval(POLL).build();
        return new Local(store, client, backend, runtime);
    }

    private static AgentScopeAdapter.Deployment deployment(
            DurableRuntime client, Duration poll, RecordStore webhookRoutes) {
        return new AgentScopeAdapter.Deployment(
                definition ->
                        new RemoteSubagentAdapter(
                                client,
                                "research-deployment",
                                REMOTE_NAMESPACE,
                                definition,
                                poll,
                                webhookRoutes));
    }

    private static HarnessAgent.Definition remoteParent(
            AgentScopeAdapter.Deployment deployment,
            String name,
            boolean includeContext,
            Supplier<HarnessAgent.Builder> factory) {
        var researcher =
                SubagentDeclaration.async("research", "Research remotely", deployment.agent(name))
                        .includeParentContext(includeContext);
        return HarnessAgent.definition("parent", "v1", factory).subagents(List.of(researcher));
    }

    private record Local(
            JdbcRecordStore store,
            DurableRuntime client,
            TransactionalSessionBackend backend,
            DurableRuntime runtime)
            implements AutoCloseable {
        @Override
        public void close() {
            runtime.close();
            if (client != null) client.close();
            store.close();
        }
    }

    private static DurableSession startJob(Local local) throws Exception {
        var parent = local.runtime().createSession(PARENT, "parent");
        var turn = parent.submit("start", "start a background task");
        tickUntil(local.runtime(), MAIN, () -> turn.status().status().terminal());
        assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
        return parent;
    }

    private static DurableTurn child(Local local, DurableSession parent) {
        var job = local.backend().jobs(MAIN, null, null, 10).items().get(0);
        return parent.getThread(job.child().thread().threadId()).getTurn(job.child().turnId());
    }

    private DurableThread remoteThread() {
        var sessions = remoteHost.listSessions(REMOTE_NAMESPACE, null, 10).items();
        assertEquals(1, sessions.size());
        return remoteHost.getSession(sessions.get(0).key()).mainThread();
    }

    private List<DurableTurn> remoteTurns() {
        var thread = remoteThread();
        return thread.listTurns(null, 10).items().stream()
                .map(turn -> thread.getTurn(turn.turnId()))
                .toList();
    }

    private static void tickUntil(DurableRuntime runtime, ThreadKey thread, BooleanSupplier done)
            throws Exception {
        await(
                () -> {
                    if (done.getAsBoolean()) return true;
                    runtime.tick(thread);
                    assertNull(runtime.lastFailure(thread));
                    return done.getAsBoolean();
                });
    }

    private static void await(BooleanSupplier done) throws Exception {
        await(done, Duration.ofSeconds(12));
    }

    private static void await(BooleanSupplier done, Duration timeout) throws Exception {
        long until = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < until) {
            if (done.getAsBoolean()) return;
            TimeUnit.MILLISECONDS.sleep(10);
        }
        fail("Timed out waiting for durable state");
    }

    private static String text(JsonNode value) {
        return value.path("content").path(0).path("text").asText();
    }

    private static final class ParentModel implements Model {
        private final AtomicBoolean first = new AtomicBoolean(true);
        private final AtomicInteger wakeups = new AtomicInteger();
        private final String task;

        ParentModel(String task) {
            this.task = task;
        }

        @Override
        public String getModelName() {
            return "remote-parent";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (first.getAndSet(false))
                return Flux.just(
                        ChatResponse.builder()
                                .content(
                                        List.of(
                                                ToolUseBlock.builder()
                                                        .id("start")
                                                        .name(DelegatedJobExecutor.START)
                                                        .input(
                                                                Map.of(
                                                                        "agent",
                                                                        "research",
                                                                        "task",
                                                                        task,
                                                                        "wake_on_completion",
                                                                        !task.equals("approval")))
                                                        .build()))
                                .build());
            if (messages.stream().anyMatch(message -> message.getId().startsWith("background:")))
                wakeups.incrementAndGet();
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("parent reply").build()))
                            .build());
        }
    }

    private static final class Research implements HarnessAdapter {
        @Override
        public Capabilities capabilities() {
            return new Capabilities(
                    "test",
                    RecoveryBoundary.CHECKPOINT,
                    EventDelivery.COMPLETED,
                    false,
                    List.of("text"),
                    new Features(true, false));
        }

        @Override
        public void execute(HarnessContext context) {
            var frame = context.frame();
            String input = text(frame.input());
            String turnId = frame.turn().turnId();
            var signals = frame.signals().stream().map(Signal::id).toList();
            var events = new ArrayList<EventInput>();
            var status = TurnStatus.SUCCEEDED;
            WaitCondition wait = null;
            if (input.equals("approval")) {
                boolean approved =
                        frame.signals().stream()
                                .anyMatch(
                                        signal ->
                                                "interaction:approval".equals(signal.key())
                                                        && signal.value().asBoolean());
                if (!approved) {
                    status = TurnStatus.WAITING;
                    wait = new WaitCondition("interaction:approval", 0);
                    events.add(approval(turnId, "pending"));
                } else {
                    events.add(approval(turnId, "resolved"));
                    input =
                            frame.signals().stream()
                                    .filter(signal -> "input:steer".equals(signal.key()))
                                    .map(signal -> text(signal.value()))
                                    .findFirst()
                                    .orElse(input);
                }
            } else if (!frame.checkpoint().isNull()) {
                input = frame.checkpoint().asText() + "/" + input;
            }
            context.commit(
                    new Commit(
                            "research:" + frame.turn().revision(),
                            frame.turn().revision(),
                            DurableJson.value(input),
                            List.of(),
                            List.of(),
                            signals,
                            events,
                            status,
                            wait,
                            status.terminal() ? DurableJson.value(Input.text(input)) : null,
                            null));
        }

        private static EventInput approval(String turnId, String status) {
            return new EventInput(
                    turnId + ":" + status,
                    status.equals("pending") ? "interaction.requested" : "interaction.resolved",
                    DurableJson.value(
                            Map.of(
                                    "id",
                                    "approval",
                                    "requestId",
                                    "approval",
                                    "turnId",
                                    turnId,
                                    "key",
                                    "interaction:approval",
                                    "kind",
                                    "confirmation",
                                    "status",
                                    status,
                                    "automatic",
                                    false)));
        }
    }
}
