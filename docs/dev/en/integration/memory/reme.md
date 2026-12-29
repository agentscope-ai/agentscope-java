---
title: ReMe
zh_link: /dev/zh/integration/memory/reme
---

`agentscope-extensions-reme` uses ReMe's personal memory API to extract memories from conversation trajectories and retrieve them by workspace.

## Server compatibility

Before setting `apiBaseUrl`, check that your ReMe server supports both requests below. `ReMeLongTermMemory` sends the configured `userId` as `workspace_id` in both requests.

| Method | Required endpoint | Request fields |
| --- | --- | --- |
| `record()` | `POST /summary_personal_memory` | `workspace_id`, `trajectories[].messages` |
| `retrieve()` | `POST /retrieve_personal_memory` | `workspace_id`, `query`, `top_k` |

The default ReMe `0.4.0.6` server returns HTTP 404 for both requests. Its `/auto_memory` and `/search` endpoints use different request and response formats. Changing the URLs alone won't make the extension compatible.

If retrieval always returns an empty string, check the server access logs for 404s. On a 404, `record()` signals an `IOException`, while `retrieve()` returns the same empty string you get when no memories match.

## When to use

- You want a lightweight self-hosted memory service that's easy to spin up.
- You care about summarizing whole conversation trajectories rather than individual messages.
- Your server scopes reads and writes by `workspace_id`.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-reme</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## Quickstart

```java
import io.agentscope.core.memory.reme.ReMeLongTermMemory;

ReMeLongTermMemory memory = ReMeLongTermMemory.builder()
    .userId("task_workspace")            // Maps to ReMe's workspace_id
    .apiBaseUrl("http://localhost:8002") // Your ReMe server
    .build();

ReActAgent agent = ReActAgent.builder()
    .name("Assistant")
    .model(model)
    .longTermMemory(memory)
    .longTermMemoryMode(LongTermMemoryMode.BOTH)
    .build();
```

To keep users' memories separate, give each user a distinct `userId` and verify that the server limits retrieval to that workspace.

In ReMe `0.4.0.6`, `session_id` identifies the conversation in an `/auto_memory` request. The default `/search` endpoint searches across the workspace. Passing `session_id` or `workspace_id` at the top level of a search request does not limit keyword results to one user.

## How it works

- `record()` groups the filtered messages into one `ReMeTrajectory` for the server to summarize.
- `retrieve()` uses the current message as the query. It returns the server's `answer` if present. Otherwise, it joins the snippets from `metadata.memory_list`.

Writes use the same filtering as Bailian:

- Only `USER` and `ASSISTANT` messages are kept.
- Assistant messages containing `ToolUseBlock` (tool-call requests) are skipped.
- Messages containing the `<compressed_history>` marker are skipped.

## Builder reference

| Method | Required | Default | Notes |
| --- | --- | --- | --- |
| `userId(String)` | ✅ | - | Workspace ID (used for both writes and reads) |
| `apiBaseUrl(String)` | ✅ | - | ReMe service URL, e.g. `http://localhost:8002` |
| `timeout(Duration)` | ❌ | `60s` | HTTP timeout |

> This extension does not expose metadata filters. If you need separate memory for each project, use a distinct workspace ID per project on a server that enforces workspace isolation.
