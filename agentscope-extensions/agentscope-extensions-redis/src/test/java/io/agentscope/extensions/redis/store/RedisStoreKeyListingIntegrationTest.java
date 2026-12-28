/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.redis.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;

/** Exercises {@link RedisStore#listKeys} and {@link RedisStore#getMany} against a live Redis. */
@EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_REDIS_URL", matches = ".+")
class RedisStoreKeyListingIntegrationTest {

    private UnifiedJedis client;
    private String keyPrefix;
    private RedisStore store;

    @BeforeEach
    void setUp() {
        client = new UnifiedJedis(System.getenv("AGENTSCOPE_TEST_REDIS_URL"));
        keyPrefix = "listing:" + UUID.randomUUID() + ":";
        store = new RedisStore(client, keyPrefix);
    }

    @AfterEach
    void tearDown() {
        List<String> keys = new ArrayList<>();
        ScanParams params = new ScanParams().match(keyPrefix + "*").count(1000);
        String cursor = ScanParams.SCAN_POINTER_START;
        do {
            ScanResult<String> page = client.scan(cursor, params);
            keys.addAll(page.getResult());
            cursor = page.getCursor();
        } while (!ScanParams.SCAN_POINTER_START.equals(cursor));
        if (!keys.isEmpty()) {
            client.del(keys.toArray(new String[0]));
        }
        client.close();
    }

    @Test
    void listKeysPagesByPrefixInKeyOrder() {
        List<String> ns = List.of("ws");
        for (int i = 0; i < 3; i++) {
            store.put(ns, "/memory/m" + i + ".md", Map.of("content", "x"));
        }
        store.put(ns, "/other/o.md", Map.of("content", "x"));

        assertEquals(
                List.of("/memory/m0.md", "/memory/m1.md"), store.listKeys(ns, "/memory/", 2, 0));
        assertEquals(List.of("/memory/m2.md"), store.listKeys(ns, "/memory/", 2, 2));
        assertEquals(List.of(), store.listKeys(ns, "/nope/", 10, 0));
        assertEquals(4, store.listKeys(ns, "", 10, 0).size());
    }

    @Test
    void listKeysKeepsKeysHoldingSupplementaryCharacters() {
        List<String> ns = List.of("ws");
        store.put(ns, "/memory/\uD83D\uDE00 note.md", Map.of("content", "x"));
        store.put(ns, "/memory/plain.md", Map.of("content", "x"));

        // Redis orders members by UTF-8 bytes, so the walk must not rely on an upper bound derived
        // from the prefix in UTF-16 order: the emoji key sorts above such a bound.
        List<String> keys = store.listKeys(ns, "/memory/", 10, 0);

        assertEquals(2, keys.size());
        assertTrue(keys.contains("/memory/\uD83D\uDE00 note.md"));
    }

    @Test
    void listKeysPaginatesPastTheFirstPage() {
        List<String> ns = List.of("ws");
        for (int i = 0; i < 1005; i++) {
            store.put(ns, String.format("/bulk/k%04d", i), Map.of("content", "x"));
        }
        store.put(ns, "/bulk/\uD83D\uDE00.md", Map.of("content", "x"));

        List<String> last = store.listKeys(ns, "/bulk/", 10, 1000);

        // Five plain keys remain on the boundary page, and the supplementary one sorts last.
        assertEquals(6, last.size());
        assertEquals(String.format("/bulk/k%04d", 1000), last.get(0));
        assertEquals(1006, store.listKeys(ns, "/bulk/", 2000, 0).size());
    }

    @Test
    void legacyRootAndStaleIndexMembersRemainReadableByTheirOriginalAddresses() {
        store.put(List.of(), "live", Map.of("v", 1));
        assertEquals(store.get(List.of(), "live"), store.get(List.of(""), "live"));
        client.zadd(keyPrefix + "idx:", 0, "stale");
        var keys = store.listKeys(List.of(""), "", 10, 0);
        assertEquals(List.of("live", "stale"), keys);
        assertEquals(List.of(store.get(List.of(), "live")), store.getMany(List.of(), keys));
    }

    @Test
    void invalidIndexMembersFailBeforeReturningAnUnaddressablePage() {
        var ns = List.of("ws");
        store.put(ns, "live", Map.of());
        String index = keyPrefix + "idx:ws";
        for (String invalid : List.of("", "bad\0key")) {
            client.zadd(index, 0, invalid);
            assertThrows(IllegalStateException.class, () -> store.listKeys(ns, "", 10, 0));
            assertThrows(IllegalStateException.class, () -> store.search(ns, 10, 0));
            client.zrem(index, invalid);
        }
        byte[] rawIndex = index.getBytes(StandardCharsets.UTF_8);
        byte[] malformed = {'b', (byte) 0xff, 'x'};
        client.zadd(rawIndex, 0, malformed);
        assertThrows(IllegalStateException.class, () -> store.listKeys(ns, "b", 10, 0));
        client.zrem(rawIndex, malformed);
        store.put(ns, "b\ufffd", Map.of());
        assertEquals(List.of("b\ufffd", "live"), store.listKeys(ns, "", 10, 0));
    }

    @Test
    void getManyKeepsOrderAndSkipsMissingKeys() {
        List<String> ns = List.of("ws");
        store.put(ns, "b", Map.of("v", 1));
        store.put(ns, "a", Map.of("v", 2));

        List<StoreItem> items = store.getMany(ns, List.of("a", "missing", "b"));

        assertEquals(2, items.size());
        assertEquals("a", items.get(0).key());
        assertEquals("b", items.get(1).key());
    }
}
