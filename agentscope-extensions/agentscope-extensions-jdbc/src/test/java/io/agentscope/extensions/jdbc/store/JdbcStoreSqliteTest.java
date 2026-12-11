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

    @BeforeEach
    void setUp() {
        SQLiteDataSource dataSource = new SQLiteDataSource();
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
}
