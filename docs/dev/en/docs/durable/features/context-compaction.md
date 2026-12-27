---
title: "Context compaction"
description: "Set an input budget, offload large tool results, and recover compacted Harness context on another host."
zh_link: /dev/zh/docs/durable/features/context-compaction
---

**Harness selects what the model reads next. Durable tracks where the Agent can resume.** As messages and tool results accumulate in a Thread, Harness reduces the input to each model call. A replacement host resumes from committed state. The application can still look up messages, tool calls, and business state.

## How Harness prepares a request

With `AgentScopeAdapter.forHarness`, `HarnessAgent` enables large result offloading and conversation compaction by default. `forReAct` and other frameworks use their own context policies. Saving tool messages or graph checkpoints does not trigger Harness compaction. See the [framework comparison](/dev/en/docs/durable/index#framework-adapters).

| Stage | Default behavior | Configuration |
| --- | --- | --- |
| Offload a large result | When eligible tool output exceeds 80,000 characters, Harness writes the full text under `large_tool_results/` and keeps a preview of both ends and the path. If the write fails, it keeps the original text. | `toolResultEviction(...)` |
| Allocate input space | Determine the limit from the model window, output reservation, and safety margin. Account for required content such as system instructions and tool definitions before dropping optional material. | `contextPolicy(...)` |
| Reduce history | Prune eligible older tool output first. Check whether to summarize earlier messages when history reaches 50 messages or the available conversation token budget. | `compaction(...)` |
| Validate the request | Check tool call and result pairs and estimate the entire request again. If it still exceeds the limit, Harness raises `ContextBudgetExceededException` before sending the main request. | The estimator and observer on `ContextPolicy` |

Offloading provides a file that the Agent can reopen. Pruning shortens historical content without creating a file for each result. Tools should explicitly save evidence that must remain available in the workspace or an application store.

## Configure HarnessAgent

Use `model` and `dataDir` from the [quick start](/dev/en/docs/durable/quickstart). Replace the `adapter` in step 1 and register it with `DurableRuntime` as before. Omit the last three builder calls to keep the default policies.

```java
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.ContextTokenEstimator;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;
import java.util.List;

var policy = new ContextPolicy(
        24_000, 4_096, 1_024, ContextTokenEstimator.approximate(),
        manifest -> System.out.printf("input=%d limit=%d changes=%s%n",
                manifest.estimatedInputTokens(), manifest.inputLimit(),
                manifest.transforms()));

var adapter = AgentScopeAdapter.forHarness(
        binding -> HarnessAgent.builder()
                .name("quickstart-demo")
                .workspace(dataDir.resolve("workspace"))
                .abstractFilesystem(new RemoteFilesystem(
                        binding.workspace(), List.of("workspace")))
                .model(model)
                .contextPolicy(policy)
                .toolResultEviction(ToolResultEvictionConfig.builder()
                        .maxResultChars(40_000).previewChars(1_000).build())
                .compaction(CompactionConfig.builder()
                        .triggerMessages(30).keepTokens(0).keepMessages(10).build()),
        List.of());
```

- The **input budget** caps each request at 24,000 input tokens. If the model window has only 20,000 tokens left after reserving 4,096 for output and 1,024 for safety, the effective limit is 20,000. `maxContextTokens` only governs workspace material loading.
- **Tool result offloading** starts above 40,000 characters and retains 1,000 characters at each end. `RemoteFilesystem` accesses the Durable workspace through `binding.workspace()`. Hosts must use the same shared backend, workspace path, and namespace.
- Harness checks for **history compaction** at 30 messages, or earlier if the token budget requires it. `keepTokens(0)` selects a message-based tail with a target of 10 messages. Preserving the latest user instruction and complete tool interactions can change the actual count.

Harness uses the main model for summaries by default. To use a dedicated model, set `.model(summaryModel)` on `CompactionConfig.builder()`. Harness adopts a summary only when it contains complete text, includes no tool calls, and reduces the size of the resulting context. If the response is empty, cut off by an output limit, or fails to save space, Harness keeps the recent messages and any successful lightweight reductions. See [Harness context management](/dev/en/docs/harness/context).

## What a replacement host recovers

| What you need | Where it comes from |
| --- | --- |
| Messages for the next request | The adapter rebuilds the original Thread from the native checkpoint and subsequent journal entries. Committed summaries and retained messages are restored. Harness selects material again for the next request. |
| Unfinished work | Durable preserves the Turn, committed tool state, wait conditions, and `ThreadState`. The next Agent invocation starts a new Run. Approvals, receipts, and business fields have their own records. |
| Files referenced by previews | The new host reads the recorded workspace version and path. If the file lived on the previous host's local disk, the application needs to share or restore it. |
| Client history | Use `thread.history(cursor, limit)` for messages and `turn.taskGraph()` for execution relationships. Compaction does not delete history. Session events follow their own retention policy. |

If a host exits during summarization, the last successful commit determines recovery. A matching recorded result can be replayed. A call without a committed outcome may run again. See [Checkpoints](/dev/en/docs/durable/internals/checkpoints) and [Interruption and recovery](/dev/en/docs/durable/features/interruption-recovery).

## Measure the effect and cost

The observer above prints estimated input tokens, the effective limit, and the transformations applied. `history_compaction` means history was reduced, which can also happen through pruning alone. To see summary model calls, read usage after the Turn runs.

```java
var usage = turn.usage();
usage.models().stream()
        .filter(row -> "SUMMARY".equals(row.purpose()))
        .forEach(row -> System.out.printf("%s calls=%d tokens=%d complete=%s%n",
                row.model(), row.usage().calls(), row.usage().knownTokens(),
                row.usage().complete()));
```

`SUMMARY` also covers auxiliary work such as memory summaries. A summary call consumes budget even if Harness rejects its output. Compaction can lower future input size. **It never credits back tokens already consumed.** See [Quotas and usage tracking](/dev/en/docs/durable/features/quotas-and-usage) to limit cumulative consumption within a Turn.
