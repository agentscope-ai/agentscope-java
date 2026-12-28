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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The reference store keeps the namespace tuple intact, so no string encoding can make two
 * different tuples share one slot.
 */
class InMemoryStoreNamespaceTest {

    @Test
    void batchReadsKeepValidEmptyKeysAndRejectNullElements() {
        InMemoryStore store = new InMemoryStore();
        List<String> namespace = List.of("ws");
        store.put(namespace, "", Map.of("content", "empty key"));

        assertEquals(List.of(store.get(namespace, "")), store.getMany(namespace, List.of("")));
        assertThrows(
                IllegalArgumentException.class,
                () -> store.getMany(namespace, Arrays.asList("", null)));
    }

    @Test
    void namespaceIsComparedComponentByComponent() {
        InMemoryStore store = new InMemoryStore();
        store.put(List.of(), "k", Map.of("v", "empty"));
        store.put(List.of(""), "k", Map.of("v", "one-empty-segment"));
        store.put(List.of("a\0b"), "k", Map.of("v", "nul-segment"));
        store.put(List.of("a", "b"), "k", Map.of("v", "two-segments"));

        assertEquals("empty", store.get(List.of(), "k").value().get("v"));
        assertEquals("one-empty-segment", store.get(List.of(""), "k").value().get("v"));
        assertEquals("nul-segment", store.get(List.of("a\0b"), "k").value().get("v"));
        assertEquals("two-segments", store.get(List.of("a", "b"), "k").value().get("v"));
        assertEquals(List.of("k"), store.listKeys(List.of("a\0b"), "", 10, 0));
    }
}
