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
package io.agentscope.extensions.redis.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The default {@code readVersionedPair} keeps adapters written against older versions working:
 * two GET calls plus an atomic verification script, with bounded retries and no unverified
 * fallback.
 */
class RedisClientAdapterDefaultReadTest {

    /** An adapter that only implements the pre-existing methods, like a legacy custom adapter. */
    private static class LegacyAdapter implements RedisClientAdapter {
        final Queue<String> getResults = new LinkedList<>();
        final Queue<Long> verifyResults = new LinkedList<>();
        final List<List<String>> verifyArgs = new ArrayList<>();
        int getCalls;

        @Override
        public String get(String key) {
            getCalls++;
            return getResults.poll();
        }

        @Override
        public long evalScript(String script, List<String> keys, List<String> args) {
            assertEquals(RedisStateVersionSupport.VERIFY_PAIR_SCRIPT, script);
            assertEquals(List.of("payload", "payload:ver"), keys);
            verifyArgs.add(args);
            return verifyResults.poll();
        }

        @Override
        public void set(String key, String value) {}

        @Override
        public void rightPushList(String key, String value) {}

        @Override
        public List<String> rangeList(String key, long start, long end) {
            return List.of();
        }

        @Override
        public long getListLength(String key) {
            return 0;
        }

        @Override
        public void deleteKeys(String... keys) {}

        @Override
        public void addToSet(String key, String member) {}

        @Override
        public Set<String> getSetMembers(String key) {
            return Set.of();
        }

        @Override
        public long getSetSize(String key) {
            return 0;
        }

        @Override
        public boolean keyExists(String key) {
            return false;
        }

        @Override
        public Set<String> findKeysByPattern(String pattern) {
            return Set.of();
        }

        @Override
        public void close() {}
    }

    @Test
    void returnsCandidatePairWhenVerificationPasses() {
        LegacyAdapter adapter = new LegacyAdapter();
        adapter.getResults.addAll(List.of("{\"value\":\"v\"}", "3"));
        adapter.verifyResults.add(1L);

        List<String> pair = adapter.readVersionedPair("payload", "payload:ver");

        assertEquals(List.of("{\"value\":\"v\"}", "3"), pair);
        assertEquals(List.of("1", "{\"value\":\"v\"}", "1", "3"), adapter.verifyArgs.get(0));
    }

    @Test
    void retriesWhenVerificationFailsThenReturnsFreshPair() {
        LegacyAdapter adapter = new LegacyAdapter();
        adapter.getResults.addAll(List.of("old", "1", "new", "2"));
        adapter.verifyResults.addAll(List.of(0L, 1L));

        List<String> pair = adapter.readVersionedPair("payload", "payload:ver");

        assertEquals(List.of("new", "2"), pair);
        assertEquals(4, adapter.getCalls);
    }

    @Test
    void throwsAfterRetriesInsteadOfReturningUnverifiedPair() {
        LegacyAdapter adapter = new LegacyAdapter();
        for (int i = 0; i < 10; i++) {
            adapter.getResults.addAll(List.of("v" + i, String.valueOf(i)));
            adapter.verifyResults.add(0L);
        }

        assertThrows(
                IllegalStateException.class,
                () -> adapter.readVersionedPair("payload", "payload:ver"));
        assertEquals(20, adapter.getCalls);
    }

    @Test
    void distinguishesAbsentKeysFromEmptyStrings() {
        LegacyAdapter adapter = new LegacyAdapter();
        adapter.getResults.add("");
        adapter.getResults.add(null);
        adapter.verifyResults.add(1L);

        List<String> pair = adapter.readVersionedPair("payload", "payload:ver");

        assertEquals("", pair.get(0));
        assertNull(pair.get(1));
        // Empty payload is flagged present, absent version is flagged missing.
        assertEquals(List.of("1", "", "0", ""), adapter.verifyArgs.get(0));
    }
}
