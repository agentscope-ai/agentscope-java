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

import io.agentscope.core.state.State;
import io.agentscope.extensions.jdbc.H2TestSupport;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for saving an empty list through {@link JdbcAgentStateStore}.
 *
 * <p>{@link io.agentscope.core.state.AgentStateStore#save(String, String, String, List)} takes
 * the full list, so an empty list clears what is stored under the key. Other stores rewrite the
 * list to empty; the JDBC store used to return before touching the database, leaving the previous
 * items readable.
 */
@DisplayName("JdbcAgentStateStore saving an empty list")
class JdbcAgentStateStoreEmptyListTest {

    record TestState(String value) implements State {}

    private JdbcAgentStateStore store;

    @BeforeEach
    void setUp() {
        DataSource ds = H2TestSupport.createDataSource("state_store_empty_list_test");
        // Tables are created and validated by the dialect builder in one pass.
        AbstractJdbcDialect dialect = AbstractJdbcDialect.from(ds).build();
        store = new JdbcAgentStateStore(ds, dialect);
    }

    @Test
    @DisplayName("Should clear the stored list when an empty list is saved")
    void emptyListClearsStoredItems() {
        store.save("user1", "s1", "messages", List.of(new TestState("a"), new TestState("b")));

        store.save("user1", "s1", "messages", List.of());

        assertEquals(List.of(), store.getList("user1", "s1", "messages", TestState.class));
    }

    @Test
    @DisplayName("Should leave other keys and sessions untouched when clearing a list")
    void emptyListLeavesOtherStateAlone() {
        store.save("user1", "s1", "messages", List.of(new TestState("a")));
        store.save("user1", "s1", "other", List.of(new TestState("x")));
        store.save("user1", "s1", "single", new TestState("v"));
        store.save("user1", "s2", "messages", List.of(new TestState("y")));

        store.save("user1", "s1", "messages", List.of());

        assertEquals(List.of(), store.getList("user1", "s1", "messages", TestState.class));
        assertEquals(
                List.of(new TestState("x")),
                store.getList("user1", "s1", "other", TestState.class));
        assertEquals(
                new TestState("v"),
                store.get("user1", "s1", "single", TestState.class).orElseThrow());
        assertEquals(
                List.of(new TestState("y")),
                store.getList("user1", "s2", "messages", TestState.class));
    }

    @Test
    @DisplayName("Should accept a new list after clearing the stored one")
    void listCanBeSavedAgainAfterClearing() {
        store.save("user1", "s1", "messages", List.of(new TestState("a"), new TestState("b")));
        store.save("user1", "s1", "messages", List.of());

        store.save("user1", "s1", "messages", List.of(new TestState("c")));

        assertEquals(
                List.of(new TestState("c")),
                store.getList("user1", "s1", "messages", TestState.class));
    }

    @Test
    @DisplayName("Should accept an empty list for a key that never had items")
    void emptyListOnMissingKeyIsHarmless() {
        store.save("user1", "s1", "messages", List.of());

        assertEquals(List.of(), store.getList("user1", "s1", "messages", TestState.class));
    }
}
