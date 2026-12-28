# Managed Agents on AgentScope Durable

Managed Agents combines platform configuration, authorization and environment management with recoverable execution. Its Java engine depends directly on the open-source `agentscope-durable` libraries. Durable has no dependency on this platform. This branch uses the new protocol and storage; it does not include legacy runtime compatibility or data migration.

## Runtime architecture

All clients use one Gateway endpoint. Pages, `/api/**` and `/hooks/**` go to Control Plane. Gateway sends `/v1/sessions` and its subpaths directly to Agent Service for session creation, Turn operations and SSE. `/api/sessions` remains a management API on Control Plane. Agent Service can still consult Control Plane over the private network for permissions, configuration and memory.

```mermaid
flowchart LR
  App[Web / CLI / SDK / ACP] --> GW[Gateway]
  GW -->|Pages / Management| CP[Control Plane + Console]
  GW -->|Sessions / SSE| API
  subgraph Service[Agent Service · JVM]
    API[platform] <-->|execution| SDK[AgentScope Durable + Harness]
  end
  API -->|Resolve resources| CP
  SDK --> Model[Model API]
  SDK <--> DB[(PostgreSQL / ObjectStore)]
  SDK <--> MQ[RocketMQ]
  CP -->|Access / releases| MQ
  MQ -->|Signed updates| API
  API -->|Session summaries| MQ
  MQ -->|Read index| CP
  MQ <--> Hands[Tool Worker]
  Hands -->|9084| API
  Hands --> DB
  Hands --> Tools[MCP / Sandbox]
```

| Component | Responsibility |
| --- | --- |
| Gateway | Routes client requests, strips internal credentials and blocks private paths. Each upstream checks user permissions. |
| Control Plane | Agent/environment/Vault/shared-memory resources, identity and policy, Team/Workflow/Task/Trigger, public product APIs and Webhooks |
| Agent Service · `platform` | Frozen admissions, caller policy and model-call budgets, snapshots/SSE, platform files/artifacts, child Runs and shared-memory routing |
| Agent Service · `execution.agentscope` | Native HarnessAgent, DurableRuntime, Turn scheduler, and remote executor assembly. Model credentials live in this role |
| Hands / Tool Worker | Durable command/control consumption, execution output/results, Sandbox lifecycle and MCP clients |
| common | Platform configuration, authorization and assembly; no second execution state machine |

Agent Service uses one `DurableRuntime` per replica. The API, Turn scheduler, AgentScope Harness and event subscriptions share the same backend. A session's pinned definition and checkpoint codec govern both initial execution and recovery.

The `execution` package defines three interfaces. `AgentExecution` exposes sessions and execution facts. `TurnAdmissions` commits a Turn together with authorization and budget information. `PlatformTools` calls platform policy, shared memory and child tasks in process. Only Tool Worker needs the private callback on port 9084. Tool commands and results travel over RocketMQ.

The public platform `runId` identifies the submitted request and maps to a Durable Turn. A kernel Run identifies an execution attempt. Workflows, SDKs and the console use the platform API.

## Session ownership

**Publishing an Agent** records a version and a change notification in one transaction. Agent Service uses the signed release reference to fetch the resource definition on a private connection. It resolves the model, workspace files, tool catalog, default mounts and grants before any Session exists. The shared store holds encrypted execution material and separate access records. The personal owner's private, shared and team configurations have separate bindings. The team configuration requires a valid `team.json`. A release hint after a successful edit lets other clients detect a stale head while RocketMQ delivery is pending.

**Creating a Session** binds a principal, immutable Agent version and resources to a new ID. The caller supplies an idempotency key. Retries reuse the original selection even after a release. The Session starts without a Turn. Only submitting input creates a Turn for the embedded Durable scheduler to claim. Active Sessions retain their chosen definition while permission changes apply independently.

**Managing a Session** uses Agent Service for metadata, forks, lifecycle changes, queries and SSE. A trigger, AgentTask or Endpoint can supply a correlation ID and a frozen resource contract over the private API. Agent Service retains that binding across retries. Existing contracts from before the upgrade remain readable. Go Team and Workflow orchestration continue to use their own APIs.

**Management queries** use a separate, eventually consistent index. Agent Service saves a versioned summary in the same transaction as a Session change, then sends it over RocketMQ. Control Plane ignores older updates and duplicate deliveries. The summary contains identifiers, title, lifecycle and timestamps. It carries no conversation history, tool output or credentials. Use Agent Service for authoritative state, authorization and execution.

## Sessions during a Control Plane outage

**User access.** Agent Service verifies the login, scope and session membership locally. Authenticated clients can inspect existing sessions, resume SSE with a cursor, submit new Turns, approve requests and cancel work. Revoking a login blocks subsequent requests from that login. CLI and ACP cache routing hints only. Agent Service still authorizes each operation.

**Execution.** Admission persists the execution grant with the caller and the Turn. Logging out does not cancel accepted work. Model preparation, tool intent and tool start check the current grants, lifecycle, original credential scope and membership. Account disablement and revocation affect future operations. Completed external effects cannot be undone by revoking access.

Control Plane records changes in a transactional outbox. RocketMQ carries login, account, scope policy and Agent release updates. Agent Service verifies signatures and commits the newest facts to shared storage before acknowledging them. `latestAgentVersion` indicates a published release. Existing sessions keep their frozen definitions. Propagation is asynchronous, so revocation takes effect after delivery.

Interactive access snapshots last one hour. Execution is authorized for up to 24 hours from the most recent policy issuance. Login, API key, membership and task deadlines may expire sooner. Healthy scopes renew every 30 minutes. If missing or expired access cannot be verified, the request returns 503. Explicit denials remain denials.

**New Sessions while offline.** An authenticated owner can open a first Session and additional Sessions against a prepared version while the login and grant remain valid. A published version number alone does not indicate readiness. A missing binding, an unseen version, application credentials, or an explicit environment, device or mount selection may require resource resolution. If unavailable the request returns `503`. Retry using the same idempotency key. Access denials remain in effect.

**Waiting for Control Plane.** Sign-in, resource management and loading the console require Control Plane. Tasks wait at operations such as shared memory, device access or resolving Vault credentials. Memory checks the existing execution ID for a receipt before reissuing an idempotent request. Hands resolves MCP credentials before marking the first dispatch. Background workers resume when the dependency returns. They cannot blindly repeat an ambiguous non-idempotent external effect.

## Execution and recovery

- Immutable Session definitions and idempotent Run admissions use request IDs. Durable owns execution state, leases/fencing, native journals, checkpoints, signals, public events and tool intents.
- Durable uses one NORMAL Turn dispatch Topic and five LiteTopic parents for Turn scheduling, owner controls, tool commands, cancellation and execution updates. Cancellation has its own consumer.
- SSE replays durable events using cursor/Last-Event-ID. Snapshots and deltas share string sequences. Disconnection does not cancel work; consumers advance their cursor only after successful processing.
- Native Harness context, workspace files, model calls and memory maintenance use Durable recovery boundaries. Restore/fork requires idle Sessions and finalized checkpoints. External Sandbox, MCP and shared-memory effects are not rolled back.
- Workspace `subagents/<name>.md` declarations freeze into child profiles at admission. Children use independent Durable Sessions/Runs, inherit the original caller, and support isolated/shared workspaces. Execution identity includes the parent Session.
- The `memory` tool provides get/search/put/delete within admitted stores. Version CAS and execution receipts commit atomically with resource changes. Query/cancel reuse the execution ID. The control plane rechecks ownership and live read-only environment policies.
- MCP endpoints and tool schemas freeze at admission. Hands resolves current Vault credentials only for the mounted server; explicit targets and placeholders control injection. Batches keep the same frozen mount boundary.
- Text file resources freeze into `resources/<filename>`; selected workspace skills use frozen files. File upload/download (8 MiB), artifact references and model-call budgets remain platform features.
- Session deletion prevents new work, cancels unfinished Runs, then cleans child Sessions and Sandboxes. Cleanup resumes after process restart. Logical deletion retains execution evidence and file/object records; it is not secure erasure or object garbage collection.

## Supported scope

Managed uses AgentScope Java with OpenAI Completions/Responses and Anthropic Messages bindings. Provider-specific model features remain provider-dependent. Hands supports explicitly enabled development local environments, E2B cloud environments, HTTP MCP and batches of allowed leaf tools.

A non-queryable external effect stays UNKNOWN if its result is lost; recovery neither fabricates completion nor blindly retries it. An uncertain E2B creation does not create a replacement Sandbox. There is currently no automatic unknown-Sandbox reconciliation UI. Archive retains the Sandbox; delete initiates cleanup. E2B Sandbox lifetime follows the provider's session TTL.

JEV middleware, runtime external skill repositories, catalog multiagent references and self_hosted environments are rejected at admission because they are not bound to this Durable execution path. Freeze skills/children into workspace definitions or expose external tools through MCP. Hosted/External runtimes and Go Team/Workflow remain platform features with their own capability contracts. Budgets count model calls, not tokens or monetary charges.

## Recovery and request validation

Agent Service loads each Session's pinned definition when it resumes a Turn. Agent Service and Tool Worker use Durable to reconnect to the original operation. When the provider supports cancellation, the worker can request it using the original execution handle. A non-idempotent operation whose outcome cannot be established stays `UNKNOWN` until reconciled. The platform does not expose `ExecutionStore.reconcile` through the public API or as a model tool.

HTTP and MQ requests use the same JSON Schema. The service rejects duplicate keys, multiple root values and numbers that would lose precision during canonicalization. Encode exact large values as strings.

## Shared Hands extensions

Agent Service and Hands use the same Durable `ToolBinding`: schema, target, definition version and digest.
Agent Service validates the digest in the tool-intent transaction; Hands validates it again when
resolving the target. Batch leaves retain frozen bindings and stable identities. `BatchExecutor`
owns bounded parallel admission, output, cancellation and recovery.

MCP discovery freezes the execution descriptor and any explicitly advertised query/cancel descriptors.
Control tools are not exposed to the model. `McpConnections` owns bounded connections and call Leases;
the platform scopes identities by Session and resolves current Vault credentials. Original-operation
lookup/cancellation requires the Durable MCP recovery contract. Ordinary MCP still remains UNKNOWN
when its result is lost.

`SandboxBindings` owns creation receipts, original-resource attachment, keepalive, caching and
idempotent cleanup. Platform code resolves environments, protects persisted state, determines shared
workspace ownership and authorizes deletion. Shared children use the root owner's frozen environment
and definition files. Query, cancellation and output never create a Sandbox; host shutdown never
destroys it. Development uses `LocalSandboxClient` with host permissions and the original shared
filesystem, without container security isolation. Deleting a root Sandbox requires closed admission
and settled Runs for every descendant, not just a terminal parent Session.

Production settings are independent:

| Environment variable | Default | Purpose |
| --- | --- | --- |
| `MANAGED_DURABLE_HANDS_PARALLELISM` | 0 | Start concurrency in each execution pool (0 for unlimited) |
| `MANAGED_DURABLE_HANDS_RECOVERY_PARALLELISM` | 0 | Separate recovery/cancellation capacity in each pool (0 for unlimited) |
| `MANAGED_DURABLE_HANDS_BATCH_PARALLELISM` | 0 | Maximum admitted leaves per batch, 0..128 (0 for unlimited) |
| `MANAGED_DURABLE_HANDS_COMMAND_CACHE_MESSAGES` | 256 | Maximum cached EXECUTE messages |
| `MANAGED_DURABLE_HANDS_COMMAND_CACHE_BYTES` | 16777216 | Byte limit for cached EXECUTE messages |
| `MANAGED_DURABLE_HANDS_COMMAND_CONSUMPTION_THREADS` | 32 | Concurrent EXECUTE callbacks |
| `MANAGED_DURABLE_HANDS_CONTROL_CACHE_MESSAGES` | 32 | Maximum cached control messages |
| `MANAGED_DURABLE_HANDS_CONTROL_CONSUMPTION_THREADS` | 8 | Concurrent control callbacks |
| `MANAGED_DURABLE_HANDS_PUBLICATION_SLOTS` | 32 | Concurrent result publications, including confirmation writeback |
| `MANAGED_DURABLE_HANDS_DRAIN_TIMEOUT` | 20s | Total drain deadline |

Top-level execution and batch leaves have separate Worker pools. Shutdown stops MQ admission,
waits for current provider calls and persisted event delivery, then drains the leaf Worker.
A deadline leaves durable work recoverable; process exit does not cancel remote effects.
Spring completes this lifecycle before destroying borrowed connections and stores. Health checks
include the Worker's admission state.

## Service restarts

A restart interrupts the local session API and inference together. Clients reconnect with their last committed cursor. A healthy replica resumes the same Turn from committed state. Tool Worker tracks remote work independently. When the outcome is uncertain, recovery checks the original execution before retrying a tool with side effects. Each replica scales API and inference capacity together. Worker capacity can be changed separately.
