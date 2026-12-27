# Durable platform process test

Run the commands from the repository root. Package the services and build the DSH client once:

```sh
mvn -B -T1C -Pmanaged-agents -pl :managed-agents-agent-service,:managed-agents-tool-worker,:managed-agents-gateway -am package
npm --prefix agentscope-examples/managed-agents/control-plane/sdk/dsh ci
npm --prefix agentscope-examples/managed-agents/control-plane/sdk/dsh run build
```

Install `psycopg[binary]` and the Python SDK from `agentscope-examples/managed-agents/control-plane/sdk/python` in the Python environment used by the fixture.
Use an isolated PostgreSQL instance and a RocketMQ 5 proxy with LiteTopic support. Run
`agentscope-examples/managed-agents/deploy/managed-mq-init.sh` with `MANAGED_DURABLE_MQ_NAMESPACE=managed-local`.
Set `DURABLE_TEST_MQ_NAMESPACE` to the initialized namespace. Parallel fixtures need separate MQ namespaces as well as separate database schemas. From the repository root, run

```sh
export DURABLE_TEST_PG_DSN='host=localhost port=5432 dbname=postgres user=postgres password=test'
export DURABLE_TEST_MQ_ENDPOINT='localhost:8081'
python3 agentscope-examples/managed-agents/tests/durable-platform/run.py
```

The fixture creates a unique PostgreSQL schema, starts the packaged Agent Service and Tool Worker JVMs and a
local model/resource server, kills Agent Service after dispatch, restarts Hands after
execution, then restarts Agent Service. It asserts one shell side effect, two primary
model calls, a terminal successful Run and cursor replay.
It also verifies binary files, artifact publication/deletion, budgets, restore/fork,
Go/Python/DSH clients, archive/reactivate, and physical Sandbox cleanup after cancellation. The fixture holds any model response racing the Go cancellation until the client has requested cancellation. The fixture reads the packaged JARs directly. Complete the build before starting a scenario.
Logs and the isolated schema remain for inspection; all fixture JVMs are stopped in finally.
No real model or cloud Sandbox credentials are used.

Invalid initial event cursors must return HTTP 400/INVALID. The SDK stream tests separately
verify explicit resynchronization when a cursor expires after streaming has started.

## Cross-replica workspace files

Run as an unprivileged user. Use the same isolated PostgreSQL DSN and an initialized RocketMQ namespace.
This scenario needs Python with `psycopg` and the packaged Agent Service and Tool Worker JARs.

```sh
python3 agentscope-examples/managed-agents/tests/durable-platform/run.py --workspace-files
```

The local model endpoint calls `workspace_write_file` on replica A. A second session pauses for write approval. After B is ready and A has exited,
B verifies the same pending interaction and approves it. In the first session,
B calls `workspace_read_file` on the same session and checks the content and opaque version of
`notes/a.md`. Each turn checks the tool response for its own call ID. The fixture checks session
isolation, read-only and write-only Agents, version conflicts, and the committed PostgreSQL file
history. It also round-trips binary data at the same sandbox path with the original Hands tools.
The final JSON includes both process IDs, the database schema, session IDs and run IDs.

## Gateway and lease failover

Use an unprivileged POSIX account with no `/workspace` mount. The fixture tests that each replica's working directory rejects a write. Both `--haproxy-drain` and `--active-lease` require `haproxy` on PATH. The fixture waits for successful HTTP and TCP health checks before routing to a replica. The Gateway address stays the same throughout each scenario.

| Command option | Fault and expected result |
| --- | --- |
| `--gateway-failover` | A waits for an approved tool after its first side effect. The fixture kills A and directs new TCP connections to the already-running B. Reconnecting with A's last SSE cursor returns the next event of the same stream. The Run succeeds with one side effect. |
| `--gateway-failover --restart-hands` | The old Hands exits before the tool is released. A replacement Hands recovers its result. `DURABLE_TEST_RESTART_HANDS=1` also enables this variant with `--gateway-failover`. |
| `--haproxy-drain` | HAProxy health checks remove A after it stops. Gateway reconnects to B. The fixture records the Hands connection count on B before starting the Worker and requires an increase after the Run succeeds. The same Run completes and its tool result is applied once. |
| `--active-lease` | The fixture kills A with a pending model request and samples its live lease again after exit. B takes over the same Run at a higher epoch and reads the reply A committed in the previous turn. |

For `--active-lease`, the last observed expiry includes any heartbeat between the two A samples.
The database-clock journal must show A's `run.lost` at or after that expiry and B's
`model.request.started` at or after the loss. The fixture requires a live post-exit sample of A to establish the deadline.
`takeoverSeconds` measures elapsed time from the crash request to B's model callback.

For example:

```sh
python3 agentscope-examples/managed-agents/tests/durable-platform/run.py --gateway-failover --restart-hands
```

Each invocation prints the schema and run directory. Its final JSON includes the scenario and target Run ID. Use the evidence from the corresponding scenario when reporting a cursor handoff, automatic routing change or lease takeover.
