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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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
        return store.get(new NamespaceKey(namespace, key));
    }

    @Override
    public void put(List<String> namespace, String key, Map<String, Object> value) {
        NamespaceKey ck = new NamespaceKey(namespace, key);
        store.compute(
                ck,
                (k, existing) -> {
                    long nextVersion = (existing != null) ? existing.version() + 1 : 1L;
                    return new StoreItem(key, value, nextVersion);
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
        boolean[] written = {false};
        store.compute(
                ck,
                (k, existing) -> {
                    long currentVersion = (existing != null) ? existing.version() : 0L;
                    if (currentVersion != expectedVersion) {
                        return existing; // version mismatch — no update
                    }
                    written[0] = true;
                    return new StoreItem(key, value, currentVersion + 1);
                });
        return written[0];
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
        return matches.subList(start, end);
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
    public List<StoreItem> getMany(List<String> namespace, List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        List<StoreItem> result = new ArrayList<>(keys.size());
        for (String key : keys) {
            StoreItem item = store.get(new NamespaceKey(namespace, key));
            if (item != null) {
                result.add(item);
            }
        }
        return result;
    }

    @Override
    public void delete(List<String> namespace, String key) {
        store.remove(new NamespaceKey(namespace, key));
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
