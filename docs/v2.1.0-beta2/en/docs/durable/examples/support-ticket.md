---
title: "Example application: follow a support ticket"
description: "Run CS-0317 and follow four workers across two processes to a verified candidate."
zh_link: /v2.1.0-beta2/zh/docs/durable/examples/support-ticket
---

A merchant reports 1,001 orders in the order system and only 1,000 rows in a CSV export. Finance later asks to preserve column order. The application maps ticket CS-0317 to a Session. A router handles both messages on the main Thread and delegates independent work to child agents.

## Run the application

Run this from the repository root with JDK 17+ and Maven. The model runs offline, and the workers obtain evidence from local SQLite data and a CSV fixture.

```sh
bash agentscope-examples/super-agent/run.sh
```

| Phase | Application behavior | What to observe |
| --- | --- | --- |
| First launch, `dispatch` | The router starts reproduction and compatibility jobs, ends its Turn, then answers the follow-up from finance. | Both child jobs have been admitted durably and are still queued when the process exits. |
| After restart, `resume` | Opens the same data directory and calls `runtime.start()`. Completion notices wake the router, which retrieves evidence, requests a fix and delegates review of the candidate digest. | No new user input is submitted. The final output includes `1001/1001`, the original header `order_id,total_cents` and the SHA-256 of the reviewed revision. |

## Connect a ticketing system

Map a ticket number to a `SessionKey` and use a stable ID for each incoming business message in `ticket.submit(requestId, text)`. The router’s root definition declares four workers, `reproduce`, `compatibility`, `fix` and `review`. Each worker registers the business tools it needs. Use the digest to distinguish revisions of the shared candidate file. The walkthrough ends with a reviewed candidate awaiting maintainer approval. The application controls deployment and ticket closure. [Router and durable subagents](/v2.1.0-beta2/en/docs/durable/super-agent/orchestration) · [Job tools](/v2.1.0-beta2/en/docs/durable/super-agent/jobs)
