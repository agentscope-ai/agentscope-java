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
package io.agentscope.extensions.mysql.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

/**
 * Unit tests for {@link MysqlAgentStateStore} optimistic-concurrency versioning.
 *
 * <p>Uses Mockito to mock JDBC resources so no real MySQL server is required. These tests cover
 * the {@code saveIfVersion} UNVERSIONED path and the {@code readVersion} method, which were
 * not covered by any existing tests.
 */
@DisplayName("MysqlAgentStateStore versioning")
class MysqlAgentStateStoreTest {

    record TestState(String value) implements State {}

    @Mock private DataSource dataSource;
    @Mock private Connection connection;
    @Mock private PreparedStatement preparedStatement;
    @Mock private ResultSet resultSet;

    private AutoCloseable mocks;

    @BeforeEach
    void setUp() throws SQLException {
        mocks = MockitoAnnotations.openMocks(this);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(preparedStatement.executeUpdate()).thenReturn(1);
        // The constructor runs, in order for the createIfNotExist=false path used by newStore():
        // verifyDatabaseExists, verifyTableExists, ensureVersionColumn. The first three need
        // resultSet.next() -> true, and the trailing false is the default for anything after them,
        // so
        // a mock that never answers false cannot make a read loop spin.
        when(resultSet.next()).thenReturn(true, true, true, false);
        // ensureVersionColumn: COUNT(*) returns 1 (column exists, no ALTER needed)
        when(resultSet.getInt(1)).thenReturn(1);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mocks != null) {
            mocks.close();
        }
    }

    private MysqlAgentStateStore newStore() {
        return new MysqlAgentStateStore(dataSource, "agentscope", "agentscope_sessions", false);
    }

    // ------------------------------------------------------------------
    //  saveIfVersion UNVERSIONED — must not deserialize State.class
    // ------------------------------------------------------------------

    @Test
    @DisplayName("saveIfVersion with UNVERSIONED returns readVersion without deserializing State")
    void saveIfVersionUnconditionalUsesReadVersion() throws SQLException {
        // The UNVERSIONED path calls save() then readVersion(). We verify that readVersion
        // only reads the 'version' column and never touches 'state_data'.
        MysqlAgentStateStore store = newStore();

        // save() issues an INSERT ... ON DUPLICATE KEY UPDATE
        when(preparedStatement.executeUpdate()).thenReturn(1);
        // readVersion() issues SELECT version FROM ...
        when(resultSet.next()).thenReturn(true, true, true, true, true);
        when(resultSet.getLong("version")).thenReturn(42L);

        long version =
                store.saveIfVersion(
                        "user",
                        "session",
                        "agent_state",
                        new TestState("v"),
                        AgentStateStore.UNVERSIONED);

        assertEquals(42L, version);
        // Regression: readVersion must never deserialize state_data as State.class
        verify(resultSet, never()).getString("state_data");
    }

    @Test
    void slotIdEscapesColonSoUserSessionPairsCannotCollide() {
        // ("alice", "team:s1") and ("alice:team", "s1") used to share the row
        // "alice:team:s1"; the escaped encoding keeps them apart.
        assertNotEquals(
                MysqlAgentStateStore.slotId("alice", "team:s1"),
                MysqlAgentStateStore.slotId("alice:team", "s1"));
        // Colon/percent-free ids keep their historical stored form.
        assertEquals("alice:s1", MysqlAgentStateStore.slotId("alice", "s1"));
        // A literal escape sequence in the input cannot forge another pair's slot.
        assertNotEquals(
                MysqlAgentStateStore.slotId("a%b", "c:d"),
                MysqlAgentStateStore.slotId("a", "b%3Ac:d"));
    }

    @Test
    @DisplayName("saveIfVersion with UNVERSIONED on absent key returns version 0")
    void saveIfVersionUnconditionalAbsentKeyReturnsZero() throws SQLException {
        // When the key doesn't exist, readVersion returns 0L.
        MysqlAgentStateStore store = newStore();

        // save() succeeds
        when(preparedStatement.executeUpdate()).thenReturn(1);
        // readVersion(): rs.next() returns false (no row)
        when(resultSet.next()).thenReturn(true, true, true, true, false);

        long version =
                store.saveIfVersion(
                        "user",
                        "session",
                        "absent_key",
                        new TestState("v"),
                        AgentStateStore.UNVERSIONED);

        assertEquals(0L, version);
        verify(resultSet, never()).getString("state_data");
    }

    // ------------------------------------------------------------------
    //  readVersion edge cases
    // ------------------------------------------------------------------

    @Test
    @DisplayName("readVersion returns version when row exists")
    void readVersionReturnsVersionWhenRowExists() throws SQLException {
        // The UNVERSIONED path of saveIfVersion exercises readVersion internally.
        MysqlAgentStateStore store = newStore();

        when(preparedStatement.executeUpdate()).thenReturn(1);
        when(resultSet.next()).thenReturn(true, true, true, true, true);
        when(resultSet.getLong("version")).thenReturn(7L);

        long version =
                store.saveIfVersion(
                        "user",
                        "session",
                        "agent_state",
                        new TestState("v"),
                        AgentStateStore.UNVERSIONED);

        assertEquals(7L, version);
    }

    @Test
    @DisplayName("saveIfVersion with UNVERSIONED propagates SQLException from readVersion")
    void saveIfVersionUnconditionalPropagatesReadVersionException() throws SQLException {
        MysqlAgentStateStore store = newStore();

        // save() succeeds
        when(preparedStatement.executeUpdate()).thenReturn(1);
        // readVersion() throws SQLException
        when(resultSet.next()).thenReturn(true, true, true, true, true);
        when(resultSet.getLong("version")).thenThrow(new SQLException("read failed"));

        assertThrows(
                RuntimeException.class,
                () ->
                        store.saveIfVersion(
                                "user",
                                "session",
                                "agent_state",
                                new TestState("v"),
                                AgentStateStore.UNVERSIONED));
    }

    // ------------------------------------------------------------------
    //  saveIfVersion expectedVersion=0 — migration-backfilled rows (#3162)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("saveIfVersion(0) falls back to CAS update when INSERT hits a duplicate key")
    void saveIfVersionZeroFallsBackToUpdateOnDuplicateKey() throws SQLException {
        // Regression for issue #3162: rows backfilled at version 0 by the ALTER TABLE migration
        // collide with the "row absent" sentinel. The INSERT hits a primary-key conflict; the
        // store must fall back to UPDATE ... WHERE version = 0 instead of reporting a phantom
        // CAS conflict.
        MysqlAgentStateStore store = newStore();
        when(preparedStatement.executeUpdate())
                .thenThrow(new SQLException("Duplicate entry", "23000", 1062))
                .thenReturn(1);

        long newVersion =
                store.saveIfVersion("user", "session", "agent_state", new TestState("v"), 0L);

        assertEquals(1L, newVersion);
    }

    @Test
    @DisplayName("saveIfVersion(0) still reports conflict when the existing row is past version 0")
    void saveIfVersionZeroConflictWhenRowAlreadyVersioned() throws SQLException {
        // The fallback UPDATE matches only version = 0. A row already at version >= 1 means a
        // real concurrent writer won the race — must stay UNVERSIONED.
        MysqlAgentStateStore store = newStore();
        when(preparedStatement.executeUpdate())
                .thenThrow(new SQLException("Duplicate entry", "23000", 1062))
                .thenReturn(0);

        long result = store.saveIfVersion("user", "session", "agent_state", new TestState("v"), 0L);

        assertEquals(AgentStateStore.UNVERSIONED, result);
    }

    @Test
    @DisplayName("auto-created sessions table pins a binary collation on session_id and state_key")
    void createTablePinsBinaryCollationOnKeyColumnsOnly() throws Exception {
        // The table default is utf8mb4_unicode_ci (case-insensitive), so two users whose ids
        // differ only in case would otherwise share session state.
        //
        // With createIfNotExist=true the constructor verifies existence after creating (next ->
        // true) and then runs the INFORMATION_SCHEMA version-column check (next -> true). The
        // DDL itself is picked out of the captured statements rather than by position, so the
        // assertion does not depend on how many statements the constructor issues.
        when(resultSet.next()).thenReturn(true, true, false);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);

        new MysqlAgentStateStore(dataSource, "agentscope", "agentscope_sessions", true);

        verify(connection, atLeastOnce()).prepareStatement(sqlCaptor.capture());
        String ddl =
                sqlCaptor.getAllValues().stream()
                        .filter(sql -> sql.startsWith("CREATE TABLE"))
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new AssertionError(
                                                "No CREATE TABLE was issued: "
                                                        + sqlCaptor.getAllValues()));

        assertTrue(ddl.contains("session_id VARCHAR(255) COLLATE utf8mb4_bin NOT NULL"));
        assertTrue(ddl.contains("state_key VARCHAR(255) COLLATE utf8mb4_bin NOT NULL"));
        assertTrue(ddl.contains("state_data LONGTEXT NOT NULL"));
        assertFalse(ddl.contains("LONGTEXT COLLATE"));
    }

    // ------------------------------------------------------------------
    //  save(List) with an empty list — full-replacement contract
    // ------------------------------------------------------------------

    @Test
    @DisplayName("save with an empty list deletes stored items and persists the cleared hash")
    void saveListEmptyDeletesExistingItemsAndPersistsClearedState() throws SQLException {
        // Regression: save(...) with an empty list must not be a silent no-op. The save(List)
        // contract is full replacement, so clearing must delete the stored items and persist
        // the empty-list hash — otherwise a cleared list resurrects after a restart.
        MysqlAgentStateStore store = newStore();
        // Constructor: database check, table check, version-column COUNT. Save: stored hash
        // row exists ("stale_hash"), and one list item row is present (max_index = 0,
        // wasNull = false -> existingCount = 1).
        when(resultSet.next()).thenReturn(true, true, true, true, true, false);
        when(resultSet.getString("state_data")).thenReturn("stale_hash");
        when(resultSet.getInt("max_index")).thenReturn(0);

        store.save("user", "session", "list", List.of());

        // Exactly two updates ran: the item DELETE and the hash upsert. The rewrite pass
        // re-inserts nothing (a single empty executeBatch).
        verify(preparedStatement, times(2)).executeUpdate();
        verify(preparedStatement, times(1)).executeBatch();
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sqlCaptor.capture());
        List<String> statements = sqlCaptor.getAllValues();
        assertTrue(
                statements.stream()
                        .anyMatch(
                                sql ->
                                        sql.startsWith("DELETE FROM")
                                                && sql.contains("state_key = ?")),
                "Expected the stored list items to be deleted, got: " + statements);
        assertTrue(
                statements.stream().anyMatch(sql -> sql.contains("ON DUPLICATE KEY UPDATE")),
                "Expected the cleared-list hash to be upserted, got: " + statements);

        // After the delete, reading the list back yields nothing.
        when(resultSet.next()).thenReturn(false);
        assertTrue(store.getList("user", "session", "list", TestState.class).isEmpty());
    }
}
