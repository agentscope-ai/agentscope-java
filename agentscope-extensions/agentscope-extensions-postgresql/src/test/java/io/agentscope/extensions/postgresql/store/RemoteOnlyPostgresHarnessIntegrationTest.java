/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.postgresql.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.journal.AtomicThreadJournal;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.postgresql.state.PostgresAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.journal.StoreJournalStorage;
import io.agentscope.harness.agent.journal.WorkspaceThreadJournalStore;
import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import reactor.core.publisher.Flux;

@EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_POSTGRES_URL", matches = ".+")
class RemoteOnlyPostgresHarnessIntegrationTest {
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String FIRST_REQUEST = "previous request from replica A";
    private static final String FIRST_REPLY = "ok";
    private static final String ORDINARY_FILE = "notes/a.md";
    private static final String REMOTE_PERSONA = "persona-provisioned-in-postgres";
    private static final String INTERRUPTED_REPLY = "reply from the interrupted round";
    private static final Pattern JOURNAL_CUT =
            Pattern.compile("(?m)^BEFORE_HEAD_CAS (\\d+) (\\d+)\\R");
    // The recovery case is portable; the read-only cwd assertion uses POSIX permissions.
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    @TempDir Path temp;
    private String schema;

    @BeforeEach
    void createStore() {
        schema = "remote_harness_" + UUID.randomUUID().toString().replace("-", "");
        PostgresBaseStore.builder(dataSource()).schemaName(schema).initializeSchema(true).build();
    }

    @AfterEach
    void dropStore() throws Exception {
        try (var connection = dataSource().getConnection();
                var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void resumesConversationAndOrdinaryFilesFromNewProcess() throws Exception {
        runReplica("write");
        runReplica("resume");
        runReplica("confirm-delete");
    }

    @Test
    void acknowledgedFileWriteSurvivesDeathBeforeJournalHeadAdvances() throws Exception {
        runReplica("write");
        long visibleSeq = runReplica("crash");
        runReplica("inspect-crash", Long.toString(visibleSeq));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void persistsWithLongSessionIdAndConfiguredSnapshotStore(boolean journalEnabled) {
        var postgres = PostgresBaseStore.builder(dataSource()).schemaName(schema).build();
        var snapshots = new PostgresAgentStateStore(dataSource(), schema, "snapshots", true);
        var rc =
                RuntimeContext.builder()
                        .userId("alice")
                        .sessionId("s".repeat(240))
                        .threadId(journalEnabled ? "main" : "worker")
                        .build();
        try (var agent =
                HarnessAgent.builder()
                        .name("long-session")
                        .agentId("long-session")
                        .model(model("write", new AtomicReference<>(() -> {})))
                        .journalEnabled(journalEnabled)
                        .stateStore(snapshots)
                        .filesystem(new RemoteFilesystemSpec(postgres).remoteOnly())
                        .disableWebTools()
                        .build()) {
            agent.getWorkspaceManager().writeUtf8WorkspaceRelative(rc, "AGENTS.md", REMOTE_PERSONA);
            agent.call(FIRST_REQUEST, rc).block(WAIT);
            if (journalEnabled) {
                assertNull(agent.getStateStore());
                assertTrue(agent.threadJournal(rc).head().seq() > 0);
            } else {
                assertTrue(agent.getStateStore().exists(rc.getUserId(), rc.getSessionId()));
                assertTrue(
                        agent.getStateStore()
                                .listSessionIds(rc.getUserId())
                                .contains(rc.getSessionId()));
                String taskSession = "s".repeat(189) + "/run";
                var task =
                        new TaskRecord("bounded-task", "worker", "long-session", taskSession, null);
                var workspace = agent.getWorkspaceManager();
                workspace.writeTaskRecord(rc, "long-session", taskSession, task);
                assertTrue(
                        workspace
                                .readTaskRecord(rc, "long-session", taskSession, "bounded-task")
                                .isPresent());
            }
        }
    }

    @Test
    void discoversAndReplaysUuidChildAndLongSessionAfterRebuild() {
        String user = UUID.randomUUID().toString();
        String agentId = UUID.randomUUID().toString();
        for (String session : List.of("sub-" + UUID.randomUUID(), "s".repeat(240))) {
            var key = new ThreadKey(user, agentId, session, "main");
            var rc = RuntimeContext.builder().userId(user).sessionId(session).build();
            assertTrue((key.storagePath() + "/commits/" + "a".repeat(64) + ".json").length() > 255);
            var event =
                    new JournalEvent(
                            JournalEvent.SCHEMA_VERSION,
                            "event",
                            1,
                            1,
                            "run/step",
                            "run",
                            "turn",
                            true,
                            "\"" + "x".repeat(65537) + "\"");
            var journal = journals(agentId).open(key, rc);
            var writer = journal.acquire("owner", WAIT);
            journal.commit(writer, "batch", 0, List.of(event));
            journal.sealWriter("owner");

            var rebuilt = journals(agentId);
            assertTrue(rebuilt.list(rc).contains(key));
            var reader = rebuilt.open(key, rc);
            assertEquals(1, reader.head().seq());
            assertEquals(List.of(event), reader.readAfter(0, 10));
            assertThrows(JournalException.class, () -> reader.acquire("owner", WAIT));
        }
    }

    private WorkspaceThreadJournalStore journals(String agentId) {
        var postgres = PostgresBaseStore.builder(dataSource()).schemaName(schema).build();
        var files =
                new RemoteFilesystemSpec(postgres).remoteOnly().toFilesystem(null, agentId, null);
        return new WorkspaceThreadJournalStore(files);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void liveInstancesUseOneCasAddressAcrossFirstOverflow(boolean narrowFirst) throws Exception {
        String path = "agents/" + "a".repeat(300) + "/head.json";
        var ns = List.of("live");
        var narrowAdapter = PostgresBaseStore.builder(dataSource()).schemaName(schema).build();
        assertFalse(narrowAdapter.fitsFlatJournalKey(path));
        var narrow = new StoreJournalStorage(narrowAdapter, ns);
        assertNull(narrow.read(path));
        try (var connection = dataSource().getConnection();
                var statement = connection.createStatement()) {
            statement.execute(
                    "ALTER TABLE " + schema + ".agentscope_store ALTER item_key TYPE text");
        }
        var wideAdapter = PostgresBaseStore.builder(dataSource()).schemaName(schema).build();
        assertTrue(wideAdapter.fitsFlatJournalKey(path));
        var wide = new StoreJournalStorage(wideAdapter, ns);
        assertNull(wide.read(path));
        var first = narrowFirst ? narrow : wide;
        var second = narrowFirst ? wide : narrow;
        assertTrue(first.compareAndSet(path, 0, new byte[] {1}));
        assertFalse(second.compareAndSet(path, 0, new byte[] {2}));
        assertEquals(1, second.read(path).version());
        assertTrue(second.compareAndSet(path, 1, new byte[] {3}));
        assertEquals(2, first.readAll(List.of(path)).get(path).version());
        assertEquals(List.of(path), second.listPaths("agents/"));
    }

    @Test
    void fullNamespaceKeepsFlatHistoryAndIsolatesOverflowAfterWidening() throws Exception {
        String partition = "__agentscope_session_log_v1__";
        String scope = "n".repeat(2048 - partition.length() - 2);
        var ns = List.of(scope);
        var flat = List.of(scope, partition);
        var adapter = PostgresBaseStore.builder(dataSource()).schemaName(schema).build();
        adapter.put(flat, "head", Map.of("bytes", "AQ=="));
        var narrow = new StoreJournalStorage(adapter, ns);
        assertTrue(narrow.compareAndSet("head", 1, new byte[] {2}));
        String fresh = "agents/" + "p".repeat(400) + "/new";
        assertTrue(narrow.compareAndSet(fresh, 0, new byte[] {5}));
        assertNull(adapter.get(flat, fresh));
        try (var connection = dataSource().getConnection();
                var st = connection.createStatement()) {
            st.execute("ALTER TABLE " + schema + ".agentscope_store ALTER item_key TYPE text");
        }
        String legacy = "agents/" + "p".repeat(400) + "/old";
        adapter.put(flat, legacy, Map.of("bytes", "Ag=="));
        var wide =
                new StoreJournalStorage(
                        PostgresBaseStore.builder(dataSource()).schemaName(schema).build(), ns);
        assertTrue(narrow.compareAndSet("short", 0, new byte[] {4}));
        assertFalse(wide.compareAndSet(fresh, 0, new byte[] {5}));
        assertFalse(narrow.compareAndSet(legacy, 0, new byte[] {6}));
        assertTrue(narrow.compareAndSet(legacy, 1, new byte[] {3}));
        assertEquals(2, adapter.get(flat, legacy).version());
        assertEquals(2, wide.read(legacy).version());
        var prefix = legacy.substring(0, legacy.lastIndexOf('/') + 1);
        assertEquals(List.of(fresh, legacy), wide.listPaths(prefix));
        var rows = wide.readAll(List.of(fresh, legacy));
        assertEquals(2, rows.get(legacy).version());
        assertEquals(1, rows.get(fresh).version());
        var other = new StoreJournalStorage(adapter, List.of(scope.substring(1) + "x"));
        assertNull(other.read(fresh));
        assertTrue(other.listPaths(prefix).isEmpty());
    }

    @Test
    void existingWidePostgresColumnRetainsLegacyJournalAddress() throws Exception {
        String path = "agents/" + "a".repeat(300) + "/head.json";
        var narrow = PostgresBaseStore.builder(dataSource()).schemaName(schema).build();
        assertTrue(
                new StoreJournalStorage(narrow, List.of("bounded"))
                        .compareAndSet(path, 0, new byte[] {1}));
        try (var connection = dataSource().getConnection();
                var statement = connection.createStatement()) {
            statement.execute(
                    "ALTER TABLE " + schema + ".agentscope_store ALTER item_key TYPE text");
        }
        var store = PostgresBaseStore.builder(dataSource()).schemaName(schema).build();
        var namespace = List.of("old", "__agentscope_session_log_v1__");
        store.put(namespace, path, Map.of("bytes", "AQ=="));

        var journal = new StoreJournalStorage(store, List.of("old"));
        assertEquals(List.of(path), journal.listPaths("agents/"));
        assertEquals(1, journal.read(path).version());
        assertTrue(journal.compareAndSet(path, 1, new byte[] {2}));
        assertEquals(2, store.get(namespace, path).version());

        var rebuilt = new StoreJournalStorage(store, List.of("bounded"));
        assertEquals(List.of(path), rebuilt.listPaths("agents/"));
        assertFalse(rebuilt.compareAndSet(path, 0, new byte[] {3}));
        assertTrue(rebuilt.compareAndSet(path, 1, new byte[] {2}));
        assertEquals(2, rebuilt.read(path).version());
    }

    @Test
    void maintainsTaskRecordsFromLongSessionNamespacesAfterRebuild() {
        var postgres = PostgresBaseStore.builder(dataSource()).schemaName(schema).build();
        var filesystem =
                new RemoteFilesystemSpec(postgres)
                        .remoteOnly()
                        .isolationScope(IsolationScope.SESSION);
        String session = "s".repeat(190) + "/run";
        var rc = RuntimeContext.builder().userId("alice").sessionId(session).build();
        try (var writer =
                new WorkspaceManager(null, filesystem.toFilesystem(null, "remote", null))) {
            writer.writeTaskRecord(
                    rc,
                    "remote",
                    session,
                    new TaskRecord("task", "worker", "remote", session, null));
            assertTrue(writer.readTaskRecord(rc, "remote", session, "task").isPresent());
        }
        try (var reader =
                new WorkspaceManager(null, filesystem.toFilesystem(null, "remote", null))) {
            var task = reader.listTaskRecordsForMaintenance("remote").iterator().next();
            assertEquals(session, task.context().getSessionId());
            assertEquals("task", task.record().getTaskId());
        }
    }

    private long runReplica(String stage, String... args) throws Exception {
        Path cwd = Files.createDirectory(temp.resolve(stage));
        Path forbidden = Files.writeString(cwd.resolve("not-a-directory"), "unchanged");
        Path scratch = Files.createDirectory(temp.resolve(stage + "-tmp"));
        Path log = temp.resolve(stage + ".log");
        String javaName = WINDOWS ? "java.exe" : "java";
        String java = Path.of(System.getProperty("java.home"), "bin", javaName).toString();
        var command =
                new ArrayList<>(
                        List.of(
                                java,
                                "-Djava.io.tmpdir=" + scratch,
                                "-Dagentscope.workspace=" + forbidden.resolve("workspace"),
                                "-Dagentscope.state.home=" + forbidden.resolve("state"),
                                "-cp",
                                System.getProperty("java.class.path"),
                                getClass().getName(),
                                stage,
                                schema));
        command.addAll(List.of(args));
        var originalPermissions = WINDOWS ? null : Files.getPosixFilePermissions(cwd);
        long visibleSeq = -1;
        if (!WINDOWS) {
            Files.setPosixFilePermissions(cwd, PosixFilePermissions.fromString("r-x------"));
        }
        try {
            var process =
                    new ProcessBuilder(command)
                            .directory(cwd.toFile())
                            .redirectErrorStream(true)
                            .redirectOutput(log.toFile())
                            .start();
            try {
                if (stage.equals("crash")) {
                    visibleSeq = killAtJournalCut(process, log);
                } else {
                    assertTrue(process.waitFor(60, TimeUnit.SECONDS), () -> readLog(log));
                    assertEquals(0, process.exitValue(), () -> readLog(log));
                }
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
                }
            }
        } finally {
            if (!WINDOWS) {
                Files.setPosixFilePermissions(cwd, originalPermissions);
            }
        }
        try (var entries = Files.list(cwd)) {
            assertEquals(
                    List.of(forbidden), entries.toList(), "no local files created by " + stage);
        }
        assertEquals("unchanged", Files.readString(forbidden));
        return visibleSeq;
    }

    private static long killAtJournalCut(Process process, Path log) throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        do {
            var marker = JOURNAL_CUT.matcher(readLog(log));
            if (marker.find()) {
                long visible = Long.parseLong(marker.group(1));
                long pending = Long.parseLong(marker.group(2));
                assertTrue(visible > 0 && pending > visible);
                assertTrue(process.isAlive(), () -> readLog(log));
                assertTrue(process.destroyForcibly().waitFor(10, TimeUnit.SECONDS));
                assertNotEquals(0, process.exitValue(), () -> readLog(log));
                return visible;
            }
            assertTrue(process.isAlive(), () -> readLog(log));
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        throw new AssertionError(
                "Replica did not reach the journal commit boundary: " + readLog(log));
    }

    private static String readLog(Path log) {
        try {
            return Files.readString(log);
        } catch (Exception e) {
            return e.toString();
        }
    }

    private static PGSimpleDataSource dataSource() {
        var dataSource = new PGSimpleDataSource();
        dataSource.setUrl(System.getenv("AGENTSCOPE_TEST_POSTGRES_URL"));
        return dataSource;
    }

    public static void main(String[] args) {
        // A privileged process can write a mode-0500 cwd. The configured roots below
        // a regular file, however, must be unusable for every replica on every platform.
        assertThrows(
                FileSystemException.class,
                () -> Files.createDirectory(Path.of(System.getProperty("agentscope.workspace"))));
        if (!WINDOWS && !Files.isWritable(Path.of("."))) {
            assertThrows(
                    AccessDeniedException.class,
                    () -> Files.writeString(Path.of("cwd-write-probe"), "must fail"));
        }
        String stage = args[0];
        var postgres = PostgresBaseStore.builder(dataSource()).schemaName(args[1]).build();
        var beforeResponse = new AtomicReference<Runnable>(() -> {});
        var store = stage.equals("crash") ? pauseBeforeReplyCommit(postgres) : postgres;
        var alice = RuntimeContext.builder().userId("alice").sessionId("thread").build();
        var bob = RuntimeContext.builder().userId("bob").sessionId("thread").build();
        try (var agent =
                HarnessAgent.builder()
                        .name("remote-replica")
                        .agentId("remote-replica")
                        .model(model(stage, beforeResponse))
                        .disableWebTools()
                        .enableLongTermMemory()
                        .filesystem(new RemoteFilesystemSpec(store).remoteOnly())
                        .build()) {
            var workspace = agent.getWorkspaceManager();
            var fs = workspace.getFilesystem();
            assertNull(workspace.getWorkspace());
            assertNull(agent.getStateStore());
            switch (stage) {
                case "write" -> {
                    workspace.writeUtf8WorkspaceRelative(alice, "AGENTS.md", REMOTE_PERSONA);
                    workspace.writeMemoryFileUtf8(alice, "memory/fact.md", "saved memory");
                    assertTrue(fs.write(alice, ORDINARY_FILE, "shared note").isSuccess());
                    agent.call(FIRST_REQUEST, alice).block(WAIT);
                }
                case "resume" -> {
                    assertEquals(
                            "shared note",
                            fs.read(alice, "/notes/a.md", 0, 0).fileData().content());
                    assertEquals(
                            "saved memory", workspace.readMemoryFileUtf8(alice, "memory/fact.md"));
                    assertTrue(fs.read(bob, ORDINARY_FILE, 0, 0).isNotFound());
                    agent.call("continue on B", alice).block(WAIT);
                    assertTrue(fs.delete(alice, ORDINARY_FILE).isSuccess());
                }
                case "crash" -> {
                    beforeResponse.set(
                            () -> {
                                var edit =
                                        fs.edit(
                                                alice,
                                                ORDINARY_FILE,
                                                "shared note",
                                                "new note",
                                                false);
                                assertTrue(edit.isSuccess(), edit::error);
                            });
                    agent.call("interrupted request", alice).block();
                    throw new AssertionError("Expected the parent to kill this replica");
                }
                case "inspect-crash" -> {
                    assertEquals(
                            "new note", fs.read(alice, ORDINARY_FILE, 0, 0).fileData().content());
                    var journal = agent.threadJournal(alice);
                    long visibleSeq = Long.parseLong(args[2]);
                    assertEquals(visibleSeq, journal.head().seq());
                    var transcript = agent.threadTranscript(alice);
                    assertEquals(visibleSeq, transcript.asOfSeq());
                    var messages = transcript.messages().stream().map(Msg::getTextContent).toList();
                    assertTrue(messages.contains(FIRST_REQUEST), messages::toString);
                    assertTrue(messages.contains(FIRST_REPLY), messages::toString);
                    assertFalse(messages.contains(INTERRUPTED_REPLY), messages::toString);
                    int completedRuns = 0;
                    for (var event : journal.scanMetadata(0, visibleSeq)) {
                        if (event.type().equals("run/end")
                                && "completed".equals(event.data().get("status"))) {
                            completedRuns++;
                        }
                    }
                    assertEquals(1, completedRuns);
                }
                case "confirm-delete" -> assertFalse(fs.exists(alice, ORDINARY_FILE));
                default -> throw new IllegalArgumentException(stage);
            }
        }
    }

    private static PostgresBaseStore pauseBeforeReplyCommit(PostgresBaseStore postgres) {
        var store = spy(postgres);
        doAnswer(
                        call -> {
                            List<String> namespace = call.getArgument(0);
                            String path = call.getArgument(1);
                            var current = postgres.get(namespace, path);
                            var next = decode(call.getArgument(2), ThreadJournal.Head.class);
                            long visible =
                                    current == null
                                            ? 0
                                            : decode(current.value(), ThreadJournal.Head.class)
                                                    .seq();
                            // The commit object is durable but invisible until the head points to
                            // it.
                            if (next.seq() > visible) {
                                String commitPath =
                                        path.substring(0, path.lastIndexOf('/') + 1)
                                                + "commits/"
                                                + next.commitId()
                                                + ".json";
                                var commit =
                                        decode(
                                                postgres.get(namespace, commitPath).value(),
                                                AtomicThreadJournal.Commit.class);
                                boolean containsReply =
                                        commit.events().stream()
                                                .anyMatch(
                                                        event ->
                                                                event.type()
                                                                                .equals(
                                                                                        "message/assistant")
                                                                        && event.payloadJson()
                                                                                .contains(
                                                                                        INTERRUPTED_REPLY));
                                if (containsReply) {
                                    System.out.println(
                                            "BEFORE_HEAD_CAS " + visible + " " + next.seq());
                                    System.out.flush();
                                    new CountDownLatch(1).await(60, TimeUnit.SECONDS);
                                    throw new AssertionError("Parent did not kill the replica");
                                }
                            }
                            return call.callRealMethod();
                        })
                .when(store)
                .putIfVersion(anyList(), endsWith("/head.json"), anyMap(), anyLong());
        return store;
    }

    private static <T> T decode(Map<String, Object> value, Class<T> type) {
        byte[] json = Base64.getDecoder().decode((String) value.get("bytes"));
        return JsonUtils.getJsonCodec().fromJson(new String(json, StandardCharsets.UTF_8), type);
    }

    private static Model model(String stage, AtomicReference<Runnable> beforeResponse) {
        return new Model() {
            @Override
            public String getModelName() {
                return "remote-workspace-test";
            }

            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                var prompt = messages.stream().map(Msg::getTextContent).toList().toString();
                assertTrue(prompt.contains(REMOTE_PERSONA), prompt);
                if (stage.equals("resume") || stage.equals("crash")) {
                    assertTrue(prompt.contains(FIRST_REQUEST), prompt);
                }
                beforeResponse.get().run();
                return Flux.just(
                        ChatResponse.builder()
                                .content(
                                        List.of(
                                                TextBlock.builder()
                                                        .text(
                                                                stage.equals("crash")
                                                                        ? INTERRUPTED_REPLY
                                                                        : FIRST_REPLY)
                                                        .build()))
                                .build());
            }
        };
    }
}
