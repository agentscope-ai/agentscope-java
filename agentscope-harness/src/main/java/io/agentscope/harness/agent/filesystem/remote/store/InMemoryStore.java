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
package io.agentscope.harness.agent.filesystem.remote.store;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Thread-safe in-memory implementation of {@link BaseStore}.
 *
 * <p>Items are stored in a ConcurrentHashMap keyed by an immutable namespace tuple and item key.
 * Namespace components and keys are opaque strings, including empty strings and {@code '\0'}.
 *
 * <p>Every successful {@link #put} and {@link #putIfVersion} increments the item's
 * {@link StoreItem#version()} counter, enabling optimistic concurrency control.
 *
 * <p>Reads and writes copy maps and lists reached through map values and list elements.
 * Each result is independent, including repeated keys in batch reads. Root keys must be
 * strings or null. Nested keys are retained by reference, except that map and list keys
 * are rejected. Unsupported keys and key collisions during copying cause
 * {@link IllegalArgumentException}. Keep keys, comparators and other shared objects
 * (including arrays) immutable and do not modify input containers during a write.
 */
public class InMemoryStore implements BaseStore {

    private record NamespaceKey(List<String> namespace, String key) {
        private NamespaceKey {
            namespace = List.copyOf(namespace);
        }
    }

    private final ConcurrentMap<NamespaceKey, StoreItem> store = new ConcurrentHashMap<>();

    @Override
    public StoreItem get(List<String> namespace, String key) {
        StoreItem item = store.get(new NamespaceKey(namespace, key));
        return item == null ? null : snapshot(item);
    }

    @Override
    public void put(List<String> namespace, String key, Map<String, Object> value) {
        NamespaceKey ck = new NamespaceKey(namespace, key);
        // Copying callers' containers may invoke callbacks or acquire their locks. Do it before
        // compute so no application code runs while the store holds an internal map lock.
        Map<String, Object> detached = copyMap(value);
        store.compute(
                ck,
                (k, existing) -> {
                    long nextVersion = (existing != null) ? existing.version() + 1 : 1L;
                    return new StoreItem(key, detached, nextVersion);
                });
    }

    /**
     * Atomic compare-and-swap: updates the item only when the stored version equals
     * {@code expectedVersion}. An {@code expectedVersion} of {@code 0} succeeds only when the
     * key does not yet exist.
     *
     * @return {@code true} if the item was written, {@code false} if the version did not match
     */
    @Override
    public boolean supportsAtomicJournalStorage() {
        return true;
    }

    @Override
    public boolean supportsNativeKeyListing() {
        return true;
    }

    @Override
    public boolean putIfVersion(
            List<String> namespace, String key, Map<String, Object> value, long expectedVersion) {
        NamespaceKey ck = new NamespaceKey(namespace, key);
        // Skip stale inputs. Copying may race with or reenter a write, so compute must recheck.
        StoreItem current = store.get(ck);
        if ((current == null ? 0L : current.version()) != expectedVersion) {
            return false;
        }
        Map<String, Object> detached = copyMap(value);
        StoreItem update = new StoreItem(key, detached, expectedVersion + 1);
        StoreItem result =
                store.compute(
                        ck,
                        (k, existing) -> {
                            long version = existing == null ? 0L : existing.version();
                            return version == expectedVersion ? update : existing;
                        });
        return result == update;
    }

    @Override
    public List<StoreItem> search(List<String> namespace, int limit, int offset) {
        if (limit <= 0) {
            return List.of();
        }
        List<String> ns = List.copyOf(namespace);
        List<StoreItem> matches = new ArrayList<>();
        for (Map.Entry<NamespaceKey, StoreItem> entry : store.entrySet()) {
            if (entry.getKey().namespace().equals(ns)) {
                matches.add(entry.getValue());
            }
        }
        Collections.sort(matches, (a, b) -> a.key().compareTo(b.key()));

        int start = Math.min(Math.max(offset, 0), matches.size());
        int end = (int) Math.min((long) start + limit, matches.size());
        List<StoreItem> result = new ArrayList<>(end - start);
        for (StoreItem item : matches.subList(start, end)) {
            result.add(snapshot(item));
        }
        return result;
    }

    @Override
    public List<String> listKeys(List<String> namespace, String prefix, int limit, int offset) {
        if (limit <= 0) {
            return List.of();
        }
        String effectivePrefix = prefix == null ? "" : prefix;
        List<String> ns = List.copyOf(namespace);
        List<String> matches = new ArrayList<>();
        for (Map.Entry<NamespaceKey, StoreItem> entry : store.entrySet()) {
            if (entry.getKey().namespace().equals(ns)
                    && entry.getValue().key().startsWith(effectivePrefix)) {
                matches.add(entry.getValue().key());
            }
        }
        Collections.sort(matches);
        int start = Math.min(Math.max(offset, 0), matches.size());
        int end = (int) Math.min((long) start + limit, matches.size());
        return List.copyOf(matches.subList(start, end));
    }

    @Override
    public void delete(List<String> namespace, String key) {
        store.remove(new NamespaceKey(namespace, key));
    }

    private static StoreItem snapshot(StoreItem item) {
        return new StoreItem(item.key(), copyMap(item.value()), item.version());
    }

    private static Map<String, Object> copyMap(Map<String, Object> value) {
        if (value == null) {
            return null;
        }
        ValueSnapshot snapshot = new ValueSnapshot();
        Map<String, Object> copy = snapshot.enqueueMap(value, true);
        while (!snapshot.pending.isEmpty()) {
            snapshot.pending.removeFirst().run();
        }
        return copy;
    }

    /** One identity table and iterative work queue per detached value graph. */
    private static final class ValueSnapshot {
        private final Map<Object, Object> copies = new IdentityHashMap<>();
        private final Deque<Runnable> pending = new ArrayDeque<>();

        private <K> Map<K, Object> enqueueMap(Map<K, ?> source, boolean root) {
            Map<K, Object> copy;
            if (source instanceof IdentityHashMap<?, ?>) {
                copy = new IdentityHashMap<>();
            } else if (source instanceof SortedMap<K, ?> sorted) {
                copy = new TreeMap<>(sorted.comparator());
            } else {
                copy = new LinkedHashMap<>();
            }
            // Register before visiting children so aliases and cycles reuse the same copy.
            copies.put(source, copy);
            pending.addLast(() -> copyEntries(source, copy, root));
            return copy;
        }

        private <K> void copyEntries(Map<K, ?> source, Map<K, Object> copy, boolean root) {
            // A caller's forEach implementation could retain a callback that mutates the copy.
            for (Map.Entry<K, ?> entry : source.entrySet()) {
                K key = entry.getKey();
                if (root && key != null && !(key instanceof String)) {
                    throw new IllegalArgumentException("Root map keys must be strings or null");
                }
                // Sharing a container key would leak it. Filling a copy after insertion could
                // change its hash or sort order.
                if (key instanceof Map<?, ?> || key instanceof List<?>) {
                    throw new IllegalArgumentException("Maps and lists cannot be snapshot keys");
                }
                if (copy.containsKey(key)) {
                    throw new IllegalArgumentException("Duplicate map key while copying value");
                }
                copy.put(key, copyValue(entry.getValue()));
            }
        }

        private Object copyValue(Object value) {
            Object existing = copies.get(value);
            if (existing != null) {
                return existing;
            }
            if (value instanceof Map<?, ?> map) {
                return enqueueMap(map, false);
            }
            if (value instanceof List<?> list) {
                List<Object> copy = new ArrayList<>(list.size());
                copies.put(list, copy);
                pending.addLast(
                        () -> {
                            for (Object element : list) {
                                copy.add(copyValue(element));
                            }
                        });
                return copy;
            }
            return value;
        }
    }

    /** Returns the number of items currently stored. */
    public int size() {
        return store.size();
    }

    /** Removes all items from the store. */
    public void clear() {
        store.clear();
    }
}
