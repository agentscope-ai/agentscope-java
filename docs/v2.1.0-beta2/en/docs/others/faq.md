---
title: FAQ
description: Frequently asked questions about AgentScope Java 2.0
zh_link: /v2.1.0-beta2/zh/docs/others/faq
---

<Accordion title="Is AgentScope Java 2.0 compatible with 1.0?">

AgentScope Java 2.0 aims to preserve compatibility with 1.x where possible so that most users can upgrade smoothly. That said, 2.0 does introduce API-level breaking changes — including a redesigned agent abstraction and the new event system, permission system, and middleware stack. See the [V1 Migration Guide](/v2.1.0-beta2/en/docs/change-log) for details.

    For new projects we recommend adopting 2.0 directly to benefit from the new capabilities; the 1.0 docs remain available for existing users.

</Accordion>



<Accordion title="Why does a new agent instance remember the previous conversation?">

The conversation does not live in the agent instance. By default `HarnessAgent` records it in a Thread journal, stored with the workspace files. If you turned the journal off with `.journalEnabled(false)`, the latest state is kept in the state store instead. In both modes the conversation is found again through the `agentId` of the builder and the `userId`, `sessionId` and `threadId` of the `RuntimeContext`. A new instance, or a new process, that uses the same values and the same storage continues the conversation. See [State and recovery](/v2.1.0-beta2/en/docs/harness/state).

</Accordion>



<Accordion title="I configured a Redis state store, but another replica has no history. Why?">

It depends on the mode the agent runs in.

In the default mode the journal is on, and the state store is not where conversations are kept. The Thread journal follows the workspace filesystem, and with the default local filesystem every replica writes its own journal to local disk. Configure `.filesystem(new RemoteFilesystemSpec())` together with the shared store, or set `.threadJournalStore(...)` explicitly. See [Going to production](/v2.1.0-beta2/en/docs/others/going-to-production#history-is-missing-after-switching-replicas).

With `.journalEnabled(false)` the state store is the only place the conversation is kept, so a shared Redis store does carry it to another replica. That mode keeps the latest state only. `threadTranscript` and the other history APIs are not available in it, see [Turning the journal off](/v2.1.0-beta2/en/docs/harness/state#turning-the-journal-off).

</Accordion>



<Accordion title="Does an interrupted call continue by itself after a restart?">

No. Harness records what happened and continues when your application calls the agent again on the same conversation. Nothing watches for interrupted calls. A task that must be picked up automatically, queued durably or taken over by another node runs under [Durable](/v2.1.0-beta2/en/docs/durable/index). See [State and recovery](/v2.1.0-beta2/en/docs/harness/state#automatic-takeover).

</Accordion>



<Accordion title="Is there a frontend that ships with AgentScope Java 2.0?">

Yes. The repository includes the `agentscope-admin-spring-boot-starter` module, an out-of-the-box web app that speaks the same protocol as `ReActAgent`. It works without any custom UI code and integrates cleanly with the event system (`AgentEvent`) and the HITL flow of the permission system.

</Accordion>



<Accordion title="Will 2.0 ship RAG and long-term memory?">

Yes. `io.agentscope.core.rag` and `io.agentscope.core.memory.LongTermMemory` already exist in the repo, but knowledge bases, document readers and similar components are still being completed — track progress in the [Release Notes](/v2.1.0-beta2/en/docs/others/release-notes) and on GitHub releases.

</Accordion>



<Accordion title="Is there a non-Java edition?">

Yes. AgentScope ships in three independent language editions, each in its own repository:

    - **Java** — [`agentscope-ai/agentscope-java`](https://github.com/agentscope-ai/agentscope-java) (this docs site)
    - **Python** — [`agentscope-ai/agentscope`](https://github.com/agentscope-ai/agentscope)
    - **TypeScript** — [`agentscope-ai/agentscope-typescript`](https://github.com/agentscope-ai/agentscope-typescript)

</Accordion>
