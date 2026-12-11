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
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Abstract interface for a namespace-based key-value store.
 *
 * <p>Items are organized by namespaces (hierarchical path-like tuples)
 * and identified by a key within each namespace. A namespace is a container, not a prefix: keys
 * are unique inside one namespace, and every read, write and listing operation addresses exactly
 * that namespace. Child namespaces ({@code ["a","b"]}) are separate containers and are never
 * included in an operation on {@code ["a"]}. A listing therefore returns keys that are all
 * readable with {@link #getMany} on the same namespace.
 */
public interface BaseStore {
    /** Run a synchronous set of related reads using one view when the backend supports it. */
    default <T> T readSnapshot(Supplier<T> read) {
        return read.get();
    }

    /** Explicit opt-in: versioned reads and durable cross-writer compare-and-set are supported. */
    default boolean supportsAtomicJournalStorage() {
        return false;
    }

    /** Whether {@link #listKeys} uses a keys-only query scoped by namespace and prefix. */
    default boolean supportsNativeKeyListing() {
        return false;
    }

    /**
     * Opt in to the original {@code RemoteFilesystem} key spellings, listings and mutation
     * order when persisted operation receipts depend on them.
     */
    default boolean requiresLegacyFilesystemReplay() {
        return false;
    }

    /**
     * Get a single item by namespace and key.
     *
     * @param namespace hierarchical namespace path
     * @param key the item key within the namespace
     * @return the store item, or {@code null} if not found
     */
    StoreItem get(List<String> namespace, String key);

    /**
     * Store or update an item.
     *
     * @param namespace hierarchical namespace path
     * @param key the item key within the namespace
     * @param value the data to store
     */
    void put(List<String> namespace, String key, Map<String, Object> value);

    /**
     * Conditional update: stores the item only when the current stored version matches
     * {@code expectedVersion}.
     *
     * <p>This is a compare-and-swap (CAS) operation that prevents lost updates when multiple
     * writers concurrently modify the same key. Callers should:
     * <ol>
     *   <li>Read the item with {@link #get} and remember {@link StoreItem#version()}.
     *   <li>Compute the new value locally.
     *   <li>Call {@code putIfVersion} passing the remembered version as {@code expectedVersion}.
     *   <li>If the call returns {@code false}, the item was modified by another writer; retry
     *       from step 1.
     * </ol>
     *
     * <p>A special value of {@code 0} for {@code expectedVersion} means "write only if the key
     * does not yet exist" (i.e. create-if-absent).
     *
     * <p>The default implementation always returns {@code false} so that existing store
     * implementations compile without changes. Backends that support distributed deployments
     * should override this method with a proper server-side atomic check.
     *
     * @param namespace hierarchical namespace path
     * @param key the item key within the namespace
     * @param value the new data to store
     * @param expectedVersion the version the caller observed; must match the current stored version
     * @return {@code true} if the item was written, {@code false} if the version did not match
     */
    default boolean putIfVersion(
            List<String> namespace, String key, Map<String, Object> value, long expectedVersion) {
        return false;
    }

    /**
     * Search for items in this namespace with pagination.
     *
     * @param namespace hierarchical namespace path
     * @param limit maximum number of items to return
     * @param offset number of items to skip
     * @return list of matching store items
     */
    List<StoreItem> search(List<String> namespace, int limit, int offset);

    /**
     * Lists the keys of this namespace under a prefix, in ascending order.
     *
     * <p>Override this when the store can scan by key prefix (sorted set, composite primary key,
     * object-store listing). The default walks {@link #search}, so it still reads every value in
     * the namespace before filtering. Keys from child namespaces are not returned: they are not
     * addressable as bare keys in this namespace.
     *
     * @param namespace hierarchical namespace path
     * @param prefix key prefix; empty lists the whole namespace
     * @param limit maximum number of keys to return
     * @param offset number of matching keys to skip
     * @return matching keys as stored, ascending, at most {@code limit}
     */
    default List<String> listKeys(List<String> namespace, String prefix, int limit, int offset) {
        if (limit <= 0) {
            return List.of();
        }
        String effectivePrefix = prefix == null ? "" : prefix;
        int skip = Math.max(offset, 0);
        List<String> result = new ArrayList<>();
        final int pageSize = 100;
        for (int rawOffset = 0; ; rawOffset += pageSize) {
            List<StoreItem> page = search(namespace, pageSize, rawOffset);
            for (StoreItem item : page) {
                String key = item.key();
                if (key == null || !key.startsWith(effectivePrefix)) {
                    continue;
                }
                if (skip > 0) {
                    skip--;
                    continue;
                }
                result.add(key);
                if (result.size() >= limit) {
                    return result;
                }
            }
            if (page.size() < pageSize) {
                return result;
            }
        }
    }

    /**
     * Whether this store normalizes key shape, so {@code "/memory/a"} and {@code "memory/a"} name
     * the same item. Callers that otherwise probe both shapes need only one scan when it returns
     * {@code true}.
     *
     * @return {@code true} when leading slashes are stripped before a key is stored
     */
    default boolean normalizesKeys() {
        return false;
    }

    /**
     * Fetches several items in one call, so a caller holding a candidate set from {@link
     * #listKeys} does not pay one round trip per key.
     *
     * <p>The result keeps the order of {@code keys} and skips keys that are not in the store.
     * Override this when the store has a batch read (pipeline, {@code IN (...)}).
     *
     * @param namespace hierarchical namespace path
     * @param keys keys to fetch, in the order they should be returned
     * @return the items that exist, in the requested order
     */
    default List<StoreItem> getMany(List<String> namespace, List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        List<StoreItem> result = new ArrayList<>(keys.size());
        for (String key : keys) {
            StoreItem item = get(namespace, key);
            if (item != null) {
                result.add(item);
            }
        }
        return result;
    }

    /**
     * Delete an item by namespace and key.
     *
     * @param namespace hierarchical namespace path
     * @param key the item key to delete
     */
    void delete(List<String> namespace, String key);
}
