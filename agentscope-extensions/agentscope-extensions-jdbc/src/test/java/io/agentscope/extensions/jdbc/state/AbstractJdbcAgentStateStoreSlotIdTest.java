/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.jdbc.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.state.State;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for the session slot id of a user id that contains {@code ':'}.
 *
 * <p>A slot id is {@code <user>:<sessionId>} and everything before the first {@code :} is the
 * user. A literal {@code :} inside the user id therefore made two identities share one slot, for
 * example {@code ("team:alice", "report")} and {@code ("team", "alice:report")}: the later write
 * replaced the other identity's state, {@code listSessionIds("team")} listed {@code
 * alice:report}, and either identity could delete the session of the other.
 */
@DisplayName("JdbcAgentStateStore slot ids for user ids containing ':'")
abstract class AbstractJdbcAgentStateStoreSlotIdTest {

    record TestState(String value) implements State {}

    private JdbcAgentStateStore store;

    /** A data source on an empty database of the dialect under test. */
    protected abstract DataSource newDataSource();

    @BeforeEach
    void setUp() {
        DataSource ds = newDataSource();
        // Tables are created and validated by the dialect builder in one pass.
        AbstractJdbcDialect dialect = AbstractJdbcDialect.from(ds).build();
        store = new JdbcAgentStateStore(ds, dialect);
    }

    @Test
    @DisplayName("Should keep the state of two identities whose slot ids used to coincide")
    void colonUserIdDoesNotShareStateWithAnotherUser() {
        store.save("team:alice", "report", "k", new TestState("team:alice / report"));
        store.save("team", "alice:report", "k", new TestState("team / alice:report"));

        assertEquals(
                Optional.of(new TestState("team:alice / report")),
                store.get("team:alice", "report", "k", TestState.class));
        assertEquals(
                Optional.of(new TestState("team / alice:report")),
                store.get("team", "alice:report", "k", TestState.class));
    }

    @Test
    @DisplayName("Should list a session only under the user that saved it")
    void listSessionIdsKeepsUsersApart() {
        store.save("team:alice", "report", "k", new TestState("v"));

        assertEquals(Set.of(), store.listSessionIds("team"));
        assertEquals(Set.of("report"), store.listSessionIds("team:alice"));
    }

    @Test
    @DisplayName("Should not let one identity delete the session of another")
    void deleteKeepsUsersApart() {
        store.save("team:alice", "report", "k", new TestState("v"));

        store.delete("team", "alice:report");

        assertEquals(
                Optional.of(new TestState("v")),
                store.get("team:alice", "report", "k", TestState.class));
    }

    @Test
    @DisplayName("Should not report a session for an identity that only coincided")
    void existsKeepsUsersApart() {
        store.save("team:alice", "report", "k", new TestState("v"));

        assertFalse(store.exists("team", "alice:report"));
        assertTrue(store.exists("team:alice", "report"));
    }

    @Test
    @DisplayName("Should give each identity a version sequence of its own")
    void versionedWritesKeepUsersApart() {
        assertEquals(1L, store.saveIfVersion("team:alice", "report", "k", new TestState("a"), 0L));

        // Both writes used to land in one slot, so the second one found version 1 and conflicted.
        assertEquals(1L, store.saveIfVersion("team", "alice:report", "k", new TestState("b"), 0L));
    }

    @ParameterizedTest(name = "userId \"{0}\"")
    @ValueSource(strings = {"plain", "a.b", "user/example", "u_anon_x"})
    @DisplayName("Should keep the slot id of a user id without ':' or '%'")
    void userWithoutSpecialCharactersIsUnchanged(String userId) {
        store.save(userId, "report", "k", new TestState("v"));

        assertEquals(
                Optional.of(new TestState("v")), store.get(userId, "report", "k", TestState.class));
        assertEquals(Set.of("report"), store.listSessionIds(userId));
    }

    @Test
    @DisplayName("Should keep a session id that contains ':' readable")
    void sessionIdMayContainColons() {
        store.save("team", "report:2026", "k", new TestState("v"));

        assertEquals(
                Optional.of(new TestState("v")),
                store.get("team", "report:2026", "k", TestState.class));
        assertEquals(Set.of("report:2026"), store.listSessionIds("team"));
    }

    @Test
    @DisplayName("Should keep a user id spelled like an encoding apart from the encoded user")
    void literalEncodingTextIsDistinctFromEncodedUser() {
        store.save("team:alice", "report", "k", new TestState("encoded"));
        store.save("team%3Aalice", "report", "k", new TestState("literal"));

        assertEquals(
                Optional.of(new TestState("encoded")),
                store.get("team:alice", "report", "k", TestState.class));
        assertEquals(
                Optional.of(new TestState("literal")),
                store.get("team%3Aalice", "report", "k", TestState.class));
        assertEquals(Set.of("report"), store.listSessionIds("team:alice"));
        assertEquals(Set.of("report"), store.listSessionIds("team%3Aalice"));
    }
}
