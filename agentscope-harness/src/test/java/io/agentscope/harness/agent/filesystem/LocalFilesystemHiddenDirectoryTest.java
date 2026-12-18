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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LocalFilesystemHiddenDirectoryTest {

    private static final RuntimeContext RT = RuntimeContext.empty();
    @TempDir Path tmp;
    private Path root;
    private LocalFilesystem filesystem;

    @BeforeEach
    void createWorkspace() throws IOException {
        // The search root itself may be hidden, even when supplied by workspace configuration.
        root = Files.createDirectories(tmp.resolve(".workspace"));
        filesystem = new LocalFilesystem(root);
        for (String file :
                List.of(
                        "open.txt",
                        "src/code.txt",
                        "node_modules/dependency.txt",
                        ".hidden/config.txt",
                        ".hidden/sub/note.txt",
                        ".hidden/.nested/secret.txt",
                        "src/.cache/old.txt",
                        ".git/history.txt",
                        ".agentscope-runtime/threads/snapshot.txt")) {
            Path target = root.resolve(file);
            Files.createDirectories(target.getParent());
            Files.writeString(target, "search-marker\n");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"javaSearch", "ripgrepSearch"})
    void recursiveGrepSkipsHiddenDirectoriesEvenWithAnIncludeGlob(String engine) throws Exception {
        for (String glob : new String[] {null, "*.txt", "**"}) {
            assertEquals(
                    Set.of("open.txt", "src/code.txt", "node_modules/dependency.txt"),
                    search(engine, root, glob),
                    engine + " glob=" + glob);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"javaSearch", "ripgrepSearch"})
    void explicitHiddenSearchRootIsAllowedButItsHiddenChildrenAreSkipped(String engine)
            throws Exception {
        for (String glob : new String[] {null, "*.txt", "**"}) {
            assertEquals(
                    Set.of(".hidden/config.txt", ".hidden/sub/note.txt"),
                    search(engine, root.resolve(".hidden"), glob),
                    engine + " glob=" + glob);
        }
    }

    @Test
    void publicGrepPreservesExplicitHiddenDirectoryAccess() {
        assertEquals(
                Set.of(".hidden/config.txt", ".hidden/sub/note.txt"),
                filesystem.grep(RT, "search-marker", ".hidden", null).matches().stream()
                        .map(match -> match.path().replace('\\', '/'))
                        .collect(Collectors.toSet()));
    }

    @Test
    void globSkipsHiddenDescendantsAndKeepsNodeModules() {
        assertEquals(
                Set.of("open.txt", "src/code.txt", "node_modules/dependency.txt"),
                filesystem.glob(RT, "**/*.txt", ".").matches().stream()
                        .map(file -> file.path().replace('\\', '/'))
                        .collect(Collectors.toSet()));
        assertTrue(filesystem.glob(RT, ".hidden/**", ".").matches().isEmpty());
    }

    @Test
    void globAllowsExplicitHiddenRootAndStillPrunesHiddenChildren() {
        assertEquals(
                Set.of(".hidden/config.txt", ".hidden/sub/note.txt"),
                filesystem.glob(RT, "**/*.txt", ".hidden").matches().stream()
                        .map(file -> file.path().replace('\\', '/'))
                        .collect(Collectors.toSet()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"javaSearch", "ripgrepSearch"})
    void directoryFilterDoesNotExcludeDotFiles(String engine) throws Exception {
        Files.writeString(root.resolve(".env.txt"), "search-marker\n");
        assertTrue(search(engine, root, "**").contains(".env.txt"));
        assertTrue(
                filesystem.glob(RT, "**/*.txt", ".").matches().stream()
                        .anyMatch(file -> file.path().equals(".env.txt")));
    }

    @Test
    void runtimeDirectoryRemainsReservedWhenExplicitlyTargeted() {
        assertTrue(
                filesystem
                        .grep(RT, "search-marker", ".agentscope-runtime", null)
                        .matches()
                        .isEmpty());
        assertThrows(
                SecurityException.class, () -> filesystem.glob(RT, "**", ".agentscope-runtime"));
        assertThrows(
                SecurityException.class,
                () -> filesystem.read(RT, ".agentscope-runtime/threads/snapshot.txt", 0, 10));
        assertTrue(
                filesystem
                        .grep(RT, "search-marker", "src/../.agentscope-runtime", "**")
                        .matches()
                        .isEmpty());
    }

    @SuppressWarnings("unchecked")
    private Set<String> search(String engine, Path path, String glob) throws Exception {
        if (engine.equals("ripgrepSearch")) {
            boolean available;
            try {
                available = new ProcessBuilder("rg", "--version").start().waitFor() == 0;
            } catch (IOException missing) {
                available = false;
            }
            Assumptions.assumeTrue(available, "ripgrep is not installed");
        }
        // Exercise both implementations regardless of whether the test host has rg installed.
        Method method =
                LocalFilesystem.class.getDeclaredMethod(
                        engine, RuntimeContext.class, String.class, Path.class, String.class);
        method.setAccessible(true);
        List<GrepMatch> matches =
                (List<GrepMatch>) method.invoke(filesystem, RT, "search-marker", path, glob);
        return matches.stream()
                .map(match -> match.path().replace('\\', '/'))
                .collect(Collectors.toSet());
    }
}
