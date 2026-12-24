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
package io.agentscope.harness.agent.filesystem;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.ExecuteResponse;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.filesystem.sandbox.BaseSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.PathPolicy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Interface-level enumeration contract tests across in-tree {@link AbstractFilesystem}
 * implementations: null-path working-directory defaults and {@code ..} namespace containment
 * (#3378).
 */
class FilesystemEnumerationContractTest {

    private static final String OWN_MARKER = "user1-own-marker";
    private static final String SIBLING_MARKER = "user2-sibling-secret";
    private static final RuntimeContext USER_1 = RuntimeContext.builder().userId("user-1").build();
    private static final RuntimeContext USER_2 = RuntimeContext.builder().userId("user-2").build();

    private static final NamespaceFactory PER_USER_NS =
            rc -> {
                String uid = rc == null ? null : rc.getUserId();
                return (uid == null || uid.isBlank()) ? List.of("anon") : List.of(uid);
            };

    @FunctionalInterface
    interface FixtureFactory {
        AbstractFilesystem create(Path workspace) throws IOException;
    }

    record BackendCase(String name, FixtureFactory factory) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<BackendCase> namespacedBackends() {
        return Stream.of(
                new BackendCase(
                        "LocalFilesystem(UNRESTRICTED)",
                        ws -> {
                            seedLocalWorkspace(ws);
                            return new LocalFilesystem(
                                    ws, LocalFsMode.UNRESTRICTED, null, 10, PER_USER_NS);
                        }),
                new BackendCase(
                        "LocalFilesystem(ROOTED)",
                        ws -> {
                            seedLocalWorkspace(ws);
                            return new LocalFilesystem(
                                            ws,
                                            LocalFsMode.ROOTED,
                                            PathPolicy.empty(),
                                            10,
                                            PER_USER_NS)
                                    .namespaceBoundary(true);
                        }),
                new BackendCase(
                        "LocalFilesystem(SANDBOXED)",
                        ws -> {
                            seedLocalWorkspace(ws);
                            return new LocalFilesystem(
                                    ws, LocalFsMode.SANDBOXED, null, 10, PER_USER_NS);
                        }),
                new BackendCase(
                        "RemoteFilesystem",
                        ws -> {
                            RemoteFilesystem remote =
                                    new RemoteFilesystem(new InMemoryStore(), PER_USER_NS);
                            remote.write(USER_1, "/own.txt", OWN_MARKER);
                            remote.write(USER_2, "/secret.txt", SIBLING_MARKER);
                            return remote;
                        }),
                new BackendCase(
                        "CompositeFilesystem(RemoteFilesystemSpec default)",
                        ws -> {
                            seedLocalWorkspace(ws);
                            return new RemoteFilesystemSpec(new InMemoryStore())
                                    .toFilesystem(ws, "agent-a", PER_USER_NS);
                        }),
                new BackendCase(
                        "OverlayFilesystem",
                        ws -> {
                            Path upperDir = ws.resolve("upper");
                            Path lowerDir = ws.resolve("lower");
                            seedLocalWorkspace(upperDir);
                            Files.createDirectories(lowerDir);
                            LocalFilesystem upper =
                                    new LocalFilesystem(
                                            upperDir,
                                            LocalFsMode.UNRESTRICTED,
                                            null,
                                            10,
                                            PER_USER_NS);
                            LocalFilesystem lower =
                                    new LocalFilesystem(
                                            lowerDir, LocalFsMode.SANDBOXED, null, 10, null);
                            return new OverlayFilesystem(upper, lower);
                        }),
                new BackendCase(
                        "ProjectAwareOverlay",
                        ws -> {
                            Path projectDir = ws.resolve("project");
                            Path workspaceDir = ws.resolve("workspace");
                            Files.createDirectories(projectDir);
                            seedLocalWorkspace(workspaceDir);
                            return new LocalFilesystemSpec()
                                    .project(projectDir)
                                    .projectWritable(true)
                                    .toFilesystem(workspaceDir, PER_USER_NS);
                        }),
                new BackendCase(
                        "BakedContextFilesystem",
                        ws -> {
                            seedLocalWorkspace(ws);
                            LocalFilesystem inner =
                                    new LocalFilesystem(
                                            ws, LocalFsMode.UNRESTRICTED, null, 10, PER_USER_NS);
                            return new BakedContextFilesystem(inner, USER_1);
                        }));
    }

    private static void seedLocalWorkspace(Path ws) throws IOException {
        Files.createDirectories(ws.resolve("user-1"));
        Files.writeString(ws.resolve("user-1/own.txt"), OWN_MARKER, StandardCharsets.UTF_8);
        Files.createDirectories(ws.resolve("user-2"));
        Files.writeString(ws.resolve("user-2/secret.txt"), SIBLING_MARKER, StandardCharsets.UTF_8);
    }

    @ParameterizedTest(name = "{0}: ls(null) and grep(null) stay within caller namespace")
    @MethodSource("namespacedBackends")
    void nullPathEnumerationStaysWithinCallerNamespace(BackendCase backend, @TempDir Path workspace)
            throws IOException {
        AbstractFilesystem fs = backend.factory().create(workspace);

        LsResult ls = fs.ls(USER_1, null);
        assertTrue(ls.isSuccess(), () -> backend + " ls(null) failed: " + ls.error());
        assertNotNull(ls.entries());
        assertTrue(
                ls.entries().stream().anyMatch(e -> e.path().contains("own.txt")),
                () -> backend + " ls(null) missed own.txt: " + ls.entries());
        assertFalse(
                ls.entries().stream()
                        .anyMatch(
                                e ->
                                        e.path().contains("user-2")
                                                || e.path().contains("secret.txt")),
                () -> backend + " ls(null) leaked sibling entry: " + ls.entries());

        GrepResult ownGrep = fs.grep(USER_1, OWN_MARKER, null, null);
        assertTrue(ownGrep.isSuccess(), () -> backend + " grep(null) failed: " + ownGrep.error());
        assertFalse(
                ownGrep.matches().isEmpty(), () -> backend + " grep(null) should match own file");

        GrepResult siblingGrep = fs.grep(USER_1, SIBLING_MARKER, null, null);
        assertTrue(
                siblingGrep.isSuccess(),
                () -> backend + " grep(null) for sibling failed: " + siblingGrep.error());
        assertTrue(
                siblingGrep.matches().isEmpty(),
                () -> backend + " grep(null) leaked sibling content: " + siblingGrep.matches());
    }

    @ParameterizedTest(name = "{0}: ls/grep/glob with '..' never expose sibling namespace")
    @MethodSource("namespacedBackends")
    void dotDotEnumerationNeverExposesSiblingNamespace(BackendCase backend, @TempDir Path workspace)
            throws IOException {
        AbstractFilesystem fs = backend.factory().create(workspace);

        for (String escapePath : new String[] {"..", "../user-2"}) {
            try {
                LsResult ls = fs.ls(USER_1, escapePath);
                if (ls.isSuccess() && ls.entries() != null) {
                    assertFalse(
                            ls.entries().stream()
                                    .anyMatch(
                                            e ->
                                                    e.path().contains("user-2")
                                                            || e.path().contains("secret.txt")),
                            () ->
                                    backend
                                            + " ls('"
                                            + escapePath
                                            + "') exposed sibling: "
                                            + ls.entries());
                }
            } catch (SecurityException | IllegalArgumentException expected) {
                // Rejecting traversal outright satisfies containment.
            }

            try {
                GlobResult glob = fs.glob(USER_1, "**", escapePath);
                if (glob.isSuccess() && glob.matches() != null) {
                    assertFalse(
                            glob.matches().stream()
                                    .anyMatch(
                                            e ->
                                                    e.path().contains("user-2")
                                                            || e.path().contains("secret.txt")),
                            () ->
                                    backend
                                            + " glob('"
                                            + escapePath
                                            + "') exposed sibling: "
                                            + glob.matches());
                }
            } catch (SecurityException | IllegalArgumentException expected) {
                // Rejecting traversal outright satisfies containment.
            }

            try {
                GrepResult grep = fs.grep(USER_1, SIBLING_MARKER, escapePath, null);
                if (grep.isSuccess() && grep.matches() != null) {
                    assertTrue(
                            grep.matches().isEmpty(),
                            () ->
                                    backend
                                            + " grep('"
                                            + escapePath
                                            + "') exposed sibling: "
                                            + grep.matches());
                }
            } catch (SecurityException | IllegalArgumentException expected) {
                // Rejecting traversal outright satisfies containment.
            }
        }
    }

    @Test
    void sandboxFilesystem_nullLsAndGrepDefaultToWorkingDirectory() {
        List<String> executedCommands = new ArrayList<>();
        BaseSandboxFilesystem sandbox =
                new BaseSandboxFilesystem() {
                    @Override
                    public String id() {
                        return "test-sandbox";
                    }

                    @Override
                    public ExecuteResponse execute(
                            RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
                        executedCommands.add(command);
                        int searchTagStart = command.indexOf("{agentscope-search-");
                        if (searchTagStart >= 0) {
                            String tag =
                                    command.substring(
                                            searchTagStart,
                                            command.indexOf('}', searchTagStart) + 1);
                            return new ExecuteResponse(
                                    tag + "\n./own.txt:1:" + OWN_MARKER + "\n\n" + tag + "0\n",
                                    0,
                                    false);
                        }
                        return new ExecuteResponse("FILE:./own.txt\t3\t0\n", 0, false);
                    }

                    @Override
                    public List<FileUploadResponse> uploadFiles(
                            RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
                        return List.of();
                    }

                    @Override
                    public List<FileDownloadResponse> downloadFiles(
                            RuntimeContext runtimeContext, List<String> paths) {
                        return List.of();
                    }
                };

        LsResult ls = sandbox.ls(USER_1, null);
        assertTrue(ls.isSuccess(), () -> "sandbox ls(null) failed: " + ls.error());
        assertTrue(
                executedCommands.get(0).contains("'.'"),
                () -> "sandbox ls(null) should quote '.', got: " + executedCommands.get(0));
        assertFalse(
                executedCommands.get(0).contains("''"),
                () ->
                        "sandbox ls(null) must not pass empty path '', got: "
                                + executedCommands.get(0));

        GrepResult grep = sandbox.grep(USER_1, OWN_MARKER, null, null);
        assertTrue(grep.isSuccess(), () -> "sandbox grep(null) failed: " + grep.error());
        assertTrue(
                executedCommands.get(1).contains("'.'"),
                () -> "sandbox grep(null) should quote '.', got: " + executedCommands.get(1));
    }
}
