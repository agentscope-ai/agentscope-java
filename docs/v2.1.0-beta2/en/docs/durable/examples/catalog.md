---
title: "Runnable integration examples"
description: "Run the HTTP, MCP, sandbox and split-deployment examples."
zh_link: /v2.1.0-beta2/zh/docs/durable/examples/catalog
---

## Run the examples

The examples live in `agentscope-examples/durable`, under the Examples Maven
aggregator. Durable's `durable-standalone` profile also includes them for standalone
builds and checks. Each scenario has its own launcher at
`agentscope-examples/durable/{integrated|brain-hands}/{scenario}/run.sh`.
Integrated scenarios are quickstart, http-server and tool-in-sandbox; brain-hands scenarios are
`sse-sandbox-tests` (sandbox execution over SSE), `tool-in-sandbox` (sandbox recovery over RocketMQ or SSE) and `mcp-tool` (a remote MCP service through RocketMQ Hands). Run from the repository root:

```sh
bash agentscope-examples/durable/integrated/quickstart/run.sh
bash agentscope-examples/durable/integrated/http-server/run.sh
bash agentscope-examples/durable/integrated/tool-in-sandbox/run.sh
bash agentscope-examples/durable/brain-hands/mcp-tool/run.sh --compile-only
bash agentscope-examples/durable/brain-hands/tool-in-sandbox/run.sh --compile-only
```

To run the SSE sandbox tests example, launch Brain in one terminal. When it prints its listening address, launch Hands in a second terminal. The model runs offline. Hands runs the workspace doctests with Python 3 and a POSIX shell.

```sh
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh brain http://127.0.0.1:8088/hands/
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh hands http://127.0.0.1:8088/hands/
```

The integrated `tool-in-sandbox` launcher starts the application twice. Both launches run Brain and Hands together. The second launch resumes the work admitted by the first.

For a split deployment, pass `<brain|hands> <endpoint> [data-directory]` to the launcher. It starts the corresponding package, `${artifact}-brain.jar` or `${artifact}-hands.jar`. For RocketMQ, start Hands first, then start Brain in a second terminal.

The RocketMQ examples require a running broker, topics and consumer groups.
