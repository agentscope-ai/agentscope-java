# Durable Java deployment

The platform deploys Gateway, Control Plane (including the console), Agent Service and Tool Worker, plus two one-shot schema jobs. It needs PostgreSQL 17 and a LiteTopic-capable RocketMQ 5 Cluster Proxy with three NORMAL Topics (Turn dispatch, platform changes and Session summaries) and five LiteTopic parents. Redis is not required.

**Upgrading from a separate Harness deployment.** Move the model credentials referenced by `MANAGED_DURABLE_MODEL_BINDINGS` and any inference limits to Agent Service. Keep the same Durable database, object store, MQ namespace and Vault key. Stop the old Harness consumers before starting the merged service. Remove the old deployment and its token once the new service is healthy. Agent Service replicas now scale the API and inference together. Size the shared connection pool for both workloads. Tool Worker retains its own credentials and replica count.

## Change delivery and outage testing

Run schema migration and MQ initialization before upgrading. Existing installations need the NORMAL Topic `<namespace>-platform-changes` and consumer group `<namespace>-platform-projection`. Set matching `MANAGED_DURABLE_MQ_NAMESPACE`, `MANAGED_DURABLE_MQ_ENDPOINT` and internal signing key `MANAGED_AGENTS_INTERNAL_TOKEN` for Control Plane and Agent Service. Control Plane produces platform changes and Agent Service consumes them. Create the NORMAL topic `<namespace>-session-changes` and the consumer group `<namespace>-session-index` for the reverse path. Give Agent Service publish access and Control Plane consume access. Apply schema migrations through `0013_release_lookup` before starting the new services. Keep the original Vault key for encrypted execution material. Monitor undelivered `policy_change_outbox` rows in `cp` and `rt` and overdue renewals in `cp.policy_targets`.

Run `tools/managed-native.sh test-outage` only on an isolated local stack. It stops the entire Control Plane for more than 60 seconds, checks first use of an already published Agent, concurrent creation, idempotency, inference, approvals, stream replay, deferred memory writes and index catch-up, then restores it. Set `SAA_TEST_RESTART=1` to restart Agent Service while Control Plane is down. See [authorization and recovery boundaries](../docs/durable-reconstruction.en.md).

## Platform endpoint

Browsers, CLI, ACP and SDKs share `http://127.0.0.1:18080`. Compose publishes only Gateway. Use `GATEWAY_PORT` for new deployments. Existing deployments retain their original host port because `CONTROL_PLANE_PUBLIC_PORT` takes precedence when both are set. The Helm `-public` Service keeps its name and port and selects Gateway.

Gateway sends pages, `/api/**` and `/hooks/**` to `control-plane:8080` and forwards `/v1/sessions` and all its subpaths, including SSE, directly to `agent-service:8084`. Control Plane port `8081` and Agent Service port `9084` are private. Gateway blocks `/internal/**`, `/api/internal/**` and Worker endpoints. For upgrades, keep the project name, environment file and volumes. Update Control Plane and Gateway together to transfer the existing host port.

## Run locally

Run these commands from `agentscope-examples/managed-agents`. Install JDK 21, Maven, Go 1.26, Node.js 22.13+, pnpm 11, Python 3 and Docker Compose v2. Extract the RocketMQ 5.5.1 binary distribution and adjust the path. The platform and Durable build together from this checkout.

```bash
make install
ROCKETMQ_DIST=/absolute/path/rocketmq-all-5.5.1-bin-release tools/managed-native.sh init
tools/managed-native.sh build
tools/managed-native.sh up -d --wait --wait-timeout 300
tools/managed-native.sh ps
tools/managed-native.sh sdk-info
```

Sign in to the [console](http://127.0.0.1:18080) with username `admin` and password `admin`. These defaults apply only to local Compose deployments bound to `127.0.0.1`. Running `init` again or restarting the service preserves existing credentials. In the `agentscope-managed` project, Agent Service embeds AgentScope Durable, stores execution state in PostgreSQL and exchanges tool requests and results with Tool Worker through RocketMQ. Stop it with `tools/managed-native.sh down` to retain the data volumes.

This development profile uses a deterministic model (`default` and `fixture`), a test MCP server and a workspace in the Hands container. To exercise recovery with two clients, run the following commands.

```bash
(cd control-plane/console && npx playwright install chromium)
tools/managed-native.sh test
```

**The test creates resources and forcibly replaces the local Agent container. Run it on a dedicated stack.** Two browser contexts submit and approve a request. The test stops the Agent while Hands executes a tool, checks that the replacement resumes the same task with one tool write, then verifies Skill loading, MCP execution and artifact retrieval.

Open [Work → Chat](http://127.0.0.1:18080/work/chat) in the console to create an Agent, resume a shared conversation or review tasks. Use **Namespace** to switch workspaces. Existing `/personal` and `/personal.html` links open the same conversation in Chat. Run `tools/managed-native.sh cli --help` to see CLI options. Launch `tools/managed-native.sh acp` from an editor. Run `tools/managed-native.sh test-clients` to verify cross-client sessions in the personal namespace. This creates local test resources and conversations.

The `sdk` command records the source revision and SHA-256 of the selected AgentScope artifacts. With that manifest present, `build` checks the packaged jars before creating images. `sdk-info` verifies the running Agent Service and Tool Worker. Rebuild both services after updating the SDK.

Use `tools/managed-native.sh test-sharing` on a dedicated development stack to verify role separation, revocation and channel delivery with local fixtures. For paired DingTalk and Feishu direct chats see [shared sessions](../docs/api-reference.en.md#shared-sessions).

From the `agentscope-examples/managed-agents` directory, run `tools/managed-native.sh test-tasks` to verify parallel delegation, approvals, background reports and triggers. Use `SAA_TEST_RESTART=1` only in an isolated local stack. It recreates the Agent Service container during a pending approval.

## General deployment settings

Each Agent Service and Hands replica uses its own pool for Durable PostgreSQL. Set `MANAGED_DURABLE_JDBC_POOL_MAX_SIZE` to cap connections per replica, with defaults of 32 for Agent Service and 64 for Hands. Set `MANAGED_DURABLE_JDBC_POOL_ACQUIRE_TIMEOUT_MS` to bound the wait for a connection. The default is 15000 ms and the minimum is 250 ms. Budget database connections by multiplying each component's cap by its replica count and allowing for Control Plane and administrative connections.

Set `MANAGED_DURABLE_BRAIN_RESULT_CACHE_MESSAGES`, `MANAGED_DURABLE_BRAIN_RESULT_CACHE_BYTES`, and `MANAGED_DURABLE_BRAIN_RESULT_CONSUMPTION_THREADS` to tune cached result envelopes, their total byte budget, and concurrent result callbacks per Agent Service replica. Durable defaults to 128 messages, 32 MiB, and 32 threads.

`MANAGED_DURABLE_JDBC_SOCKET_TIMEOUT_SECONDS` bounds how long a borrowed connection waits for a PostgreSQL response. `MANAGED_DURABLE_JDBC_IDLE_TRANSACTION_TIMEOUT_SECONDS` bounds how long PostgreSQL holds an idle transaction. Both default to 10 seconds. Set either to `0` to disable that timeout.

Agent inference, Hands execution, recovery and parallel batches, Agent Service internal HTTP work, and Control Plane execution advances and channel jobs default to `0` for unlimited slots. Set a positive limit through `MANAGED_DURABLE_BRAIN_PARALLELISM`, `MANAGED_DURABLE_HANDS_PARALLELISM`, `MANAGED_DURABLE_HANDS_RECOVERY_PARALLELISM`, `MANAGED_DURABLE_HANDS_BATCH_PARALLELISM`, `MANAGED_DURABLE_SERVICE_PARALLELISM`, or Control Plane's `--execution-slots` and `MANAGED_AGENTS_CHANNEL_SLOTS`. Per-session ordering, ordered batches, authorization and resource budgets continue to apply. Java 21 and later use virtual threads for unlimited execution.

Compose shares one database account for development. Production uses separate database roles for migration, control, service and hands. Only Agent Service receives deployment model credentials through environment variables. init-env.sh preserves existing credentials, and start/stop scripts do not reset databases or volumes.

```sh
# From deploy/; credentials are generated once and preserved on subsequent calls.
./init-env.sh 2.1.0 registry.example.com/managed
# Fill .env: MQ gRPC endpoint, model bindings/credentials, environment provider.
docker compose --env-file .env up -d --wait
```

```sh
# From agentscope-examples/managed-agents, build images without pushing (choose one local platform).
python3 release/release.py images --version 2.1.0 \
  --repository registry.example.com/managed --platforms linux/arm64 --output /tmp/managed-images
```

Alternatively, build the executable JARs on the host and package them from `agentscope-examples/managed-agents`.

```sh
tools/managed-native.sh java
docker buildx build --platform linux/amd64 --load \
  -f docker/Dockerfile.plane \
  --build-arg JAR_FILE=agent-service/target/managed-agents-agent-service-2.1.0-SNAPSHOT-exec.jar \
  -t registry.example.com/managed/managed-agents-agent-service:2.1.0 .
```

Set `JAR_FILE` to each component's executable JAR. Build Control Plane from source with `Dockerfile.control` or package the Linux executable and compiled console with `Dockerfile.go-plane`.

### Model configuration

1. Choose Alibaba Cloud DashScope, OpenAI, Anthropic or DeepSeek under **Resources → Models → Add provider** and enter an API key. Saving adds the preset's common models. Availability depends on your provider account.
2. For a **Custom endpoint**, enter the provider name, protocol, base URL and key. Use HTTPS or an exact endpoint trusted by the deployment. Changing endpoint or protocol requires a new key. If the endpoint returns no model list, use **Add model** to register a model manually.
3. **Test connection** sends one short inference request and may incur a charge. Use **Edit model** to set context and output limits, generation parameters or a comma-separated list of `tenant/namespace` pairs. New models are available to all namespaces by default.
4. Select the model under **Agents → Definition → Behavior** or when starting a session in Chat. Adding a provider leaves the platform default unchanged. Use **Set default** on an unrestricted model to change it.
5. **Providers → Sync models** adds missing models, including previously deleted ones still listed in the preset or by the service. It preserves existing aliases, settings and scopes.
6. Select **Delete** on a model or provider row. Deleting a provider also removes its models. Removing the platform default restores the deployment default. Choose another model for Agents that explicitly reference a removed alias before starting new sessions. **Deployment** entries are managed through deployment configuration.

Control Plane and Agent Service must share `MANAGED_AGENTS_VAULT_MASTER_KEY`. Control Plane encrypts API keys, commits the catalog and queues a revision notification in one transaction. Agent Service obtains the protected catalog through its internal API and keeps a local projection. Updated keys for the same provider and endpoint also apply to future calls from existing sessions. Removing a model or restricting its namespaces affects new sessions. To revoke a key, invalidate it with the provider. After a source upgrade, run the Control Plane migration job before startup.

Example model alias catalog

```json
{"default":{"provider":"openai","id":"MODEL_ID","api":"openai-completions","credentialEnv":"MANAGED_MODEL_API_KEY"}}
```

| Role | Ports | Credentials |
| --- | --- | --- |
| Gateway | 18080 public | none |
| Control Plane + Console | 8080 management, 8081 internal | cp/rt DB, signing key, internal token, Vault key, RocketMQ producer |
| Agent Service | 8084 session API, 9084 worker callbacks | durable DB/ObjectStore, MQ, signing/internal/Hands tokens, Vault key, model credentials |
| Hands | 8085 health | durable DB/ObjectStore, MQ, Hands token, Vault key, Sandbox credentials |

Expose internal APIs only within a trusted service network; configure production TLS/network isolation. Object adapters are database/file/s3/oss; Agent Service and Hands must share the object store. Helm durable.objects=file mounts one shared RWX object volume into both roles. Control-plane workspaces/artifacts require RWX. Explicitly enabled development local Sandboxes use a shared sandbox volume; cloud environments do not. Set `strategy.type=Recreate` for a single replica that uses a pre-provisioned RWO disk. The Hands image includes Python 3 for the local Sandbox.

Create private role Secrets from the corresponding .env.example files. Do not inject an all-role credential Secret into every workload. Run schema.only=true jobs first, apply postgres-roles.sh as schema owner, then start workloads. The script requires psql 17 and reads passwords from the environment. Workloads do not create tables. postgres-init.sql creates initial schemas. There is no compatibility path for old portal/dp/ma runtime schemas or execution topics; use a new runtime database.

Keep database/object data, Sandbox identity records and the original Vault key together. Hands keeps tracking tools during Agent Service restarts. The new instance resumes pending work from durable records. Session deletion waits for cancellation before Sandbox cleanup; evidence and object records remain.

`durable.mqNamespace` selects the Helm topology prefix. Use `managed-mq-init.sh` for self-managed RocketMQ. For Alibaba Cloud RocketMQ, verify LiteTopic and wildcard consumption on the instance before deploying Durable.

[MQ](../docs/cloud-rocketmq.en.md) · [Architecture](../docs/durable-reconstruction.en.md)

## Team verification and offline installation

Run `tools/managed-native.sh test-team` from the `agentscope-examples/managed-agents` directory using the local fixture stack. On a dedicated local stack, `SAA_TEST_TEAM_FAULTS=1 tools/managed-native.sh test-team` replaces the Agent Service and Hands containers, then simulates a lost acknowledgement and an undelivered write. No external account is required.

After installing dependencies and preparing the SDK and RocketMQ, use `tools/managed-native.sh release NEW_DIRECTORY` for a checked build or `tools/managed-native.sh bundle NEW_DIRECTORY` to package existing images. Use `./run.py verify` and `./run.py up` in the resulting directory on the same architecture. Docker Compose, Python 3, Bash and OpenSSL are required. The CLI and ACP use Node.js 22. The offline platform defaults to 127.0.0.1:18081. Protect the generated `local/.env`. Use `tools/managed-native.sh test-bundle /absolute/path` on the development host to verify a running distribution. Stop it with `./run.py down`. Preserve data volumes and verify storage compatibility before changing versions.
