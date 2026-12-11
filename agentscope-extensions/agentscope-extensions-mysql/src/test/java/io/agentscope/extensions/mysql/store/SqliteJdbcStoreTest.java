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
package io.agentscope.extensions.mysql.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

class SqliteJdbcStoreTest {

    @TempDir Path tempDir;

    @Test
    void listKeysAppliesLiteralCaseSensitivePrefixBeforePaging() {
        var store = openStore();
        var namespace = List.of("ws");
        store.put(namespace, "/MEMORY/a.md", Map.of());
        store.put(namespace, "/memory/!%_[]*?.md", Map.of());
        store.put(namespace, "/memory/b.md", Map.of());

        assertEquals(List.of("/memory/!%_[]*?.md"), store.listKeys(namespace, "/memory/", 1, 0));
        assertEquals(List.of("/memory/b.md"), store.listKeys(namespace, "/memory/", 1, 1));
        assertEquals(
                List.of("/memory/!%_[]*?.md"), store.listKeys(namespace, "/memory/!%_[]*?", 10, 0));
        assertEquals(3, store.listKeys(namespace, null, 10, 0).size());
    }

    private JdbcStore openStore() {
        var dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("store.db"));
        return JdbcStore.builder(dataSource).initializeSchema(true).build();
    }
}
