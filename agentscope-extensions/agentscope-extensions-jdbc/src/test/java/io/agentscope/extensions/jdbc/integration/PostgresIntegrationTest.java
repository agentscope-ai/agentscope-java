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
package io.agentscope.extensions.jdbc.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.state.State;
import io.agentscope.extensions.jdbc.JdbcDistributedStore;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.skill.JdbcAgentSkillRepository;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.sandbox.SandboxIsolationKey;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotClient;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Testcontainers integration test for PostgreSQL — validates all four components
 * with a real PostgreSQL database, especially ON CONFLICT UPSERT and BYTEA handling.
 *
 * <p>Requires Docker. Run with:
 * {@code mvn -pl agentscope-extensions/agentscope-extensions-jdbc -am verify -Pintegration}
 *
 * @author shanhongyu
 */
@Testcontainers
@TestMethodOrder(MethodOrderer.DisplayName.class)
class PostgresIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16").withDatabaseName("agentscope");

    /** Explicit cache root — versioned reads never touch the real home. */
    @TempDir Path cacheDir;

    record TestState(String value) implements State {}

    @Test
    @DisplayName("00: KV literal prefix paging and ordered batched reads")
    void kvPrefixAndBatchReadContracts() throws Exception {
        DataSource ds = createDataSource();
        var store = JdbcDistributedStore.create(ds).baseStore();
        List<String> ns = List.of("prefix-contract");
        String prefix = "/%_!\\";
        List<String> keys = List.of(prefix + "A", prefix + "a", prefix + "\u00e4");
        for (String key : keys) {
            store.put(ns, key, Map.of("key", key));
        }
        store.put(ns, "/xy!\\wrong", Map.of());
        store.put(List.of("prefix-contract", "child"), prefix + "child", Map.of());
        // PostgreSQL preserves the configured collation, rather than Java's string order.
        // Sort independent input values in the database to check that contract and paging.
        List<String> orderedKeys = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement stmt =
                        conn.prepareStatement(
                                "SELECT value FROM (VALUES (CAST(? AS TEXT)), (CAST(? AS TEXT)),"
                                    + " (CAST(? AS TEXT))) AS expected(value) ORDER BY value")) {
            for (int i = 0; i < keys.size(); i++) {
                stmt.setString(i + 1, keys.get(i));
            }
            try (ResultSet result = stmt.executeQuery()) {
                while (result.next()) {
                    orderedKeys.add(result.getString(1));
                }
            }
        }
        assertEquals(orderedKeys, store.listKeys(ns, prefix, Integer.MAX_VALUE, 0));
        assertEquals(List.of(orderedKeys.get(1)), store.listKeys(ns, prefix, 1, 1));
        assertEquals(List.of(orderedKeys.get(0)), store.listKeys(ns, prefix, 1, -1));
        assertEquals(List.of(), store.listKeys(ns, prefix, Integer.MAX_VALUE, Integer.MAX_VALUE));
        assertEquals(List.of(), store.listKeys(ns, prefix, 0, 0));
        List<String> requested = new ArrayList<>();
        for (int i = 0; i < 1001; i++) {
            requested.add(i % 4 == 0 ? "missing" : keys.get(i % 3));
        }
        var found = store.getMany(ns, requested);
        assertEquals(
                requested.stream().filter(key -> !key.equals("missing")).toList(),
                found.stream().map(StoreItem::key).toList());
        for (StoreItem item : found) {
            assertEquals(item.key(), item.value().get("key"));
            assertEquals(1L, item.version());
        }
        assertEquals(List.of(), store.getMany(ns, List.of()));
    }

    @Test
    @DisplayName("01: AbstractJdbcDialect.from detects PostgreSQL")
    void dialectDetection() {
        DataSource ds = createDataSource();
        AbstractJdbcDialect dialect = AbstractJdbcDialect.from(ds).build();
        assertTrue(dialect.getClass().getSimpleName().contains("Postgres"));
    }

    @Test
    @DisplayName("02: state store CRUD with ON CONFLICT")
    void stateStoreCrud() {
        var store = JdbcDistributedStore.create(createDataSource()).agentStateStore();
        store.save("user1", "s1", "key", new TestState("value"));

        Optional<TestState> result = store.get("user1", "s1", "key", TestState.class);
        assertTrue(result.isPresent());
        assertEquals("value", result.get().value());
    }

    @Test
    @DisplayName("03: KV store CAS with ON CONFLICT")
    void kvStoreCas() {
        var store = JdbcDistributedStore.create(createDataSource()).baseStore();
        assertTrue(store.putIfVersion(List.of("ns"), "k", Map.of("v", 1), 0L));
        StoreItem item = store.get(List.of("ns"), "k");
        assertNotNull(item);
        assertEquals(1L, item.version());
    }

    @Test
    @DisplayName("04: snapshot BYTEA upload/download")
    void snapshotBytea() throws Exception {
        var ds = createDataSource();
        var spec =
                new io.agentscope.extensions.jdbc.snapshot.JdbcSnapshotSpec(
                        ds, AbstractJdbcDialect.from(ds).build());
        RemoteSnapshotClient client = spec.getClient();

        byte[] data = "postgres bytea content".getBytes();
        client.upload("pg-snap", new ByteArrayInputStream(data));
        try (var downloaded = client.download("pg-snap")) {
            assertEquals(data.length, downloaded.readAllBytes().length);
        }
    }

    @Test
    @DisplayName("05: sandbox lock uses PostgreSQL advisory lock")
    void advisoryLock() throws Exception {
        var guard = JdbcDistributedStore.create(createDataSource()).sandboxExecutionGuard();
        // A long lock name exercises the SHA-256 -> 64-bit advisory-lock key derivation.
        String longValue = "agent-" + "x".repeat(120);
        var key = SandboxIsolationKey.resolve(IsolationScope.GLOBAL, null, longValue).orElseThrow();

        SandboxLease lease = guard.tryEnter(key);
        assertNotNull(lease);
        lease.close();
    }

    @Test
    @DisplayName("06: build() blocks when a legacy table lacks the version column")
    void buildBlocksOnLegacyTableMissingColumn() throws Exception {
        DataSource ds = createDataSource();
        // Current schema first, then regress the sessions table to the legacy shape the
        // deprecated postgresql extension created (same table name, no version column).
        AbstractJdbcDialect.from(ds).build();
        try (Connection conn = ds.getConnection();
                Statement stmt = conn.createStatement()) {
            stmt.execute("ALTER TABLE agentscope_sessions DROP COLUMN version");
        }

        try {
            IllegalStateException exception =
                    assertThrows(
                            IllegalStateException.class,
                            () -> AbstractJdbcDialect.from(ds).build());

            assertTrue(exception.getMessage().contains("version"), exception.getMessage());
            assertTrue(
                    exception.getMessage().contains("agentscope_sessions"), exception.getMessage());
        } finally {
            // The container is shared by all tests; restore even if an assertion fails.
            try (Connection conn = ds.getConnection();
                    Statement stmt = conn.createStatement()) {
                stmt.execute(
                        "ALTER TABLE agentscope_sessions ADD COLUMN version BIGINT NOT NULL DEFAULT"
                                + " 0");
            }
        }
    }

    @Test
    @DisplayName("07: skill repository round-trip on the skill table group")
    void skillRepositoryRoundTrip() {
        DataSource ds = createDataSource();
        AbstractJdbcDialect dialect = AbstractJdbcDialect.from(ds).enableSkillTables(true).build();
        var repo = new JdbcAgentSkillRepository(ds, dialect, "default", true, cacheDir);

        var skill =
                new AgentSkill(
                        Map.of(
                                "name", "pg-skill",
                                "description", "integration skill",
                                "homepage", "https://example.com"),
                        "content",
                        Map.of("readme.md", "hello"),
                        "integration");
        assertTrue(repo.save(List.of(skill), false));

        AgentSkill loaded = repo.getSkill("pg-skill", null);
        assertEquals("https://example.com", loaded.getMetadataValue("homepage"));
        assertEquals("hello", loaded.getResource("readme.md"));
        assertTrue(repo.delete("pg-skill"));
        assertFalse(repo.skillExists("pg-skill"));
    }

    @Test
    @DisplayName("08: namespaced skills coexist and stay isolated on PostgreSQL")
    void namespacedSkillIsolation() {
        DataSource ds = createDataSource();
        AbstractJdbcDialect dialect = AbstractJdbcDialect.from(ds).enableSkillTables(true).build();
        var teamARepo = new JdbcAgentSkillRepository(ds, dialect, "team-a", true, cacheDir);
        var teamBRepo = new JdbcAgentSkillRepository(ds, dialect, "team-b", true, cacheDir);

        var teamA =
                new AgentSkill(
                        Map.of("name", "pg-ns-skill", "description", "team-a"),
                        "content-a",
                        Map.of("docs/a.md", "a"),
                        "integration");
        var teamB =
                new AgentSkill(
                        Map.of("name", "pg-ns-skill", "description", "team-b"),
                        "content-b",
                        Map.of("docs/b.md", "b"),
                        "integration");
        assertTrue(teamARepo.save(List.of(teamA), false));
        assertTrue(
                teamBRepo.save(List.of(teamB), false),
                "UNIQUE(namespace, name) must admit the same name in another namespace");
        assertEquals("content-a", teamARepo.getSkill("pg-ns-skill", null).getSkillContent());
        assertEquals("content-b", teamBRepo.getSkill("pg-ns-skill", null).getSkillContent());

        // Namespace-scoped delete and clear against a real PostgreSQL.
        assertTrue(teamARepo.delete("pg-ns-skill"));
        assertEquals("b", teamBRepo.getSkill("pg-ns-skill", null).getResource("docs/b.md"));
        assertEquals(1, teamBRepo.clearAllSkills());
        assertTrue(teamBRepo.getAllSkillNames().isEmpty());
    }

    /**
     * A DataSource on the Testcontainers PostgreSQL database.
     *
     * @return the live DataSource
     */
    private DataSource createDataSource() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(postgres.getJdbcUrl());
        ds.setUser(postgres.getUsername());
        ds.setPassword(postgres.getPassword());
        return ds;
    }
}
