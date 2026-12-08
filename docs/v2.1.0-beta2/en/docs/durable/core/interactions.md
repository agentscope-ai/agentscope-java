---
title: "Approvals, external input and waits"
description: "Answer an approval or provide a manual tool result to the original Turn across restarts."
zh_link: /v2.1.0-beta2/zh/docs/durable/core/interactions
---

An Agent can release its current invocation while waiting for a human decision or a tool result supplied by a client. Durable retains the Turn, interaction ID and waiting condition. An authorized API host can accept the answer even if the original page or Brain process has closed.

| Waiting for | Application action | When execution continues |
| --- | --- | --- |
| A permission decision | Show confirmations from `turn.pendingInteractions()`, authorize the caller for that action and pass their boolean answer to `respond`. | Brain applies the accepted allow or deny decision. |
| A manual tool result | Use `turn.respondTool(requestId, interactionId, result)` with a `ToolResponse` carrying content and its error flag. | A matching result satisfies the wait. Automatic Hands tools report through the executor. |
| An application event or deadline | A custom adapter commits a `WaitCondition` with a key and absolute deadline in milliseconds. The application sends the agreed JSON with `turn.signal(requestId, "x.order.ready", value)`. | A matching signal or the configured deadline wakes the adapter to handle the outcome. |

## Answer an approval in an authorized handler

Use the `interactionId` selected by the user, a `responseRequestId` identifying this answer, and the user's actual `approved` decision. Authorize the caller for this Session, Turn and operation before submitting it. For a refund requiring confirmation, configure an `ASK` permission rule on the native Agent. [Permission system](/v2.1.0-beta2/en/docs/building-blocks/permission-system)

```java
var pending = turn.pendingInteractions();
var approval = pending.stream()
        .filter(item -> item.id().equals(interactionId) && !item.automatic()
                && "confirmation".equals(item.kind()))
        .findFirst().orElseThrow();
turn.respond(responseRequestId, approval.id(), approved);
```

If the receipt is lost, repeat the same answer with the same request ID. The receipt confirms admission. Use `interaction.resolved` and subsequent Turn state to update the UI. An explicitly paused Turn retains the answer and still requires a resume at the observed revision. [Turn controls](/v2.1.0-beta2/en/docs/durable/core/turn-controls)
