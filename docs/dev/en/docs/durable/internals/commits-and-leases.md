---
title: "Atomic commits and leases"
description: "Learn how a Thread saves progress, fences stale writers, and defines the limits of a database transaction."
zh_link: /dev/zh/docs/durable/internals/commits-and-leases
---

Two processes can work on the same Turn in succession. If instance A loses its database connection, B takes over, and A returns with an old model response, whose result can take effect?

**A lease determines who may advance a Turn. A commit determines what the next owner can observe.** This page follows the guarantees of `TransactionalSessionBackend`.

## How state is partitioned

A `SessionKey` combines a namespace and Session ID. Adding a `threadId` gives a `ThreadKey`. A Session manages its directory, main Thread, and member Thread lifecycles. Each Thread has a definition binding, ordered Turn queue, lease, native journal, checkpoints, and event sequence.

The same Thread can accept more requests at any time. Only the Turn at the head of its queue can acquire execution rights. Different Threads can advance independently, and several tools can run in parallel within one Turn. The backend uses a directory transaction for coordinated operations such as creating a child Thread, accepting its Turn, and recording the parent relationship.

| Backend | Storage layout | Requirements for takeover |
| --- | --- | --- |
| `LocalBackend.open(directory)` | SQLite records in `durable.db` and typically large objects in `objects/`. On Windows new objects go into SQLite | Preserve the entire directory for single-host restarts |
| `PostgresBackend` | PostgreSQL stores records and, by default, object content. An external `ObjectStore` is optional | Use the same database, schema, and configured object store |
| Custom backend | `RecordStore` provides transactions and a due-work index. `ObjectStore` holds referenced content | All replicas must resolve existing references and enforce the same concurrency and commit rules |

With a separate object store, the backend can upload an object before committing its reference. Readers discover content through committed references. A database transaction controls when the reference becomes visible. It cannot undo an external upload. Back up reachable objects along with the records. The reference backends reject incompatible legacy storage formats. Test reading and recovery on a copy before upgrading.

The SQLite and PostgreSQL stores support bounded reverse scans. Use `RecordStore.keysBefore` for scope keys, or `Transaction.keysBefore` and `Transaction.partsBefore` within a scope. Pass `null` for the first page, then pass the last key of each page as the exclusive cursor. Keys with the given prefix are returned in descending UTF-8 byte order, not by modification time. Custom stores can keep forward scans only; reverse scans then throw `UnsupportedOperationException`.

## What a commit saves

A refund tool has a bank reference and needs to wait for a receipt. Saving the reference alone would lose the wake condition. Updating a progress label alone would lose the next action. The phase handler submits the related changes together.

| Part of the commit | Example for this wait |
| --- | --- |
| Tool phase | Reenter the original call at `verify` with refund ID `R42` in its private checkpoint |
| Application state | Write `WAITING_BANK` to `latestRefund` with the revision read for that key |
| Result application | Record that the parent consumed the result of its bank submission operation |
| Scheduling | Move the Turn to `WAITING` until `x.refund.R42` matches or a deadline passes |
| Public changes | Record phase progress for clients reading by cursor |

The backend validates the conditions and writes the changes together with the scheduling record. A business key revision conflict rejects the entire phase update. A replacement still sees the previous committed phase. Other commits may just append journal events or save model calls, tool intents, and a native context baseline together. **One Turn usually spans multiple commits.** A four-hour wait holds no four-hour database transaction.

`Commit` is the write protocol between the adapter and backend. Applications typically use `submit`, `respond`, `signal`, or a resumable tool's return value. The bank API is outside the transaction and still needs business idempotency keys and a way to query outcomes.

## How stale writes are fenced

```mermaid
sequenceDiagram
    participant A as Instance A
    participant DB as Shared backend
    participant B as Instance B
    A->>DB: Claim the head Turn
    DB-->>A: Lease, epoch 7
    A->>DB: Commit progress and renew
    Note over A,DB: A disconnects and the lease expires
    B->>DB: Claim the same Turn
    DB-->>B: Epoch 8 and recovery position
    A->>DB: Commit new progress with epoch 7
    DB-->>A: FENCED
    B->>DB: Commit new progress with epoch 8
```

The lease records an `owner`, an `epoch`, and an expiration time. The runtime renews it independently during execution. Storage checks the head Turn, owner, epoch, and expiration against its own clock. Each new grant advances the epoch. An expired lease cannot authorize new progress even if the replacement has yet to make a business change.

Other checks address different races.

- The **Turn revision** protects state transitions against concurrent control changes. For a journal-only append the backend can validate the lease and expected journal position, allowing unrelated input updates to coexist.
- The **journal position** prevents two batches from appending to the same old tail. **Business key revisions** protect individual `ThreadState` values.
- A **commit receipt** handles a lost response after the database committed. Retrying the same `commitId` with identical content returns the stored receipt. Reusing the ID with different content causes a conflict.

A lease can fence new writes to Durable. It cannot retract a request already sent to an external service. Check a late tool response against the [original execution identity](/dev/en/docs/durable/internals/tool-recovery).

## Three different retries

| Lost response | Keep stable | Guarantee |
| --- | --- | --- |
| Client submission | Thread, `requestId`, and input | Retrieve the accepted Turn |
| Backend commit | `commitId` and payload | Recognize a committed write |
| External service call | `executionId` and business operation ID | Correlate the original operation. Safe resubmission depends on the service contract |

See [Turn scheduling and takeover](/dev/en/docs/durable/internals/turn-scheduling) for how a committed Turn gets checked again.
