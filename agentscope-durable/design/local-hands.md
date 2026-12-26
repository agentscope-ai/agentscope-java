# Run a local Hands worker over outbound SSE

**Proposal for [#4841](https://github.com/agentscope-ai/agentscope-java/issues/4841).** The launcher, configuration and pairing service below are design proposals. The existing worker already supports outbound SSE, a persistent execution ledger and [graceful drain](../../docs/dev/en/docs/durable/deployment/sse-and-mq.md). Keep those implementations.

## Deployment decision

Ship a separate executable JAR with a thin CLI over `SseHandsWorker`. A developer should be able to run it on a workstation without accepting inbound connections. A service manager can use the same process on a private-network host. Defer a Docker image and Spring Boot starter until the CLI configuration stabilizes. Neither the runtime nor the worker SDK should acquire a dependency on the launcher, a specific application or a platform database.

Proposed example for a paired workstation with one read-only capability.

```yaml
version: 1
endpoint: https://brain.example.invalid/hands/ws-27/
credentialFile: /run/secrets/hands-token
route: ws-27
ledger: /var/lib/hands/ws-27/ledger.db
parallelism: 2
recoveryParallelism: 1
drainTimeout: PT30S
tools:
  - binding: project.read.v1
    type: filesystem
    root: /srv/project
    operations: [read]
    maxBytes: 65536
```

Parse a single versioned configuration schema. A named environment override may replace the endpoint, credential **path** or ledger path. Reject unknown fields, duplicate bindings, missing credentials, unsafe roots and invalid limits before connecting. A proposed `check` subcommand resolves contracts and prints a redacted plan without executing tools. Require an absolute HTTPS base URI with a trailing slash because the SDK resolves relative paths. Keep credentials out of query strings, process arguments, logs and tool environments.

The launcher opens a private SQLite execution ledger using the JDBC record store. Preserve its directory across upgrades and reconnects. Keep the ledger outside all tool roots and limit access to the worker account. Refuse a ledger already bound to a different enrollment or route. Use the existing JDBC implementation initially and adopt the shared dialect entry after #4819. The ledger records local execution and pending publication. Brain still owns session admission and scheduling.

## Pairing, routing and authority

1. An authenticated operator creates a short-lived single-use pairing request for a tenant, user, device and approved tool set. The user confirms the displayed identity and endpoint on the target device. Exchange the code once over TLS. Store a revocable device credential in the OS secret store or an owner-only file. Pairing belongs to the host control plane.
2. Brain resolves an authorized destination **before** creating the tool call. A pool maps to a shared executor route. A personal destination maps to a dedicated opaque route registered for that tenant and user. A worker ID pins to a specific enrollment. Never select a route from model text or trust a self-asserted device ID.
3. Freeze the routed `ToolBinding` before computing its digest. Its executor participates in the digest. Configure a matching `HandsToolResolver` at the worker. A change of route or contract requires a new binding for new work. Existing retries, queries and cancellations retain the original identity and route.
4. The authenticated HTTP handler checks the principal against the endpoint route **before** opening the stream and checks route and session scope on receipts and events. Use a separate route-bound `SseHandsEndpoint` per destination. A mailbox queue is partitioned by route. A string identifying a route cannot authorize a connection by itself.
5. Use `transport` to attach credentials on each request. Use `authorize` to check incoming commands before admission and `authorizeStart` to recheck execution policy before a start, including delayed work. Reject unknown tools and mismatched digests. Rotate credentials with overlapping validity bounded by policy. Revocation closes streams and blocks future starts. Permit only authenticated recovery of outstanding outcomes.

| Destination | Eligible consumer | Offline or disconnected |
| --- | --- | --- |
| Pool | Any authorized replica on the shared route with access to the shared execution ledger | Another replica may recover using the same execution identity. |
| User or device | Worker enrolled for the selected private route | Wait for that route until the host deadline. Never send work to a pool as a fallback. |
| Specific worker | Current owner of the selected enrollment | Reconnect to its ledger. A replacement must prove ownership before it can resume. |

Initially provision routes statically, including per-device endpoints. For a larger fleet, add an authenticated registry mapping enrollments to endpoint instances with bounded idle eviction. Keep pending mailbox records independent of the lifetime of the HTTP connection. Capability advertisements can report availability and supported binding digests. They must never add an unapproved tool, alter a frozen binding or broaden a grant.

## Delivery and shutdown

| Step | Existing operation | Failure rule |
| --- | --- | --- |
| Claim | Worker opens `GET commands/stream`. Brain leases a message and supplies a delivery token. | An expired delivery may be claimed again. Reconnect with the SDK backoff and idle watchdog. |
| Admit | Validate route and authorize the batch. Persist each command locally before `POST receipts`. | On partial admission, replay fills the missing children. A stale token cannot settle a new claim. |
| Execute | Resolve the frozen binding and run under the ledger's execution identity. | Query a recoverable provider before repeating a side effect. Surface `UNKNOWN` when evidence is insufficient. |
| Report | Send pending events to `POST events` and confirm acknowledged publications. | A command receipt only confirms admission. Keep unacknowledged events for retry across restart. |
| Stop | On termination, mark unready and call `drain(timeout)`. Then call `close()` before releasing the ledger. | On timeout, keep publishing while the shutdown budget allows. Report incomplete drain, preserve the ledger and exit nonzero if forced to stop. |

Separate liveness from readiness. Report authenticated connectivity, pending publications, active calls and last successful handoff without logging arguments or file content. Never restart a draining instance. A successful drain does not imply that detached external jobs have finished.

## Local permissions

Default to an empty catalog. Each capability requires independent operator configuration and device approval. Approval records bind the user, destination, tool digest, normalized arguments, execution identity and expiration. Deny changed or expired requests. Keep cancellation and recovery available under separate narrow permissions.

| Tool | Proposed policy |
| --- | --- |
| Filesystem | Restrict operations to configured roots. Use race-safe traversal, reject symlink escapes and enforce read and write limits. Require approval for mutations. |
| Shell | Disabled by default. Allow named executables with typed argument schemas, a fixed working directory, minimal environment, time and output limits. Require per-call approval for side effects. |
| Local MCP | Only preconfigured server identities and selected tools. Never accept a server command or credentials from the model. Apply the same approval policy to delegated actions. |
| Sandbox | Require the configured isolation backend and explicit mounts, network policy and resource limits. Fail closed if isolation is unavailable. |

## Acceptance and rollout

- **Current invariant.** `DurableHttpRecoveryTest.privateRouteCannotBeClaimedByPoolOrSettledByAnotherSession` exercises two mailbox routes over one store, rejects cross-route publication and verifies session and token checks before a valid receipt. It tests mailbox isolation only. Existing recovery tests cover late connection, dropped receipts and drain timeout.
- **Launcher change.** Test configuration validation, redaction, startup with a persistent ledger, process replacement during admission and event retry after a lost acknowledgement. Verify no inbound listener is opened.
- **Pairing change.** Test replay of a consumed code, cross-tenant endpoints, revocation during an active stream, offline private routes, credential renewal and competing replicas. Verify no private command reaches a shared route.
- **Tool changes.** Ship the read-only filesystem first. Require isolated tests of policy denial, path confinement, output bounds and recovery after uncertain side effects before enabling each additional provider.

Defer bridging non-Durable `RequireExternalExecutionEvent` waits. Those waits need a separately defined owner for persistence, cancellation and result correlation. This design leaves the Durable wire messages unchanged.
