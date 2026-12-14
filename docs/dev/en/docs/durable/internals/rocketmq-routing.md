---
title: "RocketMQ and LiteTopic routing"
description: "Separate ready dispatch, control hints, and tool transport. Trace acknowledgments, redelivery, and repair after a failure."
zh_link: /dev/zh/docs/durable/internals/rocketmq-routing
---

A tool command has been consumed but its Turn is still waiting. To investigate, distinguish three responsibilities. **Turn scheduling lets an instance attempt takeover, tool transport delivers operations to Hands, and persistent storage records actual progress.**

You can enable just the tool channel or use `RocketMqTurnScheduler` for Turn scheduling independently. The lighter `RocketMqWakeups` sends Session change hints and retains [default scanning](/dev/en/docs/durable/internals/turn-scheduling). The diagram combines message scheduling with separate Hands and omits control messages.

```mermaid
flowchart TB
    API["Application API"] -->|"Save Turn"| DB[("Durable backend")]
    DB -->|"Ready records"| S["Turn scheduler"]
    S -->|"turn-ready"| B["Eligible Brain"]
    B -->|"Claim and commit"| DB
    B -->|"hands-commands"| H["Hands Worker pool"]
    H <-->|"Accept and record jobs"| L[("Execution ledger")]
    H -->|"hands-updates"| R["Brain result consumer"]
    R -->|"Store result and update readiness"| DB
```

## Why ready messages and tool messages use different routes

Consider the default MQ namespace `durable` and executor route `hands`. The parent Topic selects the channel. LITE messages also carry a LiteTopic for a Session, Thread, execution, or specific recipient within that channel. The message Key verifies payload identity. One set of parent Topics can serve many Sessions without provisioning a Topic for each one.

| Topic | Type and subscription | LiteTopic scope | Message Key |
| --- | --- | --- | --- |
| `durable-turn-ready` | NORMAL, shared | None. An eligible runner can attempt a claim | `dispatch.id()` derived from Thread, Turn, and dispatch generation |
| `durable-turn-signal` | LITE, wildcard | Target Thread | Route value for ordinary changes and `thread-ready`, child Turn ID for `thread-result` |
| `durable-turn-owner` | LITE, explicit | Brain `runnerId` or a model route | Instance route for control hints, model call `wakeKey()` for `model-ready` |
| `durable-hands-commands` | LITE, wildcard | Session | `batchId` for a batch of execution requests |
| `durable-hands-controls` | LITE, wildcard | Session | Cancellation `commandId` |
| `durable-hands-updates` | LITE, wildcard | `executionId` within a Session | First `eventId` in the batch |

`RocketMqLiteRouting` prefixes each field with its UTF-8 byte length, concatenates the fields, and hashes the result. A Session route uses the business namespace and Session ID. A Thread or execution route adds its corresponding ID. An instance route uses the fixed prefix `turn-owner` and the `runnerId`. Consumers validate both route and Key against the payload. Use the identities in the table for correlation. A plain Session ID will not match the LiteTopic.

An ordinary change hint can refresh local observers. A `thread-result` message delivers a child outcome notification to its parent Thread. Controls such as pause and cancel can also notify the executing instance directly for an early check. Lease renewal reads control changes even if that hint is lost. The backend lease governs execution rights.

## What wakes a waiting Turn

- **Remote tools and cancellation.** After dispatch, Brain waits for Hands updates. For each dispatched operation it cancels, Brain persists the cancellation and wait marker together, then attempts delivery immediately. Once all outstanding operations have a staged cancellation and can report results, the Turn stays in `CANCELLING` until the last terminal update wakes it. A receipt, `RUNNING`, or `UNKNOWN` cannot settle the Turn. An operation that already succeeded keeps its result.
- **Synchronous delegation.** Enqueuing a child Thread triggers dispatch. The parent can release its lease until `thread-result` triggers delivery. Detached jobs follow their completion notification and wait settings.
- **Separate model execution.** The model route hashes `model-worker` and the route name, separately from Brain instance routes. A `model-ready` hint carries only the call identity. The Worker claims the original request from the ledger. After completion, `thread-ready` prompts a Brain to check the schedule of that Thread alone. In-process inference uses neither message.

Providers that require polling still need status checks. Timers and due indexes cover expired leases, timeouts, failed sends, and lost notifications.

## What each acknowledgment means

| Observed event | What is established | What can still be pending |
| --- | --- | --- |
| Broker accepts the tool command | Transport has the message | Hands acceptance and execution |
| Hands acknowledges a valid command | The execution ledger records it and can recognize duplicates | Job completion or an outcome requiring verification |
| Brain has saved a terminal tool result | The original call can retrieve its result | Application to Agent context |
| A `turn-ready` delivery is acknowledged | Ownership has been durably handed off, or storage found a stale dispatch, no work, or a wait | Inference, tools, and Turn completion after a valid claim |

For example, a Brain can crash just after claiming an already acknowledged delivery. The lease deadline remains in storage and the scheduler can dispatch again after expiry. If a process saves a ready record but exits before publishing, the scheduler checks `pendingDispatches` and repairs missed publication. A reservation window limits repeated publication. Old deliveries still undergo a `generation` check. Pending child outcomes have a separate `pendingThreadResults` repair path.

## Duplicate and out-of-order delivery

**A cancellation arrives before its command.** Commands and controls use separate Topics. A shared Session route does not establish ordering across channels. Hands records cancellation against the execution identity so a late command cannot restart a cancelled operation. Different Workers may receive messages for the same Session and need a shared ledger.

**Execution updates arrive twice or out of order.** Each `ExecutionUpdates` batch contains contiguous events for a single execution. The receiver deduplicates by execution record and holds early updates until the sequence gap closes. Hands can republish a saved result if publication remains unconfirmed. If the Broker accepted it but downstream consumption keeps failing, check the updates group, backlog, and dead letters.

**An external change takes effect before the Worker saves its result.** Message deduplication identifies the original execution. You still need a business idempotency key, job handle, or query API to [verify the outcome](/dev/en/docs/durable/internals/tool-recovery). Submitting a fresh Turn can create a new execution identity.

## Check configured channels

Use `io.agentscope.extensions.durable.rocketmq.RocketMqTopology` and `java.util.List` to list both sets of subscriptions. Substitute your namespace and executor name to inspect Topic types, group names, and subscription modes. These methods describe configuration without provisioning Broker resources.

```java
var turns = RocketMqTopology.turns("durable");
var hands = RocketMqTopology.route("durable", "hands");
for (var group : List.of(turns.subscriptions(), hands.subscriptions())) {
    for (var sub : group) {
        System.out.printf("%s %s %s %s%n",
                sub.topic(), sub.consumerGroup(), sub.type(), sub.mode());
    }
}
```

Give deployments with independent databases separate MQ namespaces. Use distinct executor routes for Worker pools with different permissions or network access. See the [deployment reference](/dev/en/docs/durable/deployment/sse-and-mq) for provisioning, access settings, and scheduler statistics.
