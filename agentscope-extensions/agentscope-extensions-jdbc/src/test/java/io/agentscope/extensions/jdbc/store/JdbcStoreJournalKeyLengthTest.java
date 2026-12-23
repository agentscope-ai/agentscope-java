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
package io.agentscope.extensions.jdbc.store;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.extensions.jdbc.H2TestSupport;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.journal.StoreJournalStorage;
import io.agentscope.harness.agent.journal.WorkspaceThreadJournalStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Bounds the length of every key the session journal writes through the store, not just one shape.
 *
 * <p>The journal writes both {@code commits/} and {@code writer-seals/} below a Thread's storage
 * path. A bound that covers every shape is what keeps the next path change from reintroducing the
 * old 255-character column failure.
 */
@DisplayName("JdbcStore journal key lengths")
class JdbcStoreJournalKeyLengthTest {

    /** A 64-character SHA-256 hex digest, the longest component the journal appends. */
    private static final String DIGEST = "321cf6ad".repeat(8);

    private static final String AGENT_ID = "c5633029-487b-4d32-9701-d3e6f414c14b";

    /** The width {@code item_key} has on PostgreSQL and H2 since it was widened. */
    private static final int ITEM_KEY_WIDTH = 2048;

    private JdbcStore store;
    private DataSource ds;
    private AbstractJdbcDialect dialect;

    @BeforeEach
    void setUp() {
        ds = H2TestSupport.createDataSource("jdbc_store_journal_key_length");
        dialect = AbstractJdbcDialect.from(ds).storeTableName("custom_journal").build();
        store = JdbcStore.builder(ds).dialect(dialect).build();
    }

    @ParameterizedTest
    @ValueSource(ints = {255, ITEM_KEY_WIDTH})
    void remoteOnlyReplaysAfterCrossingActualKeyWidth(int width) throws Exception {
        resizeKey(width);
        String user = UUID.randomUUID().toString();
        String session = width == 255 ? "sub-" + UUID.randomUUID() : "s".repeat(1536);
        var key = new ThreadKey(user, AGENT_ID, session, "main");
        assertTrue((key.storagePath() + "/commits/" + DIGEST + ".json").length() > width);
        var rc = RuntimeContext.builder().userId(user).sessionId(session).build();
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
                        "{}");
        var journal = remoteJournals().open(key, rc);
        var writer = journal.acquire("owner", Duration.ofMinutes(1));
        journal.commit(writer, "batch", 0, List.of(event));
        journal.release(writer);
        var rebuilt = remoteJournals();
        assertEquals(List.of(key), rebuilt.list(rc));
        assertEquals(List.of(event), rebuilt.open(key, rc).readAfter(0, 10));
    }

    private WorkspaceThreadJournalStore remoteJournals() {
        var files =
                new RemoteFilesystemSpec(JdbcStore.builder(ds).dialect(dialect).build())
                        .remoteOnly();
        return new WorkspaceThreadJournalStore(files.toFilesystem(null, AGENT_ID, null));
    }

    @Test
    void concurrentFirstWritersAgreeOnLayoutAcrossAlterTable() throws Exception {
        resizeKey(255);
        var ns = List.of("race");
        var narrow = new StoreJournalStorage(store, ns);
        var path = "agents/" + "a".repeat(300) + "/head.json";
        assertFalse(store.fitsFlatJournalKey(path));
        resizeKey(ITEM_KEY_WIDTH);
        var wideAdapter = JdbcStore.builder(ds).dialect(dialect).build();
        assertTrue(wideAdapter.fitsFlatJournalKey(path));
        var wide = new StoreJournalStorage(wideAdapter, ns);
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var writers =
                    List.of(narrow, wide).stream()
                            .map(
                                    journal ->
                                            pool.submit(
                                                    () -> {
                                                        gate.await(10, TimeUnit.SECONDS);
                                                        return journal.compareAndSet(
                                                                path, 0, new byte[] {1});
                                                    }))
                            .toList();
            assertNotEquals(
                    writers.get(0).get(10, TimeUnit.SECONDS),
                    writers.get(1).get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertTrue(narrow.compareAndSet(path, 1, new byte[] {2}));
        assertEquals(2, wide.read(path).version());
    }

    private void resizeKey(int width) throws Exception {
        try (var connection = ds.getConnection();
                var statement = connection.createStatement()) {
            statement.execute(
                    "ALTER TABLE custom_journal ALTER COLUMN item_key VARCHAR(" + width + ")");
        }
    }

    @Test
    void staleNarrowWriterCannotHideOrRecreateWideFlatRow() throws Exception {
        resizeKey(255);
        var ns = List.of("stale");
        var narrow = new StoreJournalStorage(store, ns);
        String path = "agents/" + "a".repeat(300);
        assertFalse(store.fitsFlatJournalKey(path));
        resizeKey(ITEM_KEY_WIDTH);
        var adapter = JdbcStore.builder(ds).dialect(dialect).build();
        var flat = List.of("stale", "__agentscope_session_log_v1__");
        adapter.put(flat, path, Map.of("bytes", "AQ=="));
        var wide = new StoreJournalStorage(adapter, ns);
        assertEquals(1, wide.read(path).version());
        assertTrue(narrow.compareAndSet("short", 0, new byte[] {9}));
        var rebuilt = new StoreJournalStorage(adapter, ns);
        assertAll(
                () -> assertEquals(List.of(path), rebuilt.listPaths("agents/")),
                () -> assertEquals(List.of(path), rebuilt.listPaths(path)),
                () -> assertEquals(1, rebuilt.read(path).version()),
                () -> assertEquals(1, wide.readAll(List.of(path)).get(path).version()),
                () -> assertFalse(narrow.compareAndSet(path, 0, new byte[] {2})));
        assertTrue(rebuilt.compareAndSet(path, 1, new byte[] {3}));
        assertEquals(2, adapter.get(flat, path).version());
    }

    @Test
    void wideWritersCreateFlatKeysBesidePreviouslyOverflowedKeys() throws Exception {
        var ns = List.of("mixed");
        var flat = List.of("mixed", "__agentscope_session_log_v1__");
        String prefix = "agents/" + "a".repeat(300);
        resizeKey(255);
        var narrow = new StoreJournalStorage(store, ns);
        assertTrue(narrow.compareAndSet(prefix + "/old", 0, new byte[] {1}));
        resizeKey(ITEM_KEY_WIDTH);
        var wide = new StoreJournalStorage(JdbcStore.builder(ds).dialect(dialect).build(), ns);
        assertFalse(wide.compareAndSet(prefix + "/old", 0, new byte[] {2}));
        assertTrue(wide.compareAndSet(prefix + "/new", 0, new byte[] {3}));
        // The original adapter can read, fence and advance every newly storable flat row.
        assertEquals(1, store.get(flat, prefix + "/new").version());
        assertFalse(store.putIfVersion(flat, prefix + "/new", Map.of("bytes", "BA=="), 0));
        assertTrue(store.putIfVersion(flat, prefix + "/new", Map.of("bytes", "BA=="), 1));
        assertEquals(2, narrow.read(prefix + "/new").version());
        assertEquals(1, wide.read(prefix + "/old").version());
    }

    @Test
    void fullWidthNamespaceSupportsExistingFlatAndNewOverflowRows() throws Exception {
        resizeKey(255);
        String partition = "__agentscope_session_log_v1__";
        String scope = "n".repeat(2048 - partition.length() - 2);
        var ns = List.of(scope);
        var flat = List.of(scope, partition);
        store.put(flat, "head", Map.of("bytes", "AQ=="));
        var journal = new StoreJournalStorage(store, ns);
        assertEquals(1, journal.read("head").version());
        assertTrue(journal.compareAndSet("head", 1, new byte[] {2}));
        assertEquals(2, store.get(flat, "head").version());
        try (var connection = ds.getConnection();
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT COUNT(*) FROM custom_journal")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getInt(1), "short keys do not allocate a layout or route");
        }
        String longPath = "agents/" + "x".repeat(600) + "/head.json";
        assertTrue(journal.compareAndSet(longPath, 0, new byte[] {3}));
        var rebuilt = new StoreJournalStorage(JdbcStore.builder(ds).dialect(dialect).build(), ns);
        assertEquals(List.of(longPath, "head"), rebuilt.listPaths(""));
        assertEquals(1, rebuilt.readAll(List.of(longPath)).get(longPath).version());
        assertFalse(rebuilt.compareAndSet(longPath, 0, new byte[] {4}));
    }

    @Test
    @DisplayName("every journal key shape fits the widened item_key")
    void everyJournalKeyShapeIsStored() {
        String root =
                new ThreadKey("namespace:default:default", AGENT_ID, "sess_f684e5366474", "main")
                        .storagePath();

        List<String> keys =
                List.of(
                        root + "/writer-seals/" + DIGEST + ".json",
                        root + "/commits/" + DIGEST + ".json");

        for (String key : keys) {
            assertTrue(
                    store.putIfVersion(List.of("agents"), key, Map.of("seq", 1), 0L),
                    () -> "rejected a journal key of " + key.length() + " characters: " + key);
            assertEquals(key, store.get(List.of("agents"), key).key());
        }
    }

    @Test
    @DisplayName("a production-shaped commit key exceeds 255 characters")
    void commitKeyExceedsTheOldWidth() {
        // A storage path of 179 characters, plus "/commits/", the 64-character digest and
        // ".json", is 256 -- one over the old column.
        ThreadKey key = keyWithStoragePathAtLeast(179);
        String full = key.storagePath() + "/commits/" + DIGEST + ".json";

        assertTrue(
                full.length() > 255,
                "the documented failure key must stay over the old width: " + full.length());
        assertTrue(full.length() <= ITEM_KEY_WIDTH, "but it must fit the widened width");
        assertTrue(store.putIfVersion(List.of("agents"), full, Map.of("seq", 1), 0L));
    }

    /** Ids long enough that the storage path reaches {@code target}, like a managed session's. */
    private static ThreadKey keyWithStoragePathAtLeast(int target) {
        String sessionId = "sess_f684e5366474";
        ThreadKey key = new ThreadKey("namespace:default:default", AGENT_ID, sessionId, "main");
        while (key.storagePath().length() < target) {
            sessionId = sessionId + "0";
            key = new ThreadKey("namespace:default:default", AGENT_ID, sessionId, "main");
        }
        return key;
    }

    @Test
    @DisplayName("ids at their maximum length still fit the widened item_key")
    void maximumLengthIdsFit() {
        String widest = "x".repeat(255);
        String root = new ThreadKey(widest, widest, widest, widest).storagePath();
        String longest = root + "/writer-seals/" + DIGEST + ".json";

        assertTrue(
                longest.length() <= ITEM_KEY_WIDTH,
                "the longest reachable journal key is "
                        + longest.length()
                        + " characters, over the "
                        + ITEM_KEY_WIDTH
                        + "-character column");
        assertTrue(store.putIfVersion(List.of("agents"), longest, Map.of("seq", 1), 0L));
    }
}
