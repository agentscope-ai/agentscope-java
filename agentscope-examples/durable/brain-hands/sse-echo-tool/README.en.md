# Brain and Hands echo over SSE and HTTP

[简体中文](README.md)

Brain runs an offline ReAct agent. Hands connects to Brain on loopback using `GET /hands/commands/stream`, writes each command to its SQLite ledger, confirms admission with `POST /hands/receipts`, and sends the execution result via `POST /hands/events`. The agent uses the returned tool text as its answer.

Build both JARs from the repository root with Java 17+ and Maven.

```sh
bash agentscope-examples/durable/brain-hands/sse-echo-tool/run.sh --compile-only
```

In terminal 1, start Brain. It submits a turn and waits up to two minutes for Hands.

```sh
java -jar agentscope-examples/durable/brain-hands/sse-echo-tool/target/agentscope-durable-example-sse-echo-tool-brain.jar
```

When Brain prints `Brain listening at http://127.0.0.1:8088/hands/`, start Hands in terminal 2 from the same repository root.

```sh
java -jar agentscope-examples/durable/brain-hands/sse-echo-tool/target/agentscope-durable-example-sse-echo-tool-hands.jar
```

Hands prints `Hands executing echo <executionId>`. Brain prints `Brain received: echo: hello from Brain` and exits. Stop Hands with Ctrl+C. Each Brain run submits a new request in the same Session.

The example uses loopback HTTP for two processes on one machine. To change the port, pass `--durable.sse-echo-tool.endpoint=http://127.0.0.1:8090/hands/` to both JARs. The two SQLite directories default to `durable-sse-echo-tool-data/brain` and `durable-sse-echo-tool-data/hands`. Override each separately with `--durable.sse-echo-tool.data-directory=<directory>`.
