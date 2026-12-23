---
title: ReMe
en_link: /dev/en/integration/memory/reme
---

`agentscope-extensions-reme` 通过 ReMe 的个人记忆 API 从对话轨迹中提取记忆，并按工作区检索。

## 服务端兼容性

配置 `apiBaseUrl` 前，请确认 ReMe 服务支持下表中的两个请求。`ReMeLongTermMemory` 在写入和检索时都会把配置的 `userId` 作为 `workspace_id` 发送。

| 方法 | 必需接口 | 请求字段 |
| --- | --- | --- |
| `record()` | `POST /summary_personal_memory` | `workspace_id`、`trajectories[].messages` |
| `retrieve()` | `POST /retrieve_personal_memory` | `workspace_id`、`query`、`top_k` |

ReMe `0.4.0.6` 在默认配置下对这两个请求均返回 HTTP 404。该版本的 `/auto_memory` 和 `/search` 使用不同的请求和响应格式，仅替换 URL 无法兼容。

如果检索一直返回空字符串，请检查服务端访问日志中是否有 404。遇到 404 时，`record()` 会向调用方传递 `IOException`，而 `retrieve()` 会返回空字符串，与没有匹配记忆时的结果相同。

## 何时使用

- 想要一个轻量的本地记忆服务，启动门槛低。
- 关注整段对话轨迹的摘要，而不是单条消息级的存储。
- 服务端能按 `workspace_id` 限定记忆的写入和检索范围。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-reme</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## 快速上手

```java
import io.agentscope.core.memory.reme.ReMeLongTermMemory;

ReMeLongTermMemory memory = ReMeLongTermMemory.builder()
    .userId("task_workspace")            // 映射到 ReMe 的 workspace_id
    .apiBaseUrl("http://localhost:8002") // 你的 ReMe Server 地址
    .build();

ReActAgent agent = ReActAgent.builder()
    .name("Assistant")
    .model(model)
    .longTermMemory(memory)
    .longTermMemoryMode(LongTermMemoryMode.BOTH)
    .build();
```

如果需要隔离不同用户的记忆，请为每个用户配置不同的 `userId`，并验证服务端只返回对应工作区的记忆。

在 ReMe `0.4.0.6` 中，`/auto_memory` 请求里的 `session_id` 用来标识会话。默认的 `/search` 接口会搜索整个工作区。即使在检索请求顶层传入 `session_id` 或 `workspace_id`，关键词检索仍可能返回其他用户的记忆。

## 工作机制

- `record()` 将过滤后的消息合并为一个 `ReMeTrajectory`，交给服务端生成摘要。
- `retrieve()` 用当前消息发起查询，优先返回服务端的 `answer`。如果该字段为空，则拼接 `metadata.memory_list` 中的记忆片段。

写入时遵循与 Bailian 相同的过滤策略：

- 只保留 `USER` 与 `ASSISTANT` 消息。
- 跳过含 `ToolUseBlock` 的助手消息（工具调用请求不入记忆）。
- 跳过含 `<compressed_history>` 标记的压缩历史。

## Builder 配置参数

| 方法 | 是否必填 | 默认 | 说明 |
| --- | --- | --- | --- |
| `userId(String)` | ✅ | - | 工作区 ID（写入和检索都基于它） |
| `apiBaseUrl(String)` | ✅ | - | ReMe 服务地址，例如 `http://localhost:8002` |
| `timeout(Duration)` | ❌ | `60s` | HTTP 请求超时 |

> 此扩展不提供元数据过滤。如果需要按项目分开存储记忆，请在支持工作区隔离的服务端为每个项目使用独立的工作区 ID。
