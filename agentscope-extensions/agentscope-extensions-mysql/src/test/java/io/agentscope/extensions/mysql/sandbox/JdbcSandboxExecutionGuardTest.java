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
package io.agentscope.extensions.mysql.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.sandbox.SandboxIsolationKey;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class JdbcSandboxExecutionGuardTest {

    private final DataSource dataSource = mock(DataSource.class);
    private final PreparedStatement acquire = mock(PreparedStatement.class);
    private final PreparedStatement release = mock(PreparedStatement.class);

    @BeforeEach
    void setUp() throws SQLException {
        Connection connection = mock(Connection.class);
        ResultSet result = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement("SELECT GET_LOCK(?, ?)")).thenReturn(acquire);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(release);
        when(acquire.executeQuery()).thenReturn(result);
        when(result.next()).thenReturn(true);
        when(result.getInt(1)).thenReturn(1);
    }

    @ParameterizedTest
    @CsvSource({"1, 1", "500, 1", "1000, 1", "1500, 1", "3000, 3"})
    void bindsAtLeastOneSecondForPositiveTimeouts(long millis, int seconds) throws Exception {
        var guard =
                JdbcSandboxExecutionGuard.builder(dataSource)
                        .lockTimeout(Duration.ofMillis(millis))
                        .build();

        guard.tryEnter(session("test")).close();

        verify(acquire).setInt(2, seconds);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, Integer.MAX_VALUE + 1L})
    void rejectsTimeoutsOutsidePositiveIntRange(long seconds) {
        var builder = JdbcSandboxExecutionGuard.builder(dataSource);
        assertThrows(
                IllegalArgumentException.class,
                () -> builder.lockTimeout(Duration.ofSeconds(seconds)));
    }

    @Test
    void preservesLockNamesAtTheMySqlLimit() throws Exception {
        var guard = JdbcSandboxExecutionGuard.builder(dataSource).build();
        String id = "x".repeat(32);
        guard.tryEnter(session(id)).close();

        verify(acquire).setString(1, "agentscope:sandbox:lock:session:" + id);
    }

    @Test
    void longNamesWithTheSameStringHashUseDistinctLocksMatchingTheJdbcDialect() throws Exception {
        var guard = JdbcSandboxExecutionGuard.builder(dataSource).build();
        String common = "x".repeat(31);
        String first = common + "Aa";
        String second = common + "BB";
        assertEquals(first.hashCode(), second.hashCode());

        guard.tryEnter(session(first)).close();
        guard.tryEnter(session(second)).close();

        // The unified JDBC MySQL dialect uses the first 32 hex digits of the full name's SHA-256.
        List<String> expected =
                List.of(
                        "agentscope:sandbox:lock:session:04969ad4cfef61adfd929fe4dfb8451a",
                        "agentscope:sandbox:lock:session:3eda0ad36d802b8785290addb4daf5df");
        var calls = inOrder(acquire, release);
        for (String name : expected) {
            calls.verify(acquire).setString(1, name);
            calls.verify(release).setString(1, name);
        }
    }

    private static SandboxIsolationKey session(String id) {
        return SandboxIsolationKey.resolve(
                        IsolationScope.SESSION,
                        RuntimeContext.builder().sessionId(id).build(),
                        "agent")
                .orElseThrow();
    }
}
