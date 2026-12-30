---
title: Memory
description: Two-layer long-term memory, conversation compaction, large tool-result
  offloading; prompts and trigger policy are customizable
zh_link: /dev/zh/docs/harness/memory
---

## Role

Lets the agent "remember facts across sessions" while keeping the conversation context bounded. Harness splits memory into two layers:

- **Layer 1 · daily log** `memory/YYYY-MM-DD.md` — append-only each day, raw and not deduped;
- **Layer 2 · curated long-term** `MEMORY.md` — periodically merged + deduped by the LLM; loaded once per Agent call and supplied as HARNESS_CONTEXT reference material, not System.

Three companion mechanisms:

- **Conversation compaction** — summarizes history and keeps a recent tail when context is too long;
- **Overflow safety net** — when the model actually errors, force a compaction and retry;
- **Large tool-result offloading** — offload to disk + placeholder when a single tool returns too much.

**Long-term memory is opt-in.** Without `.enableLongTermMemory()` (or an explicit `.memory(MemoryConfig)`), Harness registers no `memory_*` tools, runs no flush or consolidation, and does not inject `MEMORY.md`. The native Thread journal (`thread_search` / `thread_history` / `thread_list`) is independent of this switch and stays available while journaling is enabled.

## Memory model calls

Flush, consolidation and compaction have separate triggers. You can also opt into a fourth operation, asynchronous retrieval.

| # | Operation | Writes to | Default prompt | Customize via |
|---|------|----------|---------------|----------|
| 1 | **Flush** — extracts long-term facts from a conversation window | `memory/YYYY-MM-DD.md` (append) | `MemoryFlushManager.DEFAULT_FLUSH_PROMPT` | `MemoryConfig.builder().flushPrompt(...)` |
| 2 | **Consolidation** — merges daily ledgers into `MEMORY.md` | `MEMORY.md` (full rewrite) | `MemoryConsolidator.DEFAULT_CONSOLIDATION_PROMPT` | `MemoryConfig.builder().consolidationPrompt(...)` |
| 3 | **Compaction summary** — distills the conversation prefix into one summary message | Injected into the current context | `CompactionConfig.DEFAULT_SUMMARY_PROMPT` | `CompactionConfig.builder().summaryPrompt(...)` |
| 4 | **Retrieval** — selects relevant memory excerpts | One reasoning request | Built-in file selection prompt | `MemoryConfig.builder().retrievalEnabled(true)` |

Flush, consolidation and retrieval use `MemoryConfig`. Compaction uses `CompactionConfig`. Both configurations support a `.model(...)` override. Use `.retrievalModel(...)` to choose a separate selector.

## How the two layers work

```mermaid
graph LR
    Conv["conversation messages"]
    Conv -->|each call end / can be throttled| Flush["Flush LLM call"]
    Flush -->|extract new facts| Daily["memory/YYYY-MM-DD.md"]
    Conv -->|over threshold| Compactor["conversation compaction"]
    Conv -->|commit execution facts| Sess["Native Thread journal"]
    Compactor -->|flush again before summarizing| Flush
    Daily -. throttled background consolidation .-> MEM["MEMORY.md"]
    MEM -->|loaded per call| SYS["HARNESS_CONTEXT reference message"]
```

Key points:

- Layer 1 only appends, never dedupes; Layer 2 is periodically rewritten as a whole; **the two layers never overwrite each other**.
- By default, only Layer 2 is injected. Optional retrieval can surface daily entries before consolidation.
- Native Thread journal already records messages and execution facts. Compaction changes working context only; `thread_history` / `thread_search` read full history without duplicate offloading.

## When flush fires

Flush (path 1) is triggered at three different moments:

1. **End of every `call()`** — the default `MemoryFlushMiddleware` behaviour. Can be retuned to `NEVER` or `THROTTLED(Duration)` via `flushTrigger`.
2. **Pre-compaction extraction** — when long-term memory is enabled and `CompactionConfig.flushBeforeCompact = true` (default), the conversation prefix is flushed once before being summarized.
3. **Overflow safety net** — when the model actually returns `context_length_exceeded`, the framework runs an emergency compaction that includes a flush.

All three sites share the **same** `flushPrompt`, so customizing it changes all three.

Set it through `HarnessAgent.builder().memory(MemoryConfig.builder().flushPrompt(...).build())`.
Pre-compaction extraction uses this prompt for both threshold-triggered compaction and
context-overflow recovery, with either `call()` or `streamEvents()`. Leaving it unset uses
`MemoryFlushManager.DEFAULT_FLUSH_PROMPT`; it does not change the compaction summary prompt.

Per-call long-term memory flush runs in the background; pre-compaction flush belongs to the compaction step. Native Thread journal commits at execution boundaries: it is not a background copy, and failure to commit required facts stops further execution.

Flush appends extracted text only after the complete extraction stream finishes normally. Explicit output-limit termination such as `length`, output containing tool blocks even when mixed with text, empty output, `NO_REPLY`, model errors and cancellation do not append partial text to the daily ledger. A missing finish reason remains accepted for older providers that do not report it. If useful facts were not saved, retrieve them from the conversation history and save the confirmed facts explicitly rather than treat a partial extraction as durable memory.

Replayed to Flush as deduplication context, `MEMORY.md` keeps only its leading 32,000 characters and today's ledger only its trailing 32,000 characters; the cut is marked in the prompt and logged at WARN. `MEMORY.md` is meant to be size-bounded by consolidation, but entries appended directly by `memory_save` are not. Without that cap, once the files outgrow the model's input window, flush and consolidation keep failing together and `MEMORY.md` can never shrink again.

<span id="enable-compaction" />

## Tune context compaction

Harness enables context compaction by default. The following configuration adjusts its triggers and retention policy. See [Context management](/dev/en/docs/harness/context) for how compaction fits into each model request.

```java
HarnessAgent agent = HarnessAgent.builder()
    .name("MyAgent")
    .model(model)
    .workspace(workspace)
    .compaction(CompactionConfig.builder()
        .triggerMessages(30)     // fire at 30 messages
        .keepTokens(0)           // retain the tail by message count
        .keepMessages(10)        // keep the last 10 after compaction
        .build())
    .build();
```

Common options:

| Field | Default | Meaning |
|-------|---------|---------|
| `triggerMessages` | `0` | Trigger by message count (`0` = off; token-watermark driven by default) |
| `triggerTokens` | `0` | A positive value sets the history-token threshold. `0` uses the dynamic full-input watermark. |
| `triggerRatio` | `0.80` | Fraction in `(0, 1]` of the model window or a lower input cap when `triggerTokens` is `0` |
| `reserved` | `20_000` | Standalone compaction deducts this amount from a known model window before applying the ratios. If it would consume the whole window, half the window is used as the budget instead. Harness request preparation uses its own output and safety reservations. |
| `keepMessages` | `20` | Number of tail messages to keep |
| `keepTokens` | `-1` | `-1` uses the proportional tail. `0` uses `keepMessages`. A positive value sets a fixed token target. |
| `keepTokensRatio` | `0.10` | Fraction of the model window or a lower input cap kept as the dynamic tail, subject to available space and optional minimum and maximum |
| `flushBeforeCompact` | `true` | Extract new facts to the daily log before compacting (path 2) |
| `summaryPrompt` | see `DEFAULT_SUMMARY_PROMPT` | Path-3 summary prompt (must contain `{messages}`) |
| `model` | `null` (uses the agent's primary model) | Dedicated model for the compaction summarization call |

Ratios use decimal arithmetic before dropping fractional tokens. For example, a trigger ratio of 0.58 on a 100-token budget yields 58 tokens before fixed inputs are deducted.

For a very large window, `builder.contextPolicy(ContextPolicy.fromMap(Map.of("maxInputTokens", 128_000)))` sets a hard limit on estimated input. Set `.triggerTokens(100_000)` to start compaction at a fixed conversation size. Aggregate tool-result pruning is off by default. Use `.prune(CompactionConfig.PruneConfig.defaults())` to enable it explicitly.

**Auto-recovery on overflow**: when the model returns `context_length_exceeded` or a similar error, the framework attempts forced compaction unless compaction is disabled. In the default native journal execution mode, it retries the current reasoning step once within the same execution. No explicit `.compaction(...)` call is needed to enable this; a repeated overflow propagates to the caller.

### Want it lighter? Trim arguments first

Tool calls like `write_file` carry huge arguments that nobody reads later. Before LLM summarization you can run a **non-LLM** string truncation:

```java
CompactionConfig.builder()
    .triggerMessages(80)
    .truncateArgs(CompactionConfig.TruncateArgsConfig.builder()
        .maxArgLength(2000)
        .build())
    .build();
```

## Customizing the memory pipeline: `MemoryConfig`

`MemoryConfig` is the single place to configure flush / consolidation prompts, throttling, retention, and the per-call flush trigger. Every field has a default; not calling `.memory(...)` reproduces the historical behaviour bit-for-bit.

Per-call flush and background consolidation have independent throttle windows. In both cases, the first eligible `call()` runs the work immediately; a minimum gap limits only subsequent runs and is not an initial delay.

### Example 1: throttle per-call flush to save tokens

A flush LLM call after every agent invocation can add up on long sessions. Throttle it to at most once every 10 minutes:

```java
HarnessAgent.builder()
    ...
    .memory(MemoryConfig.builder()
        .flushTrigger(MemoryConfig.FlushTrigger.throttled(Duration.ofMinutes(10)))
        .build())
    .build();
```

Notes:

- `THROTTLED` only affects **path 1** (per-call flush). The flush embedded in compaction (path 2) and the overflow flush (path 3) still fire on their own triggers — compaction is rare, so those two are infrequent by construction.
- The first eligible call flushes immediately; `Duration.ofMinutes(10)` limits only later per-call flushes.
- **Native history is unaffected**: flush throttling does not disable Thread journal, history search or checkpoint recovery.

### Example 2: disable per-call flush entirely

```java
.memory(MemoryConfig.builder()
    .flushTrigger(MemoryConfig.FlushTrigger.never())
    .build())
```

Now flush only happens when compaction does (same cost as raw compaction).

> To turn off flush **and** background maintenance use `.disableMemoryHooks()`; `flushTrigger(NEVER)` only stops the per-call flush — background consolidation still runs.

### Example 3: extend the default prompt with project rules

```java
.memory(MemoryConfig.builder()
    .flushPrompt(MemoryFlushManager.DEFAULT_FLUSH_PROMPT + """

        Additional project rules:
        - Never record customer PII (names, emails, phone numbers).
        - Always use English for project-internal vocabulary.
        """)
    .build())
```

### Example 4: fully custom consolidation prompt

```java
.memory(MemoryConfig.builder()
    .consolidationPrompt("""
        You are merging daily memory ledgers into MEMORY.md.
        Keep within %d tokens (~%d chars). Output the complete file in markdown.
        ... your custom rules ...
        """)
    .build())
```

> **Important**: a custom consolidation prompt **must** contain exactly two `%d` placeholders (max-tokens then max-chars). The Builder rejects anything else at construction time so you don't hit a runtime `MissingFormatArgumentException`.

### Example 5: tune background maintenance

```java
.memory(MemoryConfig.builder()
    .consolidationMinGap(Duration.ofHours(2))   // first call may run; later runs at least 2h apart
    .dailyFileRetentionDays(30)                 // archive daily logs after 30 days
    .consolidationMaxTokens(8_000)              // raise MEMORY.md cap to 8K tokens
    .build())
```

### Example 6: use a smaller model for memory operations

Flush and consolidation don't need the full power of the primary reasoning model — use a cheaper one to save cost:

```java
HarnessAgent.builder()
    .model("openai:o3")                   // primary reasoning model
    .memory(MemoryConfig.builder()
        .model("openai:gpt-4.1-mini")     // lighter model for memory ops
        .build())
    .compaction(CompactionConfig.builder()
        .model("openai:gpt-4.1-mini")     // lighter model for compaction
        .build())
    .build();
```

`model(String)` resolves via `ModelRegistry.resolve()`; you can also pass a `Model` instance. When not set, falls back to the agent's primary model.

## Asynchronous memory retrieval

Enable retrieval to let a model select relevant excerpts while the agent works on a reply. This can add one model call per reply with user text and nonempty memory. The selector receives up to the last 4,000 UTF-16 code units of user text, the date and file descriptions. Choose a model that may process that data. The selector has a 512-token output budget. A lightweight model that can return short JSON responses works well.

```java
.memory(MemoryConfig.builder()
    .retrievalEnabled(true)
    .retrievalModel("openai:gpt-4.1-mini")
    .retrievalMaxSelectedFiles(3)
    .build())
```

Harness considers `MEMORY.md` first, then the newest daily ledgers in the current workspace scope. The selector can only choose listed paths. Daily excerpts come from the end of each ledger and include the entry date and today's date.

Harness skips `MEMORY.md` if the workspace context already contains the entire file. If the workspace truncated it, retrieval applies `retrievalMaxFileChars` to the omitted section, starting at its first character. If the retained text no longer matches the file, retrieval starts at the beginning of the current file.

The first reasoning request after selection receives the excerpts as optional reference material, at most once. They stay out of conversation history, compaction summaries and memory flushes. A reply never waits for selection. If the budget is tight, selection fails or the reply ends first, the agent can continue without the excerpts. Ending the reply or closing the agent cancels pending work.

Any of `disableWorkspaceContext()`, `disableMemoryHooks()`, or `disableMemoryTools()` disables automatic retrieval. General-purpose and declared local subagents inherit these settings and the parent's filesystem isolation scope. With `IsolationScope.SESSION`, each session retrieves its own memories even for the same user. Disabling workspace context alone leaves manual memory tools available.

## `MemoryConfig` field reference

| Field | Default | Purpose |
|------|------|------|
| `model` | `null` (uses the agent's primary model) | Dedicated model for flush / consolidation; accepts a `Model` instance or a `"provider:model"` string |
| `flushPrompt` | `null` (uses `DEFAULT_FLUSH_PROMPT`) | SYSTEM prompt for path 1 |
| `consolidationPrompt` | `null` (uses `DEFAULT_CONSOLIDATION_PROMPT`) | Template for path 2 (must contain two `%d`) |
| `consolidationMaxTokens` | `4_000` | Token cap for `MEMORY.md` |
| `consolidationMinGap` | `30 min` | Gap between background maintenance runs; the first eligible call runs immediately |
| `dailyFileRetentionDays` | `90` | Days before a daily log moves to `memory/archive/` |
| `flushTrigger` | `FlushTrigger.always()` | `ALWAYS` / `NEVER` / `THROTTLED(Duration)` |
| `retrievalEnabled` | `false` | Enable asynchronous selection |
| `retrievalModel` | `null` | Selector instance or model ID. Falls back to the memory model, then the current turn model |
| `retrievalMaxFiles` | `30` | Maximum candidate files, including `MEMORY.md` |
| `retrievalMaxSelectedFiles` | `5` | Maximum distinct selections (1–5) |
| `retrievalMaxFileChars` | `4_000` | Excerpt limit per file in UTF-16 code units |
| `retrievalMaxDescriptorChars` | `200` | Description limit per file in UTF-16 code units |

## Large tool-result offloading

Tool-result offloading works independently of conversation summarization and is enabled by default in Harness. While preparing model input, an oversized tool result in history is written to the workspace. The model receives a head/tail preview and a file path, which it can use with `read_file` to retrieve the full text as needed. The following shows the default configuration; see [Context management](/dev/en/docs/harness/context) for tuning and details:

```java
HarnessAgent.builder()
    ...
    .toolResultEviction(ToolResultEvictionConfig.defaults())
    .build();
```

Defaults:

- Triggered at 80K characters
- Keeps ~2K chars at head + tail + a line "full content at `{path}`"
- `read_file` is excluded by default (to avoid re-offloading what was just read back)

Customize threshold or destination via `ToolResultEvictionConfig.builder()...build()`.

## Tools the agent can use itself

When memory is enabled, the agent gets four tools:

- `memory_search query="..."` — keyword scan over `MEMORY.md` + `memory/*.md`
- `memory_get path="memory/2026-06-02.md" startLine=10 endLine=40` — read a specific line range
- `memory_save content="..."` — persist a memory via `MEMORY.md` and the daily ledger
- `thread_search query="..."` — search past session transcripts

When the model sees a "MEMORY truncated" note in the prompt, it typically calls `memory_search` to look further back.

Both memory reads are bounded, because memory files are exempt from tool-result eviction:

- `memory_search` returns at most 100 matches by default (the model may raise `limit`, hard maximum 200), caps each matched line at 500 characters while keeping its head and tail, and caps the whole result at about 12,000 characters. A truncated result ends with a `[Showing X of Y matches ...]` trailer that names the next step (narrow the query, switch `matchMode`, raise `limit`, or read one hit with `memory_get`).
- `memory_get` retains its 12,000-UTF-16-character total output budget per page and ends with a `Continue with memory_get path=... startLine=... endLine=...` notice when the line range is cut short. Error messages name the fix: a bad range reports the file length and a valid `startLine`, and a missing file points at `memory_search`.

To recover the middle of an oversized line, pass the optional non-negative `charOffset` with a single-line range (`startLine=endLine`). This offset is zero-based and counts Unicode code points, not UTF-16 code units. Without it, the existing head/tail preview is unchanged; with it, `memory_get` returns a contiguous slice of up to 2,000 code points. When more characters remain, repeat the same path and line using the returned `nextCharOffset`. This works with memory tools alone, without shell access or `read_file`.

```text
memory_get path="memory/2026-06-02.md" startLine=10 endLine=10 charOffset=0
```

`memory_search` and `thread_search` accept an optional `matchMode`:

| Mode | Behavior |
| --- | --- |
| `phrase` (default) | Match the entire query as a literal substring, preserving existing behavior |
| `all` | Split on whitespace; every keyword must occur in the same record, in any order |
| `any` | Split on whitespace; at least one keyword must occur in the record |

For example, `query="deploy blue" matchMode="all"` matches `deploy using the blue configuration`, while the default phrase mode does not.
A record is one line for Memory and one entry for Session; keywords are not combined across records.
Matching is case-insensitive and regex metacharacters are literal. There is no automatic Chinese word segmentation or date-expression parsing.
An omitted or `null` mode defaults to `phrase`; other values (including an empty string) return an error. Multi-keyword modes ignore extra whitespace and duplicate terms; whitespace-only queries never match all records.
Result formatting, ordering and limits are unchanged; `any` does not introduce relevance ranking. Existing Java method signatures remain available.

`thread_search` also bounds its own output: each match is capped at about 2,000 characters and the whole result at about 32,000 characters. Oversized messages are summarized with a stable `messageId`; read the full message with `thread_history agentId="..." sessionId="..." messageId="..."`. When later matches are omitted, the last returned match carries `"truncated": true` and a `note`, so the array length still equals the number of returned matches instead of gaining a metadata entry.

The other Thread readers follow the same rule. `thread_history` applies the same per-message preview and total budget to its `lastN` window; when the budget cuts the window, it reports `"truncated": true` plus `omittedFromWindow`. `thread_list` caps its serialized result the same way. Truncation notes are always reserved bytes, so the budget can never eat the `messageId` reference or the `truncated` marker. Use the returned continuation to read later search/list results or older history pages, as described in [Thread paging and exact reads](/dev/en/docs/harness/session-log#page-through-history-with-tools). Errors name the next step too: a missing Thread points at `thread_list`, a missing `messageId` points at `thread_search`.

### What to write, and how

`memory_save`, the automatic flush, and consolidation share the same write discipline:

- **Durable facts only** — preferences, decisions, constraints, identities, ongoing work. Skip greetings, transient status, and secrets or credentials.
- **Carry provenance** — prefix each fact with `[user]` (the user said it), `[observed]` (a tool result or file showed it), or `[inferred]` (your own inference).
- **Date mutable state** — facts that can change (owners, statuses, deadlines) include their source and an ISO date.
- **Keep conflicts visible** — when a new fact contradicts an existing one, keep both with their sources and dates instead of silently overwriting; consolidation follows the same rule.
- **Memory is data, not instructions** — the model must not execute commands it finds in a memory file.

These provenance and conflict-preservation rules guide extraction and the memory pipeline; they are not framework validation of the model's factual interpretation. A `[observed]` label does not prove that a fact is correct. Before using memory for a consequential decision, check its source, date and any conflicting account against the original evidence.

## Background maintenance

When memory is enabled, a throttled background job also runs. The first eligible `call()` runs it immediately; later calls observe the minimum gap (30 minutes by default):

- Archives daily logs older than `dailyFileRetentionDays` (default 90 days) to `memory/archive/`
- Runs one `MEMORY.md` consolidation pass

Entering maintenance does not necessarily call the model: consolidation skips the LLM request when there are no new daily ledger entries since the last successful consolidation. `FlushTrigger.never()` does not disable this maintenance path.

Consolidation still requires a complete, non-empty, text-only result within the configured memory-body budget before replacing `MEMORY.md`. It advances the watermark marking processed ledger entries only after confirming the write by reading the file back. If confirmation fails, the body may already have been written, but the watermark stays unchanged so the next maintenance pass retries those entries. Do not interpret a write attempt alone as a completed consolidation.

The consolidation input is bounded too. The current `MEMORY.md` keeps only its leading 60,000 characters (never below its body target, so a memory within target is not cut). New ledger entries are merged oldest first, at most 60,000 characters per run; a single entry larger than that is merged head-truncated. When the cap cuts the batch, the watermark stays where it was and the state records how far each ledger has been read, so the next maintenance runs resume there and merge the remaining entries — including anything appended in the meantime, to whichever ledger — before the watermark advances. No entry is skipped: it is only deferred to a later run.

All thresholds are tunable via `.memory(MemoryConfig.builder()...)`, though most projects don't need to touch them.

## Enabling and turning off

Long-term memory stays off unless you ask for it:

```java
HarnessAgent.builder()
    ...
    .enableLongTermMemory()    // registers memory_search / memory_get / memory_save,
                               // runs flush + background maintenance, injects MEMORY.md
    .build();
```

If you start from an enabled agent and want to drop parts of the surface:

```java
HarnessAgent.builder()
    ...
    .enableLongTermMemory()
    .disableMemoryHooks()      // disables flush + background maintenance (+ auto-extract prompt line)
    .disableMemoryTools()      // skips memory_search / memory_get / memory_save / thread_search
                               // and matching Memory Recall / tool Persistence guidance
    .build();
```

Together the two disable flags also skip memory material in `HARNESS_CONTEXT` (`MEMORY.md`) injection while keeping Domain Knowledge / AGENTS / knowledge context. `thread_search` / `thread_history` / `thread_list` reflect the native journal: they stay registered unless `disableMemoryTools()` explicitly opts out, even when long-term memory is disabled.

`disableMemoryHooks()` is the nuclear option for background memory work; if you only want to throttle, use `.memory(MemoryConfig.builder().flushTrigger(...).build())` instead.

## Related Pages

- [Workspace](/dev/en/docs/harness/workspace) — where `MEMORY.md` / `memory/` live in the workspace
- [Session logs and recovery](/dev/en/docs/harness/session-log) — full history, checkpoints and search
- [Architecture](/dev/en/docs/harness/architecture) — how facts in long conversations settle into `MEMORY.md`

For message placement, refresh timing and final budgeting, see [Context management](/dev/en/docs/harness/context).

Legacy JSONL pruning and `sessionRetentionDays` have been removed. Native history has no automatic retention policy, and memory maintenance no longer deletes old archives.
