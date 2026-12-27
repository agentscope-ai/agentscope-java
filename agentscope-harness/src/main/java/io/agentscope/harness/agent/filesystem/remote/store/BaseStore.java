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
 * readable with {@link #getMany} on the same namespace. Older adapters may document a
 * compatibility layout without full namespace isolation.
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

    /** Checks an address against the backend's storage limits. An empty key checks the namespace. */
    default void validateAddress(List<String> namespace, String key) {}

    /** Preserves historical filesystem mutation order when persisted receipts depend on it. */
    default boolean requiresLegacyFilesystemReplay() {
        return false;
    }

    /** Whether the store strips leading slashes when addressing keys. */
    default boolean normalizesKeys() {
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
     * Writes the given keys in iteration order. The default performs individual puts and may
     * leave earlier writes visible on failure. Stores with transactional writes can override it.
     */
    default void putMany(List<String> namespace, Map<String, Map<String, Object>> values) {
        values.forEach((key, value) -> put(namespace, key, value));
    }

    /**
     * Applies an ordinary filesystem move: write the destinations, then retire the supplied
     * source keys. The default retains the individual store operations and their failure semantics.
     * A transactional store may return false if it cannot retain every exact destination key;
     * in that case it must leave the move unapplied.
     */
    default boolean moveMany(
            List<String> namespace,
            Map<String, Map<String, Object>> targets,
            List<String> obsoleteKeys) {
        putMany(namespace, targets);
        obsoleteKeys.forEach(key -> delete(namespace, key));
        return true;
    }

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
     * Lists the keys of this namespace under a prefix in stable backend order.
     *
     * <p>The limit is an upper bound. When paging, advance the offset by the number of keys
     * returned, even on a short page. Only an empty page signals the end of the listing.
     *
     * <p>Override this when the store can scan by key prefix (sorted set, composite primary key,
     * object-store listing). The default reads values from {@link #search} before filtering. It
     * expects consecutive pages of results and an empty page at the end; a nonempty page may be
     * shorter than requested. Stores whose search offset counts entries omitted from the response
     * must override this method. Pagination follows the backend order and namespace layout.
     *
     * @param namespace hierarchical namespace path
     * @param prefix key prefix; empty lists the whole namespace
     * @param limit maximum number of keys to return
     * @param offset number of matching keys to skip
     * @return matching keys as stored, in backend order, at most {@code limit}
     */
    default List<String> listKeys(List<String> namespace, String prefix, int limit, int offset) {
        if (limit <= 0) {
            return List.of();
        }
        String effectivePrefix = prefix == null ? "" : prefix;
        int skip = Math.max(offset, 0);
        List<String> result = new ArrayList<>();
        final int pageSize = 100;
        int rawOffset = 0;
        while (true) {
            List<StoreItem> page = search(namespace, pageSize, rawOffset);
            if (page.isEmpty()) {
                return result;
            }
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
            rawOffset = Math.addExact(rawOffset, page.size());
        }
    }

    /**
     * Fetches several items in one call, so a caller holding a candidate set from {@link
     * #listKeys} does not pay one round trip per key.
     *
     * <p>The result keeps request order and duplicates, and skips keys that are not in the store.
     * A null or empty list returns no items. Each element must be non-null and satisfy the same
     * key restrictions as {@link #get}. Override this when the store has a batch read.
     *
     * @param namespace hierarchical namespace path
     * @param keys keys to fetch, in the order they should be returned
     * @return the items that exist, in the requested order
     * @throws IllegalArgumentException if a key is null or violates the store's key restrictions
     */
    default List<StoreItem> getMany(List<String> namespace, List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        for (String key : keys) {
            if (key == null) {
                throw new IllegalArgumentException("key must not be null");
            }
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
