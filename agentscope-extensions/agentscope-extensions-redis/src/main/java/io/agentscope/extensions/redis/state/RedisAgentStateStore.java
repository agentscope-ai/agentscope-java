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

import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ListHashUtil;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.redis.state.jedis.JedisClientAdapter;
import io.agentscope.extensions.redis.state.lettuce.LettuceClientAdapter;
import io.agentscope.extensions.redis.state.redisson.RedissonClientAdapter;
import io.lettuce.core.RedisClient;
import io.lettuce.core.cluster.RedisClusterClient;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.redisson.api.RedissonClient;
import redis.clients.jedis.UnifiedJedis;

/**
 * Redis-based session implementation supporting multiple Redis clients.
 *
 * <p>This implementation provides a unified interface for Redis-based session storage, supporting
 * multiple Redis client implementations:
 *
 * <ul>
 *   <li>Jedis - Standalone, Cluster, Sentinel</li>
 *   <li>Lettuce - Standalone, Cluster, Sentinel</li>
 *   <li>Redisson - Standalone, Cluster, Sentinel, Master/Slave</li>
 * </ul>
 *
 * <p>The session state is stored in Redis with the following key structure. The session segment is
 * {@code userId/sessionId} (or {@code __anon__/sessionId} when user id is absent). By default the
 * store uses the original V0 layout. V1 is an explicit, Redis Cluster-safe alternative that wraps
 * the session segment in a Redis hash tag. Configure the same layout on every store sharing a key
 * prefix.
 *
 * <ul>
 *   <li>Single state: {@code {prefix}{sessionSegment}:{stateKey}} - Redis String containing JSON
 *   <li>Version: {@code {prefix}{sessionSegment}:{stateKey}:ver} - Redis String containing the
 *       optimistic version
 *   <li>List state: {@code {prefix}{sessionSegment}:{stateKey}:list} - Redis List containing JSON
 *       items
 *   <li>List hash: {@code {prefix}{sessionSegment}:{stateKey}:list:_hash} - Hash for change detection
 *   <li>AgentStateStore marker: {@code {prefix}{sessionSegment}:_keys} - Redis Set tracking all
 *       state keys
 * </ul>
 *
 * <p>For all state, {@code {sessionSegment}} is either V0 {@code userId/sessionId} or V1
 * {@code {userId/sessionId}}, according to the configured key layout version.
 *
 * <p><strong>Redis Cluster requires V1</strong> with every client (Jedis, Lettuce, Redisson).
 * Versioned reads access the payload and {@code :ver} keys; writes also access the {@code
 * :_keys} index. The V1 hash tag places these keys in the same slot for Lua scripts. V0 may
 * fail with {@code CROSSSLOT}. V1 changes key names; existing V0 data is not migrated
 * automatically, and the store does not set a TTL by default. Stop writers, validate V1
 * identifiers, and migrate all related keys while preserving their types and TTLs.
 * {@code RENAME} cannot move keys across slots on Redis Cluster.
 *
 * <p>Versioned reads require Lua execution permission as well as access to the keys and
 * commands used by the script. Jedis and Lettuce use {@code EVAL}. With Redisson 4.2.0's
 * default script cache, reads use {@code EVALSHA_RO} on Redis 7 or later and fall back to
 * {@code EVALSHA} if the server does not support it. Writes use {@code EVALSHA}. Cold caches
 * may require {@code SCRIPT LOAD}; when caching is disabled, reads and writes use {@code EVAL}.
 * Allow {@code GET} (also {@code EXISTS} on the default custom-adapter path) for reads, and
 * {@code EXISTS}, {@code GET}, {@code SET}, and {@code SADD} for writes, along with the required
 * key access.
 *
 * <p><strong>Jedis Usage Examples:</strong></p>
 *
 * <p>Jedis Standalone (using RedisClient):
 *
 * <pre>{@code
 * // Create Jedis RedisClient (new API)
 * RedisClient redisClient = RedisClient.create("redis://localhost:6379");
 *
 * // Build RedisAgentStateStore
 * AgentStateStore stateStore = RedisAgentStateStore.builder()
 *     .jedisClient(redisClient)
 *     .build();
 * }</pre>
 *
 * <p>Jedis Cluster (using RedisClusterClient):
 *
 * <pre>{@code
 * // Create Jedis RedisClusterClient
 * Set<HostAndPort> nodes = new HashSet<>();
 * nodes.add(new HostAndPort("localhost", 7000));
 * nodes.add(new HostAndPort("localhost", 7001));
 * nodes.add(new HostAndPort("localhost", 7002));
 * RedisClusterClient redisClusterClient = RedisClusterClient.create(nodes);
 *
 * // Build RedisAgentStateStore
 * AgentStateStore stateStore = RedisAgentStateStore.builder()
 *     .jedisClient(redisClusterClient)
 *     .keyLayoutVersion(RedisAgentStateStore.KeyLayoutVersion.V1)
 *     .build();
 * }</pre>
 *
 * <p>Jedis Sentinel (using RedisSentinelClient):
 *
 * <pre>{@code
 * // Create Jedis RedisSentinelClient
 * Set<String> sentinelNodes = new HashSet<>();
 * sentinelNodes.add("localhost:26379");
 * sentinelNodes.add("localhost:26380");
 * RedisSentinelClient redisSentinelClient = RedisSentinelClient.create("mymaster", sentinelNodes);
 *
 * // Build RedisAgentStateStore
 * AgentStateStore stateStore = RedisAgentStateStore.builder()
 *     .jedisClient(redisSentinelClient)
 *     .build();
 * }</pre>
 *
 * <p><strong>Lettuce Usage Examples:</strong></p>
 *
 * <p>Lettuce Standalone:
 *
 * <pre>{@code
 * // Create Lettuce RedisClient
 * RedisClient redisClient = RedisClient.create("redis://localhost:6379");
 *
 * // Build RedisAgentStateStore
 * AgentStateStore stateStore = RedisAgentStateStore.builder()
 *     .lettuceClient(redisClient)
 *     .build();
 * }</pre>
 *
 * <p>Lettuce Cluster:
 *
 * <pre>{@code
 * // Create Lettuce RedisClusterClient for cluster mode
 * RedisClusterClient clusterClient = RedisClusterClient.create(
 *     RedisURI.create("localhost", 7000));
 *
 * // Build RedisAgentStateStore
 * AgentStateStore stateStore = RedisAgentStateStore.builder()
 *     .lettuceClusterClient(clusterClient)
 *     .keyLayoutVersion(RedisAgentStateStore.KeyLayoutVersion.V1)
 *     .build();
 * }</pre>
 *
 * <p>Lettuce Sentinel:
 *
 * <pre>{@code
 * // Create Lettuce RedisClient for sentinel
 * RedisURI sentinelUri = RedisURI.builder()
 *     .withSentinelMasterId("mymaster")
 *     .withSentinel("localhost", 26379)
 *     .withSentinel("localhost", 26380)
 *     .build();
 * RedisClient redisClient = RedisClient.create(sentinelUri);
 *
 * // Build RedisAgentStateStore
 * AgentStateStore stateStore = RedisAgentStateStore.builder()
 *     .lettuceClient(redisClient)
 *     .build();
 * }</pre>
 *
 * <p><strong>Redisson Usage Example:</strong></p>
 *
 * <pre>{@code
 * // Create RedissonClient (configure as needed for your deployment mode)
 * Config config = new Config();
 * config.useSingleServer().setAddress("redis://localhost:6379");
 * // or for cluster: config.useClusterServers().addNodeAddress("redis://localhost:7000");
 * // (cluster also requires .keyLayoutVersion(RedisAgentStateStore.KeyLayoutVersion.V1) below)
 * // or for sentinel: config.useSentinelServers().setMasterName("mymaster").addSentinelAddress("redis://localhost:26379");
 *
 * RedissonClient redissonClient = Redisson.create(config);
 *
 * // Build RedisAgentStateStore
 * AgentStateStore stateStore = RedisAgentStateStore.builder()
 *     .redissonClient(redissonClient)
 *     .build();
 * }</pre>
 *
 * <p><strong>Custom Key Prefix Example:</strong></p>
 *
 * <pre>{@code
 * // Create Redis client
 * RedisClient redisClient = RedisClient.create("redis://localhost:6379");
 *
 * // Build RedisAgentStateStore with custom key prefix
 * AgentStateStore stateStore = RedisAgentStateStore.builder()
 *     .jedisClient(redisClient)
 *     .keyPrefix("myapp:session:")
 *     .build();
 * }</pre>
 */
public class RedisAgentStateStore implements AgentStateStore {

    /** Redis key layout used by this store instance. */
    public enum KeyLayoutVersion {
        /** Default, original key layout without a Redis Cluster hash tag. */
        V0,
        /** Cluster-safe key layout with the session segment in a Redis hash tag. */
        V1
    }

    private static final String DEFAULT_KEY_PREFIX = "agentscope:session:";

    private static final String HASH_SUFFIX = ":_hash";

    private final RedisClientAdapter client;

    private final String keyPrefix;

    private final KeyLayoutVersion keyLayoutVersion;

    private RedisAgentStateStore(Builder builder) {
        if (builder.client == null) {
            throw new IllegalArgumentException("Redis client cannot be null");
        }
        if (builder.keyPrefix == null || builder.keyPrefix.trim().isEmpty()) {
            throw new IllegalArgumentException("Key prefix cannot be null or empty");
        }
        if (builder.keyLayoutVersion == null) {
            throw new IllegalArgumentException("Key layout version cannot be null");
        }
        if (builder.keyLayoutVersion == KeyLayoutVersion.V1) {
            RedisAgentStateKeyLayout.validateV1KeyPrefix(builder.keyPrefix);
        }
        this.client = builder.client;
        this.keyPrefix = builder.keyPrefix;
        this.keyLayoutVersion = builder.keyLayoutVersion;
    }

    /**
     * Creates a new builder for {@link RedisAgentStateStore}.
     *
     * @return a new Builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    public boolean supportsVersioning() {
        return true;
    }

    @Override
    public void save(String userId, String sessionId, String key, State value) {
        saveVersioned(userId, sessionId, key, value, UNCONDITIONAL_EXPECTED);
    }

    private static final long UNCONDITIONAL_EXPECTED = Long.MIN_VALUE;

    private long saveVersioned(
            String userId, String sessionId, String key, State value, long expectedVersion) {
        RedisAgentStateKeyLayout keyLayout = resolveKeyLayout(userId, sessionId);
        String redisKey = keyLayout.getStateKey(key);
        String versionKey = RedisStateVersionSupport.versionKey(redisKey);
        String keysKey = keyLayout.getKeysKey();
        try {
            String json = JsonUtils.getJsonCodec().toJson(value);
            long result =
                    client.evalScript(
                            RedisStateVersionSupport.SAVE_SCRIPT,
                            RedisStateVersionSupport.saveScriptKeys(redisKey, versionKey, keysKey),
                            expectedVersion == UNCONDITIONAL_EXPECTED
                                    ? RedisStateVersionSupport.unconditionalSaveArgs(json, key)
                                    : RedisStateVersionSupport.saveScriptArgs(
                                            json, expectedVersion, key));
            if (result == -1L) {
                throw new RuntimeException("Version conflict saving state: " + key);
            }
            return result;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to save state: " + key, e);
        }
    }

    @Override
    public <T extends State> VersionedState<T> getVersioned(
            String userId, String sessionId, String key, Class<T> type) {
        RedisAgentStateKeyLayout keyLayout = resolveKeyLayout(userId, sessionId);
        String redisKey = keyLayout.getStateKey(key);
        String versionKey = RedisStateVersionSupport.versionKey(redisKey);
        try {
            List<String> result = client.readVersionedPair(redisKey, versionKey);
            String json = result.get(0);
            if (json == null) {
                return new VersionedState<>(null, 0L);
            }
            long version = RedisStateVersionSupport.parseVersion(json, result.get(1));
            return new VersionedState<>(JsonUtils.getJsonCodec().fromJson(json, type), version);
        } catch (Exception e) {
            throw new RuntimeException("Failed to get versioned state: " + key, e);
        }
    }

    @Override
    public long saveIfVersion(
            String userId, String sessionId, String key, State value, long expectedVersion) {
        if (expectedVersion == UNVERSIONED) {
            // saveVersioned returns the new version directly — no read-back needed (and reading
            // back via State.class is impossible because `State` is a marker interface Jackson
            // cannot instantiate).
            return saveVersioned(userId, sessionId, key, value, UNCONDITIONAL_EXPECTED);
        }
        RedisAgentStateKeyLayout keyLayout = resolveKeyLayout(userId, sessionId);
        String redisKey = keyLayout.getStateKey(key);
        String versionKey = RedisStateVersionSupport.versionKey(redisKey);
        String keysKey = keyLayout.getKeysKey();
        try {
            String json = JsonUtils.getJsonCodec().toJson(value);
            long result =
                    client.evalScript(
                            RedisStateVersionSupport.SAVE_SCRIPT,
                            RedisStateVersionSupport.saveScriptKeys(redisKey, versionKey, keysKey),
                            RedisStateVersionSupport.saveScriptArgs(json, expectedVersion, key));
            return result == -1L ? UNVERSIONED : result;
        } catch (Exception e) {
            throw new RuntimeException("Failed to save state if version: " + key, e);
        }
    }

    @Override
    public void save(String userId, String sessionId, String key, List<? extends State> values) {
        RedisAgentStateKeyLayout keyLayout = resolveKeyLayout(userId, sessionId);
        String listKey = keyLayout.getListKey(key);
        String hashKey = listKey + HASH_SUFFIX;
        String keysKey = keyLayout.getKeysKey();
        try {
            // Compute current hash
            String currentHash = ListHashUtil.computeHash(values);
            // Get stored hash
            String storedHash = client.get(hashKey);
            // Get current list length
            long existingCount = client.getListLength(listKey);
            // Determine if full rewrite is needed
            boolean needsFullRewrite =
                    ListHashUtil.needsFullRewrite(values, storedHash, (int) existingCount);
            if (needsFullRewrite) {
                // Delete and recreate the list
                client.deleteKeys(listKey);
                for (State item : values) {
                    String json = JsonUtils.getJsonCodec().toJson(item);
                    client.rightPushList(listKey, json);
                }
            } else if (values.size() > existingCount) {
                // Incremental append
                List<? extends State> newItems = values.subList((int) existingCount, values.size());
                for (State item : newItems) {
                    String json = JsonUtils.getJsonCodec().toJson(item);
                    client.rightPushList(listKey, json);
                }
            }
            // else: no change, skip
            // Update hash
            client.set(hashKey, currentHash);
            // Track this key in the session's key set
            client.addToSet(keysKey, keyLayout.getListTrackKey(key));
        } catch (Exception e) {
            throw new RuntimeException("Failed to save list: " + key, e);
        }
    }

    @Override
    public <T extends State> Optional<T> get(
            String userId, String sessionId, String key, Class<T> type) {
        RedisAgentStateKeyLayout keyLayout = resolveKeyLayout(userId, sessionId);
        String redisKey = keyLayout.getStateKey(key);
        try {
            String json = client.get(redisKey);
            if (json == null) {
                return Optional.empty();
            }
            return Optional.of(JsonUtils.getJsonCodec().fromJson(json, type));
        } catch (Exception e) {
            throw new RuntimeException("Failed to get state: " + key, e);
        }
    }

    @Override
    public <T extends State> List<T> getList(
            String userId, String sessionId, String key, Class<T> itemType) {
        RedisAgentStateKeyLayout keyLayout = resolveKeyLayout(userId, sessionId);
        String redisKey = keyLayout.getListKey(key);
        try {
            List<String> jsonList = client.rangeList(redisKey, 0, -1);
            if (jsonList == null || jsonList.isEmpty()) {
                return List.of();
            }
            List<T> result = new ArrayList<>();
            for (String json : jsonList) {
                T item = JsonUtils.getJsonCodec().fromJson(json, itemType);
                result.add(item);
            }
            return result;
        } catch (Exception e) {
            throw new RuntimeException("Failed to get list: " + key, e);
        }
    }

    @Override
    public boolean exists(String userId, String sessionId) {
        RedisAgentStateKeyLayout keyLayout = resolveKeyLayout(userId, sessionId);
        try {
            return client.getSetSize(keyLayout.getKeysKey()) > 0;
        } catch (Exception e) {
            throw new RuntimeException(
                    "Failed to check session existence: "
                            + RedisAgentStateKeyLayout.normalizeUser(userId)
                            + "/"
                            + sessionId,
                    e);
        }
    }

    @Override
    public void delete(String userId, String sessionId) {
        RedisAgentStateKeyLayout keyLayout = resolveKeyLayout(userId, sessionId);
        try {
            String keysKey = keyLayout.getKeysKey();
            Set<String> trackedKeys = client.getSetMembers(keysKey);

            if (trackedKeys != null && !trackedKeys.isEmpty()) {
                Set<String> keysToDelete = new HashSet<>();
                keysToDelete.add(keysKey);

                for (String trackedKey : trackedKeys) {
                    if (RedisAgentStateKeyLayout.isListTrackKey(trackedKey)) {
                        String baseKey =
                                RedisAgentStateKeyLayout.baseKeyFromListTrackKey(trackedKey);
                        keysToDelete.add(keyLayout.getListKey(baseKey));
                        keysToDelete.add(keyLayout.getListKey(baseKey) + HASH_SUFFIX);
                    } else {
                        keysToDelete.add(keyLayout.getStateKey(trackedKey));
                        keysToDelete.add(
                                RedisStateVersionSupport.versionKey(
                                        keyLayout.getStateKey(trackedKey)));
                    }
                }

                // Delete one key per command to avoid crossing unknown Cluster slots.
                for (String keyToDelete : keysToDelete) {
                    client.deleteKeys(keyToDelete);
                }
            }
        } catch (Exception e) {
            throw new RuntimeException(
                    "Failed to delete session: "
                            + RedisAgentStateKeyLayout.normalizeUser(userId)
                            + "/"
                            + sessionId,
                    e);
        }
    }

    @Override
    public Set<String> listSessionIds(String userId) {
        String userSegment = RedisAgentStateKeyLayout.normalizeUser(userId);
        if (keyLayoutVersion == KeyLayoutVersion.V1) {
            RedisAgentStateKeyLayout.validateV1UserId(userSegment);
        }
        try {
            Set<String> sessionIds = new HashSet<>();
            if (keyLayoutVersion == KeyLayoutVersion.V1) {
                String pattern = RedisAgentStateKeyLayout.v1KeysPattern(keyPrefix, userSegment);
                for (String keysKey : client.findKeysByPattern(pattern)) {
                    RedisAgentStateKeyLayout.parseV1SessionIdFromKeysKey(
                                    keysKey, keyPrefix, userSegment)
                            .ifPresent(sessionIds::add);
                }
            } else {
                String pattern = RedisAgentStateKeyLayout.v0KeysPattern(keyPrefix, userSegment);
                for (String keysKey : client.findKeysByPattern(pattern)) {
                    RedisAgentStateKeyLayout.parseV0SessionIdFromKeysKey(
                                    keysKey, keyPrefix, userSegment)
                            .ifPresent(sessionIds::add);
                }
            }
            return sessionIds;
        } catch (Exception e) {
            throw new RuntimeException("Failed to list sessions", e);
        }
    }

    /** Resolve keys in the configured layout. */
    private RedisAgentStateKeyLayout resolveKeyLayout(String userId, String sessionId) {
        return switch (keyLayoutVersion) {
            case V0 -> RedisAgentStateKeyLayout.v0(keyPrefix, userId, sessionId);
            case V1 -> RedisAgentStateKeyLayout.v1(keyPrefix, userId, sessionId);
        };
    }

    @Override
    public void close() {
        client.close();
    }

    /**
     * Builder for {@link RedisAgentStateStore}.
     *
     * <p>The builder supports multiple Redis client types. Only one client type should be set.
     *
     * <p>Supported client types:
     * <ul>
     *   <li>Jedis: {@link #jedisClient(UnifiedJedis)}
     *   <li>Lettuce Standalone/Sentinel: {@link #lettuceClient(RedisClient)}
     *   <li>Lettuce Cluster: {@link #lettuceClusterClient(RedisClusterClient)}
     *   <li>Redisson: {@link #redissonClient(RedissonClient)}
     *   <li>Custom: {@link #clientAdapter(RedisClientAdapter)}
     * </ul>
     */
    public static class Builder {

        private String keyPrefix = DEFAULT_KEY_PREFIX;

        private RedisClientAdapter client;

        private KeyLayoutVersion keyLayoutVersion = KeyLayoutVersion.V0;

        public Builder keyPrefix(String keyPrefix) {
            this.keyPrefix = keyPrefix;
            return this;
        }

        /**
         * Select the key layout for this store.
         *
         * <p>V0 is the default for compatibility. V1 must be selected explicitly and used
         * consistently by every store instance sharing the Redis namespace.
         *
         * @param keyLayoutVersion key layout version, never {@code null}
         * @return this builder
         */
        public Builder keyLayoutVersion(KeyLayoutVersion keyLayoutVersion) {
            this.keyLayoutVersion = keyLayoutVersion;
            return this;
        }

        public Builder jedisClient(UnifiedJedis unifiedJedis) {
            this.client = JedisClientAdapter.of(unifiedJedis);
            return this;
        }

        public Builder lettuceClient(RedisClient redisClient) {
            this.client = LettuceClientAdapter.of(redisClient);
            return this;
        }

        public Builder lettuceClusterClient(RedisClusterClient redisClusterClient) {
            this.client = LettuceClientAdapter.of(redisClusterClient);
            return this;
        }

        public Builder redissonClient(RedissonClient redissonClient) {
            this.client = RedissonClientAdapter.of(redissonClient);
            return this;
        }

        public Builder clientAdapter(RedisClientAdapter clientAdapter) {
            this.client = clientAdapter;
            return this;
        }

        public RedisAgentStateStore build() {
            return new RedisAgentStateStore(this);
        }
    }
}
