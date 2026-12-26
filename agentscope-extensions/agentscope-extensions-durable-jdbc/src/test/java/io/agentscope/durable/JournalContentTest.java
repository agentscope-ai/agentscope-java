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

import io.agentscope.durable.store.ObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JournalContentTest {
    @TempDir Path directory;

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
                roots.add(content.put(scope, Arrays.copyOf(history, turn * 2048)));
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
            var root = content.put(scope, history);
            assertEquals(1, borrows.get() - before);
            for (int i = 2; i <= 10; i++)
                content.put(ObjectStore.digest(new byte[] {(byte) i}), history);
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
            assertEquals(root, cold.put(scope, history));
            assertEquals(1, borrows.get() - before);
        }
    }

    @Test
    void coldReaderVerifiesCompressedChunks() throws Exception {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("compressed.db"))) {
            var scope = ObjectStore.digest(new byte[0]);
            var bytes = new byte[8192];
            var root = new JournalContent(records).put(scope, bytes);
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
}
