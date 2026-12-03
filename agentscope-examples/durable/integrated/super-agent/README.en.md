# A Super Agent for an order export issue

[简体中文](README.md) · [Durable examples](../../README.en.md)

Issue #317 reports that exporting 1,001 orders produces only 1,000 CSV rows. Support asks the router to investigate. Finance follows up on the same issue to say that its month-end scripts depend on the original column names and order. Four workers collect evidence, repair the query and review the candidate on separate Threads. The router delivers the verdict to the maintainer.

## Run

From the repository root, use JDK 17+ and Maven. The example uses an offline model and local SQLite.

```sh
bash agentscope-examples/durable/integrated/super-agent/run.sh
```

The script builds the application and starts two JVMs in succession against one data directory.

1. **dispatch** creates `orders/issue-317`. The router calls `start_job` twice, receives the receipts, and ends its Turn. It can already answer a second message from finance. This phase drives only the parent Thread to make the restart point repeatable. Both child Jobs have been admitted and are still queued when the process exits.
2. **resume** opens the same Session and starts the regular scheduler with `runtime.start()`. Durable delivers worker completions to the parent Thread. The router wakes, reads full evidence with `get_job`, dispatches the repair once it has both reports, then sends the candidate SHA-256 for review. This phase submits no user messages. The CLI subscribes to Session events and displays the Thread and result for each worker.

| Worker | Operation | Evidence returned to the router |
| --- | --- | --- |
| `reproduce` | Executes the original export query on 1,001 SQLite orders | Actual baseline of 1,000 rows |
| `compatibility` | Reads a historical finance CSV sample | Original header `order_id,total_cents` |
| `fix` | Checks the reproduction, header and finance instruction, then removes the single-page limit | SHA-256 of the local `issue-317/candidate.sql` |
| `review` | Checks the candidate SHA-256, reruns the export and verifies each order and amount | Reviewed revision, 1,001 rows and the original header |

The first two workers may finish in either order. Look for `Issue #317 ready for maintainer review: 1001/1001 orders`, followed by the header and SHA-256. The maintainer owns the merge decision.

The default script removes its temporary directory on exit. Supply a directory to retain the database and candidate SQL. You can resume the same issue again to see its result.

```sh
bash agentscope-examples/durable/integrated/super-agent/run.sh ./issue-317-data

java -jar agentscope-examples/durable/integrated/super-agent/target/agentscope-durable-example-super-agent.jar \
  --durable.super-agent.phase=resume --durable.super-agent.data-directory=./issue-317-data
```

## Integration points

A long-running host registers the router once and starts the scheduler. The example’s `definition(directory)` method assembles all four workers.

```java
var router = definition(directory);
var runtime = DurableRuntime.builder().backend(backend)
        .harness(AgentScopeAdapter.forHarness(router)).build();
runtime.start();
var issue = runtime.createSession(new SessionKey("orders", "issue-317"), "orders-router");
issue.submit("issue-317-opened", "1001 orders were reported but only 1000 exported. Investigate.");
issue.submit("issue-317-finance", FINANCE);
```

- [SuperAgentExample.java](src/main/java/io/agentscope/durable/examples/superagent/SuperAgentExample.java) declares the four roles in `definition` using `SubagentDeclaration.async` and registers the router root once with Durable. Each worker factory authorizes its own business tool. Both business inputs use `issue.submit(requestId, text)`. The issue identifies the Session and each stable request ID makes a repeated delivery return the original Turn.
- [IssueModel.java](src/main/java/io/agentscope/durable/examples/superagent/IssueModel.java) is the deterministic offline model. It reads the Thread's messages, completion notices and tool results, then emits real Job tool calls. To use a production model, configure it and its prompts in the Harness factories. The example reads `worker` and `value` from each worker’s JSON and recognizes the final router reply by its `Issue #317 ready for maintainer review` prefix. Durable handles scheduling, checkpoints, recovery and wakeups in this example.
- [OrderExport.java](src/main/java/io/agentscope/durable/examples/superagent/OrderExport.java) and the [fixtures](src/main/resources/issue-317) implement reproduction and review locally. A candidate file and its digest represent a code revision. The integrating application supplies its issue tracker, pull requests, CI events and human approvals.
