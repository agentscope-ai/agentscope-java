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

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

/** SQLite-specific behaviour of {@link JdbcStore}, which cannot express a binary LIKE. */
@DisplayName("JdbcStore on SQLite")
class JdbcStoreSqliteTest {

    @TempDir Path tempDir;

    private JdbcStore store;
    private SQLiteDataSource dataSource;

    @BeforeEach
    void setUp() {
        dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("store.db").toAbsolutePath());
        store =
                JdbcStore.builder(dataSource)
                        .dialect(AbstractJdbcDialect.from(dataSource).build())
                        .build();
    }

    @Test
    @DisplayName("listKeys compares the key prefix case-sensitively, like get does")
    void listKeysMatchesPrefixCaseSensitively() {
        List<String> ns = List.of("ws");
        store.put(ns, "/MEMORY/a.md", Map.of("c", 1));
        store.put(ns, "/memory/b.md", Map.of("c", 2));

        assertEquals(List.of("/memory/b.md"), store.listKeys(ns, "/memory/", 10, 0));
    }

    @Test
    void listKeysMatchesNulAndMetacharactersLiterallyBeforePaging() {
        var namespace = List.of("ws");
        String prefix = "a\u0000b%_!/";
        store.put(namespace, prefix + "1", Map.of());
        store.put(namespace, prefix + "2", Map.of());
        store.put(namespace, "a\u0000c/0", Map.of());
        store.put(namespace, "a/0", Map.of());
        store.put(List.of("ws", "child"), prefix + "0", Map.of());

        assertEquals(List.of(prefix + "1"), store.listKeys(namespace, prefix, 1, 0));
        assertEquals(List.of(prefix + "2"), store.listKeys(namespace, prefix, 1, 1));
        assertEquals(List.of(), store.listKeys(namespace, prefix, 1, 2));
        assertEquals(4, store.listKeys(namespace, "", 10, 0).size());
        assertEquals(4, store.listKeys(namespace, null, 10, 0).size());
    }

    @Test
    void getManyPreservesPointReadMatchingAndRequestOrderAcrossBatches() throws Exception {
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            statement.execute("DROP TABLE agentscope_store");
            statement.execute(
                    "CREATE TABLE agentscope_store (namespace_path TEXT NOT NULL,"
                            + " item_key TEXT COLLATE NOCASE NOT NULL, value_json TEXT NOT NULL,"
                            + " version INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
                            + " PRIMARY KEY (namespace_path, item_key))");
        }
        var namespace = List.of("ws");
        store.put(namespace, "Note", Map.of("v", 1));
        store.put(namespace, "Note", Map.of("v", 2));
        store.put(namespace, "Other", Map.of("v", 3));
        store.put(List.of("ws", "child"), "missing", Map.of());
        var keys = new ArrayList<>(List.of("other", "note", "missing", "NOTE", "note"));
        keys.addAll(java.util.Collections.nCopies(510, "note"));

        assertEquals("note", store.get(namespace, "note").key());
        assertEquals(
                keys.stream()
                        .map(key -> store.get(namespace, key))
                        .filter(java.util.Objects::nonNull)
                        .toList(),
                store.getMany(namespace, keys));
    }
}
