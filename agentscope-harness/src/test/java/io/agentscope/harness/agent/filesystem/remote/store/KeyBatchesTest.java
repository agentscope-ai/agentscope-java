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

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class KeyBatchesTest {

    @Test
    void splitsAtTheStatementLimitAndKeepsOrder() {
        assertEquals(List.of(), sizes(0));
        assertEquals(List.of(500), sizes(500));
        assertEquals(List.of(500, 1), sizes(501));
        assertEquals(List.of(500, 500, 200), sizes(1200));

        List<String> keys = keys(1200);
        List<String> flattened = new ArrayList<>();
        KeyBatches.of(keys).forEach(flattened::addAll);
        assertEquals(keys, flattened);
    }

    private static List<Integer> sizes(int count) {
        return KeyBatches.of(keys(count)).stream().map(List::size).toList();
    }

    private static List<String> keys(int count) {
        List<String> keys = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            keys.add("k" + i);
        }
        return keys;
    }
}
