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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mysql.cj.jdbc.MysqlDataSource;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.store.JdbcStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import reactor.core.publisher.Flux;

class RemoteOnlyJdbcAddressIntegrationTest {
    private static final Duration WAIT = Duration.ofSeconds(30);

    @Test
    @EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_POSTGRES_URL", matches = ".+")
    void postgresCommitsAndReopensBusinessIdsAndUuids() throws Exception {
        var dataSource = new PGSimpleDataSource();
        dataSource.setUrl(System.getenv("AGENTSCOPE_TEST_POSTGRES_URL"));
        String schema = "remote_ids_" + suffix();
        execute(dataSource, "CREATE SCHEMA " + schema);
        dataSource.setCurrentSchema(schema);
        try {
            for (String id : List.of("customer-service", UUID.randomUUID().toString())) {
                String user =
                        id.equals("customer-service") ? "alice" : UUID.randomUUID().toString();
                String session =
                        id.equals("customer-service") ? "ticket-42" : UUID.randomUUID().toString();
                assertReopens(dataSource, schema, id, context(user, session));
            }
        } finally {
            execute(dataSource, "DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_POSTGRES_URL", matches = ".+")
    void postgresRejectsAFileAddressTypeThatCanTruncateKeys() throws Exception {
        var ds = new PGSimpleDataSource();
        ds.setUrl(System.getenv("AGENTSCOPE_TEST_POSTGRES_URL"));
        String schema = "remote_types_" + suffix();
        execute(ds, "CREATE SCHEMA " + schema);
        ds.setCurrentSchema(schema);
        try {
            var store = store(ds, schema);
            execute(ds, "ALTER TABLE " + schema + "_files ALTER COLUMN item_key TYPE name");
            var rc = context("alice", "ticket-42");
            try (var agent = agent(store, "support", new AtomicInteger())) {
                var fs = agent.getWorkspaceManager().getFilesystem();
                var error =
                        assertThrows(
                                IllegalArgumentException.class,
                                () -> fs.write(rc, "notes/" + "a".repeat(70), "must not write"));
                assertTrue(error.getMessage().contains("Unsupported PostgreSQL type for item_key"));
            }
            try (var c = ds.getConnection();
                    var statement = c.createStatement();
                    var rows =
                            statement.executeQuery("SELECT COUNT(*) FROM " + schema + "_files")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
        } finally {
            execute(ds, "DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_MYSQL_URL", matches = ".+")
    void mysqlReopensShortIdsAndRejectsAnOversizedJournalBeforeTheModel() throws Exception {
        var dataSource = new MysqlDataSource();
        dataSource.setURL(System.getenv("AGENTSCOPE_TEST_MYSQL_URL"));
        dataSource.setUser(System.getenv("AGENTSCOPE_TEST_MYSQL_USER"));
        dataSource.setPassword(System.getenv("AGENTSCOPE_TEST_MYSQL_PASSWORD"));
        String prefix = "remote_ids_" + suffix();
        try {
            assertReopens(dataSource, prefix, "customer-service", context("alice", "ticket-42"));
            var store = store(dataSource, prefix);
            var rc = context(UUID.randomUUID().toString(), UUID.randomUUID().toString());
            var calls = new AtomicInteger();
            try (var agent = agent(store, UUID.randomUUID().toString(), calls)) {
                var error =
                        assertThrows(
                                JournalException.class,
                                () -> agent.call("must not run", rc).block(WAIT));
                assertTrue(error.getMessage().contains("item_key"), error::getMessage);
                assertEquals(0, calls.get());
                var head = agent.threadJournal(rc).head();
                assertEquals(0L, head.seq());
                assertEquals(0L, head.epoch());
            }
        } finally {
            for (String table : storeTables(prefix))
                execute(dataSource, "DROP TABLE IF EXISTS " + table);
        }
    }

    private static void assertReopens(
            DataSource ds, String prefix, String agentId, RuntimeContext rc) {
        try (var first = agent(store(ds, prefix), agentId, new AtomicInteger())) {
            assertTrue(
                    first.getWorkspaceManager()
                            .getFilesystem()
                            .write(rc, "notes/a.md", "shared")
                            .isSuccess());
            first.call("first message", rc).block(WAIT);
            assertTrue(first.threadJournal(rc).head().seq() > 0);
        }
        try (var second = agent(store(ds, prefix), agentId, new AtomicInteger())) {
            assertEquals(
                    "shared",
                    second.getWorkspaceManager()
                            .getFilesystem()
                            .read(rc, "notes/a.md", 0, 0)
                            .fileData()
                            .content());
            var history = second.threadTranscript(rc).messages();
            assertTrue(
                    history.stream().anyMatch(msg -> "first message".equals(msg.getTextContent())));
            second.call("second message", rc).block(WAIT);
        }
    }

    private static RuntimeContext context(String user, String session) {
        return RuntimeContext.builder().userId(user).sessionId(session).build();
    }

    private static HarnessAgent agent(BaseStore store, String agentId, AtomicInteger calls) {
        Model model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "jdbc-real-store";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        calls.incrementAndGet();
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(List.of(TextBlock.builder().text("ok").build()))
                                        .build());
                    }
                };
        return HarnessAgent.builder()
                .name(agentId)
                .agentId(agentId)
                .model(model)
                .filesystem(
                        new RemoteFilesystemSpec(store)
                                .remoteOnly()
                                .isolationScope(IsolationScope.SESSION))
                .disableWebTools()
                .build();
    }

    private static JdbcStore store(DataSource dataSource, String prefix) {
        return JdbcStore.builder(dataSource)
                .dialect(
                        AbstractJdbcDialect.from(dataSource)
                                .tablePrefix(prefix + "_")
                                .storeTableName(prefix + "_files")
                                .sessionStateTableName(prefix + "_sessions")
                                .snapshotTableName(prefix + "_snapshots")
                                .build())
                .build();
    }

    private static List<String> storeTables(String prefix) {
        return List.of(prefix + "_snapshots", prefix + "_sessions", prefix + "_files");
    }

    private static String suffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static void execute(DataSource dataSource, String sql) throws Exception {
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
