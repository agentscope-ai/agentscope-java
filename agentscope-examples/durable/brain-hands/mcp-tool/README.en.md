# Query an MCP service through RocketMQ Hands

[简体中文](README.md) · [Back to overview](../../README.en.md)

Brain gives its offline ReAct agent a `service_status` contract. When the agent asks about billing, Brain sends the call to Hands over RocketMQ. Hands verifies the binding, borrows a Streamable HTTP connection and calls `get_service_status(service="billing")` on an independent MCP server. Brain prints the text returned by the server.

The tool implementation and service data live in [status_server.py](status_server.py). Both JVMs use the versioned [tools/list descriptor](src/main/resources/get_service_status.json). Only Hands needs the MCP server address and network access to it.

## Infrastructure

Following the [official RocketMQ quick start](https://rocketmq.apache.org/docs/quick-start/), prepare
Java 17+, Maven, and a LiteTopic-capable Broker with a reachable Cluster Proxy **gRPC endpoint**.
Provision the NORMAL Turn dispatch Topic and five LITE parent Topics:

- `durable-turn-ready` (NORMAL)
- `durable-turn-signal`
- `durable-turn-owner`
- `durable-hands-commands`
- `durable-hands-controls`
- `durable-hands-updates`

Topics and consumer groups derive from the default MQ namespace `durable` and executor route
`hands`. Configure a consumer group per Topic. The LITE owner group uses an explicit
subscription and the other LITE groups use wildcard delivery. Grant access as described
in the [Durable LiteTopic setup](../../../../docs/dev/en/docs/harness/durable.md). The script creates no
infrastructure and configures no credentials. Production hosts add authentication and TLS to
`ClientConfiguration`. Do not mix independent Brain databases in one consumer group.

## Build and run

From the repository root, build both JARs with Java 17+ and Maven.

```sh
bash agentscope-examples/durable/brain-hands/mcp-tool/run.sh --compile-only
```

In terminal 1, start the example MCP server with Python 3.10+.

```sh
python3 -m venv /tmp/durable-mcp-venv
/tmp/durable-mcp-venv/bin/python -m pip install 'mcp==1.26.0'
/tmp/durable-mcp-venv/bin/python agentscope-examples/durable/brain-hands/mcp-tool/status_server.py
```

With the broker ready, start Hands in terminal 2 and Brain in terminal 3.

```sh
# Hands
java -jar agentscope-examples/durable/brain-hands/mcp-tool/target/agentscope-durable-example-mcp-tool-hands.jar
```

```sh
# Brain
java -jar agentscope-examples/durable/brain-hands/mcp-tool/target/agentscope-durable-example-mcp-tool-brain.jar --durable.mcp-tool.timeout=60s
```

The default RocketMQ gRPC endpoint is `localhost:8081`. Override it on both applications with `--durable.mcp-tool.endpoint=<host:port>`. Brain uses an 8-second dispatch long poll. Set `--durable.mcp-tool.receive-wait` to match your proxy limits. The default MCP URL is `http://127.0.0.1:8765/mcp`. Set `MCP_SERVER_URL` on Hands to reach the same tool deployed elsewhere. A tool descriptor change requires updating the frozen contract deployed to both applications.

Hands prints `mcp-tool hands ready`. Brain prints `status=SUCCEEDED` and `billing: operational`, then exits. Each process owns a SQLite directory under `durable-mcp-tool-data/`. Restart with the same directories and request ID to read the original Turn. Use `--durable.mcp-tool.request-id=request-2` on Brain for a fresh lookup. Stop Hands and the MCP server with Ctrl+C.

## Run tests

```sh
mvn -B -ntp -T1C -pl :agentscope-durable-example-mcp-tool -am test \
  -Dtest=McpRoundTripTest,McpToolExampleTest -Dsurefire.failIfNoSpecifiedTests=false
```

The tests exercise the production Brain and Hands wiring with an in-memory command transport and a controlled MCP client. They check argument forwarding, returned MCP content, duplicate delivery and recovery of a recorded result after restart. If an ordinary MCP call loses its response before Hands records it, its execution outcome can be `UNKNOWN`.
