/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.agentprotocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Persistence and defensive-copy behavior of the BaseStore task-context implementation. */
class BaseStoreProtocolTaskContextStoreTest {

    private final InMemoryStore store = new InMemoryStore();
    private final BaseStoreProtocolTaskContextStore contexts =
            new BaseStoreProtocolTaskContextStore(store);

    @Test
    void roundTripsEveryProtocolFieldAndTheRawContext() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("user_id", "u1");
        raw.put("detail", "full");
        raw.put("custom", Map.of("tenant", "acme"));
        ProtocolTaskContext context =
                new ProtocolTaskContext("u1", "parent-session", "planner", "full", raw);

        contexts.save("t1", context);

        ProtocolTaskContext seen = contexts.find("t1").orElseThrow();
        assertEquals(context, seen);
        assertEquals(Map.of("tenant", "acme"), seen.raw().get("custom"));
        assertThrows(UnsupportedOperationException.class, () -> seen.raw().put("new", true));
    }

    @Test
    void blankTaskIdsAreNoOpsAndClearIsIdempotent() {
        contexts.save(" ", ProtocolTaskContext.empty());
        contexts.clear(null);
        contexts.clear(" ");
        assertFalse(contexts.find(" ").isPresent());
        contexts.clear("missing");
    }

    @Test
    void missingOrBlankDetailFallsBackToStatus() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("user_id", "u1");
        value.put("detail", " ");
        value.put("raw", Map.of());
        store.put(List.of("agent-protocol", "task-context-store"), "t1", value);

        assertEquals("status", contexts.find("t1").orElseThrow().detail());
    }
}
