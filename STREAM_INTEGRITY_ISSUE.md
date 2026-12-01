# Issue 标题（直接粘贴）

[Bug]: Streaming response terminated without `[DONE]`/`finish_reason` is silently accepted as a complete answer

# Issue 正文（直接粘贴）

## Environment

- AgentScope-Java: `main @ 2f0da9708` (2.1.0-SNAPSHOT)
- Model path: `agentscope-extensions-model-openai` (`OpenAIChatModel`) against an
  OpenAI-compatible endpoint behind an LLM gateway (multi-tenant production deployment)
- JDK 17, streaming (`stream=true`) throughout

## Describe the bug

When a streaming chat completion is **cut mid-generation** — the gateway or provider
closes the connection early, so the SSE stream simply ends **without the `[DONE]`
sentinel and without any chunk carrying `finish_reason`** — the entire stack treats the
partial content as a **normal, successful completion**:

- no error is raised anywhere,
- no WARN/ERROR is logged,
- the retry machinery never engages,
- the truncated text is persisted as a complete assistant turn and delivered to the user
  as if the model had finished normally.

In production (multi-tenant gateway) this surfaces as **users receiving silently
truncated answers**. Because nothing fails, it cannot be distinguished from a model that
"just said less" — neither by ops dashboards nor by the conversation history.

### Root-cause chain (current `main`)

**1. Transport: a clean server-side FIN is a *normal* completion.**
`JdkHttpTransport.processStreamResponse` parses the body via blocking line reads:

```java
// agentscope-core/src/main/java/io/agentscope/core/model/transport/JdkHttpTransport.java
return Flux.fromStream(reader.lines())   // server closes mid-stream → reader ends
                                        // → Flux completes NORMALLY, no error
```

A server that closes the connection mid-SSE produces `onComplete`, not `onError`.
Read-timeout configuration does not help: it only fires on *silence*, not on a clean
FIN.

**2. `OpenAIClient`: `[DONE]` is consumed but never *checked*.**

```java
// agentscope-extensions-model-openai/.../OpenAIClient.java
return transport.stream(httpRequest)
        .takeWhile(data -> !SSE_DONE_MARKER.equals(data))   // completes ON [DONE],
                                                            // but a stream that ENDS
                                                            // without it also just completes
        .<OpenAIResponse>handle((data, sink) -> {
                OpenAIResponse response = parseStreamData(data);
                ...
                sink.next(response);
                // no finish_reason tracking, no completeness check
        })
```

`takeWhile` guarantees the Flux completes *when* `[DONE]` arrives, but nothing verifies
that it (or a `finish_reason` chunk) **ever did**. Per the OpenAI streaming spec, the
`[DONE]` sentinel is mandatory, and the final chunk always carries `finish_reason` —
their joint absence means the response did not finish.

**3. `ModelUtils.applyTimeoutAndRetry`: the emission guard only governs errors that
*are* raised.** The #3058 guard correctly skips retrying after visible content was
emitted (preventing duplicated content) — but in this scenario no error is ever raised,
so the guard is never consulted.

**4. `ReasoningContext` / `ReActAgent`: partial accumulation is final.** The reasoning
accumulator builds the final assistant message from whatever chunks arrived; a message
with real (partial) content is a perfectly "successful" result, so the run finishes
normally and the turn is persisted.

### Minimal reproduction (mock SSE)

```
data: {"object":"chat.completion.chunk","choices":[{"delta":{"role":"assistant","content":"Here is the first part of the an"},"finish_reason":null}]}

data: {"object":"chat.completion.chunk","choices":[{"delta":{"content":"swer, and the second part incl"},"finish_reason":null}]}

<server closes the connection — no finish_reason chunk, no data: [DONE]>
```

Result on current `main`: the assistant turn ends with "…the second part incl" as a
**complete** answer — `finish_reason == null`, no log, no retry, no error event.

## How we hit it

Multi-tenant production deployment, every tenant's agent behind a shared OpenAI-compatible
gateway. During a gateway rolling-redeploy / connection-recycling window, mid-generation
SSE connections were closed cleanly. The framework accepted each truncated stream as a
complete answer; end users received cut-off replies, and because the turn persisted
normally, the failure was invisible to monitoring. We only traced it by diffing response
lengths against direct-to-provider calls.

We are aware the *frequency* of this depends on gateway behavior (idle timeouts, deploys,
load balancing) — but we could find **no configuration path in the framework** that makes
a completion-signal-less stream surface as anything other than success. That is the gap
this issue reports.

## Related but distinct (please see before closing as duplicate)

- **#2962 / #2968** — the *empty* variant: a `[DONE]`-only / zero-content stream ends as
  silent success. Same family ("no completeness check"), opposite symptom: ours has
  *partial content*, so `buildFinalMessage()` returns a real message and none of the
  empty-response paths trigger. #2968's fail-empty check would not fire here.
- **#2478 / #2479 / #3057 / #3058** — retry *duplication* safety: those govern retries
  **after an error is raised**. In this scenario no error is raised at all; #3058's
  emission guard is never consulted.
- **#2648 / #2649** — `finish_reason=length` truncation: the provider *confirms*
  completion with an explicit reason. Here the provider never confirms anything.
- **#2750 / #2755** — empty *final* response retry (thinking-only turns).

## Suggested direction (we run this in production)

We fixed this in production and are happy to upstream it. Sketch:

1. **Detect.** `OpenAIClient` tracks whether either completion signal was seen
   (`[DONE]` sentinel or any chunk carrying `finish_reason`); if the stream completes
   with neither, error with a typed exception (e.g. `IncompleteStreamException`)
   implementing a small capability interface (`PartialStreamContent`) that says
   "content may already be downstream".

```java
.concatWith(Flux.defer(() -> sawCompletionSignal.get()
        ? Flux.empty()
        : Flux.error(new IncompleteStreamException(
                "streaming response ended without [DONE] or finish_reason chunk; "
                + "response is likely truncated", emittedChunks > 0, emittedChunks))))
```

2. **Keep generic retry away from it.** `ModelUtils`'s default `retryOn` excludes
   `PartialStreamContent` — a blind flux-level resubscription would duplicate the
   already-delivered chunks (composes with #3058's emission guard rather than
   replacing it).

3. **Retry safely at the reasoning layer.** `ReActAgent` retries such a model call
   **once** after `ReasoningContext.resetStreamState()` (text/thinking/tool-call
   accumulators, chunk history, metadata), so the retried attempt's content *replaces*
   the aborted attempt's partial content instead of concatenating. Each attempt gets a
   fresh `replyId`; `ModelCallStartEvent` carries an `attempt` number and
   `ModelCallEndEvent` exposes the provider `finishReason`, so downstream consumers can
   drop the aborted attempt's partial content instead of duplicating it.

4. **Observability.** Surfacing `finishReason` on `ModelCallEndEvent` also gives
   consumers a general "provider did not confirm completion" signal (`null` =
   unconfirmed) even on deployments where throwing is undesired.

Scope note: the DashScope client appears to have the same structural gap
(`finishReason` exists in the DTOs but is never used as a completion signal) — worth
aligning whatever approach is chosen.

One compatibility consideration: an OpenAI-compatible server that (non-compliantly)
never sends `[DONE]` *nor* `finish_reason` even on success would start failing under a
strict check. If that is a concern, the strictness could be configurable — we'd defer
to maintainers on the default.

## Checklist

- [x] Could not find an existing open issue for this exact behavior (searched
      `finish_reason`, `[DONE]`, `truncated`, `stream closed`; nearest ones listed above)
