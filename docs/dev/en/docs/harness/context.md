---
title: Model input and context management
sidebarTitle: Model input and compaction
zh_link: /dev/zh/docs/harness/context
description: Follow the reasoning loop to assemble useful model input, keep task state visible, and manage long conversations
---

An agent debugging a change may read project rules, inspect code, run tests, and revise its plan many times before replying. At every reasoning step, the model needs the current goal, relevant evidence, available tools, and enough recent conversation to choose its next action. Sending an ever-growing transcript alone does not meet that need.

`ReActAgent` provides the reasoning–tool–result loop. `HarnessAgent` uses that same loop and adds context assembly, workspace materials, task projections, budgeting, and conversation compaction. Use `HarnessAgent` for the configuration below; a plain `ReActAgent` does not install this pipeline. For persistence and the distinction between `RuntimeContext` and `AgentState`, see [Context & AgentState](/dev/en/docs/building-blocks/context).

```mermaid
flowchart TD
    A[Restore session state and accept input] --> B[Prepare this reasoning request]
    B --> C[Assemble instructions, history, current state and references]
    C --> D[Offload, select and compact to fit the budget]
    D --> E[Validate and call the model]
    E --> F{Tool calls?}
    F -- yes --> G[Check permissions, execute tools, record results]
    G --> B
    F -- no --> H[Return reply; retain committed state for the next call]
```

## What the model sees at one reasoning step

The model does not receive "the conversation". Before every model request, Harness builds the request again from several sources and sends them in a fixed order.

```mermaid
flowchart TB
    subgraph R["One model request"]
        direction TB
        S["1 System message<br/>sysPrompt, instruction(...), framework guidance, AGENTS.md<br/>then session facts and subagent status"]
        K["2 Skill catalog<br/>name and description of each available skill"]
        H["3 Conversation<br/>summary of the earlier part, if there is one<br/>user and assistant messages, tool calls and results"]
        T["4 Current state<br/>results of finished background tasks, runtime blocks<br/>task list, PLAN or BUILD mode"]
        M["5 Reference material<br/>MEMORY.md, knowledge, additional files, reference blocks"]
        S --> K --> H --> T --> M
    end
    X["Tool schemas<br/>a separate field of the request,<br/>counted in the same budget"]
```

| Part | Comes from | Read | When the request is too large |
| --- | --- | --- | --- |
| System message | `sysPrompt`, `instruction(...)`, `AGENTS.md`, framework guidance | Once per call | Never dropped |
| Skill catalog | The skill directories and repositories | Once per call | Never dropped. A large catalog is rendered as a compact index |
| Conversation | The working conversation of the Thread | Grows with every step | Large tool results are offloaded, then older messages are summarized |
| Current state | Task list, plan mode, `ContextBlock.runtime` blocks, finished background tasks | Before every model request | Blocks from a `contextSource` can be dropped unless marked `required()` |
| Reference material | `MEMORY.md` when long-term memory is on, `knowledge/`, additional files, `ContextBlock.reference` blocks | Workspace files once per call, `contextSource` blocks before every request | Dropped first: memory, then knowledge, then the rest. Additional files are required and stay |
| Tool schemas | The tools registered for this call | Before every model request | Never dropped |

"Once per call" means once for each `call()` or `streamEvents()`. A call usually contains several model requests, one for each reasoning step, and the parts read once per call stay the same across them. That is why an edit to `AGENTS.md` shows up on the next call and a `contextSource` shows up on the next step.

### Three things that are easy to mix up

- **The model input** is what the table describes. It is rebuilt for every request and has to fit a budget, so it is the shortest of the three.
- **The Thread history** is every message of the conversation, kept in the Thread journal. It is not sent to the model. Shortening the model input does not shorten it. The agent can look into it with `thread_history` and `thread_search`.
- **Long-term memory** is off by default. When it is on, facts extracted from conversations are written to `MEMORY.md`, which arrives as reference material in later calls and other sessions. It is not a copy of any conversation.

### How the budget is spent

The input limit is the model's window minus room for the reply and a safety margin. For a model with a 131,072-token window:

```text
window                         131,072
reply reserve  min(4,096, window / 8)    - 4,096
safety margin  window / 50               - 2,621
input limit                            = 124,355
```

Sizes are estimated at 2.5 characters per token, plus a fixed amount for each message and tool schema. The system message and the tool schemas come out of the limit first. In the [tutorial](/dev/en/docs/harness/context-tutorial) they take about 9,000 tokens before the conversation holds anything. The conversation and the optional material share what remains.

When a request does not fit, Harness works through four measures in this order and stops as soon as it fits:

1. Offload tool results over 80,000 characters to files.
2. Drop optional reference material: memory, then knowledge, then other optional blocks.
3. Summarize the older part of the conversation and keep the recent part.
4. Fail the request with `ContextBudgetExceededException`. Nothing required is discarded silently.

Compaction also runs without budget pressure once the conversation reaches 50 messages. [Tutorial: watch the model input change](/dev/en/docs/harness/context-tutorial) runs one conversation through measures 1 and 3 and prints the numbers.

## Where one large tool result ends up

A concrete case separates the stores that are often confused. Suppose the agent runs a diagnostic tool and receives a 300,000-character log. Much later in the same conversation the user asks about a line in that log, and the model says it cannot see it. The log was never deleted. It exists in several places, and the model's input is only one of them.

| Place | What it holds for this log | Default | How to get the full text |
| --- | --- | --- | --- |
| **Thread journal**, the committed history | The tool call and its result as part of the conversation. For an offloaded result the message history normally holds the shortened notice, for the reason given [below](#when-offload-happens-and-what-the-journal-records) | On | `threadTranscript()` and `thread_history` return the message history. For the full text, read the offloaded file |
| **Working conversation**, the list the next model input is built from | A notice with the file path, plus the first and last 2,000 characters | On for results over 80,000 characters | Not from here. This is the shortened view |
| **Model input** of each later step | The same notice and preview, until compaction summarizes that part of the conversation | On | The model calls `read_file` on the path in the notice |
| **Offloaded file** in the workspace | The complete text at `large_tool_results/<agent name>/<tool call id>-<hash>` | On for results over 80,000 characters | `read_file`, or read it through the workspace from your code |
| **Compaction summary** | Whatever the summarizer judged worth keeping, usually a sentence about the finding | On. Runs when the conversation reaches 50 messages or the token budget | Not recoverable from the summary. Go back to the file |
| **Long-term memory** | Facts extracted for later sessions, if any | Off | `MEMORY.md` and the `memory_search` tool, once enabled |

The notice the model sees in place of the log reads as follows, followed by the two previews:

```text
Tool output was too large (300000 chars) and has been saved to `large_tool_results/...`.
To read the full output, use `read_file` with path `large_tool_results/...`.

Preview (first and last 2,000 chars):
```

Three consequences follow from the table.

Shortening the model's input never removes history. Compaction changes the working conversation, and the journal keeps the messages that were summarized. When the model "forgot" something, the question is which of the shortened views it was looking at. For a message that was summarized, the journal has the original. For an offloaded tool result, the file is the complete copy.

The offloaded file belongs to the workspace, so it follows the file isolation rules, by default one directory per user. The journal belongs to the Thread. A different session of the same user can read the file but has a different history.

Long-term memory is not a copy of the conversation. It is off by default, and when enabled it stores extracted facts that are supplied to future sessions as reference material. It does not help the model recall a detail inside the current conversation.

### When offload happens, and what the journal records

"Does the journal have the full text" is easy to answer wrongly, because the journal writes two kinds of record for one tool result, at two different times.

1. **The tool finishes.** The journal gets an execution record that carries the raw result the tool returned. This record exists for recovery: after an interruption, Harness uses it to know that the call already has a result.
2. **The next model request is prepared.** When the result is over the threshold, Harness first writes the full text to a file. After that write succeeded, it replaces the tool result message in the working conversation with the notice and the previews. The message keeps its ID.
3. **The conversation message is recorded.** While the same request is prepared, new messages in the working conversation are written to the journal. By then that message is normally the notice and the previews.

So anything that reads the history as messages sees what the model saw:

| How you read | What you get for an offloaded tool result |
| --- | --- |
| Your code calls `agent.threadTranscript(ctx)` | The message, containing the notice and the two previews |
| The agent calls `thread_history` or `thread_search` | The same. They read the same message history |
| The offloaded file named in the notice | The full text |

In the run of the [tutorial](/dev/en/docs/harness/context-tutorial), the 145,911-character log is 4,331 characters in the message that `threadTranscript()` returns, and the execution record written when the tool finished is 149,531 characters and contains the full text.

What you can rely on, and what you should not:

- **Rely on:** an offloaded result has a complete copy in a file, and the notice that replaces it names the path. The message is replaced only after the file was written. `threadTranscript()` and `thread_history` return the message history.
- **Do not rely on:** the execution record carrying the raw result. That is how recovery is implemented today. You can see it by scanning events with `agent.threadJournal(ctx)`, but neither its format nor its retention is promised.
- **Do not rely on:** the message history always holding the notice. A message can also be recorded before offload, for example for a tool whose result is submitted from outside, and then the full text is what was recorded. When your application needs the full text, read the file named in the notice, and do not decide by the length of a history message.

The following sections go through the pipeline in order. [Offload a large tool result](#offload-a-large-tool-result) and [Shorten accumulated conversation](#shorten-accumulated-conversation) give the configuration for the two shortening steps.

## Start from the session's working state

At call entry, the Agent restores the session's committed working state and accepts the new input. The conversation can contain earlier user and assistant messages, tool calls, tool results, and a summary from an earlier compaction. New tool results join this working context before the next reasoning step. A single `call()` can therefore prepare many model requests.

Background notifications reach the next model request as separate user-role context messages in inbox order. Each message identifies the automated source and carries the original notification ID and source in metadata; receiving a notification does not grant user approval. File references such as `@./README.md` append a preview alongside the original message's text and images. Line or character limits are marked so the agent can read the original path for the rest.

When a model stops at its output limit, incomplete tool-call starts receive error results instead of executing with empty arguments. Complete calls in the same batch remain executable, and malformed JSON is rejected even when it begins with a valid object. Output-limit errors ask the model to split large work or shorten the arguments rather than repeat the same call.

Configure a shared Builder at application startup. Build and close an Agent for each direct request, keeping the same identity and storage configuration when continuing a conversation:

```java
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;

HarnessAgent.Builder agentBuilder = HarnessAgent.builder()
        .name("change-assistant")
        .agentId("change-assistant")
        .model("dashscope:qwen-plus")
        .sysPrompt("Investigate changes, implement fixes, and report supporting evidence.")
        .workspace(Path.of(".agentscope/workspace"));

// Apply the optional Builder settings below before sharing it with request handlers.
// In a request handler, use authenticated and authorized user/session identities.
try (HarnessAgent agent = agentBuilder.build()) {
    RuntimeContext ctx = RuntimeContext.builder()
            .userId("alice").sessionId("change-42").build();
    agent.call(new UserMessage("Fix the report export failure and verify the result."), ctx)
            .block();
}
```

Configure the shared builder before the first build; carry request data in a fresh RuntimeContext. Close direct-call Agents after execution. Background persistent tasks use [Durable](/dev/en/docs/durable/index), whose Runtime owns execution-host lifetime.

## Prepare useful input for each reasoning step

After reasoning hooks and middleware have prepared their input, Harness assembles the final model request. It reads the current task and plan state, loads registered business sources, and combines these with the call's workspace materials and conversation. This is the place to make relevant application information visible without requiring the model to discover and call a tool first.

<span id="materials-and-stable-instructions" />
<span id="refresh-lifecycle" />

### Stable instructions and workspace material

Put persistent behavior in `sysPrompt`, project conventions in workspace `AGENTS.md`, and named application rules in `instruction`. Write ordinary Markdown; Harness supplies the wrappers.

```java
agentBuilder.instruction(
        "change-policy",
        "Preserve public API behavior and report which checks support the proposed fix.");
```

<Note>
`instruction` is available in AgentScope Java 2.1 and later; the released 2.0.x line does not provide it. On 2.0.x, add the rule to `sysPrompt` together with your existing prompt:

```java
agentBuilder.sysPrompt(
        "Investigate changes, implement fixes, and report supporting evidence. "
                + "Preserve public API behavior and report which checks support the proposed fix.");
```
</Note>

Workspace material is loaded once per Agent call. It includes project rules, environment guidance, and reference material such as `MEMORY.md` and knowledge files. Editing one of these files during a tool call does not automatically reload the workspace context for the next reasoning step in that same call. Read a changed file explicitly through a tool when needed; the next Agent call loads workspace material again. Mode rules and current PLAN/BUILD state refresh at model boundaries, including transitions within a call.

Harness includes the current date (`session_state`) and the subagent capability/status catalog in the leading System message. The workspace middleware keeps the internal session ID in `RuntimeContext` and omits it from `session_state`. Sessions with the same date and configuration can share the same prompt prefix while keeping separate histories.

Stable instructions stay in the first text block. Volatile framework state goes in the second block, and `MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS = 1` marks the first block as the stable prefix. This keeps the instructions eligible for automatic prefix caching and Anthropic explicit system caching (`AnthropicBaseFormatter`) when volatile state changes. A change in the second block also affects prefix reuse for all messages that follow it. Ordinary `ContextBlock.runtime(...)` data, reference material, team notices and delivered task results retain their existing data channels. Harness may omit the date to fit the input budget. Recompilation replaces the previous date without adding it to conversation history.

When a session spans multiple calendar days (or resumes on a later day than earlier history), Harness projects immutable `<CONVERSATION_DATE>` temporal anchors onto the request copy of compaction summaries, each day group's first genuine user turn, and cross-day tool-only resumes without mutating durable history or adding extra messages. Same-day sessions stay unchanged, the turn's resolved date is frozen once per call so mid-turn midnight crossings do not invalidate prefix caches, and date anchors drop gracefully under tight budgets before rejecting a request. Compaction summaries preserve covered timestamps and date spans across days.

<span id="add-dynamic-business-context" />

### Add current business information

Use `contextSource` for information that should be read before **each reasoning request**. For the export fix, this could be the current change record and the applicable report format. The example returns a fixed illustrative snapshot; replace the body with an authorized asynchronous lookup using `request.userId()` and `request.sessionId()`.

```java
import io.agentscope.harness.agent.context.ContextBlock;
import java.util.List;
import reactor.core.publisher.Mono;

agentBuilder.contextSource(
        "change-record",
        request -> Mono.just(List.of(
                ContextBlock.runtime("status", "Change 42: export fix under investigation"),
                ContextBlock.reference("format", "Export columns: date, account, amount"))));
```

Registration and Agent construction do not invoke the source. During request preparation, the source is loaded once, and budgeting and rendering reuse that result. The next reasoning preparation loads it again, including a new preparation for fallback or recovery. A provider SDK's internal transport retry need not create a new preparation.

Sources must be read-only. Run tests and change business records through tools or controlled application actions, then let the source read their current results. This keeps preparing a model request from repeating side effects. A reusable source implements `ContextSource.load(ContextRequest): Mono<List<ContextBlock>>`.

`ContextRequest` supplies `agentId`, `userId`, `sessionId`, `callId`, and `purpose`; it does not expose mutable `AgentState`. These identities may be absent and do not establish authorization. Source instances may be shared across sessions and copied Agents, so keep them thread-safe and avoid storing a current user or session in instance fields. Free-form `RuntimeContext` attributes are not automatically exposed to the model; explicitly select the data it needs.

<span id="what-the-model-receives" />
<span id="example-request-fragments" />

### Control roles and visibility

The usual message order is **System → skill catalog → workspace knowledge → conversation → transient state → other references**. When this order would leave an Assistant message last, Harness places workspace knowledge (or the skill catalog when no workspace knowledge is present) after the conversation to keep a User message at the end. Tool schemas travel in separate request fields and also consume the input budget.

Stable System sources are combined into one text block, with a blank line between sources; when volatile framework state (the date or subagent status) is also present, it trails in a second text block so explicit system cache breakpoints stay on the stable prefix. Original text within each source is preserved, and rebuilding a request replaces framework material instead of duplicating it.

| Material | How to supply it | Model placement |
| --- | --- | --- |
| Instructions and framework state | `sysPrompt`, `instruction`, `AGENTS.md`, framework guidance, current date, subagent capability/status catalog | System |
| Available skills | `<available_skills>`, generated by Harness | Request-only User message, normally before the conversation |
| Workspace knowledge | `knowledge/KNOWLEDGE.md` and sorted `knowledge/` file listing | Request-only reference User message, normally after the skill catalog and before the conversation |
| User input and prior actions | Conversation messages and tool results | Conversation |
| Current task, PLAN/BUILD mode, plan path | Task and plan state projections | Transient USER messages |
| Current business state | `ContextBlock.runtime` | Transient User material after the conversation |
| Other supporting documents | `ContextBlock.reference`, `MEMORY.md`, additional context files | Reference USER material after the conversation |

The catalog, workspace knowledge, task state, runtime state, and reference material are rendered for the current request and stay outside durable conversation history. Workspace knowledge remains optional reference material eligible for budget eviction. Dynamic blocks cannot create System instructions. Reserve `instruction` for trusted application configuration. Memory-use guidance can appear in System while the contents of `MEMORY.md` remain reference material.

Framework origin does not by itself make a message transient. Persisted subagent deliveries and empty-response reminders remain at their conversation position and participate in compaction. Request-only projections remain outside the durable history; overflow recovery rebuilds from the latest history without restoring notices already summarized.

Persisted notifications are recognized by message ID, including after copying or deserialization. This does not make request-only content or metadata edits durable: a compacted model view replaces working history only when that view still matches the canonical conversation.

Harness skips request-only projections at the end of the conversation when placing automatic prompt cache breakpoints. This includes a skill catalog moved to the end to avoid a trailing Assistant message. The request copy carries `MessageMetadataKeys.CACHE_CONTROL = false` unless the caller supplied a directive. With `GenerateOptions.cacheControl(true)`, Anthropic, DashScope, and OpenAI-compatible formatters look back to the latest eligible message. Multi-agent formatters preserve the boundary between a cached conversation prefix and these trailing projections, including when the caller marks a message explicitly.

Tags such as `TASK_STATE`, `RUNTIME_STATE`, `HARNESS_CONTEXT`, and `CONVERSATION_DATE` identify purpose and origin. They help the model interpret content, but do not authorize an action or isolate untrusted instructions. Tool schemas describe callable tools; [permissions](/dev/en/docs/building-blocks/permission-system) separately decide whether execution may proceed. Filtering tools or omitting a source from the current request does not erase information already present in conversation history.

### Bounded material views

Small skill catalogs keep their complete view. Large default skill catalogs use a compact index (12,000-character target), shortening descriptions and deferring files-root details to `load_skill_through_path`. Use `load_skill_through_path(query="", offset=...)` to continue the index, or search names, IDs and descriptions with `query`. Discovery and loading use the same per-call catalog and skill grants. Code-execution guidance (including custom instructions) is retained in the compact index. If the per-call skill loader is hidden or replaced by an external tool, the complete catalog is retained. Explicit `exposeAllMetadata=true` retains the full metadata view.

Default content-hash revisions stay in the manifest and internal state rather than model-facing tags. Explicit semantic revisions remain visible. Message roles and ordering are unchanged.

Pre-compaction memory extraction requires long-term memory to be enabled, both for ordinary compaction and context-overflow recovery. `flushBeforeCompact=false` disables this extraction without disabling conversation summaries. `disableMemoryTools()` controls tool visibility independently and is inherited by general-purpose and declared subagents even when long-term memory is off.

## Keep the task visible during long work

After many code reads and test runs, the original request can be far back in the transcript. A summary may preserve its intent, but task progress and acceptance criteria should have an explicit owner. For the export fix, track “reproduce, fix, verify” as progress; keep “preserve the public format” and the relevant check results as application-owned requirements and evidence.

Enable Todo when the Agent should maintain its work list:

```java
agentBuilder.enableTaskList();
```

For long multi-batch runs where a model may emit an interim progress update without tool calls while tasks are still `pending`, you can optionally enable bounded continuation nudges via `agentBuilder.maxIncompleteTaskContinuations(1)` (default `0`, not inherited by automatically constructed subagents) and call `ReActAgent.suppressIncompleteTaskContinuation(ctx)` from custom wrap-up middlewares or tools that intentionally stop a turn early.

The `todo_write` tool updates `TaskContextState` and returns an immutable short receipt that records the revision and a digest of the arguments it accepted. Earlier receipts stay unchanged in conversation history so the model can reuse the request prefix. Harness uses the latest call and receipt while the revision is current and the call still hashes to the digest on its receipt. If the call is missing or its arguments no longer match that digest, if the receipt is missing or has lost its tracking metadata, or if the receipt is stale, Harness reconstructs `<TASK_STATE>` from state. Replacing only the receipt text, as eviction does, does not trigger a rebuild. Todo state survives conversation compaction.

### Optional task information

Enable additional projections when the application maintains a task objective, requirements, or verification results:

```java
import io.agentscope.harness.agent.context.TaskContextOptions;

agentBuilder.taskContext(TaskContextOptions.builder()
        .includeRequirements()
        .includeVerificationResults()
        .build());
```

Both options are off by default. Either option also makes an existing task scope/objective visible. The switches select what the model sees; the application still needs to populate the state and decide when evidence is current:

| State | Who maintains it |
| --- | --- |
| Task identity and objective | Application calls `beginTask` with a `Scope` |
| Todo progress | `todo_write`, or explicit application updates |
| Requirements | `propose`; trusted caller confirms or rejects with `decide` |
| Version of the subject being checked | Application calls `setSubjectVersion` or `invalidateSubject` |
| Verification summaries | Application invokes `VerificationService.verify`; this SDK component stores the report and updates task state |

Perform state changes inside the owning session's controlled execution and use the expected revision checks provided by the mutation APIs. User messages and `PLAN.md` are not automatically parsed into requirements, Markdown checkboxes are not synchronized with Todo, and file changes do not automatically update the checked subject version.

If the model should propose candidate requirements, add `.allowRequirementProposals()` to `TaskContextOptions.builder()`; it also enables requirement projection. `enableTaskList()` alone does not enable that tool. A new `taskContext(...)` call replaces the previous options.

Todo completion reports progress. A confirmed requirement records authorization; a passed verification records a bounded check. Stale evidence cannot establish the current result, and none of these states automatically declares the whole task complete. Your application owns that decision; projections keep the evidence available after history is shortened.

<span id="budgets-and-diagnostics" />
<span id="what-harnessagent-ships" />

## Fit the request within the model's budget

By now the request includes much more than conversation: instructions, tool schemas, current state, and references all need space. Harness budgets the complete request and reserves room for the model's response. Configure an explicit cap when your provider's effective limit differs from the model metadata:

```java
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.ContextTokenEstimator;

agentBuilder.contextPolicy(new ContextPolicy(
        24000, // Maximum input tokens; 0 derives the limit from the model window.
        4096,  // Output reservation; 0 uses the default.
        1024,  // Safety margin; 0 uses the default.
        ContextTokenEstimator.approximate(),
        manifest -> {
            // Optionally record construction metadata in your observability system.
        }));
```

At the final reasoning boundary, Harness first offloads oversized tool results. If the request is still too large, it removes optional memory material, then optional knowledge, then other optional sources. It computes the remaining conversation allowance after fixed material and tool schemas, runs conversation reduction, and projects current task/plan state into the result. It finally validates tool-call/result pairing and the complete request budget.

The estimator configured in `ContextPolicy` also governs compaction triggers, token-based retention, and lightweight reductions. Each candidate is measured message by message with the model and options, so tool schemas and other fixed material are charged once rather than per candidate; fixed costs are deducted once from the available input space. Images therefore participate in the compaction decision under the same estimation rules as the final check, including when you supply a custom estimator. These remain estimates rather than provider-reported usage.

Tool-output protection and pruning thresholds count the individual result, excluding unrelated task projections and fixed request overhead. Keeping fewer messages can require projecting task state again, so retained suffixes are checked after projection.

System instructions and `required()` materials are not directly evicted. If the resulting request still exceeds the allowance, preparation raises `ContextBudgetExceededException`. Reducing history cannot solve a request whose instructions, schemas, or required materials already fill the available space.

<span id="2-large-tool-result-eviction-toolresultevictionmiddleware" />

### Offload a large tool result

An export diagnostic may produce a huge log in a single tool result. Harness's default offloading pass runs **before the next model reasoning call**. It writes oversized text to workspace storage, then replaces it in working context with a head/tail preview and a path the Agent can read on demand. A failed write does not replace the original with a broken pointer.

Only text is offloaded. Images, audio, and other non-text blocks stay in the tool result in their original order, with retained text on the same side of each block. The preview allowance applies across all text blocks in that result; the saved file contains the complete text. Storage still uses the configured Workspace Filesystem, including remote backends.

```java
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;

agentBuilder.toolResultEviction(ToolResultEvictionConfig.builder()
        .maxResultChars(80000)
        .previewChars(2000)
        .evictionPath("large_tool_results")
        .build());
```

These are the defaults: results exceeding 80,000 characters are eligible, and the first and last 2,000 characters remain as previews. Exemptions follow the tool's own registration: the built-in `read_file`, `write_file`, `edit_file`, `memory_search`, and `memory_get` declare `@Tool(evictable = false)` — their results are small or self-paginating — so a custom tool sharing one of those names is still offloaded unless it declares the same. Shell `execute`, `thread_search`, and other search and list outputs remain eligible, and `excludedToolNames(...)` adds name-based exemptions. Prefer paginated tools and targeted reads so the next step can use the relevant portion without loading the entire file again.

<span id="1-conversation-summarization-compactionmiddleware" />
<span id="4-pre-summary-argument-truncation-optional" />

### Shorten accumulated conversation

By default, conversation compaction leaves old tool arguments and results intact below the token watermark, avoiding prefix-cache misses caused by those rewrites. At the default watermark, 80% of the model context window or configured input cap, Harness tries to summarize a prefix and keeps a recent tail without splitting tool calls from their results. The built-in summarizer keeps the latest user input verbatim before the retained tool steps even when those steps fill the configured tail.

When explicitly opted in via `PruneConfig`, tool-result pruning shortens only text, keeping non-text blocks and retained text in their original order. Each result shares one head/tail text allowance and keeps its tool-call ID, tool name, metadata, state, and execution details. Pruning does not create a recovery file for each result; use Session Log to retrieve the original evidence when enabled. Retained media still counts toward the final request budget.

For image-heavy sessions, set `CompactionConfig.builder().maxImages(4)` to keep the four newest images inline across messages and tool results. During request preparation, older inline Base64 images are saved under `large_tool_results/context-images/` in the scoped workspace and replaced with text pointing to their files. Images backed by URLs or provider IDs are not fetched; excess images of these types, or images on a middleware without a filesystem, are replaced by a notice without a path. If decoding or uploading any image fails, no image replacements are applied for that turn. Normal compaction still runs on the original messages when its threshold is reached. The default, `maxImages(0)`, leaves the count unlimited.

Argument truncation preserves message IDs, timestamps, metadata and usage, as well as tool-call metadata and execution state. When formatting requests, raw argument JSON is regenerated from the truncated input. Provider server-tool calls are left unchanged because their provider-owned replay metadata may be authoritative.

```java
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;

agentBuilder.compaction(CompactionConfig.builder()
        .triggerMessages(30)
        .keepTokens(0) // Use message count for the tail instead of a token allowance.
        .keepMessages(10)
        .truncateArgs(CompactionConfig.TruncateArgsConfig.builder()
                .maxArgLength(2000)
                .build())
        .build());
```

The standard summary records session intent, user preferences and corrections, every genuine user message, decisions, artifacts, commands and errors, pending tasks, and the current work with an optional next step; still-active constraints — including security-relevant rules — are kept in the user's wording, and earlier compaction summaries and framework-injected messages are never treated as user speech. The working conversation becomes the summary plus recent messages, and the summary message notes that preserved post-cutoff messages are newer than the summary itself (while clarifying when a carried-forward latest user message was already included in the summary); exact tail boundaries can expand to keep tool exchanges intact. Summarization and truncation are lossy. Keep critical requirements in explicit state, store important artifacts, and retrieve original evidence when needed.

A summary replaces the conversation only when it is complete and actually smaller. Each batch rejects output stopped at a provider token limit, an explicit `incomplete` or `content_filter` finish reason, tool calls, or empty text. A rejected batch stops the sequence. A missing finish reason is allowed. The complete candidate — the summary wrapper, merged prior summaries, and the kept tail — is measured with the same configured estimator as the final request check, and only a strictly smaller candidate can replace the working conversation. However aggressive the keep settings are, the newest message always survives verbatim, so a request never degrades to a summary alone. If the summary input exceeds the summary model’s local budget, Harness summarizes it in batches on that model and carries the prior batch’s summary forward. When a summary is rejected or its input cannot fit the local budget, Harness can retain the previous summary and recent tail with a `thread_history` reference. If any message to be removed is missing from that lookup, Harness checkpoints the current working history and checks again. Before truncating, Harness verifies that the lookup returns the original messages being removed. A matching ID with different content is insufficient. Otherwise the working history retains any already-completed lightweight reductions. Provider-reported context overflow follows the existing model error handling.

<span id="coordination-with-memory" />

With `flushBeforeCompact(true)`, the compactor also attempts to extract useful facts into long-term memory before summarizing. This is best-effort extraction, not a guarantee that every detail survives. It is separate from native conversation history and from the current task projection. See [Memory](/dev/en/docs/harness/memory) for memory extraction and maintenance.

To keep a synthetic message out of the built-in compaction summary and pre-compaction memory extraction, set both `Msg.METADATA_SYNTHETIC` and `ConversationCompactor.EXCLUDE_FROM_MODEL_INPUT_METADATA_KEY` to the boolean `true` in its metadata. This applies to ordinary compaction and overflow recovery. It does not exclude the message from normal reasoning while it remains in working history, and it cannot remove text already copied into a prior summary.

<span id="what-compaction-does-not-touch" />

Compaction changes the conversation list, not the independently stored task, plan, or permission state. Background subagent work has its own task lifecycle; see [Subagent](/dev/en/docs/harness/subagent) for result delivery and recovery.

### Request compaction at a subtask boundary

To let the model request an earlier summary, add `.enableCompactContext(0.2)` to the `CompactionConfig.builder()` chain. Harness registers `compact_context` only when you opt in and compaction is enabled. The buffer must be greater than 0 and less than 1. Only the token trigger moves earlier. The message-count trigger is off by default. If you set `.triggerMessages(50)`, it still takes 50 messages to trigger automatic compaction by count, even with the buffer.

Java reduces the effective conversation token trigger by a fraction of that trigger. For a 100,000-token window and an effective trigger of 80,000, a buffer of 0.2 gives 64,000 (80,000 × 0.8). Python subtracts the buffer from the trigger ratio, giving 60,000 with the same numbers ((0.8 − 0.2) × 100,000). Java caps a positive `triggerTokens` at the available conversation budget. With the default `triggerTokens = 0`, Harness applies `triggerRatio` (default 0.80) to the input window or lower input cap, subtracts fixed inputs, and caps the result at the available conversation budget before applying the buffer. Without a declared or learned window, Harness starts with a fallback input budget of 64,000 tokens before accounting for fixed inputs.

For example, `not_long_enough estimated_tokens=11400 threshold_tokens=64000` reports the conversation estimate after lightweight reductions and the buffered trigger. Even above the trigger a safe cutoff is required. Keep the full context during an investigation or when exact earlier details still matter.

The tool returns `pending: compact_context` immediately. After the batch completes, Harness processes requests from that batch together while preparing the next model call. The original journal keeps the pending receipt. The validated request and active history show `compressed` with message counts before and after, `not_long_enough` if the threshold or safe cutoff prevented summarization, or `failed` if the summary failed validation or generation. A failed early request alone cannot truncate history. If the automatic threshold is also met, the verified `thread_history` fallback can still apply. If no further request is prepared, the pending receipt does not imply success.

Inbox notifications after the tool results stay with the batch. If a middleware edits only the model request or the iteration limit adds a final instruction, Harness reports `failed` for the proactive request and keeps those edits out of active history. Automatic compaction can still reduce the model input.

<span id="3-overflow-safety-net" />

### Recover from provider overflow

The estimator cannot exactly predict every provider's token accounting. When the provider reports a recognized context overflow, enabled compaction can force a smaller conversation and retry that reasoning request once within the same execution. Both `call()` and `streamEvents()` use this recovery with native session logging or the legacy state store. The retry preserves the request's output constraints and continues with the results of tools that already ran. If compaction is disabled, recovery cannot reduce the input, or the retry fails, the error propagates.

Conversation summaries use the dedicated model configured with `CompactionConfig.model(...)`. When none is configured, they use the effective model for the current call, including a `RuntimeContext` model override, or the Agent's configured model when there is no override. This selection applies to both ordinary compaction and overflow recovery with native Thread journaling or the legacy state store.

<span id="letting-the-agent-inspect-its-own-history" />

## Continue the loop and retain the right state

Once validation succeeds, Harness commits the candidate working-history changes and sends the model request. If the model calls a tool, the ReAct loop handles permissions and execution, records the result, and returns to context preparation. Business sources and task projections are refreshed; the call's workspace material is reused. If the model replies, the call ends.

When `ON_ACTING` middleware requests an ordinary stop, completed tool results are added to conversation history before the call ends. Stopping does not undo an executed action or require rerunning it to recover its result. `GenerateReason.PERMISSION_ASKING` instead leaves the operation suspended, without executing it before approval; continue through the permission-confirmation flow. Interpret the typed `GenerateReason` together with tool execution state, whether consuming `call()` or `streamEvents()`. A `returnDirect` tool can return its successful result without another reasoning step, but does not turn a failed, unexecuted or pending-approval operation into success.

At `GenerateReason.MAX_ITERATIONS`, the closing response is a factual wrap-up, not execution of the remaining plan or a declaration of business success. It should distinguish actions already executed from actions not executed, pending confirmation and unfinished work. For example, “The file was edited; tests were not run; deployment awaits approval” preserves the next steps without claiming the change is verified. Check the recorded results and obtain any required approval before continuing unfinished work.

Working context and durable history serve different purposes. Native Thread journal records committed conversation and execution facts; checkpoints retain the working state used for continuation. Compaction does not rewrite that full conversation history. With the session capability enabled, the Agent can inspect earlier evidence through:

- `thread_list agentId="..."` — find prior sessions.
- `thread_history agentId="..." sessionId="..." lastN=20` — read recent messages; pass `messageId="..."` to read one full message summarized by `thread_search`.
- `thread_search query="..." agentId="..."` — search conversation history.

Use stable agent/user/session identity and the same storage backend on the next call to restore committed state. Persistence details differ between native logging and legacy state-store mode; see [Context & AgentState](/dev/en/docs/building-blocks/context) and [Session operations, events and recovery](/dev/en/docs/harness/session-log).

## Configuration details and diagnostics

<span id="timeout-and-failure" />

<Accordion title="Source loading, failures, revisions, and priority">

The default source timeout is five seconds; a loading failure fails request preparation. For optional material, configure omission explicitly:

```java
import io.agentscope.harness.agent.context.SourceFailurePolicy;
import java.time.Duration;

agentBuilder.contextSource(
        "release-notes",
        request -> Mono.just(List.of(ContextBlock.reference("notes", "Current release notes"))),
        options -> options.timeout(Duration.ofSeconds(2)).onFailure(SourceFailurePolicy.OMIT));
```

`OMIT` does not reuse old data or automatically tell the model that a source failed. Return an explicit “unavailable” block when that distinction matters. An empty list means no materials; `Mono.empty()` is a loading failure. Duplicate/null blocks are structural errors and are not hidden by `OMIT`. Sources run sequentially, so their latency can accumulate.

Blocks are optional by default. `.required()` prevents budget eviction and cannot be combined with an `OMIT` source. `.withPriority(20)` changes omission order within the same material category; lower values are considered first. `.withRevision("change-v7")` sets a business revision; otherwise the revision is a content hash. Neither establishes freshness or acceptance. Fluent methods return new blocks.

Source names start with a letter or digit and contain only letters, digits, `_`, `.`, or `-`. They must be unique. Block IDs must be nonblank and unique within their source. Manifest IDs look like `source/change-record/status`; avoid secrets in identifiers. Cancellation propagates through Reactor but does not guarantee immediate cancellation of remote or blocking work.

`SUMMARY` preparation does not load dynamic sources or add task projections. The agent's iteration-limit summary fallback uses the same preparation, so it also offloads large tool results and compacts history when over budget, instead of failing on exactly the long sessions that triggered it. Stable instructions remain when using the same compiler; auxiliary summary or memory calls using their own compiler do not implicitly inherit business sources. Copying an Agent retains source registrations and instances without rerunning their options callbacks.

</Accordion>

<Accordion title="Budget and compaction defaults">

Default estimation includes messages, tool schemas, and multimodal placeholders. With a known model window, the default output reservation is one eighth of the window, capped at 4,096; the safety margin is 2%, with each at least one token. A larger explicit output request reserves more space. Unknown windows use a 64,000-token input fallback; if a request still overflows, the window stated in the provider error is remembered and replaces this fallback for subsequent requests. Workspace `maxContextTokens` (default 8,000) limits material preparation; it is not the final request budget.

Harness enables compaction and tool-result offloading by default. Use `disableCompaction()` or `disableToolResultEviction()` to disable them independently. With `triggerMessages = 0` and `triggerTokens = 0`, the model window (or a lower configured input cap) sets the basis for the full-input watermark (`triggerRatio = 0.80`) and the retained tail (`keepTokensRatio = 0.10`). The tail is capped at half the available conversation budget and can be further bounded with `keepTokensMin` and `keepTokensMax`. Set `keepTokens(0)` to use `keepMessages`. For 1M-token windows, use `agentBuilder.contextPolicy(ContextPolicy.fromMap(Map.of("maxInputTokens", 128_000)))` to set a hard limit on estimated input. A positive `triggerTokens` sets the history-token threshold for starting compaction.

Argument truncation is off until `truncateArgs(...)` is configured. Its defaults trigger at 25 messages or 40,000 estimated tokens and protect the latest 20 messages. `maxArgLength` is the eligibility threshold; an eligible string is replaced with a sentinel-prefixed placeholder (`<<AGENTSCOPE_HISTORY_ARG_OMITTED original_chars=...>> (...)`) without retaining leading raw file content, and marked with `agentscope.tool_args_truncated` so subsequent passes do not rewrite it again. Built-in `write_file`, `edit_file` (`new_string`), and `execute` reject calls whose arguments echo an omission placeholder. Aggregate tool-result pruning (`CompactionConfig.PruneConfig`) is also off by default (`null`) to avoid rewriting old results during ordinary turns; opt in via `.prune(CompactionConfig.PruneConfig.defaults())` or a custom `PruneConfig` (for example on non-caching backends). When enabled, its defaults protect the latest 40,000 tokens of tool output, require 20,000 prunable tokens, and keep 2,000-character previews; exemptions follow `@Tool(prunable = false)` — declared by `read_file`, `memory_search`, `memory_get`, and `thread_search` — plus `PruneConfig.excludedTools(...)`, counting each result independently when a message batches multiple results.

Use `.model(...)` on `CompactionConfig` for a separate summary model and `.summaryPrompt(...)` for a custom template containing `{messages}`. `flushBeforeCompact` defaults to `true`. For custom material selection, `contextSelectionPolicy` returns omission order; it must not return unknown or duplicate IDs, required material, or System instructions.

</Accordion>

<span id="limits-and-troubleshooting" />

## Inspect a request with ContextManifest

When the model appears to miss some information, use `ContextManifest` to check which materials were prepared, how much input budget they used, and what was omitted. Harness generates this **context build manifest** automatically. It contains metadata, not prompt bodies; your application does not need to create it.

One `agent.call()` may involve several reasoning steps and tool executions, each with its own request preparation and Manifest. Inspect the preparation for the step in question. `validation = passed` means preparation passed, not that the provider request succeeded or that the model used every piece of information.

### Read the manifest in your application

Configure a `ContextPolicy` observer before building the Agent. This example retains the budget from earlier in this guide and prints each preparation's result, retained items, and transformations. Once you create an Agent with `agentBuilder.build()`, calling `call` or consuming `streamEvents` triggers the observer.

```java
import io.agentscope.harness.agent.context.ContextManifest;
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.ContextTokenEstimator;

agentBuilder.contextPolicy(new ContextPolicy(
        24000, 4096, 1024,
        ContextTokenEstimator.approximate(),
        (ContextManifest manifest) -> {
            System.out.printf("call=%s purpose=%s validation=%s tokens=%d/%d%n",
                    manifest.callId(), manifest.purpose(), manifest.validation(),
                    manifest.estimatedInputTokens(), manifest.inputLimit());
            manifest.items().forEach(item -> System.out.printf(
                    "  source=%s revision=%s placement=%s%n",
                    item.sourceId(), item.revision(), item.placement()));
            manifest.transforms().forEach(change -> System.out.println("  " + change));
        }));
```

`contextPolicy(...)` replaces the whole policy. If you already customized it, retain your limits and estimator when adding the callback. Agents built from a shared Builder reuse the observer, so make it thread-safe and return quickly. In production, send this metadata to your application's observability system without doing slow work in the callback.

### Diagnose missing material

Start with `validation()` and the budget, then find the material by `sourceId()`.

| Read | Meaning |
| --- | --- |
| `callId()`, `purpose()`, `model()` | Identifies this model request preparation, its purpose, and model. `callId` is separate from session, turn, and run IDs |
| `estimatedInputTokens()`, `inputLimit()` | Estimated size of the entire input and its effective input limit, not provider usage or billing. `countingMethod()` and `exact()` describe the count |
| `items()` | Retained messages, tool schemas, and material metadata. For materials, use `sourceId`, `revision`, and `contentHash` to identify the source and version, and `placement` to check placement. Message and tool entries may have null revisions and placements |
| `transforms()` | Preparation actions, including `tool_result_offload`, `history_compaction`, budget omissions, and source failures |
| `validation()` | `passed`: preparation succeeded; `budget_exceeded`: insufficient budget; `invalid_tool_pairs`: malformed tool exchanges; `state_conflict` / `history_conflict`: state or history changed during preparation; `build_failed`: another build failure |

For example, the `format` block from the earlier `change-record` source has the ID `source/change-record/format`. If it appears in `items()` and validation passed, the material was included in the prepared request. Compare its revision or hash across requests to check which version was used. If the answer still ignores it, inspect the content and instructions themselves.

If the item is absent, check `transforms()`. `omitted_for_budget:source/change-record/format` means it was dropped for budget reasons: shorten it or adjust the budget or priority. `source_unavailable:source/change-record/:...` means a source configured with `OMIT` failed to load; check the source or its timeout. If neither appears, check whether the source returned an empty list, whether it was due to refresh, and whether this request purpose loads it.

An early build failure can leave the item list empty, both token figures at `-1`, and the counting method at `unavailable`. These indicate missing statistics. Inspect the accompanying exception instead of assuming all materials were omitted for budget reasons.

### Read live events and stored logs

If your application already consumes `streamEvents`, handle the `context_build` custom event in that same stream. There is no need to start another Agent call just to obtain a Manifest. This example shows a complete subscription; keep your existing handlers for text and tool events alongside it.

```java
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.context.ContextManifest;

RuntimeContext ctx = RuntimeContext.builder()
        .userId("alice").sessionId("export-fix-001").build();

try (HarnessAgent agent = agentBuilder.build()) {
    agent.streamEvents(new UserMessage("Continue investigating the export issue"), ctx)
            .doOnNext(event -> {
                if (event instanceof CustomEvent custom
                        && "context_build".equals(custom.getName())
                        && custom.getValue().get("context_manifest")
                                instanceof ContextManifest manifest) {
                    System.out.printf("session=%s call=%s validation=%s%n",
                            ctx.getSessionId(), manifest.callId(), manifest.validation());
                }
            })
            .blockLast();
}
```

`context_build` reports both successful and failed preparation, before a provider request. The type check above applies to live, in-process SDK events. After JSON storage or transport, read `context_manifest` as a JSON object.

The default native Thread journal stores this as `context/build`. Decode the record's payload with `SessionEvent.data()` and read its `event.value.context_manifest` object. Use `agent.threadJournal(ctx)` to inspect a past session and correlate the record with its session, turn, and run. See [Session operations, events, and recovery](/dev/en/docs/harness/session-log) for log access. A Manifest cannot replay full prompts or restore a session. Source IDs can contain filenames, so apply your application's access controls when exporting diagnostic records.

<span id="compaction-lifecycle-events" />

### Show compaction progress

A conversation summary is a model call of its own and can take as long as a reasoning step. `context_build` arrives only after it finishes, so an interface that waits for it cannot tell a long compaction from a stalled agent. Each compaction therefore announces itself in the same `streamEvents` stream as two custom events, both before the reply of the turn that triggered it:

- `context_compaction_started` — emitted once the trigger is met, before the memory flush and the summary call. Value: `compactionId`, `beforeMsgCount`, `beforeTokenCount`.
- `context_compaction_finished` — emitted when the compaction ends. Adds `status`: `completed`, `failed` (the summary model errored) or `cancelled` (the call was cancelled). A completed compaction also carries `afterMsgCount` and `afterTokenCount`.

```java
agent.streamEvents(request, ctx)
        .doOnNext(event -> {
            if (event instanceof CustomEvent custom) {
                switch (custom.getName()) {
                    case "context_compaction_started" ->
                            view.showStatus("Compacting conversation…");
                    case "context_compaction_finished" -> {
                        Map<String, Object> value = custom.getValue();
                        if ("completed".equals(value.get("status"))) {
                            Object after = value.get("afterMsgCount");
                            view.showStatus(after == null
                                    ? "Compacted " + value.get("beforeMsgCount") + " messages"
                                    : "Compacted " + value.get("beforeMsgCount")
                                            + " → " + after + " messages");
                        } else {
                            view.showStatus("Compaction " + value.get("status"));
                        }
                    }
                    default -> { }
                }
            }
        })
        .blockLast();
```

The events cover ordinary compaction, overflow recovery and compaction triggered directly from the compaction middleware, with or without native logging. Message counts exclude the System prefix, and token counts are net of the fixed input overhead (both under the configured estimator). `afterMsgCount`/`afterTokenCount` are absent when the estimator fails on a completed compaction. `completed` means the compaction computation ran to its end — the event may arrive before the journal has committed its records, so treat it as progress, not as durable confirmation. A summary-model timeout is reported as `failed`, not `cancelled`. `failed` only reports that this compaction attempt failed; on an ordinary summary failure the middleware can still continue reasoning with the original input. `cancelled` is emitted on the cancellation path and is intended for other subscribers or post-hoc inspection — the client that initiated the cancellation may never see it. Unknown event names should be ignored, as with any custom event.

<span id="related-pages" />

See [Workspace](/dev/en/docs/harness/workspace) for material loading, [Memory](/dev/en/docs/harness/memory) for durable knowledge, and [Plan mode](/dev/en/docs/harness/plan-mode) for planning state and tools.
