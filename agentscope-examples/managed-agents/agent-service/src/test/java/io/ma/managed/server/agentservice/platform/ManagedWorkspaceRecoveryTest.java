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
package io.ma.managed.server.agentservice.platform;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTurn;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolExecutionStatus;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.Executor;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionResources;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.agentservice.execution.PlatformTools;
import io.ma.managed.server.agentservice.execution.agentscope.AgentScopeExecution;
import io.ma.managed.server.agentservice.execution.agentscope.AgentScopeHarness;
import io.ma.managed.server.agentservice.execution.agentscope.ManagedAdmissions;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.web.auth.JwtService;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;

class ManagedWorkspaceRecoveryTest {
    private static final String READ = "workspace_read_file";
    private static final String WRITE = "workspace_write_file";
    private static final String WRITE_ID = "w".repeat(256);
    private static final String READ_ID = "read-note";
    private static final String PATH = "notes/result.txt";
    private static final String CONTENT = "first revision\n";
    private static final Map<String, Object> CREATE = Map.of("path", PATH, "content", CONTENT);
    private static final List<String> NAMESPACE = List.of("managed-workspace-files");
    private static final ThreadKey THREAD =
            ManagedProfileStore.primaryThread(ManagedProfile.key("tenant", "default", "workspace"));

    @TempDir Path directory;

    enum Cut {
        BEFORE_CAS,
        AFTER_CAS
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false", "true,false"})
    void modelRequestHonorsWorkspaceGrantsAcrossToolsets(boolean readFirst, boolean readEnabled) {
        var writer =
                DurableJson.parse(
                        """
                        {"type":"agent_toolset","defaultConfig":{"enabled":false},"configs":[
                         {"name":"workspace_write_file","enabled":true,"permissionPolicy":{"type":"always_ask"}}]}
                        """);
        var reader =
                DurableJson.parse(
                        """
                        {"type":"agent_toolset","mcpServerName":"second","defaultConfig":{"enabled":true},
                         "configs":[{"name":"workspace_read_file","enabled":%s}]}
                        """
                                .formatted(readEnabled));
        try (var host = open(null)) {
            var turn =
                    host.submit(
                            DurableJson.value(
                                    readFirst ? List.of(reader, writer) : List.of(writer, reader)));
            host.runtime.tick(THREAD);
            assertEquals(TurnStatus.WAITING, turn.status().status());
            assertEquals(
                    readEnabled
                            ? List.of("request_review", READ, WRITE)
                            : List.of("request_review", WRITE),
                    host.model.advertisedTools);
        }
    }

    @ParameterizedTest
    @EnumSource(Cut.class)
    void recoversDispatchedCreateOnTheOriginalManagedRun(Cut cut) {
        var loss = new StorageLoss(cut);
        String runId;
        JournalEvent dispatch;
        try (var first = open(loss)) {
            var turn = first.submit("always_allow");
            runId = turn.turnId();
            first.runtime.tick(THREAD);

            // Read the full live journal at the storage boundary, including entries newer than
            // the last checkpoint. Neither the original owner nor its local retry got a reply.
            assertNotNull(loss.journal, "The registered workspace writer must reach file CAS");
            dispatch = only(writeDispatches(loss.journal));
            assertEquals(runId, dispatch.turnId());
            assertEquals(WRITE_ID, dispatch.data().get("toolCallId"));
            assertEquals("safe", dispatch.data().get("replay"));
            assertEquals(CREATE, dispatch.data().get("arguments"));
            assertTrue(results(loss.journal, WRITE_ID).isEmpty());
            var pending = turn.getToolCall(WRITE_ID);
            assertEquals(ToolExecutionStatus.RUNNING, pending.status());
            assertFalse(pending.applied());
            assertEquals(dispatch.executionRunId(), pending.origin().runId());
        }

        try (var next = open(null)) {
            var turn = next.runtime.getSession(THREAD.session()).getTurn(runId);
            var before = next.fileHistory();
            if (cut == Cut.AFTER_CAS) {
                assertTrue(loss.position > 0);
                assertEquals(List.of(loss.position), before);
            } else {
                assertTrue(before.isEmpty());
            }
            var atRenewal = next.expirePolicyAndArrangeRenewal();
            next.finish(turn);
            assertEquals(before, atRenewal.get(), "Renew before replaying the file operation");

            assertEquals(runId, only(next.runtime.backend().snapshot(THREAD).turns()).turnId());
            var applied = turn.getToolCall(WRITE_ID);
            assertEquals(WRITE_ID, applied.callId());
            assertEquals(WRITE, applied.name());
            assertEquals(dispatch.executionRunId(), applied.origin().runId());
            assertEquals(ToolExecutionStatus.SUCCEEDED, applied.status());
            assertTrue(applied.applied());
            assertEquals(0, next.model.createProposals, "Recovery must use the original dispatch");

            var journal = next.checkpointJournal();
            assertEquals(List.of(dispatch), writeDispatches(journal));
            var write = success(only(results(journal, WRITE_ID)), WRITE);
            assertEquals(write, success(only(next.model.visibleWrites), WRITE));
            var version = write.required("version");
            assertTrue(version.isTextual() && !version.textValue().isBlank());
            var read = success(only(results(journal, READ_ID)), READ);
            assertTrue(read.required("found").booleanValue());
            assertEquals(CONTENT, read.required("content").textValue());
            assertEquals(version, read.required("version"));
            long position = only(next.fileHistory());
            assertTrue(position > 0);
            if (cut == Cut.AFTER_CAS) assertEquals(loss.position, position);
        }
    }

    @ParameterizedTest(name = "first workspace write, approval={0}")
    @ValueSource(booleans = {false, true})
    void firstWriteRequiresTheFrozenApproval(boolean approve) {
        String turnId;
        String gateId;
        try (var host = open(null)) {
            var turn = host.submit("always_ask");
            assertEquals(
                    ManagedProfile.Permission.ASK,
                    host.profiles.get(THREAD.session()).tool(WRITE).permission());
            host.runtime.tick(THREAD);
            assertAll(
                    "before the owner responds",
                    () -> assertEquals(TurnStatus.WAITING, turn.status().status()),
                    () -> assertEquals(List.of(), host.fileHistory(), "file history positions"),
                    () ->
                            assertEquals(
                                    0,
                                    writeDispatches(host.checkpointJournal()).size(),
                                    "write dispatches"));
            var gate = only(turn.answerableInteractions());
            assertEquals("confirmation", gate.kind());
            assertEquals(WRITE_ID, gate.requestId());
            assertEquals(WRITE, gate.call().required("name").asText());
            assertEquals(DurableJson.value(CREATE), gate.call().required("arguments"));

            turnId = turn.turnId();
            gateId = gate.id();
        }

        try (var host = open(null)) {
            var turn = host.runtime.getSession(THREAD.session()).getTurn(turnId);
            assertEquals(gateId, only(turn.answerableInteractions()).id());
            host.respond(turn, gateId, approve);
            host.finish(turn);
            var journal = host.checkpointJournal();
            var result = only(results(journal, WRITE_ID));
            var applied =
                    only(
                            host
                                    .runtime
                                    .backend()
                                    .events(THREAD.session(), null, 500)
                                    .events()
                                    .stream()
                                    .filter(event -> event.type().equals("confirmation.applied"))
                                    .toList());
            assertEquals(gateId, applied.data().required("interactionId").textValue());
            assertEquals(approve, applied.data().required("allowed").booleanValue());
            if (approve) {
                success(result, WRITE);
                assertEquals(1, writeDispatches(journal).size());
                assertEquals(1, host.fileHistory().size());
            } else {
                assertEquals(ToolResultState.DENIED, result.getState());
                assertTrue(writeDispatches(journal).isEmpty());
                assertTrue(host.fileHistory().isEmpty());
            }
        }
    }

    @Test
    void renewsTheOriginalCallersAuthorityBeforeAnApprovedWorkspaceWrite() {
        try (var host = open(null)) {
            var turn = host.submit("always_ask");
            host.runtime.tick(THREAD);
            var gate = only(turn.answerableInteractions());
            host.respond(turn, gate.id(), true);
            var atRenewal = host.expirePolicyAndArrangeRenewal();
            host.finish(turn);
            assertEquals(1, host.fileHistory().size());
            assertEquals(List.of(), atRenewal.get(), "Renew before writing the file");
        }
    }

    // Model the first host losing its connection on the file CAS. HarnessContext retries an
    // unavailable operation once. Both attempts lose the response and the context stops, fencing
    // subsequent journal commits. The replacement uses an unwrapped backend on the same DB.
    private static final class StorageLoss {
        final Cut cut;
        List<JournalEvent> journal;
        long position;

        StorageLoss(Cut cut) {
            this.cut = cut;
        }

        SessionBackend wrap(SessionBackend storage) {
            var endpoint = mock(SessionBackend.class, delegatesTo(storage));
            doAnswer(
                            invocation -> {
                                Lease lease = invocation.getArgument(0);
                                SessionResources.Request request = invocation.getArgument(1);
                                if (request.operation() != SessionResources.Operation.CAS
                                        || !NAMESPACE.equals(request.namespace())
                                        || !PATH.equals(request.key()))
                                    return storage.resource(lease, request);
                                if (journal == null) {
                                    if (cut == Cut.AFTER_CAS)
                                        position =
                                                storage.resource(lease, request)
                                                        .required("position")
                                                        .longValue();
                                    journal = decode(storage.journal(lease, 0, 1000));
                                }
                                throw new DurableException(
                                        DurableException.Code.UNAVAILABLE,
                                        "Lost file CAS connection");
                            })
                    .when(endpoint)
                    .resource(any(), any());
            return endpoint;
        }
    }

    private Host open(StorageLoss loss) {
        var records = JdbcRecordStore.sqlite(directory.resolve("workspace.db"));
        var platform = mock(PlatformTools.class);
        var storage =
                new TransactionalSessionBackend(
                        records,
                        new RecordObjectStore(records),
                        ManagedAdmissions.policy(platform::refreshPolicy));
        var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
        var model = new FileModel();
        var runtime =
                AgentScopeHarness.runtime(
                        loss == null ? storage : loss.wrap(storage),
                        profiles,
                        ignored -> model,
                        mock(Executor.class),
                        platform,
                        1,
                        LiveEvents.none());
        var jwt = new JwtService("fixture-signing-secret-of-at-least-thirty-two-bytes");
        String token = jwt.generate("owner", "owner", List.of("user"));
        var control = mock(ManagedControlPlane.class);
        when(control.account("userId", "owner", "Bearer " + token))
                .thenReturn(DurableJson.value(Map.of("username", "owner")));
        var sessions =
                new ManagedSessions(
                        new AgentScopeExecution(runtime),
                        records,
                        profiles,
                        new ManagedAdmissions(records, runtime, profiles),
                        mock(ManagedDefinitions.class),
                        control,
                        jwt,
                        new RecordObjectStore(records));
        var client =
                WebTestClient.bindToController(new ManagedSessionController(sessions))
                        .configureClient()
                        .defaultHeaders(headers -> headers.setBearerAuth(token))
                        .build();
        return new Host(records, profiles, runtime, model, platform, client);
    }

    private record Host(
            JdbcRecordStore records,
            ManagedProfileStore profiles,
            DurableRuntime runtime,
            FileModel model,
            PlatformTools platform,
            WebTestClient client)
            implements AutoCloseable {
        DurableTurn submit(String policy) {
            return submit(
                    DurableJson.parse(
                            """
                            [{"type":"agent_toolset","defaultConfig":{"enabled":false},"configs":[
                              {"name":"workspace_write_file","enabled":true,"permissionPolicy":{"type":"%s"}},
                              {"name":"workspace_read_file","enabled":true}]}]
                            """
                                    .formatted(policy)));
        }

        DurableTurn submit(JsonNode toolsets) {
            var definitions =
                    new ManagedDefinitions(
                            DurableJson.parse(
                                    """
                                    {"fixture":{"provider":"openai","api":"openai-completions","id":"fixture","credentialEnv":"MANAGED_MODEL_FIXTURE_KEY"}}
                                    """),
                            mock(ManagedMcpClients.class));
            var document =
                    (ObjectNode)
                            DurableJson.parse(
                                    """
                                    {"session":{"ownerId":"owner"},"collaborative":true,
                                     "agentSnapshot":{"name":"writer","model":"fixture","maxIters":5}}
                                    """);
            document.withObject("/agentSnapshot").set("tools", toolsets);
            var profile =
                    definitions.freeze("tenant", "default", THREAD.session().sessionId(), document);
            profiles.admit(profile, ManagedDurablePlatformTest.policy());
            var run =
                    command(
                            "create-note",
                            "submit",
                            Map.of(
                                    "input",
                                    "Create the note and read it back",
                                    "maxModelCalls",
                                    5));
            return runtime.getSession(THREAD.session()).getTurn(run.required("runId").textValue());
        }

        void respond(DurableTurn turn, String gateId, boolean approve) {
            command(
                    "owner-answer",
                    "respond",
                    Map.of("runId", turn.turnId(), "interactionId", gateId, "response", approve));
        }

        JsonNode command(String key, String operation, Map<String, Object> payload) {
            return DurableJson.parse(
                    client.post()
                            .uri("/v1/sessions/{id}/requests", THREAD.session().sessionId())
                            .header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(
                                    DurableJson.value(
                                                    Map.of(
                                                            "operation",
                                                            operation,
                                                            "payload",
                                                            payload))
                                            .toString())
                            .exchange()
                            .expectStatus()
                            .isOk()
                            .expectBody(String.class)
                            .returnResult()
                            .getResponseBody());
        }

        AtomicReference<List<Long>> expirePolicyAndArrangeRenewal() {
            var session = THREAD.session();
            var policy = profiles.policy(session);
            var atRenewal = new AtomicReference<List<Long>>();
            profiles.policy(
                    session,
                    DurableJson.hash(policy),
                    ((ObjectNode) policy.deepCopy()).put("valid_until", 1));
            doAnswer(
                            invocation -> {
                                atRenewal.set(fileHistory());
                                profiles.policy(
                                        session,
                                        DurableJson.hash(profiles.policy(session)),
                                        policy);
                                return null;
                            })
                    .when(platform)
                    .refreshPolicy(session);
            return atRenewal;
        }

        void finish(DurableTurn turn) {
            runtime.start();
            var outcome = turn.await(Duration.ofSeconds(45)).toCompletableFuture().join();
            assertEquals(TurnStatus.SUCCEEDED, outcome.status(), outcome::toString);
        }

        List<JournalEvent> checkpointJournal() {
            var backend = runtime.backend();
            var checkpoints = backend.checkpoints(THREAD, 0, 1000);
            assertFalse(checkpoints.isEmpty());
            long last = Long.parseLong(checkpoints.get(checkpoints.size() - 1).position());
            return decode(backend.checkpointJournal(THREAD, last, 0, 1000));
        }

        List<Long> fileHistory() {
            String prefix =
                    "thread-data:" + DurableJson.hash(THREAD.threadId()) + ":resource-history:";
            var rows = records.readParts(THREAD.storageKey(), prefix, null, 1000);
            assertTrue(rows.size() < 1000, "Expected the complete resource history");
            return rows.stream()
                    .map(RecordStore.Part::value)
                    .filter(
                            row ->
                                    DurableJson.value(NAMESPACE).equals(row.get("namespace"))
                                            && PATH.equals(row.required("key").textValue()))
                    .map(
                            row -> {
                                var version = row.required("version");
                                assertTrue(version.isIntegralNumber());
                                return version.longValue();
                            })
                    .toList();
        }

        @Override
        public void close() {
            try {
                runtime.close();
            } finally {
                records.close();
            }
        }
    }

    private static List<JournalEvent> decode(List<JsonNode> entries) {
        assertTrue(entries.size() < 1000, "Expected the complete journal");
        return entries.stream()
                .map(entry -> DurableJson.convert(entry, JournalEvent.class))
                .toList();
    }

    private static List<JournalEvent> writeDispatches(List<JournalEvent> journal) {
        return journal.stream()
                .filter(
                        event ->
                                "tool/dispatch".equals(event.type())
                                        && WRITE.equals(event.data().get("name")))
                .toList();
    }

    private static List<ToolResultBlock> results(List<JournalEvent> journal, String id) {
        return journal.stream()
                .filter(event -> "tool/result".equals(event.type()))
                .map(
                        event ->
                                JsonUtils.getJsonCodec()
                                        .convertValue(event.data().get("message"), Msg.class))
                .flatMap(message -> message.getContentBlocks(ToolResultBlock.class).stream())
                .filter(block -> id.equals(block.getId()))
                .toList();
    }

    private static <T> T only(List<T> items) {
        assertEquals(1, items.size(), items::toString);
        return items.get(0);
    }

    private static JsonNode success(ToolResultBlock result, String tool) {
        assertEquals(tool, result.getName());
        assertEquals(ToolResultState.SUCCESS, result.getState());
        var payload = DurableJson.parse(((TextBlock) only(result.getOutput())).getText());
        assertEquals(PATH, payload.required("path").textValue());
        return payload;
    }

    private static final class FileModel implements Model {
        volatile int createProposals;
        volatile List<String> advertisedTools = List.of();
        volatile List<ToolResultBlock> visibleWrites = List.of();

        @Override
        public String getModelName() {
            return "fixture";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            advertisedTools = tools.stream().map(ToolSchema::getName).sorted().toList();
            var results =
                    messages.stream()
                            .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                            .filter(block -> !block.isSuspended())
                            .toList();
            visibleWrites =
                    results.stream().filter(block -> WRITE_ID.equals(block.getId())).toList();
            ContentBlock next;
            if (results.stream()
                    .anyMatch(
                            block ->
                                    READ_ID.equals(block.getId())
                                            || block.getState() == ToolResultState.DENIED)) {
                next = TextBlock.builder().text("done").build();
            } else if (!visibleWrites.isEmpty()) {
                next =
                        ToolUseBlock.builder()
                                .id(READ_ID)
                                .name(READ)
                                .input(Map.of("path", PATH))
                                .build();
            } else {
                createProposals++;
                next = ToolUseBlock.builder().id(WRITE_ID).name(WRITE).input(CREATE).build();
            }
            return Flux.just(ChatResponse.builder().content(List.of(next)).build());
        }
    }
}
