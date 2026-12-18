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
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

class SqliteJdbcStoreDialectTest {

    @Test
    void listKeysUsesBinaryRangeOnUtf8Connection() throws Exception {
        var dialect = new SqliteJdbcStoreDialect();
        Connection connection = sqliteEncodingConnection("UTF-8");
        String sql = dialect.getListKeysSql(connection, "/notes/");

        assertTrue(
                sql.contains("item_key COLLATE BINARY >= ? AND item_key COLLATE BINARY < ?"), sql);
        assertTrue(sql.contains("ORDER BY item_key LIMIT ? OFFSET ?"), sql);

        PreparedStatement ps = mock(PreparedStatement.class);
        assertEquals(4, dialect.bindListKeysAddress(ps, connection, "ns", "/notes/"));
        verify(ps).setString(1, "ns");
        verify(ps).setString(2, "/notes/");
        verify(ps).setString(3, "/notes0");
        verifyNoMoreInteractions(ps);
    }

    @Test
    void listKeysFallsBackToByteComparisonOnNonUtf8Connection() throws Exception {
        var dialect = new SqliteJdbcStoreDialect();
        Connection connection = sqliteEncodingConnection("UTF-16le");
        String sql = dialect.getListKeysSql(connection, "/notes/");

        assertTrue(sql.contains("instr(CAST(item_key AS BLOB), CAST(? AS BLOB)) = 1"), sql);

        PreparedStatement ps = mock(PreparedStatement.class);
        assertEquals(3, dialect.bindListKeysAddress(ps, connection, "ns", "/notes/"));
        verify(ps).setString(1, "ns");
        verify(ps).setString(2, "/notes/");
        verifyNoMoreInteractions(ps);

        // Connection-free rendering keeps the byte comparison as well.
        assertTrue(dialect.getListKeysSql("/notes/").contains("instr("));
    }

    @Test
    void listKeysWithoutPrefixReadsTheNamespace() throws Exception {
        var dialect = new SqliteJdbcStoreDialect();
        Connection connection = sqliteEncodingConnection("UTF-8");

        assertEquals(
                "SELECT item_key FROM %s WHERE namespace_path = ?"
                        + " ORDER BY item_key LIMIT ? OFFSET ?",
                dialect.getListKeysSql(connection, ""));

        PreparedStatement ps = mock(PreparedStatement.class);
        assertEquals(2, dialect.bindListKeysAddress(ps, connection, "ns", ""));
        verify(ps).setString(1, "ns");
        verifyNoMoreInteractions(ps);
    }

    @Test
    void unicodePrefixUsesRangeOnUtf8Connection() throws Exception {
        var dialect = new SqliteJdbcStoreDialect();
        Connection connection = sqliteEncodingConnection("UTF-8");
        String emoji = "\uD83D\uDE00";

        assertTrue(dialect.getListKeysSql(connection, emoji).contains("COLLATE BINARY >= ?"));

        PreparedStatement ps = mock(PreparedStatement.class);
        assertEquals(4, dialect.bindListKeysAddress(ps, connection, "ns", emoji));
        verify(ps).setString(1, "ns");
        verify(ps).setString(2, emoji);
        verify(ps).setString(3, "\uD83D\uDE01");
        verifyNoMoreInteractions(ps);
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
