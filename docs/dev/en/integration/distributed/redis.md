---
title: Redis
zh_link: /dev/zh/integration/distributed/redis
---

`agentscope-extensions-redis` provides full-stack Redis distributed storage — the recommended store for multi-replica production deployments.

## Dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-redis</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

The module does not force a specific Redis client — import whichever you use (Jedis / Lettuce / Redisson).

## One-Line Setup

```java
import io.agentscope.extensions.redis.RedisDistributedStore;

JedisPooled jedis = new JedisPooled("redis://localhost:6379");
DistributedStore store = RedisDistributedStore.fromJedis(jedis);

HarnessAgent agent = HarnessAgent.builder()
    .distributedStore(store)
    .filesystem(new RemoteFilesystemSpec()
            .isolationScope(IsolationScope.USER))
    .build();
```

Custom key prefix for multi-environment isolation:

```java
DistributedStore store = RedisDistributedStore.fromJedis(jedis, "prod:");
```

## Components Provided

### 1. RedisAgentStateStore

Agent state persisted to Redis. Supports Jedis / Lettuce / Redisson.

```java
import io.agentscope.extensions.redis.state.RedisAgentStateStore;

// Jedis
AgentStateStore store = RedisAgentStateStore.builder()
    .jedisClient(new JedisPooled("redis://localhost:6379"))
    .keyPrefix("myapp:session:")
    .build();

// Lettuce Cluster (V1 key layout is required on Redis Cluster)
AgentStateStore store = RedisAgentStateStore.builder()
    .lettuceClusterClient(RedisClusterClient.create(RedisURI.create("localhost", 7000)))
    .keyLayoutVersion(RedisAgentStateStore.KeyLayoutVersion.V1)
    .build();

// Redisson
Config config = new Config();
config.useSingleServer().setAddress("redis://localhost:6379");
AgentStateStore store = RedisAgentStateStore.builder()
    .redissonClient(Redisson.create(config))
    .build();
```

**Redis Cluster:** use V1 for the agent state store, as shown above. Built-in versioned reads access the payload and version keys in one Lua script; writes also access the session index. V0 keys can hash to different slots and cause `CROSSSLOT`. The one- and two-argument `RedisDistributedStore.fromJedis` overloads default to V0. For Cluster, select V1 for the agent state store using the three-argument overload:

```java
RedisDistributedStore store = RedisDistributedStore.fromJedis(
    jedis, "myapp:", RedisAgentStateStore.KeyLayoutVersion.V1);
```

**Upgrades:** V1 changes key names. The store does not set a TTL by default or migrate V0 data automatically. Stop writers sharing the prefix, validate identifiers against V1's restrictions, and migrate all related keys while preserving types, versions, and TTLs. Redis Cluster does not support cross-slot `RENAME`. If the old state is disposable, remove the old keys explicitly. Switch all stores sharing the prefix together.

**ACLs:** versioned reads now require scripting permission. Jedis and Lettuce use `EVAL` for reads and writes. With Redisson 4.2.0's default script cache, reads use `EVALSHA_RO` on Redis 7 or later (`EVALSHA` on servers without that command), writes use `EVALSHA`, and cache misses may require `SCRIPT LOAD`. With caching disabled, reads and writes use `EVAL`. Allow the applicable script commands, their internal commands (`GET`, and `EXISTS` for the default custom-adapter verification; `EXISTS`, `GET`, `SET`, and `SADD` for writes), and access to the keys they use.

### 2. RedisStore (BaseStore)

Workspace filesystem KV storage for `RemoteFilesystemSpec`.

```java
import io.agentscope.extensions.redis.store.RedisStore;

BaseStore store = new RedisStore(jedis);
BaseStore store = new RedisStore(jedis, "myapp:store:");
```

Concurrency-safe: `put` / `putIfVersion` use Lua scripts for atomicity.

### 3. RedisSnapshotSpec

Sandbox snapshots stored as Redis binary keys. Best for small workspaces + short TTL.

```java
import io.agentscope.extensions.redis.snapshot.RedisSnapshotSpec;

SandboxSnapshotSpec spec = new RedisSnapshotSpec(jedis, "myapp:snapshot:", 3600);
```

### 4. RedisSandboxExecutionGuard

Redis `SET NX PX` lease-based distributed lock for multi-replica sandbox concurrency control.

```java
import io.agentscope.extensions.redis.sandbox.RedisSandboxExecutionGuard;

SandboxExecutionGuard guard = RedisSandboxExecutionGuard.builder(jedis)
    .keyPrefix("myapp:guard:")
    .leaseTtl(Duration.ofMinutes(30))
    .retryInterval(Duration.ofMillis(500))
    .build();
```

## When to Use

| Scenario | Recommendation |
|----------|---------------|
| Multi-replica production, low latency | **First choice**: Redis |
| Existing Redis cluster | Lettuce Cluster or Redisson Sentinel |
| Small workspace + short TTL snapshots | Redis snapshots work, watch memory |
| Large workspace snapshots | Mixed store: Redis for state/lock, OSS for snapshots |
