---
title: "Checkpoints, restore and fork"
description: "Restore native state or branch from a settled checkpoint with compatible definitions."
zh_link: /v2.1.0-beta2/zh/docs/durable/core/checkpoints
---

The Runtime normally takes over a failed invocation automatically and retains the original Turn. Use the Thread checkpoint API when the application deliberately wants to restore earlier native state or explore another path from it.

| Goal | Thread API | Effect |
| --- | --- | --- |
| Find a recovery position | `thread.checkpoints(after, limit)` | Choose a retained, settled checkpoint. |
| Restore the original Thread | `thread.restore(position, expectedPosition, requestId)` | Requires an idle target at the expected position. On a conflict, inspect the current position before deciding to restore. |
| Create independent context | `thread.fork(position, targetThreadKey, requestId)` or `forkSession(...)` | The target inherits a compatible native baseline. External effects such as sent mail or payments persist. |

## Branch into a new Session

To branch from a retained, settled checkpoint into an independent Session, use the
source Thread and a new Session key in the same namespace.

```java
var branch = conversation.mainThread().forkSession(
        checkpointPosition, new SessionKey("demo", "alternate"), "fork-alternate");
branch.submit("alternate-1", "Explore another approach.");
```

The new Session, its main Thread and the restored baseline become visible together.
The main Thread inherits the source binding and checkpointed private resources.
Retry with the same source checkpoint, target key and request ID after a lost reply.
A destination created by another request causes a conflict. Use `fork` for a Thread
in an existing Session. External files and Sandbox lifetimes follow their configured stores.

## Recovery limits

Threads pin Harness and native-state versions. Restarts need matching factories,
tool bindings and execution environments. A replacement host that shares the backend must also be able to read the original native state.

Recovery requires an active Runtime and accessible storage. Closing the Runtime does
not cancel durable work or close caller-owned backends/providers. If all hosts stop,
an external process manager must restart one.

Each Thread stores its lease, Turn queue, native journal, checkpoints and public events in its own
transaction scope. A running journal append checks that Thread's lease and journal position. Other
Threads can append concurrently on PostgreSQL. Session lifecycle and delegation admission use a
catalogue transaction when they coordinate multiple Threads.
The new layout requires a fresh Durable store. The reference backend rejects earlier store formats.
Recovery cannot recreate a deleted workspace or establish the outcome of an unqueryable
external effect. Validate provider query/cancel behavior and storage durability in the
deployment environment.
