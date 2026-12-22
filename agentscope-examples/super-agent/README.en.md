# A Super Agent for customer service ticket CS-0317

[简体中文](README.md) · [Durable examples](../durable/README.en.md)

A merchant finds 1,001 orders in the order system but only 1,000 rows in the month-end CSV. Customer support opens ticket **CS-0317** for the missing order. The order support agent acts as the router and delegates the investigation. Finance follows up on the same ticket because its scripts read the CSV columns by position. Four workers collect evidence, repair the query and review the candidate on separate Threads. The router returns the verdict to the ticket’s Session.

## Run

From the repository root, use JDK 17+ and Maven. The example uses an offline model and local SQLite.

```sh
bash agentscope-examples/super-agent/run.sh
```

The script builds the application and starts two JVMs in succession against one data directory.

1. **dispatch** creates the ticket’s Session, `customer-service/CS-0317`. The router calls `start_job` twice, receives the receipts, and ends its Turn. It can already answer a second message from finance. This phase drives only the parent Thread to make the restart point repeatable. Both child Jobs have been admitted and are still queued when the process exits.
2. **resume** opens the same Session and starts the regular scheduler with `runtime.start()`. Durable delivers worker completions to the parent Thread. The router wakes, reads full evidence with `get_job`, dispatches the repair once it has both reports, then sends the candidate SHA-256 for review. This phase submits no user messages. The CLI subscribes to Session events and displays the Thread and result for each worker.

| Worker | Operation | Evidence returned to the router |
| --- | --- | --- |
| `reproduce` | Executes the original export query on 1,001 SQLite orders | Actual baseline of 1,000 rows |
| `compatibility` | Reads a historical finance CSV sample | Original header `order_id,total_cents` |
| `fix` | Checks the reproduction, header and finance instruction, then removes the single-page limit | SHA-256 of the local `CS-0317/candidate.sql` |
| `review` | Checks the candidate SHA-256, reruns the export and verifies each order and amount | Reviewed revision, 1,001 rows and the original header |

The two phases print the following router messages. Between them, four lines beginning with `[CS-0317] Worker` report the worker results. The first two workers can finish in either order.

```text
Customer service ticket CS-0317: 2 jobs recorded. Router answered finance: Finance's column constraint is recorded. Waiting for worker evidence.
Customer service ticket CS-0317: candidate verified. 1001/1001 orders, header order_id,total_cents, SHA-256 39ec639a2d679073d821b5e48206afee174cce601bc7af0c90156bd9abef99b1. Awaiting maintainer approval.
```

The review worker has verified the candidate, which now awaits maintainer approval. In the support workflow, the ticket stays open until the fix ships and the merchant confirms the export.

The default script removes its temporary directory on exit. Supply a directory to retain the database and candidate SQL. Resume the same ticket to see its result again.

```sh
bash agentscope-examples/super-agent/run.sh ./CS-0317-data

java -jar agentscope-examples/super-agent/target/agentscope-durable-example-super-agent.jar \
  --durable.super-agent.phase=resume --durable.super-agent.data-directory=./CS-0317-data
```

## When does finance follow up?

The application declares the available roles with `subagents(...)`. The router decides when to call `start_job`. Only then does Durable create a Job, its child Thread and its first Turn. A message on the main Thread reaches the router. The router decides which jobs need new instructions.

The default run prints two different Turn IDs. The first Turn finishes before the application submits the finance message. If the second message arrived earlier, `submit` would still return a new Turn handle immediately. Execution on the main Thread would wait for the previous Turn to finish. The investigations can run independently.

Run each command with a fresh directory to compare two other timings.

```sh
bash agentscope-examples/super-agent/run.sh --steer
bash agentscope-examples/super-agent/run.sh --late
```

- **`--steer`** calls `opened.steer(...)` while the first Turn is active. Both printed Turn IDs match. The router reads the instruction at its next opportunity to take input. Calls already sent to tools continue running.
- **`--late`** first generates `draft.sql`, restores the 1,001 rows and waits for finance. The second JVM submits the finance message. The router reads the draft’s `jobId` from the result and calls `update_job(ENQUEUE)`. The repair worker uses the original evidence to produce `candidate.sql` on its existing Thread. The two `fix` results have the same Job ID and different child Turn IDs. The router reads each version by both IDs and sends only the revised digest to review.

## Inspect and guide a job from a ticket UI

[TicketJobs.java](src/main/java/io/agentscope/durable/examples/superagent/TicketJobs.java) runs the operations that a ticket service would expose to the UI. Use a fresh directory for this alternative to `--late` so that finance submits the requirement only once.

```sh
data=$(mktemp -d)
bash agentscope-examples/super-agent/run.sh --manual "$data"
```

The script stops after the draft. Opening the job list calls `listJobs`. Selecting a revision calls `getJob(jobId, turnId)`. Copy the two assignments `jobId=...` and `turnId=...` from the `fix (draft)` row into your shell, then run the command below to request a revision.

```sh
java -jar agentscope-examples/super-agent/target/agentscope-durable-example-super-agent.jar \
  --durable.super-agent.data-directory="$data" \
  --durable.super-agent.phase=revise \
  --durable.super-agent.job-id="$jobId" \
  --durable.super-agent.turn-id="$turnId"
```

The `revise` action checks the selected draft and uses `commandJob(ENQUEUE)` to add the finance requirement. A retry for the same draft returns the same receipt. The router dispatches the review when the new result arrives. A production service must check ticket access and action permissions first.

## Integration points

A long-running host registers the router once and starts the scheduler. The example’s `definition(directory)` method assembles all four workers.

```java
var router = definition(directory);
var runtime = DurableRuntime.builder().backend(backend)
        .harness(AgentScopeAdapter.forHarness(router)).build();
runtime.start();
var ticketNo = "CS-0317";
var ticket = runtime.createSession(new SessionKey("customer-service", ticketNo), "orders-router");
ticket.submit("support:ticket-created:" + ticketNo,
        "A merchant exported 1001 orders but the CSV contains only 1000. Investigate.");
// Later, finance sends a separate request.
ticket.submit("finance:msg-1755", FINANCE);
```

- [SuperAgentExample.java](src/main/java/io/agentscope/durable/examples/superagent/SuperAgentExample.java) declares the four roles in `definition` using `SubagentDeclaration.async` and registers the router root once with Durable. Each worker factory authorizes its own business tool. In the default run both inputs use `ticket.submit(requestId, text)`. The ticket number identifies the Session and each stable request ID makes a repeated delivery return the original Turn.
- [TicketModel.java](src/main/java/io/agentscope/durable/examples/superagent/TicketModel.java) is the deterministic offline model. It reads the Thread's messages, completion notices and tool results, then emits real Job tool calls. The router tracks notifications by child Turn ID so that it can read multiple revisions of one Job. To use a production model, configure it and its prompts in the Harness factories. The example reads `worker` and `value` from each worker’s JSON and returns the review result and pending approval status to the ticket. Durable handles scheduling, checkpoints, recovery and wakeups in this example.
- [OrderExport.java](src/main/java/io/agentscope/durable/examples/superagent/OrderExport.java) and the [fixtures](src/main/resources/CS-0317) implement reproduction and review locally. A candidate file and its digest represent a code revision. The integrating application writes the router’s reply back to the customer service system and connects pull requests, CI events and human approvals.
