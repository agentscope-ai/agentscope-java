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
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Reuses the workspace's distributed store and resolved namespace, with a private runtime partition. */
public final class StoreJournalStorage implements AtomicJournalStorage {
    private static final int KEY_PAGE_SIZE = 1000;

    private final BaseStore store;
    private final List<String> namespace;
    private final boolean validateAddresses;

    public StoreJournalStorage(BaseStore store, List<String> namespace) {
        this(store, namespace, false);
    }

    public StoreJournalStorage(BaseStore store, List<String> namespace, boolean validateAddresses) {
        if (!store.supportsAtomicJournalStorage())
            throw new UnsupportedOperationException(
                    "Workspace store does not declare atomic session storage: "
                            + store.getClass().getName());
        this.store = store;
        this.validateAddresses = validateAddresses;
        var scoped = new ArrayList<>(namespace);
        scoped.add("__agentscope_session_log_v1__");
        this.namespace = List.copyOf(scoped);
    }

    @Override
    public void validateWriteAddress(String path) {
        if (!validateAddresses) return;
        try {
            store.validateAddress(namespace, path);
        } catch (IllegalArgumentException e) {
            throw new JournalException("Invalid Thread journal address: " + e.getMessage(), e);
        }
    }

    @Override
    public List<String> listPaths(String prefix) {
        var paths = new TreeSet<String>();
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
        return List.copyOf(paths);
    }

    @Override
    public Value read(String path) {
        var item = store.get(namespace, path);
        return item == null ? null : decode(item);
    }

    @Override
    public Map<String, Value> readAll(Collection<String> paths) {
        var result = new HashMap<String, Value>();
        for (var batch : KeyBatches.of(List.copyOf(paths))) {
            for (var item : store.getMany(namespace, batch)) result.put(item.key(), decode(item));
        }
        return result;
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
        validateWriteAddress(path);
        return store.putIfVersion(
                namespace,
                path,
                Map.of("bytes", Base64.getEncoder().encodeToString(bytes)),
                expected);
    }
}
