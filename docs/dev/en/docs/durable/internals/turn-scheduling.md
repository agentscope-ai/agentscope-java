---
title: "Turn scheduling and takeover"
description: "Follow a persistent wait through the ready index, database scans, message dispatch, and recovery after a lease expires."
zh_link: /dev/zh/docs/durable/internals/turn-scheduling
---

A refund tool requests a bank receipt with a four-hour deadline. Its instance exits immediately. A callback may reach another server, or the deadline may pass without any callback. Who remembers to check?

**The Turn stores its wait conditions. The backend uses them to calculate when another attempt is allowed.** The runtime scheduler discovers due work. A replacement process can recover that decision even after the original thread, timer, or SSE connection is gone.

## How the backend determines readiness

When a Thread changes, `TransactionalSessionBackend` checks its head Turn and updates the ready index. The diagram follows a signal wait, omitting branches such as cancellation and tool verification.

```mermaid
flowchart TD
    S["Commit a signal key<br/>and deadline"] --> I["Update the ready index"]
    R["Callback posts a matching signal"] --> I
    I -->|"Due or input available"| D["Discover a candidate Thread"]
    I -->|"Still waiting"| T["Keep the deadline"]
    T -->|"Deadline passes"| D
    D --> C{"Head, lease and conditions valid?"}
    C -->|"Yes"| A["Claim the Turn and check progress"]
    C -->|"No"| W["Skip this claim and use current state"]
```

The signal key and deadline are structured fields of `WaitCondition`. The scheduler need not parse a tool's private checkpoint or run its Java logic. With `DurableTool.await("verify", id, "x.refund.R42", deadline)`, the tool reads the receipt, checks the refund ID, or queries the bank only when it enters `verify`.

| Head Turn condition | When another attempt is allowed |
| --- | --- |
| New request reaches the head | Immediately. Later Turns wait until the head settles |
| Valid lease | Other instances wait for release or expiry. Renewal postpones takeover |
| Signal wait with no deadline | A matching input must be available, unconsumed, and still valid. The tool need not run periodically |
| Signal wait with a deadline | An early matching signal updates readiness. Otherwise the deadline determines when to check |
| Event-driven external tool | Wait for the execution channel to deliver a result. Polling executors check the original job on a schedule |
| Retry backoff | Wait for the recorded `retryAt`. Restarting preserves the failure count |
| User pause | `PAUSED` suspends normal execution until explicit resume, even if results arrive |

Several constraints can coexist. A callback can satisfy a signal wait while a valid lease, pause, or retry delay still prevents execution. A due time allows **an attempt to claim**. Capacity, storage latency, and scheduling determine the actual start time.

## How the runtime discovers ready Turns

### Default scanning and change notifications

After `runtime.start()`, execution instances periodically query the backend for ready Threads matching their registered definitions. The default `pollInterval` is 100 milliseconds. Each scan first tries to deliver outstanding child results, then claims work when there is capacity. The backend indexes work by definition and due time so the scan can skip loading conversation histories.

If the backend provides `Wakeups`, a commit can prompt an earlier check of a particular Session. `Wakeups.local()` only reaches in-process listeners. A different process sharing the database can still discover work on its next scan. The client Session event stream has its own cursor and reconnection protocol. Closing the stream leaves scheduling active.

### RocketMQ dispatch

With `RocketMqTurnScheduler`, the runtime delegates discovery to the scheduler and stops its regular scan. The backend stores dispatch identity and due time. The scheduler can publish immediately or schedule a future check for a known deadline. It also checks pending dispatches and outstanding child results to repair missed timers, failed delivery, and publisher exits.

The consumer validates the Thread, Turn, and dispatch generation, then attempts to claim in storage. A stale message cannot restart a completed task. Configuring only `RocketMqWakeups` or using MQ solely for tool commands keeps default scanning active. See [RocketMQ and LiteTopic routing](/dev/en/docs/durable/internals/rocketmq-routing).

## How the interruption point affects recovery

| Interruption | What drives the next action | Recovery point |
| --- | --- | --- |
| Submission committed before claim | Due scan, change hint, or valid dispatch | Original Turn input |
| Owner stops renewing after claim | Lease expiry remains discoverable through the scheduler | Advance the lease epoch, account for an abandoned Run, then read committed progress |
| Instance exits while waiting for approval | Reviewer calls `respond` on the original interaction | Reschedule after the decision is saved. Restarting alone cannot approve a request |
| An answer or tool result is saved but unapplied | The commit updates readiness and the scheduler discovers the original Turn | Deliver the saved result to its call and continue inference |
| A follow-up is queued when the prior Turn finishes | Terminal commit advances the queue and updates scheduling | The next Turn uses its own input and the same Thread context |

Each claim requires a fresh state check. The runtime may only verify an external operation, advance one tool phase, or handle cancellation before releasing its lease. **Only another Agent invocation creates a new Run.** A dispatch, a lease, and a model call can have different counts.

## Diagnose stalled work

```java
var progress = turn.progress();
System.out.println(progress.turn().status());
System.out.println(progress.leaseHeld());
for (var blocker : progress.blockers()) {
    System.out.println(blocker.kind() + " " + blocker.targetId() + " " + blocker.readyAt());
}
```

Look for blockers such as `QUEUE_HEAD`, `APPROVAL`, `SIGNAL`, `MODEL_REPLY`, or `RETRY_BACKOFF`. An open-ended approval can have a null `readyAt`. When conditions are met but progress stalls, check whether a compatible instance has called `start()`, whether it has spare capacity, and whether the previous lease is still valid.

`runtime.schedulingStatistics()` reports scans and claims by source on the current instance, including database, Session hints, and MQ. In MQ deployments, inspect `scheduler.statistics()` for repairs and failures. For failed execution, check `turn.status().recovery()`. Repeated losses of unfinished Runs also have a limit to prevent endless takeover. See [Interruptions and recovery](/dev/en/docs/durable/features/interruption-recovery).
