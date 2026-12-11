/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.postgresql.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import reactor.core.publisher.Flux;

@EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_POSTGRES_URL", matches = ".+")
class RemoteOnlyPostgresHarnessIntegrationTest {
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String FIRST_REQUEST = "previous request from replica A";
    private static final String ORDINARY_FILE = "notes/a.md";
    private static final String REMOTE_PERSONA = "persona-provisioned-in-postgres";

    @TempDir Path temp;

    @Test
    void resumesConversationAndOrdinaryFilesFromNewProcess() throws Exception {
        String schema = "remote_harness_" + UUID.randomUUID().toString().replace("-", "");
        try {
            PostgresBaseStore.builder(dataSource())
                    .schemaName(schema)
                    .initializeSchema(true)
                    .build();
            runReplica("write", schema);
            runReplica("resume", schema);
            runReplica("confirm-delete", schema);
        } finally {
            try (var connection = dataSource().getConnection();
                    var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    private void runReplica(String stage, String schema) throws Exception {
        Path cwd = Files.createDirectory(temp.resolve(stage));
        Path forbidden = Files.writeString(cwd.resolve("not-a-directory"), "unchanged");
        Path log = temp.resolve(stage + ".log");
        String javaName = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        String java = Path.of(System.getProperty("java.home"), "bin", javaName).toString();
        var process =
                new ProcessBuilder(
                                java,
                                "-Dagentscope.workspace=" + forbidden.resolve("workspace"),
                                "-Dagentscope.state.home=" + forbidden.resolve("state"),
                                "-cp",
                                System.getProperty("java.class.path"),
                                getClass().getName(),
                                stage,
                                schema)
                        .directory(cwd.toFile())
                        .redirectErrorStream(true)
                        .redirectOutput(log.toFile())
                        .start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), () -> "Timed out: " + stage);
            assertEquals(0, process.exitValue(), () -> readLog(log));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        }
        try (var entries = Files.list(cwd)) {
            assertEquals(
                    List.of(forbidden), entries.toList(), "no local files created by " + stage);
        }
    }

    private static String readLog(Path log) {
        try {
            return Files.readString(log);
        } catch (Exception e) {
            return e.toString();
        }
    }

    private static PGSimpleDataSource dataSource() {
        var dataSource = new PGSimpleDataSource();
        dataSource.setUrl(System.getenv("AGENTSCOPE_TEST_POSTGRES_URL"));
        return dataSource;
    }

    public static void main(String[] args) {
        String stage = args[0];
        var store = PostgresBaseStore.builder(dataSource()).schemaName(args[1]).build();
        var alice = RuntimeContext.builder().userId("alice").sessionId("thread").build();
        var bob = RuntimeContext.builder().userId("bob").sessionId("thread").build();
        try (var agent =
                HarnessAgent.builder()
                        .name("remote-replica")
                        .agentId("remote-replica")
                        .model(model(stage))
                        .disableWebTools()
                        .enableLongTermMemory()
                        .filesystem(new RemoteFilesystemSpec(store).remoteOnly())
                        .build()) {
            var workspace = agent.getWorkspaceManager();
            var fs = workspace.getFilesystem();
            assertNull(workspace.getWorkspace());
            assertNull(agent.getStateStore());
            switch (stage) {
                case "write" -> {
                    workspace.writeUtf8WorkspaceRelative(alice, "AGENTS.md", REMOTE_PERSONA);
                    workspace.writeMemoryFileUtf8(alice, "memory/fact.md", "saved memory");
                    assertTrue(fs.write(alice, ORDINARY_FILE, "shared note").isSuccess());
                    agent.call(FIRST_REQUEST, alice).block(WAIT);
                }
                case "resume" -> {
                    assertEquals(
                            "shared note",
                            fs.read(alice, "/notes/a.md", 0, 0).fileData().content());
                    assertEquals(
                            "saved memory", workspace.readMemoryFileUtf8(alice, "memory/fact.md"));
                    assertTrue(fs.read(bob, ORDINARY_FILE, 0, 0).isNotFound());
                    agent.call("continue on B", alice).block(WAIT);
                    assertTrue(fs.delete(alice, ORDINARY_FILE).isSuccess());
                }
                case "confirm-delete" -> assertFalse(fs.exists(alice, ORDINARY_FILE));
                default -> throw new IllegalArgumentException(stage);
            }
        }
    }

    private static Model model(String stage) {
        return new Model() {
            @Override
            public String getModelName() {
                return "remote-workspace-test";
            }

            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                var prompt = messages.stream().map(Msg::getTextContent).toList().toString();
                assertTrue(prompt.contains(REMOTE_PERSONA), prompt);
                if (stage.equals("resume")) {
                    assertTrue(prompt.contains(FIRST_REQUEST), prompt);
                }
                return Flux.just(
                        ChatResponse.builder()
                                .content(List.of(TextBlock.builder().text("ok").build()))
                                .build());
            }
        };
    }
}
