---
title: Redis 状态存储
en_link: /dev/en/integration/session/redis
---

<Note>

本页面内容已迁移至 [分布式存储 — Redis](/dev/zh/integration/distributed/redis)。以下内容保留作为参考，但建议使用新文档。

</Note>


# Redis 状态存储

`agentscope-extensions-redis` 把 AgentScope 的 Agent 状态存到 Redis。统一抽象出 `RedisClientAdapter`，支持 **Jedis、Lettuce、Redisson** 三个客户端，覆盖 Standalone、Cluster、Sentinel 等部署模式。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-redis</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

模块本身不强制依赖某一客户端，按你项目里实际用的引入即可（Jedis / Lettuce / Redisson）。

## 快速上手（Lettuce 单机）

```java
import io.lettuce.core.RedisClient;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;

RedisClient redisClient = RedisClient.create("redis://localhost:6379");

AgentStateStore stateStore = RedisAgentStateStore.builder()
    .lettuceClient(redisClient)
    .build();
```

## 三种客户端的接入

### Jedis

```java
import redis.clients.jedis.UnifiedJedis;

UnifiedJedis jedis = new redis.clients.jedis.JedisPooled("localhost", 6379);
AgentStateStore stateStore = RedisAgentStateStore.builder()
    .jedisClient(jedis)   // UnifiedJedis、JedisCluster、JedisSentineled 都可
    // 用 JedisCluster 时还必须加 .keyLayoutVersion(RedisAgentStateStore.KeyLayoutVersion.V1)
    .build();
```

### Lettuce 集群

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

> Redisson 还支持 `useClusterServers()` / `useSentinelServers()` / `useMasterSlaveServers()`，配好后照样传给 `redissonClient(...)`。用 `useClusterServers()` 时还必须设置 `.keyLayoutVersion(RedisAgentStateStore.KeyLayoutVersion.V1)`，原因见下文「Redis Cluster 与 key 布局」。

## 自定义 key 前缀

默认所有 key 形如 `agentscope:session:{userSegment}/{sessionId}:...`（`userSegment` 即 `userId`，匿名 session 用 `__anon__`）。多个项目共享同一个 Redis 时建议自定义：

```java
AgentStateStore stateStore = RedisAgentStateStore.builder()
    .lettuceClient(redisClient)
    .keyPrefix("myapp:session:")
    .build();
```

## Key 结构

`(userId, sessionId)` 二元组会被打包成单一槽位标识 `{userSegment}/{sessionId}`（`userSegment` 为 `userId`，`userId` 为 null 时取 `__anon__`）。

| 类型 | Key 模式 |
| --- | --- |
| 单值 | `{prefix}{userSegment}/{sessionId}:{stateKey}`（Redis String，存 JSON） |
| 列表 | `{prefix}{userSegment}/{sessionId}:{stateKey}:list`（Redis List，每项一条 JSON） |
| 列表 hash | `{prefix}{userSegment}/{sessionId}:{stateKey}:list:_hash`（变更检测用） |
| Session 索引 | `{prefix}{userSegment}/{sessionId}:_keys`（Redis Set，记录该 session 下所有 stateKey） |

`_keys` 索引让 `delete(userId, sessionId)`、`exists(userId, sessionId)` 都只需要常数次 Redis 调用，避免 `KEYS *`。

## Redis Cluster 与 key 布局

默认 key 布局是 **V0**：key 形如 `agentscope:session:user/session:state`，没有 Redis hash tag。**在 Redis Cluster 上必须选 V1**，与用哪个客户端无关（Jedis、Lettuce、Redisson 都一样）：

```java
.keyLayoutVersion(RedisAgentStateStore.KeyLayoutVersion.V1)
```

V1 把 session 段放入 hash tag，key 变成 `agentscope:session:{user/session}:state`，使 payload、`:ver` 版本 key 和 `:_keys` 索引位于同一 cluster slot。内置适配器通过一次 Lua 脚本读取 payload 和版本，写入脚本还会访问 session 索引。V0 的这些 key 可能分属不同 slot，Redis 会以 `CROSSSLOT` 拒绝脚本。单机和 Sentinel 部署可以继续使用默认 V0。

V1 会改变实际的 key 名称，切到 V1 后无法读取已有 V0 key。Store 默认不设置 TTL，也不提供自动迁移。切换布局前，停止所有共享该 key 前缀的写入，确认前缀、userId 和 sessionId 符合 V1 限制（前缀不能含花括号，ID 不能含花括号或斜杠），迁移所有相关 key 并保留 Redis 数据类型、版本号和 TTL，包括列表、列表 hash、版本 key 和 session 索引。Redis Cluster 不支持跨槽 `RENAME`。如果旧状态不再需要，也可以显式清理旧 key。共享同一前缀的 store 应统一切换布局。

**脚本与 ACL 权限：** 带版本的读取现在需要 Lua 执行权限以及相关 key 的访问权限。Jedis 和 Lettuce 的读写使用 `EVAL`。Redisson 4.2.0 默认开启脚本缓存，在 Redis 7 及以上读取使用 `EVALSHA_RO`，服务端不支持只读命令时回退到 `EVALSHA`；写入使用 `EVALSHA`。缓存未命中可能需要 `SCRIPT LOAD`。关闭脚本缓存后，读写使用 `EVAL`。按客户端和服务端的实际配置放行相关命令。脚本内部的命令同样受 ACL 约束：读取使用 `GET`（默认自定义适配器的校验还使用 `EXISTS`），写入使用 `EXISTS`、`GET`、`SET` 和 `SADD`；ACL 的 key 模式也必须覆盖脚本所访问的 key。

## 挂载到 Agent

```java
ReActAgent agent = ReActAgent.builder()
    .name("assistant")
    .model(model)
    .stateStore(stateStore)
    .build();
```

之后你的 Memory、Workspace、Plan 等组件就会自动通过 Redis 持久化。每次调用读写哪个槽位，由该次调用的 `RuntimeContext` 决定：

```java
RuntimeContext rc = RuntimeContext.builder()
    .userId("alice")
    .sessionId("session-1")
    .build();

agent.call(msg, rc).block();
```

## 自定义客户端适配

如果你需要接其他 Redis 兼容存储（比如 KeyDB、Tair），可以实现 `RedisClientAdapter` 然后通过 `clientAdapter(...)` 注入：

```java
AgentStateStore stateStore = RedisAgentStateStore.builder()
    .clientAdapter(new MyCustomAdapter(...))
    .build();
```

`getVersioned` 通过 `RedisClientAdapter.readVersionedPair(...)` 把 payload 和版本号作为
一致的一对读出来。内置的 Jedis、Lettuce、Redisson 适配器用一次 Lua 脚本调用同时读两个
key。按旧版本写的自定义适配器无需修改：默认实现先读两个 key，再用一个只读脚本在 Redis
内校验两个 key 仍然恰好是刚读到的值，如果中间有并发写入就重试几次。没有竞争时是
三次请求。只有想拿到单次请求的读取时才需要覆盖 `readVersionedPair`。

## Builder 配置参数

| 方法 | 说明 |
| --- | --- |
| `jedisClient(UnifiedJedis)` | Jedis 单机/集群/哨兵任意一种 |
| `lettuceClient(RedisClient)` | Lettuce 单机/Sentinel |
| `lettuceClusterClient(RedisClusterClient)` | Lettuce 集群 |
| `redissonClient(RedissonClient)` | Redisson 任意部署模式 |
| `clientAdapter(RedisClientAdapter)` | 自定义适配器 |
| `keyPrefix(String)` | 默认 `agentscope:session:` |
| `keyLayoutVersion(KeyLayoutVersion)` | 默认 `V0`；**Redis Cluster 上必须用 `V1`** |

> 上述客户端方法互斥，只设置一个。
