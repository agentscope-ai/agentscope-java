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
package io.agentscope.core.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for user and session ids that are made of dots or end with a dot.
 *
 * <p>Such ids match the file-system safe pattern character by character, yet no file system
 * treats them as literal names: {@code .} and {@code ..} resolve to the current and the parent
 * directory everywhere, and Windows strips trailing dots from any other name. They must therefore
 * be encoded like any other unsafe id instead of being used as a path segment.
 */
@DisplayName("JsonFileAgentStateStore dotted ids")
class JsonFileAgentStateStoreDottedIdTest {

    record DotState(String value) implements State {}

    @ParameterizedTest(name = "sessionId \"{0}\"")
    @ValueSource(strings = {".", ".."})
    @DisplayName("Should keep a dot-only session id inside its user directory")
    void dotOnlySessionIdStaysInsideUserDirectory(String sessionId, @TempDir Path tempDir)
            throws IOException {
        JsonFileAgentStateStore store = new JsonFileAgentStateStore(tempDir.resolve("state"));
        Path userDir = store.getRootDirectory().resolve("user1");

        store.save("user1", sessionId, "k", new DotState("dot"));

        Path sessionDir = store.getSessionDir("user1", sessionId).toAbsolutePath().normalize();
        assertTrue(
                sessionDir.startsWith(userDir),
                "session escaped the user directory: " + sessionDir);
        assertNotEquals(userDir, sessionDir, "dot-only session id aliased the user directory");
        assertTrue(Files.isRegularFile(sessionDir.resolve("k.json")));
        assertEquals(
                Optional.of(new DotState("dot")),
                store.get("user1", sessionId, "k", DotState.class));
    }

    @ParameterizedTest(name = "sessionId \"{0}\"")
    @ValueSource(strings = {".", ".."})
    @DisplayName("Should not let a dot-only session id delete sibling sessions")
    void deletingDotOnlySessionKeepsSiblings(String sessionId, @TempDir Path tempDir) {
        JsonFileAgentStateStore store = new JsonFileAgentStateStore(tempDir);
        store.save("user1", "session1", "k", new DotState("sibling"));
        store.save("user2", "session1", "k", new DotState("other user"));

        store.save("user1", sessionId, "k", new DotState("dot"));
        // With the literal segments ".." is the state root and "." is the user directory, so this
        // used to remove every session saved above.
        store.delete("user1", sessionId);

        assertEquals(
                Optional.of(new DotState("sibling")),
                store.get("user1", "session1", "k", DotState.class));
        assertEquals(
                Optional.of(new DotState("other user")),
                store.get("user2", "session1", "k", DotState.class));
        assertEquals(Set.of("session1"), store.listSessionIds("user1"));
    }

    @Test
    @DisplayName("Should not report a session for a dot-only id that was never written")
    void dotOnlySessionIdIsAbsentWhenNothingWasSaved(@TempDir Path tempDir) {
        JsonFileAgentStateStore store = new JsonFileAgentStateStore(tempDir);
        store.save("user1", "session1", "k", new DotState("sibling"));

        // With the literal segment the session directory resolves to the state root, which exists,
        // so the store used to report a session that was never written.
        assertFalse(store.exists("user1", ".."));
        assertEquals(Optional.empty(), store.get("user1", "..", "k", DotState.class));
        assertEquals(List.of(), store.getList("user1", "..", "k", DotState.class));
    }

    @ParameterizedTest(name = "userId \"{0}\"")
    @ValueSource(strings = {".", ".."})
    @DisplayName("Should keep a dot-only user id inside the state root")
    void dotOnlyUserIdStaysInsideRoot(String userId, @TempDir Path tempDir) throws IOException {
        JsonFileAgentStateStore store = new JsonFileAgentStateStore(tempDir.resolve("state"));
        Path root = store.getRootDirectory();

        store.save(userId, "session1", "k", new DotState("dot"));

        Path sessionDir = store.getSessionDir(userId, "session1").toAbsolutePath().normalize();
        assertTrue(sessionDir.startsWith(root), "session escaped the state root: " + sessionDir);
        assertNotEquals(root, sessionDir.getParent(), "dot-only user id aliased the state root");
        assertEquals(
                Optional.of(new DotState("dot")),
                store.get(userId, "session1", "k", DotState.class));
        // Nothing is written next to the root: the literal ".." resolves to the parent directory.
        try (Stream<Path> entries = Files.list(tempDir)) {
            assertEquals(
                    List.of("state"), entries.map(path -> path.getFileName().toString()).toList());
        }
    }

    @Test
    @DisplayName("Should not let a dot-only user id write into another user's directory")
    void dotUserIdDoesNotWriteIntoOtherUsersDirectories(@TempDir Path tempDir) throws IOException {
        JsonFileAgentStateStore store = new JsonFileAgentStateStore(tempDir);
        store.save("session1", "inner", "k", new DotState("other user"));

        store.save(".", "session1", "k", new DotState("dot"));

        // With the literal segment the store writes <root>/session1/k.json: a stray file inside
        // the directory that belongs to the user named "session1".
        try (Stream<Path> entries = Files.list(tempDir.resolve("session1"))) {
            assertEquals(
                    List.of("inner"),
                    entries.map(path -> path.getFileName().toString()).sorted().toList());
        }
        assertFalse(store.exists(".", "inner"));
    }

    @Test
    @DisplayName("Should keep a session id that ends with a dot apart from the trimmed id")
    void trailingDotSessionIdDoesNotAliasTrimmedSession(@TempDir Path tempDir) {
        JsonFileAgentStateStore store = new JsonFileAgentStateStore(tempDir);

        store.save("user1", "abc", "k", new DotState("trimmed"));
        store.save("user1", "abc.", "k", new DotState("trailing dot"));

        // Windows strips the trailing dot, so the second save used to overwrite the first session.
        assertEquals(
                Optional.of(new DotState("trimmed")),
                store.get("user1", "abc", "k", DotState.class));
        assertEquals(
                Optional.of(new DotState("trailing dot")),
                store.get("user1", "abc.", "k", DotState.class));
        Set<String> sessions = store.listSessionIds("user1");
        assertEquals(2, sessions.size());
        assertTrue(sessions.contains("abc"));
    }

    @Test
    @DisplayName("Should keep a user id that ends with a dot apart from the trimmed user")
    void trailingDotUserIdDoesNotAliasTrimmedUser(@TempDir Path tempDir) {
        JsonFileAgentStateStore store = new JsonFileAgentStateStore(tempDir);

        store.save("user1", "session1", "k", new DotState("trimmed"));
        store.save("user1.", "session1", "k", new DotState("trailing dot"));

        assertEquals(
                Optional.of(new DotState("trimmed")),
                store.get("user1", "session1", "k", DotState.class));
        assertEquals(
                Optional.of(new DotState("trailing dot")),
                store.get("user1.", "session1", "k", DotState.class));
        assertEquals(Set.of("session1"), store.listSessionIds("user1"));
        assertEquals(Set.of("session1"), store.listSessionIds("user1."));
    }

    @ParameterizedTest(name = "id \"{0}\"")
    @ValueSource(strings = {"a.b", "v1.0", "user.example.com"})
    @DisplayName("Should keep ids with inner dots as literal directory names")
    void innerDotsStayLiteral(String id, @TempDir Path tempDir) {
        JsonFileAgentStateStore store = new JsonFileAgentStateStore(tempDir);

        assertEquals(
                store.getRootDirectory().resolve("user").resolve(id),
                store.getSessionDir("user", id));
        assertEquals(
                store.getRootDirectory().resolve(id).resolve("session"),
                store.getSessionDir(id, "session"));
    }
}
