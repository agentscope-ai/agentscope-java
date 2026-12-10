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

import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.util.List;
import java.util.Map;

/**
 * In-memory store whose keys carry no leading slash, the way OSS and COS store them.
 *
 * <p>Mirrors those back ends closely enough to exercise the code paths that depend on {@link
 * io.agentscope.harness.agent.filesystem.remote.store.BaseStore#normalizesKeys()}.
 */
class NormalizingStore extends InMemoryStore {

    @Override
    public boolean normalizesKeys() {
        return true;
    }

    @Override
    public void put(List<String> namespace, String key, Map<String, Object> value) {
        super.put(namespace, strip(key), value);
    }

    @Override
    public boolean putIfVersion(
            List<String> namespace, String key, Map<String, Object> value, long version) {
        return super.putIfVersion(namespace, strip(key), value, version);
    }

    @Override
    public StoreItem get(List<String> namespace, String key) {
        return super.get(namespace, strip(key));
    }

    @Override
    public List<StoreItem> getMany(List<String> namespace, List<String> keys) {
        if (keys == null) {
            return List.of();
        }
        return super.getMany(namespace, keys.stream().map(NormalizingStore::strip).toList());
    }

    @Override
    public void delete(List<String> namespace, String key) {
        super.delete(namespace, strip(key));
    }

    @Override
    public List<String> listKeys(List<String> namespace, String prefix, int limit, int offset) {
        return super.listKeys(namespace, strip(prefix), limit, offset);
    }

    private static String strip(String key) {
        if (key == null) {
            return null;
        }
        int first = 0;
        while (first < key.length() && key.charAt(first) == '/') {
            first++;
        }
        return key.substring(first);
    }
}
