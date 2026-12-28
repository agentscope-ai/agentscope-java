---
title: Overview
zh_link: /dev/zh/integration/memory/overview
---

`LongTermMemory` is the AgentScope interface for persisting user preferences, facts, and key takeaways across multiple turns and sessions. The `agentscope-extensions-*` repository ships ready-to-use implementations for the major memory stores:

| Extension | Backend | Best for |
| --- | --- | --- |
| [Mem0](/dev/en/integration/memory/mem0) | [Mem0](https://mem0.ai/) Platform / self-hosted | General-purpose semantic memory with multi-tenant isolation and metadata filtering |
| [Bailian](/dev/en/integration/memory/bailian) | Alibaba Cloud Bailian memory service | Cloud-managed memory with rerank / judge / rewrite features |
| [ReMe](/dev/en/integration/memory/reme) | Self-hosted ReMe with the personal memory API | Workspace-level memory with trajectory summarization |

All three implement the same `io.agentscope.core.memory.LongTermMemory` interface and are wired into an Agent the same way:

```java
ReActAgent agent = ReActAgent.builder()
    .name("Assistant")
    .model(model)
    .longTermMemory(memory)                       // any of the three implementations
    .longTermMemoryMode(LongTermMemoryMode.BOTH)  // record AND retrieve
    .build();
```

## Choosing an implementation

- **Want to run a memory service locally** → Mem0 or [ReMe with the required API](/dev/en/integration/memory/reme#server-compatibility)
- **Already on Alibaba Cloud Bailian** → Bailian
- **Need metadata filtering (slice memory by business dimension)** → Mem0
- **Care about end-to-end conversation trajectory summarization** → ReMe

The implementations only differ in initialization parameters and filter semantics; they are transparent to the Agent itself. See each subpage for details.
