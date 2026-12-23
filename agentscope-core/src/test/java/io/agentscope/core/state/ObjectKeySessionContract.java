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
package io.agentscope.core.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Contract for object-key snapshot adapters; subclasses supply only the provider's SDK stub. */
public abstract class ObjectKeySessionContract {
    private record Value(String text) implements State {}

    protected final Map<String, byte[]> objects = new HashMap<>();
    protected final String prefix = "目录/".repeat(8);
    protected int gets;
    private int puts;
    private boolean rejectNext;
    private final int maxKeyBytes;

    protected ObjectKeySessionContract(int maxKeyBytes) {
        this.maxKeyBytes = maxKeyBytes;
    }

    protected abstract NamedSessionStore raw();

    protected abstract AgentStateStore reopen();

    protected abstract void stubBucket();

    @Test
    protected void objectKeyBudgetIncludesPrefixUtf8AndStateSuffix() {
        String head = prefix + "u/";
        int room =
                maxKeyBytes
                        - head.getBytes(StandardCharsets.UTF_8).length
                        - 1
                        - 255
                        - ".list.hash".length();
        String exact = "界".repeat(room / 3) + "a".repeat(room % 3);
        assertFalse(raw().requiresBoundedSessionId("u", exact));
        assertTrue(raw().requiresBoundedSessionId("u", exact + "a"));
    }

    @Test
    protected void emptyListAloneIsEnumerableAndKeyDeletionReclaimsItsName() {
        stubBucket();
        String name = "work/sub";
        rejectNext = true;
        assertThrows(RuntimeException.class, () -> reopen().save("user", name, "list", List.of()));
        assertTrue(objects.isEmpty());
        reopen().save("user", name, "list", List.of());
        assertEquals(1, puts);
        assertEquals(Set.of(name), reopen().listSessionIds("user"));
        assertTrue(reopen().getList("user", name, "list", Value.class).isEmpty());
        reopen().delete("user", name, "list");
        assertTrue(objects.isEmpty());
        assertTrue(reopen().listSessionIds("user").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    protected void originalNameSurvivesReopenAndAllObjectsAreReclaimed(boolean oversized) {
        stubBucket();
        String id = oversized ? "会话".repeat(171) : "work/sub";
        var value = new Value("payload");
        var writer = reopen();
        writer.save("user", "work", "key", value);
        assertEquals(1, objects.size());
        assertTrue(objects.keySet().iterator().next().endsWith("/work/key.json"));

        rejectNext = true;
        assertThrows(RuntimeException.class, () -> writer.save("user", id, "key", value));
        assertEquals(Set.of("work"), reopen().listSessionIds("user"));
        assertEquals(1, objects.size());
        writer.save("user", id, "key", value);
        writer.save("user", id, "key", List.of(value));
        writer.save("user", id, "remaining", value);
        assertEquals(4, puts, "exactly one successful PUT per save");
        assertEquals(4, objects.size());

        var reader = reopen();
        assertEquals(Set.of("work", id), reader.listSessionIds("user"));
        assertEquals(1, gets, "only one record is read for the bounded session name");
        assertTrue(reader.listSessionIds("other").isEmpty());
        assertEquals(value, reader.get("user", id, "key", Value.class).orElseThrow());
        assertEquals(List.of(value), reader.getList("user", id, "key", Value.class));
        reader.delete("user", id, "key");
        assertTrue(reader.get("user", id, "key", Value.class).isEmpty());
        assertTrue(reader.getList("user", id, "key", Value.class).isEmpty());
        assertTrue(reader.exists("user", id));
        reader.delete("user", "work");
        assertEquals(Set.of(id), reopen().listSessionIds("user"));
        reader.delete("user", id);
        assertTrue(objects.isEmpty(), "neither identity nor payload survives deletion");
        assertFalse(reopen().exists("user", id));
    }

    protected final void put(String key, InputStream body) throws IOException {
        if (rejectNext) {
            rejectNext = false;
            throw new IllegalStateException("rejected by bucket");
        }
        if (key.getBytes(StandardCharsets.UTF_8).length > maxKeyBytes) {
            throw new IllegalArgumentException("object key exceeds " + maxKeyBytes + " bytes");
        }
        objects.put(key, body.readAllBytes());
        puts++;
    }
}
