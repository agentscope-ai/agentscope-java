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

import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.state.State;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentScopedStateStoreTest {

    private static final String LONG_ID = "session".repeat(40);

    private record Value(String text) implements State {}

    @Test
    void conflictOnMissingLongSessionDoesNotCreateIt() {
        var backend = new InMemoryAgentStateStore();
        var writer = AgentScopedStateStore.scope(backend, "agent");
        var reader = AgentScopedStateStore.scope(backend, "agent");
        assertEquals(
                AgentStateStore.UNVERSIONED,
                writer.saveIfVersion("user", LONG_ID, "worker", new Value("stale"), 1));
        assertFalse(reader.exists("user", LONG_ID));
        assertTrue(reader.listSessionIds("user").isEmpty());
        assertEquals(0, backend.getSessionCount());
    }

    @Test
    void anonymousAliasesShareReadsWritesAndDeletion() {
        var store = AgentScopedStateStore.scope(new InMemoryAgentStateStore(), "agent");
        store.save(null, "short", "key", new Value("first"));
        assertEquals(Set.of("short"), store.listSessionIds("__anon__"));
        assertTrue(store.listSessionIds("named").isEmpty());
        assertEquals(1, store.getVersioned("__anon__", "short", "key", Value.class).version());
        assertEquals(2, store.saveIfVersion("__anon__", "short", "key", new Value("next"), 1));
        assertEquals(new Value("next"), store.get("  ", "short", "key", Value.class).orElseThrow());
        store.delete("__anon__", "short");
        assertFalse(store.exists(null, "short"));
    }

    @Test
    void unlimitedStoreGetsOriginalIdsEvenWhenTheyLookLikeAnInternalSlot() {
        var backend = new InMemoryAgentStateStore();
        String bucket = "ra1-EoEvC79Dx6c1AFNx4Z-Lww";
        var scoped = AgentScopedStateStore.scope(backend, "agent");
        for (String id : List.of("ra1s-short", LONG_ID)) {
            scoped.save("user", id, "state", new Value(id));
        }
        assertEquals(Set.of("ra1s-short", LONG_ID), backend.listSessionIds(bucket));
        assertEquals(2, backend.getSessionCount());
    }

    @Test
    void fileIdsMustRoundTripThroughNativeFileNames(@TempDir Path root) {
        var scoped = AgentScopedStateStore.scope(new JsonFileAgentStateStore(root), "agent");
        var ids = Set.of("session:eu", "会话", "normal", "s".repeat(240));
        for (String id : ids) {
            scoped.save("user", id, "state", new Value(id));
        }
        var reopened = AgentScopedStateStore.scope(new JsonFileAgentStateStore(root), "agent");
        assertEquals(ids, reopened.listSessionIds("user"));
        for (String id : ids) {
            assertEquals(
                    new Value(id), reopened.get("user", id, "state", Value.class).orElseThrow());
        }
    }

    @Test
    void thirdPartyStoreCanRejectUnrepresentableIdsWithoutWriting() {
        var backend =
                new InMemoryAgentStateStore() {
                    @Override
                    public boolean requiresBoundedSessionId(String user, String id) {
                        return id.length() > 20;
                    }
                };
        var store = AgentScopedStateStore.scope(backend, "agent");
        assertThrows(
                IllegalArgumentException.class,
                () -> store.save("user", LONG_ID, "state", new Value("not written")));
        assertEquals(0, backend.getSessionCount());
        store.save("user", "short", "state", new Value("ok"));
        assertEquals(Set.of("short"), store.listSessionIds("user"));
    }

    @Test
    void deletingOneValuePreservesTheDelegatesListAtTheSameKey() {
        var backend = new InMemoryAgentStateStore();
        var writer = AgentScopedStateStore.scope(backend, "agent");
        var reader = AgentScopedStateStore.scope(backend, "agent");
        String key = "__remote_workspace_session_id";
        assertEquals(1, writer.saveIfVersion("user", LONG_ID, key, new Value("one"), 0));
        writer.save("user", LONG_ID, key, List.of(new Value("item")));
        assertEquals(Set.of(LONG_ID), reader.listSessionIds("user"));
        assertEquals(
                AgentStateStore.UNVERSIONED,
                writer.saveIfVersion("user", LONG_ID, key, new Value("stale"), 0));
        assertEquals(new Value("one"), reader.get("user", LONG_ID, key, Value.class).orElseThrow());
        reader.delete("user", LONG_ID, key);
        assertTrue(writer.get("user", LONG_ID, key, Value.class).isEmpty());
        assertEquals(List.of(new Value("item")), writer.getList("user", LONG_ID, key, Value.class));
        assertEquals(Set.of(LONG_ID), writer.listSessionIds("user"));
        reader.delete("user", LONG_ID);
        assertFalse(writer.exists("user", LONG_ID));
        assertTrue(writer.listSessionIds("user").isEmpty());
        assertEquals(0, backend.getSessionCount(), "session deletion must reclaim the name too");
    }

    @Test
    void failedFirstWriteIsInvisibleAndCanBeRetried() {
        var backend =
                new InMemoryAgentStateStore() {
                    @Override
                    public void save(String userId, String sessionId, String key, State value) {
                        if ("rejected".equals(key)) {
                            throw new IllegalStateException("write failed");
                        }
                        super.save(userId, sessionId, key, value);
                    }
                };
        var store = AgentScopedStateStore.scope(backend, "agent");
        assertThrows(
                IllegalStateException.class,
                () -> store.save("user", LONG_ID, "rejected", new Value("unused")));
        assertFalse(store.exists("user", LONG_ID));
        assertTrue(store.listSessionIds("user").isEmpty());
        assertEquals(0, backend.getSessionCount(), "a rejected write must not register a name");
        store.save("user", LONG_ID, "accepted", new Value("ok"));
        assertEquals(Set.of(LONG_ID), store.listSessionIds("user"));
    }

    @Test
    void rejectedFirstListHashDoesNotPublishTheHeader(@TempDir Path root) throws Exception {
        var store = AgentScopedStateStore.scope(new JsonFileAgentStateStore(root), "agent");
        var values = List.of(new Value("payload"));
        store.save("user", LONG_ID, "list", values);
        Path hash;
        try (var files = Files.walk(root)) {
            hash = files.filter(p -> p.toString().endsWith(".hash")).findFirst().orElseThrow();
        }
        store.delete("user", LONG_ID);
        Files.createDirectories(hash); // the hash file cannot be replaced
        assertThrows(RuntimeException.class, () -> store.save("user", LONG_ID, "list", values));
        assertFalse(store.exists("user", LONG_ID));
        assertTrue(store.listSessionIds("user").isEmpty());
        assertTrue(store.getList("user", LONG_ID, "list", Value.class).isEmpty());
        Files.delete(hash);
        store.save("user", LONG_ID, "list", values);
        assertEquals(values, store.getList("user", LONG_ID, "list", Value.class));
    }

    @Test
    void namedListAloneIsDiscoverableFromItsJsonlHeader(@TempDir Path root) throws Exception {
        var writer = AgentScopedStateStore.scope(new JsonFileAgentStateStore(root), "agent");
        var values = List.of(new Value("one"), new Value("two"));
        writer.save("user", LONG_ID, "list", values);
        try (var files = Files.walk(root)) {
            var jsonl =
                    files.filter(p -> p.toString().endsWith(".jsonl")).findFirst().orElseThrow();
            var lines = Files.readAllLines(jsonl);
            assertEquals(3, lines.size());
            assertTrue(lines.get(0).contains(LONG_ID));
            assertFalse(lines.get(1).contains(LONG_ID));
        }
        var reader = AgentScopedStateStore.scope(new JsonFileAgentStateStore(root), "agent");
        assertEquals(Set.of(LONG_ID), reader.listSessionIds("user"));
        assertEquals(values, reader.getList("user", LONG_ID, "list", Value.class));
        reader.save("user", LONG_ID, "list", List.of());
        assertEquals(Set.of(LONG_ID), writer.listSessionIds("user"));
        assertTrue(writer.getList("user", LONG_ID, "list", Value.class).isEmpty());
        reader.delete("user", LONG_ID, "list");
        assertFalse(writer.exists("user", LONG_ID));
        try (var files = Files.walk(root)) {
            assertTrue(files.noneMatch(Files::isRegularFile));
        }
    }

    @Test
    void unversionedWriteSurvivesReopenAndDeletingLastFileHidesSession(@TempDir Path root)
            throws Exception {
        var store = AgentScopedStateStore.scope(new JsonFileAgentStateStore(root), "agent");
        assertFalse(store.supportsVersioning());
        assertEquals(
                AgentStateStore.UNVERSIONED,
                store.saveIfVersion("__anon__", LONG_ID, "state", new Value("on disk"), 42));
        var reopened = AgentScopedStateStore.scope(new JsonFileAgentStateStore(root), "agent");
        assertEquals(
                new Value("on disk"),
                reopened.get(null, LONG_ID, "state", Value.class).orElseThrow());
        assertEquals(Set.of(LONG_ID), reopened.listSessionIds(" "));
        reopened.delete("", LONG_ID, "state");
        assertFalse(store.exists(null, LONG_ID));
        assertTrue(store.listSessionIds("__anon__").isEmpty());
        try (var paths = Files.walk(root)) {
            assertTrue(paths.noneMatch(Files::isRegularFile));
        }
    }
}
