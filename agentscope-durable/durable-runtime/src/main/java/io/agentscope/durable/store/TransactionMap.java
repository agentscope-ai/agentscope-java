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
package io.agentscope.durable.store;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import java.util.AbstractMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Lazy transaction-local map. Only accessed and changed entries are written. */
public final class TransactionMap<V> extends AbstractMap<String, V> {
    private final RecordStore.Transaction tx;
    private final String prefix;
    private final Class<V> type;
    private final Map<String, V> cache = new LinkedHashMap<>();
    private final Map<String, JsonNode> originals = new LinkedHashMap<>();
    private boolean complete;

    public TransactionMap(RecordStore.Transaction tx, String prefix, Class<V> type) {
        this.tx = tx;
        this.prefix = prefix;
        this.type = type;
    }

    public static String partKey(String prefix, String key) {
        return prefix + DurableJson.hash(key);
    }

    private String part(String key) {
        return partKey(prefix, key);
    }

    @Override
    public V get(Object key) {
        if (!(key instanceof String text)) return null;
        if (!cache.containsKey(text) && !complete) load(text, tx.get(part(text)));
        return cache.get(text);
    }

    private void load(String key, JsonNode stored) {
        JsonNode value = stored == null ? null : stored.get("value");
        originals.put(key, value);
        cache.put(key, value == null ? null : DurableJson.convert(value, type));
    }

    @Override
    public boolean containsKey(Object key) {
        return get(key) != null;
    }

    @Override
    public V put(String key, V value) {
        V old = get(key);
        write(key, value);
        return old;
    }

    /** Replaces a value when the caller already knows its identity. */
    public void write(String key, V value) {
        cache.put(key, value);
    }

    @Override
    public V remove(Object key) {
        V old = get(key);
        if (key instanceof String text) cache.put(text, null);
        return old;
    }

    @Override
    public Set<Entry<String, V>> entrySet() {
        if (!complete) {
            String cursor = null;
            while (true) {
                var page = tx.parts(prefix, cursor, 1000);
                for (var part : page) {
                    var record = part.value();
                    String key = record.path("key").asText();
                    if (!cache.containsKey(key)) load(key, record);
                    cursor = part.key();
                }
                if (page.size() < 1000) break;
            }
            complete = true;
        }
        var result = new LinkedHashSet<Entry<String, V>>();
        cache.forEach(
                (key, value) -> {
                    if (value != null) result.add(new SimpleImmutableEntry<>(key, value));
                });
        return result;
    }

    public void flush() {
        cache.forEach(
                (key, value) -> {
                    JsonNode updated = value == null ? null : DurableJson.value(value);
                    if (!Objects.equals(updated, originals.get(key))) {
                        tx.put(
                                part(key),
                                updated == null
                                        ? null
                                        : DurableJson.value(Map.of("key", key, "value", updated)));
                    }
                });
    }
}
