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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.Test;

class SqliteJdbcStoreDialectTest {

    @Test
    void listKeysUsesBinaryRangeOnUtf8Connection() throws Exception {
        var dialect = new SqliteJdbcStoreDialect();
        var query = dialect.listKeysQuery(sqliteEncodingConnection("UTF-8"), "ns", "/notes/");

        assertTrue(
                query.sql()
                        .contains("item_key COLLATE BINARY >= ? AND item_key COLLATE BINARY < ?"),
                query.sql());
        assertTrue(query.sql().contains("ORDER BY item_key LIMIT ? OFFSET ?"), query.sql());
        assertEquals(List.of("ns", "/notes/", "/notes0"), query.parameters());
    }

    @Test
    void listKeysFallsBackToByteComparisonOnNonUtf8Connection() throws Exception {
        var dialect = new SqliteJdbcStoreDialect();
        var query = dialect.listKeysQuery(sqliteEncodingConnection("UTF-16le"), "ns", "/notes/");

        assertTrue(
                query.sql().contains("instr(CAST(item_key AS BLOB), CAST(? AS BLOB)) = 1"),
                query.sql());
        assertEquals(List.of("ns", "/notes/"), query.parameters());
    }

    @Test
    void unicodePrefixUsesRangeOnUtf8Connection() throws Exception {
        var dialect = new SqliteJdbcStoreDialect();
        var query = dialect.listKeysQuery(sqliteEncodingConnection("UTF-8"), "ns", "/\uD83D\uDE00");

        assertTrue(query.sql().contains("COLLATE BINARY >= ?"), query.sql());
        assertEquals(List.of("ns", "/\uD83D\uDE00", "/\uD83D\uDE01"), query.parameters());
    }

    @Test
    void listKeysWithoutPrefixReadsTheNamespaceWithoutProbingEncoding() throws Exception {
        var dialect = new SqliteJdbcStoreDialect();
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
    void failedEncodingProbeKeepsByteComparison() throws Exception {
        var dialect = new SqliteJdbcStoreDialect();
        Connection connection = mock(Connection.class);
        when(connection.createStatement()).thenThrow(new SQLException("closed"));
        var query = dialect.listKeysQuery(connection, "ns", "/notes/");

        assertTrue(query.sql().contains("instr("), query.sql());
        assertEquals(List.of("ns", "/notes/"), query.parameters());
    }

    @Test
    void maximumCodePointPrefixFallsBackToByteComparison() throws Exception {
        var dialect = new SqliteJdbcStoreDialect();
        var query = dialect.listKeysQuery(sqliteEncodingConnection("UTF-8"), "ns", "\uDBFF\uDFFF");

        assertTrue(query.sql().contains("instr("), query.sql());
        assertEquals(List.of("ns", "\uDBFF\uDFFF"), query.parameters());
    }

    private static Connection sqliteEncodingConnection(String encoding) throws Exception {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet row = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("PRAGMA encoding")).thenReturn(row);
        when(row.next()).thenReturn(true);
        when(row.getString(1)).thenReturn(encoding);
        return connection;
    }
}
