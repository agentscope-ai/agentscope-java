---
title: Redis State Store
zh_link: /dev/zh/integration/session/redis
---

<Note>

This page has been superseded by [Distributed Storage — Redis](/dev/en/integration/distributed/redis). Content below is kept for reference.

</Note>


# Redis State Store

`agentscope-extensions-redis` persists AgentScope agent state in Redis. The unified `RedisClientAdapter` abstracts over **Jedis, Lettuce, and Redisson**, covering Standalone, Cluster, and Sentinel deployment modes.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-redis</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

The module does not pin a Redis client — bring whatever you already use (Jedis / Lettuce / Redisson).

## Quickstart (Lettuce, standalone)

```java
import io.lettuce.core.RedisClient;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;

RedisClient redisClient = RedisClient.create("redis://localhost:6379");

AgentStateStore stateStore = RedisAgentStateStore.builder()
    .lettuceClient(redisClient)
    .build();
```

## Wiring each client

### Jedis

```java
import redis.clients.jedis.UnifiedJedis;

UnifiedJedis jedis = new redis.clients.jedis.JedisPooled("localhost", 6379);
AgentStateStore stateStore = RedisAgentStateStore.builder()
    .jedisClient(jedis)   // UnifiedJedis, JedisCluster, JedisSentineled all work
    // JedisCluster additionally requires .keyLayoutVersion(RedisAgentStateStore.KeyLayoutVersion.V1)
    .build();
```

### Lettuce cluster

```java
import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.RedisURI;

RedisClusterClient clusterClient = RedisClusterClient.create(
    RedisURI.create("redis://localhost:7000"));

AgentStateStore stateStore = RedisAgentStateStore.builder()
    .lettuceClusterClient(clusterClient)
    .keyLayoutVersion(RedisAgentStateStore.KeyLayoutVersion.V1)
    .build();
```

### Redisson

```java
import org.redisson.Redisson;
import org.redisson.config.Config;

Config config = new Config();
config.useSingleServer().setAddress("redis://localhost:6379");
RedissonClient redisson = Redisson.create(config);

AgentStateStore stateStore = RedisAgentStateStore.builder()
    .redissonClient(redisson)
    .build();
```

> Redisson also supports `useClusterServers()` / `useSentinelServers()` / `useMasterSlaveServers()`; pass the resulting `RedissonClient` to `redissonClient(...)`. With `useClusterServers()` you must also set `.keyLayoutVersion(RedisAgentStateStore.KeyLayoutVersion.V1)` — see [Redis Cluster and key layout](#redis-cluster-and-key-layout).

## Custom key prefix

By default, all keys look like `agentscope:session:{userSegment}/{sessionId}:...` (where `userSegment` is the `userId`, or `__anon__` for anonymous sessions). When several projects share the same Redis, override it:

```java
AgentStateStore stateStore = RedisAgentStateStore.builder()
    .lettuceClient(redisClient)
    .keyPrefix("myapp:session:")
    .build();
```

## Key layout

The `(userId, sessionId)` pair is packed into a single slot id `{userSegment}/{sessionId}` (`userSegment` = `userId`, or `__anon__` when `userId` is null).

| Type | Key pattern |
| --- | --- |
| Single value | `{prefix}{userSegment}/{sessionId}:{stateKey}` (Redis String, JSON value) |
| List | `{prefix}{userSegment}/{sessionId}:{stateKey}:list` (Redis List, one JSON item per element) |
| List hash | `{prefix}{userSegment}/{sessionId}:{stateKey}:list:_hash` (change detection) |
| Session index | `{prefix}{userSegment}/{sessionId}:_keys` (Redis Set tracking all stateKeys) |

The `_keys` index makes `delete(userId, sessionId)` and `exists(userId, sessionId)` O(1) without needing `KEYS *`.

## Redis Cluster and key layout

The default key layout is **V0**: keys look like `agentscope:session:user/session:state`, with no Redis hash tag. **On Redis Cluster you must select V1**, whichever client you use (Jedis, Lettuce, or Redisson):

```java
.keyLayoutVersion(RedisAgentStateStore.KeyLayoutVersion.V1)
```

V1 wraps the session segment in a hash tag: `agentscope:session:{user/session}:state`. This puts the payload, `:ver` version key, and `:_keys` index in the same cluster slot. Built-in versioned reads use one Lua script accessing the payload and version keys; writes also access the session index. With V0, these keys can land in different slots and Redis rejects the script with `CROSSSLOT`. Standalone and Sentinel deployments can keep the default V0.

V1 changes the physical key names. A store configured for V1 cannot see existing V0 keys, and the store does not set a TTL by default. There is no automatic migration. Before switching layouts, stop all writers sharing the key prefix, check that the prefix, user IDs, and session IDs satisfy the V1 restrictions (no braces in the prefix; no braces or slashes in the IDs), and migrate all related keys while preserving their Redis types, versions, and TTLs. This includes list state, list hashes, the version key and session index. Redis Cluster does not support cross-slot `RENAME`. If old state is disposable, remove the old keys explicitly instead. Switch all stores sharing the prefix to the new layout together.

**Scripting and ACL permissions:** versioned reads now require permission to execute Lua as well as access to the relevant keys. Jedis and Lettuce use `EVAL` for reads and writes. With Redisson 4.2.0's default script cache enabled, reads use `EVALSHA_RO` on Redis 7 or later (`EVALSHA` if the server does not support the read-only command), and writes use `EVALSHA`. A cache miss may require `SCRIPT LOAD`. With script caching disabled, reads and writes use `EVAL`. Allow the commands relevant to your client and server configuration. Commands executed inside scripts are ACL-checked too: reads use `GET` (the default custom-adapter verification also uses `EXISTS`), and writes use `EXISTS`, `GET`, `SET`, and `SADD`. The ACL key pattern must cover the keys used by each script.

## Wire into an agent

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model(model)
    .stateStore(stateStore)
    .build();
```

After this, your Memory, Workspace, Plan, etc. are persisted through Redis automatically. The slot each call reads / writes is chosen per-call from the `RuntimeContext`:

```java
RuntimeContext rc = RuntimeContext.builder()
    .userId("alice")
    .sessionId("session-1")
    .build();

agent.call(msg, rc).block();
```

## Custom adapter

If you target a Redis-compatible store (KeyDB, Tair, ...), implement `RedisClientAdapter` and inject it via `clientAdapter(...)`:

```java
AgentStateStore stateStore = RedisAgentStateStore.builder()
    .clientAdapter(new MyCustomAdapter(...))
    .build();
```

`getVersioned` reads the payload and its version counter as one consistent pair through
`RedisClientAdapter.readVersionedPair(...)`. The built-in Jedis, Lettuce, and Redisson
adapters read both keys in a single Lua script call. A custom adapter written against an
older version needs no changes: the default implementation reads both keys and then verifies
in Redis, with one read-only script, that both still hold exactly those values, retrying a
few times if a concurrent save lands in between. That costs three requests when nothing
races. Overriding `readVersionedPair` is only needed to get the single-request read.

## Builder reference

| Method | Notes |
| --- | --- |
| `jedisClient(UnifiedJedis)` | Jedis standalone / cluster / sentinel |
| `lettuceClient(RedisClient)` | Lettuce standalone / sentinel |
| `lettuceClusterClient(RedisClusterClient)` | Lettuce cluster |
| `redissonClient(RedissonClient)` | Redisson, any deployment mode |
| `clientAdapter(RedisClientAdapter)` | Custom adapter |
| `keyPrefix(String)` | Default `agentscope:session:` |
| `keyLayoutVersion(KeyLayoutVersion)` | Default `V0`; **required `V1` on Redis Cluster** |

> The client setters are mutually exclusive — set exactly one.
