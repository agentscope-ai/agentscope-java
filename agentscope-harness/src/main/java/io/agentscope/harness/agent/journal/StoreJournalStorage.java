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
package io.agentscope.harness.agent.journal;

import io.agentscope.core.journal.AtomicJournalStorage;
import io.agentscope.core.journal.JournalException;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.KeyBatches;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Reuses the workspace's distributed store with a private runtime partition. Bounded SQL
 * stores keep existing flat rows in place. New overflow rows use fixed-size namespaces so
 * even an already-full workspace namespace can address them.
 *
 * <p>Stop flat-only writers before widening an item_key column: old binaries cannot see an
 * overflow row for a key they could not previously store. Updated writers coordinate per key.
 */
public final class StoreJournalStorage implements AtomicJournalStorage {
    /** Shared SQL stores with isolated namespaces. The bounded layout fits all shipped DDLs. */
    public interface BoundedKeys {
        /** SQLite keys have no column width and never need a second address. */
        default boolean usesBoundedJournalKeys() {
            return true;
        }

        /** Point lookup with the same equality as get, without fetching the value. */
        boolean hasJournalKey(List<String> namespace, String key);

        /** Proposal only: writers may have observed different column widths. */
        boolean fitsFlatJournalKey(String key);
    }

    private static final int KEY_PAGE_SIZE = 1000;
    // Persisted address format, independent of a live table's declared width. The smallest
    // built-in SQL item_key is VARCHAR(255); UTF-16 units also fit code-point-based columns.
    private static final int FLAT_LIMIT = 255;
    private static final int CHUNK = 127;
    private final BaseStore store;
    private final List<String> namespace;
    private final BoundedKeys bounded;
    private final String overflowScope;

    public StoreJournalStorage(BaseStore store, List<String> namespace) {
        if (!store.supportsAtomicJournalStorage())
            throw new UnsupportedOperationException(
                    "Workspace store does not declare atomic session storage: "
                            + store.getClass().getName());
        this.store = store;
        var scoped = new ArrayList<>(namespace);
        scoped.add("__agentscope_session_log_v1__");
        this.namespace = List.copyOf(scoped);
        bounded = store instanceof BoundedKeys sql && sql.usesBoundedJournalKeys() ? sql : null;
        if (bounded == null) {
            overflowScope = null;
        } else {
            var scope = new StringBuilder();
            for (String part : this.namespace) scope.append(part.length()).append(':').append(part);
            overflowScope = hash(scope.toString());
        }
    }

    @Override
    public List<String> listPaths(String prefix) {
        var paths = new TreeSet<>(keys(namespace, prefix));
        if (bounded == null) return List.copyOf(paths);
        int split = split(prefix);
        var parents = new ArrayDeque<String>();
        parents.add(prefix.substring(0, split));
        while (!parents.isEmpty()) {
            var parent = parents.removeLast();
            var tail = prefix.substring(Math.min(parent.length(), prefix.length()));
            if (!parent.isEmpty()) {
                for (var key : keys(bucket(parent), tail)) paths.add(parent + key);
            }
            if (tail.length() > CHUNK) {
                parents.add(parent + tail.substring(0, nextChunk(tail, 0)));
            } else {
                for (var chunk : keys(overflow(parent, "branches"), tail))
                    parents.add(parent + chunk);
            }
        }
        return List.copyOf(paths);
    }

    private List<String> keys(List<String> namespace, String prefix) {
        var paths = new ArrayList<String>();
        if (store.supportsNativeKeyListing()) {
            for (int offset = 0; ; ) {
                var page = store.listKeys(namespace, prefix, KEY_PAGE_SIZE, offset);
                if (page.isEmpty()) break;
                for (var key : page) if (key.startsWith(prefix)) paths.add(key);
                offset = Math.addExact(offset, page.size());
            }
        } else {
            // Keep the journal's page size when the store can only scan full rows.
            final int pageSize = 256;
            for (int offset = 0; ; ) {
                var page = store.search(namespace, pageSize, offset);
                if (page.isEmpty()) break;
                for (var item : page) if (item.key().startsWith(prefix)) paths.add(item.key());
                offset = Math.addExact(offset, page.size());
            }
        }
        return paths;
    }

    @Override
    public Value read(String path) {
        var item = store.get(namespace, path);
        if (item == null) {
            int split = split(path);
            if (split != 0)
                item = store.get(bucket(path.substring(0, split)), path.substring(split));
        }
        return item == null ? null : decode(item);
    }

    @Override
    public Map<String, Value> readAll(Collection<String> paths) {
        var result = new HashMap<String, Value>();
        var requested = List.copyOf(paths);
        readBatches("", requested, result);
        if (bounded == null || result.size() == requested.size()) return result;
        var groups = new HashMap<String, List<String>>();
        for (String path : requested) {
            if (result.containsKey(path)) continue;
            int split = split(path);
            if (split != 0)
                groups.computeIfAbsent(path.substring(0, split), unused -> new ArrayList<>())
                        .add(path.substring(split));
        }
        groups.forEach((parent, keys) -> readBatches(parent, keys, result));
        return result;
    }

    private void readBatches(String parent, List<String> keys, Map<String, Value> result) {
        var bucket = bucket(parent);
        for (var batch : KeyBatches.of(keys)) {
            for (var item : store.getMany(bucket, batch))
                result.put(parent + item.key(), decode(item));
        }
    }

    private static Value decode(StoreItem item) {
        if (item.version() < 1)
            throw new JournalException("Workspace store returned an unversioned journal object");
        Object value = item.value().get("bytes");
        if (!(value instanceof String encoded))
            throw new JournalException("Invalid journal object");
        return new Value(item.version(), Base64.getDecoder().decode(encoded));
    }

    @Override
    public boolean compareAndSet(String path, long expected, byte[] bytes) {
        int split = split(path);
        var target = namespace;
        String key = path;
        if (split != 0) {
            // A pre-existing flat row owns its version, regardless of a writer's cached width.
            if (bounded.hasJournalKey(namespace, path)) {
                if (expected == 0) return false;
            } else {
                String parent = path.substring(0, split);
                String leaf = path.substring(split);
                if (expected != 0 || !chooseFlat(path, parent, leaf)) {
                    if (expected == 0) publishBranches(path, split);
                    target = bucket(parent);
                    key = leaf;
                }
            }
        }
        return store.putIfVersion(
                target, key, Map.of("bytes", Base64.getEncoder().encodeToString(bytes)), expected);
    }

    // Publish the choice before the leaf. Replicas on opposite sides of an ALTER must
    // use the same address even if the first creator stops before writing the payload.
    private boolean chooseFlat(String path, String parent, String leaf) {
        var routes = overflow(parent, "routes");
        boolean flat = bounded.fitsFlatJournalKey(path);
        if (store.putIfVersion(routes, leaf, Map.of("flat", flat), 0)) return flat;
        var route = store.get(routes, leaf);
        if (route == null || !(route.value().get("flat") instanceof Boolean selected))
            throw new JournalException("Invalid journal key route");
        return selected;
    }

    private void publishBranches(String path, int split) {
        // A failed create can leave an empty directory, but never a visible phantom leaf.
        for (int start = 0; start < split; ) {
            int end = nextChunk(path, start);
            store.putIfVersion(
                    overflow(path.substring(0, start), "branches"),
                    path.substring(start, end),
                    Map.of(),
                    0);
            start = end;
        }
    }

    private int split(String path) {
        if (bounded == null || path.length() <= FLAT_LIMIT) return 0;
        // Reserve at least half a key for the leaf so sibling commits batch together.
        int offset = 0;
        while (path.length() - offset > FLAT_LIMIT) {
            offset = nextChunk(path, offset);
        }
        return offset;
    }

    private static int nextChunk(String path, int offset) {
        int end = offset + CHUNK;
        return Character.isLowSurrogate(path.charAt(end)) ? end - 1 : end;
    }

    private List<String> bucket(String parent) {
        return parent.isEmpty() ? namespace : overflow(parent, "leaves");
    }

    private List<String> overflow(String parent, String partition) {
        return List.of(
                "__agentscope_session_log_overflow_v1__", overflowScope, hash(parent), partition);
    }

    private static String hash(String text) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
