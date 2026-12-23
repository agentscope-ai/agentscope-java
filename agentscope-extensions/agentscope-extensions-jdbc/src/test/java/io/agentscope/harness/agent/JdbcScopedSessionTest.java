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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.state.State;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.state.JdbcAgentStateStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JdbcScopedSessionTest {
    private static final String ID = "long-name".repeat(40) + "\"\\末";

    private record Value(String text) implements State {}

    @Test
    void namedListUsesNativeRowsAndDeletesItsHash(@TempDir Path root) throws Exception {
        var ds = dataSource(root);
        var dialect = AbstractJdbcDialect.from(ds).sessionStateTableName("sessions").build();
        var store = AgentScopedStateStore.scope(new JdbcAgentStateStore(ds, dialect), "agent");
        var items = IntStream.range(0, 21).mapToObj(i -> new Value(i + "x".repeat(120))).toList();
        try (var conn = ds.getConnection();
                var sql = conn.createStatement()) {
            sql.execute("ALTER TABLE sessions ALTER COLUMN state_data VARCHAR(2048) NOT NULL");
            store.save(null, ID, "list", items.subList(0, 20));
            // A full rewrite would discard this marker on an existing item.
            assertEquals(
                    1, sql.executeUpdate("UPDATE sessions SET version = 97 WHERE item_index = 1"));
            store.save(null, ID, "list", items);
            assertEquals(items, store.getList(null, ID, "list", Value.class));
            assertEquals(23, rows(sql)); // header, 21 native items, and one native hash
            assertEquals(Set.of(ID), store.listSessionIds(null));
            try (var rs =
                    sql.executeQuery(
                            "SELECT state_data, version FROM sessions WHERE item_index = 1")) {
                assertTrue(rs.next());
                assertEquals(JsonUtils.getJsonCodec().toJson(items.get(0)), rs.getString(1));
                assertEquals(97, rs.getLong(2));
            }
            store.save(null, ID, "list", List.of());
            assertTrue(store.getList(null, ID, "list", Value.class).isEmpty());
            assertEquals(2, rows(sql));
            assertEquals(Set.of(ID), store.listSessionIds(null));
            store.delete(null, ID, "list");
            assertEquals(0, rows(sql));
            assertFalse(store.exists(null, ID));
        }
    }

    @Test
    void independentWritersAndDeletion(@TempDir Path root) throws Exception {
        var ds = dataSource(root);
        var dialect = AbstractJdbcDialect.from(ds).sessionStateTableName("sessions").build();
        var a = AgentScopedStateStore.scope(new JdbcAgentStateStore(ds, dialect), "agent");
        var b = AgentScopedStateStore.scope(new JdbcAgentStateStore(ds, dialect), "agent");
        var v = new Value("ok");
        try (var conn = ds.getConnection();
                var sql = conn.createStatement()) {
            sql.execute("ALTER TABLE sessions ALTER COLUMN state_data VARCHAR(2048) NOT NULL");
            var tooLarge = new Value("v".repeat(3000));
            assertEquals(-1, a.saveIfVersion(null, ID, "k", v, 1));
            assertThrows(RuntimeException.class, () -> a.save(null, ID, "k", tooLarge));
            assertThrows(RuntimeException.class, () -> a.save(null, ID, "k", List.of(tooLarge)));
            assertThrows(RuntimeException.class, () -> a.saveIfVersion(null, ID, "k", tooLarge, 0));
            assertFalse(b.exists(null, ID));
            assertTrue(b.listSessionIds(null).isEmpty());
            assertEquals(0, rows(sql));

            var start = new CyclicBarrier(2);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var left =
                        pool.submit(
                                () -> {
                                    start.await(10, TimeUnit.SECONDS);
                                    a.save(null, ID, "a", v);
                                    return a.saveIfVersion(null, ID, "k", v, 0);
                                });
                var right =
                        pool.submit(
                                () -> {
                                    start.await(10, TimeUnit.SECONDS);
                                    b.save(null, ID, "b", v);
                                    return b.saveIfVersion(null, ID, "k", v, 0);
                                });
                assertEquals(
                        Set.of(1L, -1L),
                        Set.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS)));
            } finally {
                pool.shutdownNow();
            }
            assertEquals(3, rows(sql));
            assertEquals(1, a.getVersioned(null, ID, "a", Value.class).version());
            assertEquals(1, b.getVersioned(null, ID, "b", Value.class).version());
            assertEquals(2, b.saveIfVersion(null, ID, "k", new Value("updated"), 1));
            a.save(null, ID, "k", List.of(v));
            assertEquals(List.of(v), b.getList(null, ID, "k", Value.class));
            b.delete(null, ID, "k");
            assertTrue(a.get(null, ID, "k", Value.class).isEmpty());
            assertTrue(a.getList(null, ID, "k", Value.class).isEmpty());
            assertEquals(Set.of(ID), b.listSessionIds("__anon__"));
            assertEquals(2, rows(sql));
            b.delete(null, ID);
            assertTrue(a.listSessionIds(null).isEmpty());
            assertEquals(0, rows(sql));
            assertEquals(1, a.saveIfVersion(null, ID, "k", v, 0));
            assertEquals(Set.of(ID), b.listSessionIds(null));
            var race = Executors.newSingleThreadExecutor();
            try {
                for (int i = 0; i < 12; i++) {
                    var raceStart = new CyclicBarrier(2);
                    var write =
                            race.submit(
                                    () -> {
                                        raceStart.await(10, TimeUnit.SECONDS);
                                        a.save(null, ID, "k", v);
                                        return null;
                                    });
                    raceStart.await(10, TimeUnit.SECONDS);
                    b.delete(null, ID);
                    write.get(10, TimeUnit.SECONDS);
                    boolean present = a.get(null, ID, "k", Value.class).isPresent();
                    assertEquals(present, b.exists(null, ID));
                    assertEquals(present ? Set.of(ID) : Set.of(), b.listSessionIds(null));
                    assertEquals(present ? 1 : 0, rows(sql));
                }
            } finally {
                race.shutdownNow();
            }
        }
    }

    private static int rows(java.sql.Statement sql) throws Exception {
        try (var r = sql.executeQuery("SELECT COUNT(*) FROM sessions")) {
            assertTrue(r.next());
            return r.getInt(1);
        }
    }

    private static JdbcDataSource dataSource(Path root) {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:file:" + root.resolve("snapshots"));
        return ds;
    }

    @Test
    void processRestartAndPhysicalDeletion(@TempDir Path root) throws Exception {
        for (String stage : List.of("write", "resume-delete", "audit")) {
            var process =
                    new ProcessBuilder(
                                    Path.of(System.getProperty("java.home"), "bin", "java")
                                            .toString(),
                                    "-cp",
                                    System.getProperty(
                                            "surefire.test.class.path",
                                            System.getProperty("java.class.path")),
                                    JdbcScopedSessionTest.class.getName(),
                                    root.toString(),
                                    stage)
                            .inheritIO()
                            .start();
            try {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS), stage);
                assertEquals(0, process.exitValue(), stage);
            } finally {
                process.destroyForcibly();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var ds = dataSource(Path.of(args[0]));
        var store =
                AgentScopedStateStore.scope(
                        new JdbcAgentStateStore(
                                ds,
                                AbstractJdbcDialect.from(ds)
                                        .sessionStateTableName("sessions")
                                        .build()),
                        "agent");
        var v = new Value("persisted");
        switch (args[1]) {
            case "write" -> {
                store.save(null, ID, "key", v);
                store.save(null, ID, "key", List.of(v));
            }
            case "resume-delete" -> {
                assertEquals(Set.of(ID), store.listSessionIds(null));
                assertEquals(v, store.get(null, ID, "key", Value.class).orElseThrow());
                assertEquals(List.of(v), store.getList(null, ID, "key", Value.class));
                store.delete(null, ID);
            }
            case "audit" -> {
                assertTrue(store.listSessionIds(null).isEmpty());
                try (var conn = ds.getConnection();
                        var sql = conn.createStatement()) {
                    assertEquals(0, rows(sql));
                }
            }
            default -> throw new IllegalArgumentException(args[1]);
        }
    }
}
