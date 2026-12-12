# Local Durable quick start

[简体中文](README.md) · [Back to examples](../../README.en.md)

The example connects `HarnessAgent` to `DurableRuntime` through `AgentScopeAdapter.forHarness`. SQLite stores Sessions and Turns. Spring Boot provides the command-line entry point. The offline model returns `Durable hello` and needs no API key.

## Run

With JDK 17 or later and Maven, run this command from the repository root.

```sh
bash agentscope-examples/durable/integrated/quickstart/run.sh
```

[QuickstartExample.java](src/main/java/io/agentscope/durable/examples/quickstart/QuickstartExample.java) contains the agent factory, submission, Session event subscription and recovery logic. The script creates a temporary data directory and starts three JVMs in sequence.

| Launch | Action | Expected output |
| --- | --- | --- |
| 1 | Call `createSession` and `submit`, keep the printed `turn` and close the runtime | `status=QUEUED`, `modelInvocations=0` |
| 2 | Reopen the data directory, call `getSession` and `getTurn`, subscribe to the snapshot and events, then call `runtime.start()` and `turn.await(...)` | Same `turn`, `status=SUCCEEDED`, `modelInvocations=1` |
| 3 | Read the saved answer and execution history by the same Turn ID | `answer=Durable hello`, `modelInvocations=0` |

## Manual run and configuration

After Maven builds the `agentscope-durable-example-quickstart` module, run its JAR directly to retain the data. Run these commands from the repository root and use a fresh directory for the first launch. Set `TURN_ID` to the value printed by that launch.

```sh
jar=agentscope-examples/durable/integrated/quickstart/target/agentscope-durable-example-quickstart.jar
java -jar "$jar" --durable.quickstart.data-directory=./durable-demo --durable.quickstart.start-runtime=false
TURN_ID='turn value from the first launch'
java -jar "$jar" --durable.quickstart.data-directory=./durable-demo --durable.quickstart.turn-id="$TURN_ID"
```

The JAR submits and executes by default. Options under `durable.quickstart` include `data-directory`, `namespace`, `session-id`, `request-id`, `timeout`, `start-runtime` (default true) and `turn-id` (optional). Supplying `turn-id` opens an existing Turn on the main Thread. Omitting it and reusing the same request ID and input retrieves the original submission.

To delegate work from a Turn to background workers, declare the workers on the router and register its root definition with the same `DurableRuntime`. The [Durable guide](../../../../docs/dev/en/docs/durable/applications/super-agent.md#detached-jobs) shows the setup for local and remote workers.
