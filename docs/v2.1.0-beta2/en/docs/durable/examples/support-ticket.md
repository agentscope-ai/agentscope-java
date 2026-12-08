---
title: "Example application: follow a support ticket"
description: "Run CS-0317 and follow four workers across two processes to a verified candidate."
zh_link: /v2.1.0-beta2/zh/docs/durable/examples/support-ticket
---

A merchant reports 1,001 orders in the order system and only 1,000 rows in a CSV export. Finance later asks to preserve column order. The application maps ticket CS-0317 to a Session. A router handles both messages on the main Thread and delegates independent work to child agents.

## Who does what

| Agent | Thread | Task | Evidence it returns |
| --- | --- | --- | --- |
| Router `orders-router` | `main` | Talks to support and finance, starts jobs, reads their results, decides the next job | The messages on the ticket |
| Worker `reproduce` | Its own child Thread | Runs the original export query against 1,001 orders in SQLite | The actual row count, 1,000 |
| Worker `compatibility` | Its own child Thread | Reads an earlier finance CSV | The header finance depends on, `order_id,total_cents` |
| Worker `fix` | Its own child Thread | Checks both reports and the instruction from finance, then removes the single-page limit from the query | The SHA-256 of the candidate file |
| Worker `review` | Its own child Thread | Checks the candidate's SHA-256, runs the export again and verifies every order and amount | Reviewed revision, 1,001 rows, original header |

## Run the application

Run this from the repository root of the `v2.1.0-beta2` tag with JDK 17 or newer and Maven. The model is scripted and runs offline, and the workers obtain evidence from local SQLite data and a CSV fixture. No model key is needed.

```sh
bash agentscope-examples/super-agent/run.sh
```

The script builds the application and starts two JVMs one after the other on the same data directory. The output of a verified run:

```text
Customer service ticket CS-0317: 2 jobs recorded. Router answered finance: Finance's column constraint is recorded. Waiting for worker evidence.
[CS-0317] Worker compatibility [child-c83c43c6…] returned order_id,total_cents
[CS-0317] Worker reproduce [child-33882133…] returned 1000
[CS-0317] Worker fix [child-eeb02a91…] returned 39ec639a2d679073d821b5e48206afee174cce601bc7af0c90156bd9abef99b1
[CS-0317] Worker review [child-aa307c45…] returned 1001/1001 orders, header order_id,total_cents, SHA-256 39ec639a2d679073d821b5e48206afee174cce601bc7af0c90156bd9abef99b1
Customer service ticket CS-0317: candidate verified. 1001/1001 orders, header order_id,total_cents, SHA-256 39ec639a2d679073d821b5e48206afee174cce601bc7af0c90156bd9abef99b1. Awaiting maintainer approval.
```

The first line comes from the first JVM, everything after it from the second. The first two worker lines can appear in either order.

## What happens in each process

```mermaid
sequenceDiagram
    participant S as Support and finance
    participant R as Router (main)
    participant W as Workers (child Threads)
    rect rgb(240, 240, 240)
    Note over S,W: Process 1, phase dispatch
    S->>R: ticket: 1,001 orders, 1,000 rows
    R->>W: start_job reproduce, start_job compatibility
    R-->>S: 2 jobs recorded
    S->>R: finance: keep the column order
    R-->>S: constraint recorded, waiting for evidence
    Note over W: both jobs accepted, still queued
    end
    Note over S,W: the process exits
    rect rgb(240, 240, 240)
    Note over S,W: Process 2, phase resume. No user input is submitted
    W-->>R: reproduce: 1000 · compatibility: order_id,total_cents
    Note over R: woken by the completion notices
    R->>W: start_job fix
    W-->>R: fix: SHA-256 of the candidate
    R->>W: start_job review
    W-->>R: review: 1001/1001, header kept, same SHA-256
    R-->>S: candidate verified, awaiting maintainer approval
    end
```

| Phase | Application behavior | What to observe |
| --- | --- | --- |
| First launch, `dispatch` | The router starts the reproduction and compatibility jobs, ends its Turn, then answers the follow-up from finance. | Both child jobs have been accepted and are still queued when the process exits. The router was free to answer finance because it did not wait for the jobs |
| After restart, `resume` | Opens the same data directory and calls `runtime.start()`. The workers run. Their completion notices wake the router, which reads the evidence, requests a fix and has the candidate reviewed by its digest. | No new user input is submitted. Every step after the restart is driven by recorded jobs and notices. The final output includes `1001/1001`, the original header `order_id,total_cents` and the SHA-256 of the reviewed revision |

What the example shows about the pattern:

- The jobs outlived the process that started them. They were records in the Backend, not threads in a JVM.
- After the restart the router ran only background Turns, started by completion notices. Its two user Turns had ended in the first process.
- The `fix` job was started only after both reports were in, and `review` only after the fix returned a digest. The router takes these decisions when it reads the evidence with `get_job`. In this example its model is scripted, so the sequence is repeatable.
- The review checked a digest, so the router could tell which revision of the shared candidate file had been reviewed.

The script removes its temporary directory when it ends. Pass a directory to keep the database and the candidate SQL, then run the `resume` phase again to read the same result without any new work:

```sh
bash agentscope-examples/super-agent/run.sh ./CS-0317-data

java -jar agentscope-examples/super-agent/target/agentscope-durable-example-super-agent.jar \
  --durable.super-agent.phase=resume --durable.super-agent.data-directory=./CS-0317-data
```

## Connect a ticketing system

Map a ticket number to a `SessionKey` and use a stable ID for each incoming business message in `ticket.submit(requestId, text)`. The router’s root definition declares four workers, `reproduce`, `compatibility`, `fix` and `review`. Each worker registers the business tools it needs. Use the digest to distinguish revisions of the shared candidate file. The walkthrough ends with a reviewed candidate awaiting maintainer approval. The application controls deployment and ticket closure. [Super Agent overview](/v2.1.0-beta2/en/docs/durable/super-agent/index) · [Router and durable subagents](/v2.1.0-beta2/en/docs/durable/super-agent/orchestration) · [Job tools](/v2.1.0-beta2/en/docs/durable/super-agent/jobs)
