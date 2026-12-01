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
package io.agentscope.harness.agent.coordination;

import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory {@link BaseStore} with real namespace separation and versioned conditional writes.
 *
 * <p>Namespace separation matters: the reaper claims a slot through {@link
 * StoreBackedPeriodicGate}, and a store that ignored namespaces would surface that claim as a
 * cancel intent. Versioning must also behave like a real backend (absent = 0, increments per
 * write), otherwise CAS paths silently take the fallback branch.
 */
final class FakeVersionedStore implements BaseStore {

    private final Map<String, Map<String, Object>> values = new ConcurrentHashMap<>();
    private final Map<String, Long> versions = new ConcurrentHashMap<>();
    private final AtomicLong versionSeq = new AtomicLong(1);
    private final AtomicLong writes = new AtomicLong();

    private static String id(List<String> namespace, String key) {
        return String.join("/", namespace) + "|" + key;
    }

    /** Number of successful writes, for idempotency assertions. */
    long writes() {
        return writes.get();
    }

    @Override
    public boolean supportsAtomicJournalStorage() {
        return true;
    }

    @Override
    public StoreItem get(List<String> namespace, String key) {
        String id = id(namespace, key);
        Map<String, Object> value = values.get(id);
        if (value == null) {
            return null;
        }
        return new StoreItem(key, new HashMap<>(value), versions.getOrDefault(id, 0L));
    }

    @Override
    public void put(List<String> namespace, String key, Map<String, Object> value) {
        String id = id(namespace, key);
        values.put(id, new HashMap<>(value));
        versions.put(id, versionSeq.getAndIncrement());
        writes.incrementAndGet();
    }

    @Override
    public boolean putIfVersion(
            List<String> namespace, String key, Map<String, Object> value, long expectedVersion) {
        String id = id(namespace, key);
        long current = versions.getOrDefault(id, 0L);
        if (current != expectedVersion) {
            return false;
        }
        put(namespace, key, value);
        return true;
    }

    @Override
    public List<StoreItem> search(List<String> namespace, int limit, int offset) {
        String prefix = String.join("/", namespace) + "|";
        List<StoreItem> items = new ArrayList<>();
        values.forEach(
                (id, value) -> {
                    if (!id.startsWith(prefix)) {
                        return;
                    }
                    items.add(
                            new StoreItem(
                                    id.substring(prefix.length()),
                                    new HashMap<>(value),
                                    versions.getOrDefault(id, 0L)));
                });
        if (offset >= items.size()) {
            return List.of();
        }
        return items.subList(offset, Math.min(items.size(), offset + limit));
    }

    @Override
    public void delete(List<String> namespace, String key) {
        String id = id(namespace, key);
        values.remove(id);
        versions.remove(id);
    }
}
