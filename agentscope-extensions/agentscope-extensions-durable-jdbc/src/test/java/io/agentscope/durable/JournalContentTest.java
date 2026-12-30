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
package io.agentscope.durable;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.JournalAppend;
import io.agentscope.durable.DurableTypes.Restoration;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionSpec;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JournalContentTest {
    @TempDir Path directory;

    private static JournalContent.Root put(
            JdbcRecordStore records, JournalContent content, String scope, byte[] bytes) {
        var batch = content.new Batch(scope);
        var root = batch.stage(bytes);
        records.transaction(
                "owner",
                tx -> {
                    batch.flush(tx);
                    return null;
                });
        batch.committed();
        return root;
    }

    @Test
    void growingHistorySharesBytesAndRecoversEveryVersion() throws Exception {
        String url = "jdbc:sqlite:" + directory.resolve("history.db");
        try (var records = JdbcRecordStore.sqlite(directory.resolve("history.db"))) {
            var content = new JournalContent(records);
            byte[] history = new byte[512 * 2048];
            new Random(42).nextBytes(history);
            String scope = ObjectStore.digest(new byte[0]);
            var roots = new java.util.ArrayList<JournalContent.Root>();
            for (int turn = 1; turn <= 512; turn++) {
                roots.add(put(records, content, scope, Arrays.copyOf(history, turn * 2048)));
            }
            assertTrue(roots.get(511).levels() >= 2);
            assertTrue(
                    roots.stream()
                            .filter(root -> root.levels() > 0)
                            .allMatch(root -> root.reference().size() <= 32 * 36),
                    "Growing histories must share the index instead of copying all leaf"
                            + " descriptors");
            try (var db = DriverManager.getConnection(url);
                    var stmt = db.createStatement();
                    var rows =
                            stmt.executeQuery("SELECT sum(length(payload)) FROM durable_parts")) {
                assertTrue(rows.next());
                long stored = rows.getLong(1);
                assertTrue(
                        stored < history.length * 10L, "Unique chunk and index bytes: " + stored);
            }
            for (int i = 0; i < roots.size(); i++)
                assertArrayEquals(
                        Arrays.copyOf(history, (i + 1) * 2048), content.read(scope, roots.get(i)));
        }
    }

    @Test
    void coldAndEvictedSessionsBatchReadsByIndexLevel() throws Exception {
        var borrows = new AtomicInteger();
        String url = "jdbc:sqlite:" + directory.resolve("batch.db");
        try (var records =
                new JdbcRecordStore(
                        () -> {
                            borrows.incrementAndGet();
                            return DriverManager.getConnection(url);
                        },
                        JdbcRecordStore.Dialect.SQLITE)) {
            var content = new JournalContent(records);
            var scope = ObjectStore.digest(new byte[] {1});
            byte[] history = new byte[1024 * 1024];
            new Random(42).nextBytes(history);
            int before = borrows.get();
            var root = put(records, content, scope, history);
            assertEquals(1, borrows.get() - before);
            for (int i = 2; i <= 10; i++)
                put(records, content, ObjectStore.digest(new byte[] {(byte) i}), history);
            for (var reader : List.of(content, new JournalContent(records))) {
                before = borrows.get();
                assertArrayEquals(history, reader.read(scope, root));
                assertEquals(root.levels() + 1, borrows.get() - before);
                assertThrows(
                        DurableException.class,
                        () -> reader.read(ObjectStore.digest(new byte[] {2}), root));
            }
            var cold = new JournalContent(records);
            before = borrows.get();
            assertEquals(root, put(records, cold, scope, history));
            assertEquals(1, borrows.get() - before);
        }
    }

    @Test
    void coldReaderVerifiesCompressedChunks() throws Exception {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("compressed.db"))) {
            var scope = ObjectStore.digest(new byte[0]);
            var bytes = new byte[8192];
            var root = put(records, new JournalContent(records), scope, bytes);
            assertArrayEquals(bytes, new JournalContent(records).read(scope, root));
            records.transaction(
                    "journal-chunks:" + scope,
                    tx -> {
                        var digest = root.reference().digest();
                        var encoded = tx.get(digest).asText();
                        assertTrue(encoded.startsWith("~"));
                        tx.put(
                                digest,
                                DurableJson.value(encoded.substring(0, encoded.length() - 4)));
                        return null;
                    });
            assertThrows(
                    DurableException.class, () -> new JournalContent(records).read(scope, root));
        }
    }

    @Test
    void appendAndColdReplayBatchAcrossEntries() throws Exception {
        var borrows = new AtomicInteger();
        String url = "jdbc:sqlite:" + directory.resolve("append.db");
        try (var records =
                new JdbcRecordStore(
                        () -> {
                            borrows.incrementAndGet();
                            return DriverManager.getConnection(url);
                        },
                        JdbcRecordStore.Dialect.SQLITE)) {
            var backend = new TransactionalSessionBackend(records);
            var key = new SessionKey("test", "page");
            backend.create(
                    new SessionSpec(
                            key, new ThreadBinding("test", "v1", "1"), DurableJson.value(null)));
            var thread = new ThreadKey(key, "main");
            backend.submit(thread, "request", DurableJson.value("hello"));
            var lease = backend.claim(thread, "worker", Duration.ofMinutes(1)).orElseThrow();
            var entries =
                    java.util.stream.IntStream.range(0, 100)
                            .mapToObj(i -> DurableJson.value(i + "x".repeat(10000)))
                            .toList();
            var command =
                    new Commit(
                            "append",
                            backend.frame(lease).turn().revision(),
                            DurableJson.value(null),
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(),
                            TurnStatus.RUNNING,
                            null,
                            null,
                            null,
                            new JournalAppend(0, entries));
            var before = borrows.get();
            backend.commit(lease, command);
            int writes = borrows.get() - before;
            var head = backend.frame(lease).journalHead();
            var cold = new TransactionalSessionBackend(records);
            before = borrows.get();
            var actual = cold.replayJournal(lease, head, 0, 100);
            int reads = borrows.get() - before;
            var mixed =
                    List.of(
                            DurableJson.value("inline"),
                            entries.get(0),
                            DurableJson.value("y".repeat(400000)),
                            entries.get(0));
            var next =
                    new Commit(
                            "mixed",
                            backend.frame(lease).turn().revision(),
                            DurableJson.value(null),
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(),
                            TurnStatus.RUNNING,
                            null,
                            null,
                            null,
                            new JournalAppend(100, mixed));
            backend.commit(lease, next);
            var mixedHead = backend.frame(lease).journalHead();
            assertEquals(
                    mixed,
                    new TransactionalSessionBackend(records)
                            .replayJournal(lease, mixedHead, 100, 4));
            assertEquals(entries, actual);
            assertEquals(
                    List.of(1, 3),
                    List.of(writes, reads),
                    "commit and cold replay connection borrows");
        }
    }

    @Test
    void rejectedWritesDoNotPublishChunksOrDamageSharedHistory() throws Exception {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("reject.db"))) {
            var backend = new TransactionalSessionBackend(records);
            var key = new SessionKey("test", "conflict");
            var binding = new ThreadBinding("test", "v1", "1");
            backend.create(new SessionSpec(key, binding, DurableJson.value(null)));
            var thread = new ThreadKey(key, "main");
            backend.submit(thread, "request", DurableJson.value("hello"));
            var lease = backend.claim(thread, "worker", Duration.ofMinutes(1)).orElseThrow();
            var shared = DurableJson.value("x".repeat(10000));
            backend.commit(
                    lease,
                    new Commit(
                            "ok",
                            backend.frame(lease).turn().revision(),
                            shared,
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(),
                            TurnStatus.RUNNING,
                            null,
                            null,
                            null,
                            new JournalAppend(0, List.of(shared))));
            var scope = "journal-chunks:" + DurableJson.hash(key);
            var previous = records.snapshot(scope, tx -> tx.keys("", null, 100));
            org.junit.jupiter.api.Assertions.assertFalse(previous.isEmpty());
            var revision = backend.frame(lease).turn().revision();
            for (int i = 0; i < 3; i++) {
                var rejected = DurableJson.value("x".repeat(10000) + i);
                var cmd =
                        new Commit(
                                "bad" + i,
                                revision,
                                rejected,
                                List.of(),
                                List.of(),
                                List.of(),
                                List.of(),
                                TurnStatus.RUNNING,
                                null,
                                null,
                                null,
                                new JournalAppend(0, List.of(rejected)));
                assertEquals(
                        DurableException.Code.CONFLICT,
                        assertThrows(DurableException.class, () -> backend.commit(lease, cmd))
                                .code());
            }
            var cold = new TransactionalSessionBackend(records);
            assertEquals(shared, cold.frame(lease).checkpoint());
            assertEquals(List.of(shared), cold.journal(lease, 0, 10));
            assertEquals(previous, records.snapshot(scope, tx -> tx.keys("", null, 100)));
        }
    }

    @Test
    void rejectedRestoreLeavesNoChunks() throws Exception {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("restore.db"))) {
            var backend = new TransactionalSessionBackend(records);
            var key = new SessionKey("test", "restore");
            var binding = new ThreadBinding("test", "v1", "1");
            backend.create(new SessionSpec(key, binding, DurableJson.value(null)));
            var target = new ThreadSpec(new ThreadKey(key, "main"), binding);
            var big = DurableJson.value("history".repeat(2000));
            var restore = new Restoration("bad", 1, target, big, List.of(big), List.of(), false);
            assertEquals(
                    DurableException.Code.CONFLICT,
                    assertThrows(DurableException.class, () -> backend.restore(restore)).code());
            var scope = "journal-chunks:" + DurableJson.hash(key);
            assertTrue(records.snapshot(scope, tx -> tx.keys("", null, 1)).isEmpty());
            backend.restore(
                    new Restoration("good", 0, target, big, List.of(big), List.of(), false));
            assertEquals(
                    big,
                    new TransactionalSessionBackend(records)
                            .checkpoint(target.key(), 1)
                            .checkpoint());
        }
    }
}
