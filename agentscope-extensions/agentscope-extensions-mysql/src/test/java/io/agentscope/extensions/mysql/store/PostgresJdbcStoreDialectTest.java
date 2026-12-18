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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.sql.PreparedStatement;
import java.util.List;
import org.junit.jupiter.api.Test;

class PostgresJdbcStoreDialectTest {

    @Test
    void listKeysUsesRangeWhenPrefixHasAsciiUpperBound() throws Exception {
        var dialect = new PostgresJdbcStoreDialect();
        String sql = dialect.getListKeysSql("/notes/");

        assertTrue(
                sql.contains(
                        "item_key::text COLLATE pg_catalog.\"C\" >= ?"
                                + " AND item_key::text COLLATE pg_catalog.\"C\" < ?"),
                sql);
        assertTrue(sql.contains("ORDER BY item_key LIMIT ? OFFSET ?"), sql);

        PreparedStatement ps = mock(PreparedStatement.class);
        assertEquals(4, dialect.bindListKeysAddress(ps, "ns", "/notes/"));
        verify(ps).setString(1, "ns");
        verify(ps).setString(2, "/notes/");
        verify(ps).setString(3, "/notes0");
        verifyNoMoreInteractions(ps);
    }

    @Test
    void listKeysFallsBackToLikeWithoutSafeUpperBound() throws Exception {
        var dialect = new PostgresJdbcStoreDialect();
        String max = "\uDBFF\uDFFF";
        for (String prefix : List.of(max, "/\uD83D\uDE00", "/\u00E4", "\u007F")) {
            String sql = dialect.getListKeysSql(prefix);
            assertTrue(sql.contains("LIKE ? ESCAPE '!'"), sql);

            PreparedStatement ps = mock(PreparedStatement.class);
            assertEquals(3, dialect.bindListKeysAddress(ps, "ns", prefix));
            verify(ps).setString(1, "ns");
            verify(ps).setString(2, prefix + "%");
            verifyNoMoreInteractions(ps);
        }
        assertTrue(
                dialect.getListKeysSql("\u007E").contains(">= ? AND"),
                "0x7E has an ASCII successor and should use the range predicate");
    }

    @Test
    void listKeysWithoutPrefixReadsTheNamespace() throws Exception {
        var dialect = new PostgresJdbcStoreDialect();
        String sql = dialect.getListKeysSql("");

        assertEquals(
                "SELECT item_key FROM %s WHERE namespace_path = ?"
                        + " ORDER BY item_key LIMIT ? OFFSET ?",
                sql);

        PreparedStatement ps = mock(PreparedStatement.class);
        assertEquals(2, dialect.bindListKeysAddress(ps, "ns", ""));
        verify(ps).setString(1, "ns");
        verifyNoMoreInteractions(ps);
    }

    @Test
    void nonPostgresFallbackKeepsThePortableLikeQuery() throws Exception {
        var dialect = new PostgresJdbcStoreDialect(false);
        String sql = dialect.getListKeysSql("/notes/");

        assertTrue(sql.contains("item_key LIKE ? ESCAPE '!'"), sql);
        assertTrue(sql.contains("ORDER BY item_key LIMIT ? OFFSET ?"), sql);

        PreparedStatement ps = mock(PreparedStatement.class);
        assertEquals(3, dialect.bindListKeysAddress(ps, "ns", "/notes/"));
        verify(ps).setString(1, "ns");
        verify(ps).setString(2, "/notes/%");
        verifyNoMoreInteractions(ps);
    }
}
