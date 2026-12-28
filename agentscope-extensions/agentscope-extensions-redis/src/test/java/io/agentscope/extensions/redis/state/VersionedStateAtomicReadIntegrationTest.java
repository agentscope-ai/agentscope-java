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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.extensions.redis.state.jedis.JedisAgentStateStore;
import io.agentscope.extensions.redis.state.redisson.RedissonAgentStateStore;
import io.lettuce.core.RedisClient;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.UnifiedJedis;

/**
 * Real Redis verification that {@code getVersioned} reads the payload and version atomically
 * through every built-in client. Gated on {@code AGENTSCOPE_TEST_REDIS_URL} like the other real
 * Redis integration tests in this module.
 */
@EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_REDIS_URL", matches = ".+")
class VersionedStateAtomicReadIntegrationTest {

    record TestState(String value) implements State {}

    private record NamedStore(String name, AgentStateStore store, String prefix) {}

    @Test
    void atomicReadAcrossClients() throws Exception {
        String url = System.getenv("AGENTSCOPE_TEST_REDIS_URL");
        String run = "it:atomic-read:" + UUID.randomUUID() + ":";
        List<AutoCloseable> resources = new ArrayList<>();
        try {
            List<NamedStore> stores = stores(url, run, resources);
            try (Jedis raw = new Jedis(URI.create(url))) {
                for (NamedStore named : stores) {
                    verifyStore(named, raw);
                }
            }
        } finally {
            try (Jedis raw = new Jedis(URI.create(url))) {
                for (String key : raw.keys(run + "*")) {
                    raw.del(key);
                }
            } catch (RuntimeException cleanupFailure) {
                // Best effort only; never mask the test result with a cleanup failure.
                System.err.println("cleanup failed: " + cleanupFailure);
            }
            for (AutoCloseable resource : resources) {
                resource.close();
            }
        }
    }

    private List<NamedStore> stores(String url, String run, List<AutoCloseable> resources) {
        List<NamedStore> stores = new ArrayList<>();

        UnifiedJedis unifiedJedis = new UnifiedJedis(url);
        resources.add(unifiedJedis::close);
        stores.add(
                new NamedStore(
                        "jedis-adapter",
                        RedisAgentStateStore.builder()
                                .jedisClient(unifiedJedis)
                                .keyPrefix(run + "jedis-adapter:")
                                .build(),
                        run + "jedis-adapter:"));

        RedisClient lettuce = RedisClient.create(url);
        resources.add(lettuce::shutdown);
        stores.add(
                new NamedStore(
                        "lettuce-adapter",
                        RedisAgentStateStore.builder()
                                .lettuceClient(lettuce)
                                .keyPrefix(run + "lettuce-adapter:")
                                .build(),
                        run + "lettuce-adapter:"));

        Config config = new Config();
        config.useSingleServer().setAddress(url);
        RedissonClient redisson = Redisson.create(config);
        resources.add(redisson::shutdown);
        stores.add(
                new NamedStore(
                        "redisson-adapter",
                        RedisAgentStateStore.builder()
                                .redissonClient(redisson)
                                .keyPrefix(run + "redisson-adapter:")
                                .build(),
                        run + "redisson-adapter:"));

        JedisPool jedisPool = new JedisPool(URI.create(url));
        resources.add(jedisPool::close);
        stores.add(
                new NamedStore(
                        "jedis-store",
                        JedisAgentStateStore.builder()
                                .jedisPool(jedisPool)
                                .keyPrefix(run + "jedis-store:")
                                .build(),
                        run + "jedis-store:"));

        stores.add(
                new NamedStore(
                        "redisson-store",
                        RedissonAgentStateStore.builder()
                                .redissonClient(redisson)
                                .keyPrefix(run + "redisson-store:")
                                .build(),
                        run + "redisson-store:"));

        // A legacy custom adapter that only implements the pre-existing methods, so
        // getVersioned goes through the default verified-read path.
        stores.add(
                new NamedStore(
                        "legacy-adapter",
                        RedisAgentStateStore.builder()
                                .clientAdapter(new LegacyAdapter(jedisPool))
                                .keyPrefix(run + "legacy-adapter:")
                                .build(),
                        run + "legacy-adapter:"));

        return stores;
    }

    /**
     * A pre-existing custom adapter shape: only the methods that existed before {@code
     * readVersionedPair}, backed by a Jedis pool so concurrent callers each get a connection.
     */
    private static class LegacyAdapter implements RedisClientAdapter {
        private final JedisPool pool;

        LegacyAdapter(JedisPool pool) {
            this.pool = pool;
        }

        @Override
        public void set(String key, String value) {
            try (Jedis jedis = pool.getResource()) {
                jedis.set(key, value);
            }
        }

        @Override
        public String get(String key) {
            try (Jedis jedis = pool.getResource()) {
                return jedis.get(key);
            }
        }

        @Override
        public void rightPushList(String key, String value) {
            try (Jedis jedis = pool.getResource()) {
                jedis.rpush(key, value);
            }
        }

        @Override
        public List<String> rangeList(String key, long start, long end) {
            try (Jedis jedis = pool.getResource()) {
                return jedis.lrange(key, start, end);
            }
        }

        @Override
        public long getListLength(String key) {
            try (Jedis jedis = pool.getResource()) {
                return jedis.llen(key);
            }
        }

        @Override
        public void deleteKeys(String... keys) {
            try (Jedis jedis = pool.getResource()) {
                jedis.del(keys);
            }
        }

        @Override
        public void addToSet(String key, String member) {
            try (Jedis jedis = pool.getResource()) {
                jedis.sadd(key, member);
            }
        }

        @Override
        public Set<String> getSetMembers(String key) {
            try (Jedis jedis = pool.getResource()) {
                return jedis.smembers(key);
            }
        }

        @Override
        public long getSetSize(String key) {
            try (Jedis jedis = pool.getResource()) {
                return jedis.scard(key);
            }
        }

        @Override
        public boolean keyExists(String key) {
            try (Jedis jedis = pool.getResource()) {
                return jedis.exists(key);
            }
        }

        @Override
        public Set<String> findKeysByPattern(String pattern) {
            try (Jedis jedis = pool.getResource()) {
                return jedis.keys(pattern);
            }
        }

        @Override
        public long evalScript(String script, List<String> keys, List<String> args) {
            try (Jedis jedis = pool.getResource()) {
                Object result = jedis.eval(script, keys, args);
                if (result instanceof Number number) {
                    return number.longValue();
                }
                throw new IllegalStateException("Unexpected Lua script result: " + result);
            }
        }

        @Override
        public void close() {
            // The pool is closed through the resources list.
        }
    }

    /**
     * A legacy adapter with one-shot hooks that inject a write at an exact point of the default
     * verified read, so the racing interleavings are reproduced deterministically instead of
     * relying on thread scheduling.
     */
    private static class InterleavingAdapter extends LegacyAdapter {
        Runnable beforeVersionGet;
        Runnable beforeVerify;
        int verifyCalls;

        InterleavingAdapter(JedisPool pool) {
            super(pool);
        }

        @Override
        public String get(String key) {
            if (beforeVersionGet != null && key.endsWith(":ver")) {
                Runnable hook = beforeVersionGet;
                beforeVersionGet = null;
                hook.run();
            }
            return super.get(key);
        }

        @Override
        public long evalScript(String script, List<String> keys, List<String> args) {
            if (RedisStateVersionSupport.VERIFY_PAIR_SCRIPT.equals(script)) {
                verifyCalls++;
                if (beforeVerify != null) {
                    Runnable hook = beforeVerify;
                    beforeVerify = null;
                    hook.run();
                }
            }
            return super.evalScript(script, keys, args);
        }
    }

    /**
     * Deterministic version of the race the concurrent stress test only samples: a save lands
     * at a precise point of the legacy adapter's verified read. The torn candidate must fail
     * verification, and the retry must return the new payload with its own version.
     */
    @Test
    void legacyAdapterSurvivesDeterministicInterleavings() {
        String url = System.getenv("AGENTSCOPE_TEST_REDIS_URL");
        String run = "it:atomic-read-interleave:" + UUID.randomUUID() + ":";
        try (JedisPool pool = new JedisPool(URI.create(url))) {
            InterleavingAdapter adapter = new InterleavingAdapter(pool);
            AgentStateStore store =
                    RedisAgentStateStore.builder().clientAdapter(adapter).keyPrefix(run).build();
            AgentStateStore writer =
                    RedisAgentStateStore.builder()
                            .clientAdapter(new LegacyAdapter(pool))
                            .keyPrefix(run)
                            .build();
            try {
                // Save lands between the payload GET and the version GET, so the candidate
                // pairs the old payload with the new version.
                store.save("between-gets", "session", "state", new TestState("1"));
                adapter.verifyCalls = 0;
                adapter.beforeVersionGet =
                        () -> writer.save("between-gets", "session", "state", new TestState("2"));
                var betweenGets =
                        store.getVersioned("between-gets", "session", "state", TestState.class);
                assertEquals(new TestState("2"), betweenGets.value());
                assertEquals(2L, betweenGets.version());
                assertEquals(2, adapter.verifyCalls, "torn candidate must fail and retry");

                // Save lands after both GETs, before the verification script runs, so the
                // candidate is the whole old pair but no longer current.
                store.save("before-verify", "session", "state", new TestState("1"));
                adapter.verifyCalls = 0;
                adapter.beforeVerify =
                        () -> writer.save("before-verify", "session", "state", new TestState("2"));
                var beforeVerify =
                        store.getVersioned("before-verify", "session", "state", TestState.class);
                assertEquals(new TestState("2"), beforeVerify.value());
                assertEquals(2L, beforeVerify.version());
                assertEquals(2, adapter.verifyCalls, "stale candidate must fail and retry");
            } finally {
                try (Jedis raw = new Jedis(URI.create(url))) {
                    for (String key : raw.keys(run + "*")) {
                        raw.del(key);
                    }
                } catch (RuntimeException cleanupFailure) {
                    System.err.println("cleanup failed: " + cleanupFailure);
                }
            }
        }
    }

    private void verifyStore(NamedStore named, Jedis raw) throws Exception {
        AgentStateStore store = named.store();
        String user = "user";
        String session = "session";
        String key = "state";
        String payloadKey = named.prefix() + user + "/" + session + ":" + key;
        String versionKey = payloadKey + ":ver";

        // Neither key exists.
        var absent = store.getVersioned(user, session, key, TestState.class);
        assertNull(absent.value(), named.name());
        assertEquals(0L, absent.version(), named.name());

        // Non-ASCII payload round-trips with its version.
        store.save(user, session, key, new TestState("值-✓-1"));
        var saved = store.getVersioned(user, session, key, TestState.class);
        assertEquals(new TestState("值-✓-1"), saved.value(), named.name());
        assertEquals(1L, saved.version(), named.name());

        // Legacy payload without a version counter reads back as version 0.
        raw.del(versionKey);
        var legacy = store.getVersioned(user, session, key, TestState.class);
        assertEquals(new TestState("值-✓-1"), legacy.value(), named.name());
        assertEquals(0L, legacy.version(), named.name());

        verifyConcurrentReadsStayConsistent(named);
    }

    /**
     * The writer stores its own version number inside the payload. Every read must pair a
     * payload with the version it was written under; a torn read shows up as a mismatch.
     */
    private void verifyConcurrentReadsStayConsistent(NamedStore named) throws Exception {
        AgentStateStore store = named.store();
        String user = "writer";
        String session = "session";
        String key = "counter";
        store.save(user, session, key, new TestState("1-值"));

        int writes = 200;
        AtomicBoolean writerDone = new AtomicBoolean(false);
        ExecutorService executor = Executors.newFixedThreadPool(3);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> writer =
                    executor.submit(
                            () -> {
                                try {
                                    await(start);
                                    long version = 1L;
                                    for (int i = 0; i < writes; i++) {
                                        long next =
                                                store.saveIfVersion(
                                                        user,
                                                        session,
                                                        key,
                                                        new TestState((version + 1) + "-值"),
                                                        version);
                                        assertEquals(
                                                version + 1,
                                                next,
                                                named.name() + " writer CAS must succeed");
                                        version = next;
                                        // Stress test only: pacing the writer like real
                                        // traffic gives the legacy adapter's verified read
                                        // quiet moments to succeed in. The racing
                                        // interleavings themselves are covered
                                        // deterministically by
                                        // legacyAdapterSurvivesDeterministicInterleavings,
                                        // so this loop does not need to hit them.
                                        Thread.sleep(1);
                                    }
                                    return null;
                                } finally {
                                    writerDone.set(true);
                                }
                            });
            List<Future<Integer>> readers = new ArrayList<>();
            for (int r = 0; r < 2; r++) {
                readers.add(
                        executor.submit(
                                () -> {
                                    await(start);
                                    int reads = 0;
                                    while (!writerDone.get()) {
                                        var read =
                                                store.getVersioned(
                                                        user, session, key, TestState.class);
                                        long payloadVersion =
                                                Long.parseLong(read.value().value().split("-")[0]);
                                        assertEquals(
                                                read.version(),
                                                payloadVersion,
                                                named.name() + " returned a torn read");
                                        reads++;
                                    }
                                    return reads;
                                }));
            }
            start.countDown();
            writer.get(60, TimeUnit.SECONDS);
            int totalReads = 0;
            for (Future<Integer> reader : readers) {
                totalReads += reader.get(60, TimeUnit.SECONDS);
            }
            assertTrue(totalReads > 0, named.name() + " readers never ran");
        } finally {
            executor.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
