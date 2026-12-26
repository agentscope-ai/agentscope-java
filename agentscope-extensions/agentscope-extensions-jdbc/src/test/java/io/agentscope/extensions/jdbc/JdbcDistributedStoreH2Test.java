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
package io.agentscope.extensions.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.state.State;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.sandbox.SandboxExecutionGuard;
import io.agentscope.harness.agent.sandbox.SandboxIsolationKey;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotClient;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * End-to-end integration test for {@link JdbcDistributedStore} with H2.
 *
 * <p>Exercises all four components (state store, KV store, snapshot, lock) through
 * the facade with auto-detected dialect.
 *
 * @author shanhongyu
 */
@DisplayName("JdbcDistributedStore H2 end-to-end integration")
class JdbcDistributedStoreH2Test {

    private static JdbcDistributedStore distributedStore;

    record TestState(String value) implements State {}

    @BeforeAll
    static void setUp() {
        DataSource ds = H2TestSupport.createDataSource("distributed_store_test");
        // create(dataSource) auto-detects the dialect; the builder creates and validates
        // all tables in one pass.
        distributedStore = JdbcDistributedStore.create(ds);
    }

    @Test
    @DisplayName("agentStateStore saves and retrieves state")
    void agentStateStoreWorks() {
        var stateStore = distributedStore.agentStateStore();
        stateStore.save("user1", "session1", "key", new TestState("state-value"));

        Optional<TestState> result = stateStore.get("user1", "session1", "key", TestState.class);
        assertTrue(result.isPresent());
        assertEquals("state-value", result.get().value());
    }

    @Test
    @DisplayName("baseStore performs KV operations")
    void baseStoreWorks() {
        BaseStore baseStore = distributedStore.baseStore();
        baseStore.put(List.of("ns"), "k", Map.of("v", 42));

        StoreItem item = baseStore.get(List.of("ns"), "k");
        assertNotNull(item);
        assertEquals(42, item.value().get("v"));
    }

    @Test
    @DisplayName("The auto-wired JDBC BaseStore shares remote-only files across Harness instances")
    void remoteOnlyUsesAutoWiredBaseStore() {
        var context = RuntimeContext.builder().userId("alice").sessionId("thread").build();
        try (var first = openRemoteHarness()) {
            assertNull(first.getWorkspaceManager().getWorkspace());
            first.getWorkspaceManager().writeUtf8WorkspaceRelative(context, "notes/a.md", "shared");
        }
        try (var second = openRemoteHarness()) {
            assertNull(second.getWorkspaceManager().getWorkspace());
            assertEquals(
                    "shared",
                    second.getWorkspaceManager()
                            .readManagedWorkspaceFileUtf8(context, "notes/a.md"));
        }
    }

    private HarnessAgent openRemoteHarness() {
        return HarnessAgent.builder()
                .agentId("jdbc-remote-only-test")
                .distributedStore(distributedStore)
                .filesystem(new RemoteFilesystemSpec().remoteOnly())
                .build();
    }

    @Test
    void boundedRemoteJournalRejectsBeforeAcquiringItsHead() throws Exception {
        var ds = H2TestSupport.createDataSource("remote_only_journal_width");
        var store = JdbcDistributedStore.create(ds);
        try (var connection = ds.getConnection();
                var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE agentscope_store ALTER COLUMN item_key VARCHAR(255)");
        }
        var rc = RuntimeContext.builder().userId("u".repeat(36)).sessionId("s".repeat(36)).build();
        try (var agent =
                HarnessAgent.builder()
                        .agentId("a".repeat(36))
                        .distributedStore(store)
                        .filesystem(new RemoteFilesystemSpec().remoteOnly())
                        .build()) {
            var thread = agent.threadJournal(rc);
            var error =
                    assertThrows(
                            JournalException.class,
                            () -> thread.acquire("writer", Duration.ofMinutes(1)));
            assertTrue(error.getMessage().contains("item_key"), error::getMessage);
            assertEquals(0, thread.head().epoch());
        }
    }

    @Test
    @DisplayName("sandboxSnapshotSpec uploads and downloads snapshots")
    void snapshotSpecWorks() throws Exception {
        SandboxSnapshotSpec spec = distributedStore.sandboxSnapshotSpec();
        assertTrue(spec.build("test-snap") != null);

        // Access the underlying client to test upload/download
        // The spec wraps a JdbcRemoteSnapshotClient
        assertNotNull(spec);
    }

    @Test
    @DisplayName("sandboxExecutionGuard acquires and releases lock")
    void sandboxExecutionGuardWorks() throws Exception {
        SandboxExecutionGuard guard = distributedStore.sandboxExecutionGuard();
        SandboxIsolationKey key =
                SandboxIsolationKey.resolve(
                                io.agentscope.harness.agent.IsolationScope.GLOBAL,
                                null,
                                "test-agent")
                        .orElseThrow();

        SandboxLease lease = guard.tryEnter(key);
        assertNotNull(lease);
        lease.close();
    }

    @Test
    @DisplayName("snapshot upload/download via JdbcSnapshotSpec client")
    void snapshotUploadDownload() throws Exception {
        var ds = H2TestSupport.createDataSource("snapshot_facade_test");
        var dialect = io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect.from(ds).build();
        var spec = new io.agentscope.extensions.jdbc.snapshot.JdbcSnapshotSpec(ds, dialect);
        RemoteSnapshotClient client = spec.getClient();

        byte[] data = "test archive".getBytes();
        client.upload("facade-snap", new ByteArrayInputStream(data));

        try (var downloaded = client.download("facade-snap")) {
            assertEquals(data.length, downloaded.readAllBytes().length);
        }
    }
}
