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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.Test;

class PostgresJdbcStoreDialectTest {

    @Test
    void listKeysUsesRangeWhenPrefixHasAsciiUpperBound() throws Exception {
        var dialect = new PostgresJdbcStoreDialect();
        Connection connection = mock(Connection.class);
        var query = dialect.listKeysQuery(connection, "ns", "/notes/");

        assertTrue(query.sql().startsWith("SELECT item_key FROM"), query.sql());
        assertTrue(
                query.sql()
                        .contains(
                                "WHERE namespace_path = ?"
                                        + " AND item_key::text COLLATE pg_catalog.\"C\" >= ?"
                                        + " AND item_key::text COLLATE pg_catalog.\"C\" < ?"
                                        + " ORDER BY item_key LIMIT ? OFFSET ?"),
                query.sql());
        assertEquals(List.of("ns", "/notes/", "/notes0"), query.parameters());
        verifyNoInteractions(connection);
    }

    @Test
    void listKeysUsesRangeForUnicodePrefixOnUtf8Connection() throws Exception {
        var dialect = new PostgresJdbcStoreDialect();
        Connection connection = mock(Connection.class);
        stubUtf8(connection, true);
        var query = dialect.listKeysQuery(connection, "ns", "/\u7B14\u8BB0");

        assertTrue(query.sql().contains(">= ? AND"), query.sql());
        assertTrue(query.sql().contains("< ?"), query.sql());
        assertEquals(List.of("ns", "/\u7B14\u8BB0", "/\u7B14\u8BB1"), query.parameters());
    }

    @Test
    void listKeysFallsBackToLikeWithoutSafeUpperBoundOrUtf8Connection() throws Exception {
        var dialect = new PostgresJdbcStoreDialect();
        String max = "\uDBFF\uDFFF";
        Connection noProbe = mock(Connection.class);
        var maxQuery = dialect.listKeysQuery(noProbe, "ns", max);
        assertTrue(maxQuery.sql().contains("LIKE ? ESCAPE '!'"), maxQuery.sql());
        assertEquals(List.of("ns", max + "%"), maxQuery.parameters());
        verifyNoInteractions(noProbe);

        for (String prefix : List.of("/\uD83D\uDE00", "/\u00E4", "\u007F")) {
            Connection connection = mock(Connection.class);
            stubUtf8(connection, false);
            var query = dialect.listKeysQuery(connection, "ns", prefix);
            assertTrue(query.sql().contains("LIKE ? ESCAPE '!'"), query.sql());
            assertEquals(List.of("ns", prefix + "%"), query.parameters());
        }
        Connection tilde = mock(Connection.class);
        assertTrue(
                dialect.listKeysQuery(tilde, "ns", "\u007E").sql().contains(">= ? AND"),
                "0x7E has an ASCII successor and should use the range predicate");
        verifyNoInteractions(tilde);

        Connection utf8 = mock(Connection.class);
        stubUtf8(utf8, true);
        var del = dialect.listKeysQuery(utf8, "ns", "\u007F");
        assertTrue(del.sql().contains(">= ? AND"), del.sql());
        assertEquals(List.of("ns", "\u007F", "\u0080"), del.parameters());
    }

    @Test
    void listKeysEscapesLikeMetacharacters() throws Exception {
        var dialect = new PostgresJdbcStoreDialect();
        Connection connection = mock(Connection.class);
        stubUtf8(connection, false);
        var query = dialect.listKeysQuery(connection, "ns", "/a_b%c!\u00E4");

        assertTrue(query.sql().contains("LIKE ? ESCAPE '!'"), query.sql());
        assertEquals(List.of("ns", "/a!_b!%c!!\u00E4%"), query.parameters());
    }

    @Test
    void listKeysWithoutPrefixReadsTheNamespace() throws Exception {
        var dialect = new PostgresJdbcStoreDialect();
        for (String prefix : new String[] {null, ""}) {
            Connection connection = mock(Connection.class);
            var query = dialect.listKeysQuery(connection, "ns", prefix);

            assertTrue(
                    query.sql()
                            .contains(
                                    "WHERE namespace_path = ? ORDER BY item_key LIMIT ? OFFSET ?"),
                    query.sql());
            assertEquals(List.of("ns"), query.parameters());
            verifyNoInteractions(connection);
        }
    }

    @Test
    void nonPostgresFallbackKeepsThePortableLikeQuery() throws Exception {
        var dialect = new PostgresJdbcStoreDialect(false);
        var query = dialect.listKeysQuery(mock(Connection.class), "ns", "/notes/");

        assertTrue(query.sql().contains("item_key LIKE ? ESCAPE '!'"), query.sql());
        assertTrue(query.sql().contains("ORDER BY item_key LIMIT ? OFFSET ?"), query.sql());
        assertEquals(List.of("ns", "/notes/%"), query.parameters());

        var empty = dialect.listKeysQuery(mock(Connection.class), "ns", null);
        assertTrue(empty.sql().contains("item_key LIKE ? ESCAPE '!'"), empty.sql());
        assertEquals(List.of("ns", "%"), empty.parameters());
    }

    @Test
    void listKeysPropagatesEncodingProbeFailure() throws Exception {
        var dialect = new PostgresJdbcStoreDialect();
        Connection connection = mock(Connection.class);
        when(connection.createStatement()).thenThrow(new SQLException("closed"));

        assertThrows(
                SQLException.class, () -> dialect.listKeysQuery(connection, "ns", "/\u7B14\u8BB0"));
    }

    private static void stubUtf8(Connection connection, boolean utf8) throws Exception {
        Statement statement = mock(Statement.class);
        ResultSet row = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(row);
        when(row.next()).thenReturn(true);
        when(row.getBoolean(1)).thenReturn(utf8);
    }
}
