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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mysql.cj.jdbc.MysqlDataSource;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.state.State;
import io.agentscope.extensions.jdbc.JdbcDistributedStore;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.skill.JdbcAgentSkillRepository;
import io.agentscope.extensions.jdbc.store.JdbcStore;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.journal.StoreJournalStorage;
import io.agentscope.harness.agent.sandbox.SandboxIsolationKey;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotClient;
import java.io.ByteArrayInputStream;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.MySQLContainer;

/**
 * MySQL integration test that validates all four components
 * (state store, KV store, snapshot, lock) with a real MySQL database.
 *
 * <p>Uses Docker unless AGENTSCOPE_TEST_MYSQL_URL points at a dedicated test database. Run with:
 * {@code mvn -pl agentscope-extensions/agentscope-extensions-jdbc -am verify -Pintegration}
 *
 * @author shanhongyu
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
class MysqlIntegrationTest {

    private static final String JDBC_URL = System.getenv("AGENTSCOPE_TEST_MYSQL_URL");
    private static MySQLContainer<?> mysql;

    @BeforeAll
    static void startDatabase() {
        if (JDBC_URL == null || JDBC_URL.isEmpty()) {
            mysql = new MySQLContainer<>("mysql:8.0").withDatabaseName("agentscope");
            mysql.start();
        }
    }

    @AfterAll
    static void stopDatabase() {
        if (mysql != null) {
            mysql.stop();
        }
    }

    record TestState(String value) implements State {}

    @Test
    void fullWidthNamespaceCanUpdateFlatAndRebuildOverflow() throws Exception {
        var ds = createDataSource();
        var dialect = AbstractJdbcDialect.from(ds).build();
        var store = JdbcStore.builder(ds).dialect(dialect).build();
        String partition = "__agentscope_session_log_v1__";
        String scope = UUID.randomUUID() + "n".repeat(512 - 36 - partition.length() - 2);
        var ns = List.of(scope);
        var flat = List.of(scope, partition);
        store.put(flat, "head", Map.of("bytes", "AQ=="));
        var journal = new StoreJournalStorage(store, ns);
        assertTrue(journal.compareAndSet("head", 1, new byte[] {2}));
        assertEquals(2, store.get(flat, "head").version());
        String path = "agents/" + "x".repeat(300) + "/head.json";
        assertTrue(journal.compareAndSet(path, 0, new byte[] {3}));
        var rebuilt = new StoreJournalStorage(JdbcStore.builder(ds).dialect(dialect).build(), ns);
        assertEquals(List.of(path), rebuilt.listPaths("agents/"));
        assertEquals(1, rebuilt.readAll(List.of(path)).get(path).version());
        assertFalse(rebuilt.compareAndSet(path, 0, new byte[] {4}));
    }

    @ParameterizedTest(name = "server prepared: {0}")
    @ValueSource(booleans = {false, true})
    void kvBatchReadsListedKeysOnALossyConnection(boolean serverPrepared) throws Exception {
        MysqlDataSource ds = createDataSource();
        ds.setCharacterEncoding("UTF-8");
        var dialect = AbstractJdbcDialect.from(ds).build();
        var store = JdbcStore.builder(ds).dialect(dialect).build();
        String scope = UUID.randomUUID().toString();
        var namespace = List.of(scope);
        var unicodeNamespace = List.of(scope, "文本");
        StoreItem unicode = new StoreItem("文本", Map.of("body", "中文"), 2L);
        StoreItem collision = new StoreItem("??", Map.of("body", "替代"), 1L);
        store.put(namespace, unicode.key(), Map.of());
        store.put(namespace, unicode.key(), unicode.value());
        store.put(namespace, collision.key(), collision.value());
        store.put(unicodeNamespace, unicode.key(), unicode.value());
        store.put(List.of(scope, "??"), unicode.key(), Map.of("body", "foreign"));

        MysqlDataSource lossy = createDataSource();
        lossy.setCharacterEncoding("ISO-8859-1");
        lossy.setCharacterSetResults("latin1");
        lossy.setUseServerPrepStmts(serverPrepared);
        lossy.setEmulateUnsupportedPstmts(false);
        var reader = JdbcStore.builder(lossy).dialect(dialect).build();
        var listed = reader.listKeys(namespace, "文", 10, 0);
        var scoped = reader.listKeys(unicodeNamespace, "", 10, 0);
        assertEquals(List.of(unicode.key()), listed);
        assertEquals(listed, scoped);
        var requested = List.of("??", "missing", listed.get(0), "??", listed.get(0));
        assertAll(
                () ->
                        assertEquals(
                                List.of(collision, unicode, collision, unicode),
                                reader.getMany(namespace, requested)),
                () -> assertEquals(List.of(collision), reader.getMany(namespace, List.of("??"))),
                () ->
                        assertEquals(
                                List.of(new StoreItem(unicode.key(), unicode.value(), 1L)),
                                reader.getMany(unicodeNamespace, scoped)));
    }

    @Test
    @DisplayName("00: KV literal prefix paging and ordered batched reads")
    void kvPrefixAndBatchReadContracts() {
        var store = JdbcDistributedStore.create(createDataSource()).baseStore();
        List<String> ns = List.of("prefix-contract");
        String prefix = "/%_!\\";
        List<String> keys = List.of(prefix + "A", prefix + "a", prefix + "\u00e4");
        for (String key : keys) {
            store.put(ns, key, Map.of("key", key));
        }
        store.put(ns, "/xy!\\wrong", Map.of());
        store.put(List.of("prefix-contract", "child"), prefix + "child", Map.of());
        assertEquals(keys, store.listKeys(ns, prefix, Integer.MAX_VALUE, 0));
        assertEquals(List.of(keys.get(1)), store.listKeys(ns, prefix, 1, 1));
        assertEquals(List.of(keys.get(0)), store.listKeys(ns, prefix, 1, -1));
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
    @DisplayName("00: KV batch and point reads agree for padded key comparisons")
    void kvBatchUsesPointReadKeyMatching() {
        var store = JdbcDistributedStore.create(createDataSource()).baseStore();
        List<String> ns = List.of("padded-batch");
        store.put(ns, "note", Map.of("v", 1));
        store.put(ns, "note ", Map.of("v", 2));
        store.put(ns, "文本", Map.of("v", 3));
        var requested = List.of("note ", "missing", "note", "文本", "note ");
        var expected =
                requested.stream()
                        .map(key -> store.get(ns, key))
                        .filter(item -> item != null)
                        .toList();
        assertEquals(4, expected.size());
        assertEquals(expected, store.getMany(ns, requested));
    }

    @Test
    @DisplayName("01: AbstractJdbcDialect.from detects MySQL")
    void dialectDetection() {
        DataSource ds = createDataSource();
        AbstractJdbcDialect dialect = AbstractJdbcDialect.from(ds).build();
        assertTrue(dialect.getClass().getSimpleName().contains("Mysql"));
    }

    @Test
    @DisplayName("02: state store CRUD")
    void stateStoreCrud() {
        var store = JdbcDistributedStore.create(createDataSource()).agentStateStore();
        store.save("user1", "s1", "key", new TestState("value"));

        Optional<TestState> result = store.get("user1", "s1", "key", TestState.class);
        assertTrue(result.isPresent());
        assertEquals("value", result.get().value());
    }

    @Test
    @DisplayName("03: KV store CAS")
    void kvStoreCas() {
        var store = JdbcDistributedStore.create(createDataSource()).baseStore();
        assertTrue(store.putIfVersion(List.of("ns"), "k", Map.of("v", 1), 0L));
        StoreItem item = store.get(List.of("ns"), "k");
        assertNotNull(item);
        assertEquals(1L, item.version());
    }

    @Test
    @DisplayName("04: snapshot BLOB upload/download")
    void snapshotBlob() throws Exception {
        var ds = createDataSource();
        var spec =
                new io.agentscope.extensions.jdbc.snapshot.JdbcSnapshotSpec(
                        ds, AbstractJdbcDialect.from(ds).build());
        RemoteSnapshotClient client = spec.getClient();

        byte[] data = "mysql blob content".getBytes();
        client.upload("mysql-snap", new ByteArrayInputStream(data));
        try (var downloaded = client.download("mysql-snap")) {
            assertEquals(data.length, downloaded.readAllBytes().length);
        }
    }

    @Test
    @DisplayName("05: sandbox lock with a >64-char lock name is SHA-256-normalized")
    void longLockName() throws Exception {
        var guard = JdbcDistributedStore.create(createDataSource()).sandboxExecutionGuard();
        // The composed lock name exceeds MySQL's 64-char GET_LOCK limit; the dialect must
        // normalize it (truncated prefix + SHA-256 digest) so acquisition still works.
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
        // deprecated mysql extension created (same table name, no version column).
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
        var repo = new JdbcAgentSkillRepository(ds, dialect);

        var skill =
                new AgentSkill(
                        Map.of(
                                "name", "mysql-skill",
                                "description", "integration skill",
                                "homepage", "https://example.com"),
                        "content",
                        Map.of("readme.md", "hello"),
                        "integration");
        assertTrue(repo.save(List.of(skill), false));

        AgentSkill loaded = repo.getSkill("mysql-skill");
        assertEquals("https://example.com", loaded.getMetadataValue("homepage"));
        assertEquals("hello", loaded.getResource("readme.md"));
        assertTrue(repo.delete("mysql-skill"));
        assertFalse(repo.skillExists("mysql-skill"));
    }

    @Test
    @DisplayName("08: namespaced skills coexist, and the documented index rebuild enables them")
    void namespacedSkillIsolation() {
        DataSource ds = createDataSource();
        AbstractJdbcDialect dialect = AbstractJdbcDialect.from(ds).enableSkillTables(true).build();
        var repo = new JdbcAgentSkillRepository(ds, dialect);

        var teamA =
                new AgentSkill(
                        Map.of("name", "mysql-ns-skill", "description", "team-a"),
                        "content-a",
                        Map.of("docs/a.md", "a"),
                        "integration");
        var teamB =
                new AgentSkill(
                        Map.of("name", "mysql-ns-skill", "description", "team-b"),
                        "content-b",
                        Map.of("docs/b.md", "b"),
                        "integration");
        assertTrue(repo.save("team-a", List.of(teamA), false));
        assertTrue(
                repo.save("team-b", List.of(teamB), false),
                "UNIQUE(namespace, name) must admit the same name in another namespace");
        assertEquals("content-a", repo.getSkill("team-a", "mysql-ns-skill").getSkillContent());
        assertEquals("content-b", repo.getSkill("team-b", "mysql-ns-skill").getSkillContent());

        // Delete and clear stay inside their namespace; name comparisons still run under
        // MySQL's case-insensitive collation, which the local H2/SQLite tests cannot cover.
        assertTrue(repo.delete("team-b", "mysql-ns-skill"));
        assertEquals("a", repo.getSkill("team-a", "mysql-ns-skill").getResource("docs/a.md"));
        repo.clearAllSkills("team-a");
        assertTrue(repo.getAllSkillNames("team-a").isEmpty());
        assertTrue(repo.getAllSkillNames("team-b").isEmpty());

        // Case-differing namespaces are distinct scopes on MySQL: the namespace columns
        // are pinned to utf8mb4_bin (like the store/session key columns), so 'Team-a'
        // and 'team-a' coexist instead of collapsing into one under the case-insensitive
        // table default.
        var caseSkill =
                new AgentSkill(
                        Map.of("name", "case-skill", "description", "d"),
                        "content",
                        Map.of(),
                        "integration");
        assertTrue(repo.save("Team-a", List.of(caseSkill), false));
        assertTrue(
                repo.save("team-a", List.of(caseSkill), false),
                "utf8mb4_bin namespace must treat 'Team-a' and 'team-a' as distinct scopes");
        assertEquals(1, repo.getAllSkillNames("Team-a").size());
        assertEquals(1, repo.getAllSkillNames("team-a").size());
        repo.clearAllSkills("Team-a");
        repo.clearAllSkills("team-a");
    }

    private MysqlDataSource createDataSource() {
        MysqlDataSource ds = new MysqlDataSource();
        if (mysql == null) {
            ds.setUrl(JDBC_URL);
            ds.setUser(System.getenv("AGENTSCOPE_TEST_MYSQL_USER"));
            ds.setPassword(System.getenv("AGENTSCOPE_TEST_MYSQL_PASSWORD"));
        } else {
            ds.setUrl(mysql.getJdbcUrl());
            ds.setUser(mysql.getUsername());
            ds.setPassword(mysql.getPassword());
        }
        return ds;
    }
}
