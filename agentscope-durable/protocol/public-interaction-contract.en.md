# Durable public interaction contract: operations, messages and events

[中文](public-interaction-contract.md)

Executable formats are in [schema.json](schema.json); the
[Java usage guide](../../docs/dev/en/docs/durable/index.md) covers application integration.
Only the current contract is supported: no old entry points, conversion, dual protocol or
compatibility paths. Reject version mismatches while preserving idempotency, fencing and recovery.

## 1. Shared concepts and lifecycle

The user API, Input/Message and PublicEvent/Snapshot form one language-neutral contract.
Java binds that contract; Future/Promise, callbacks and iterators can vary by language,
but operation scope, state conditions, identities, idempotency, events and errors cannot.

- SessionKey is namespace + sessionId. Session holds metadata, lifecycle and a Thread directory; creation atomically creates the `main` Thread.
- ThreadKey is SessionKey + threadId. ThreadBinding pins harness/definitionVersion/stateVersion. Each Thread owns its context, FIFO, checkpoints and execution lease; different Threads in one Session can run concurrently.
- Session / Thread lifecycle is OPEN/CLOSED. Nonterminal work prevents closure. A closed Session rejects new Threads, submissions and checkpoint restoration, while historical queries remain available.
- DurableTurn is a persistent logical task; Run is one native invocation, and each Step belongs to one Run.
  Native AgentRun shares runId with the persistent Run record. Recovery retains turnId and creates new runId/stepId.
  Pause persists intent; PAUSED confirms a safe boundary. Resume requires the observed revision.
- requestId identifies admission/control. turnId/runId/stepId/messageId/eventId/interactionId/executionId
  have distinct scopes and are not interchangeable.
- The Java backend accepts nonblank namespace, sessionId, threadId and requestId values up to
  256 UTF-16 code units. A supplementary character takes two units. For example, 128 emoji
  fit exactly. Appending one ASCII character exceeds the Java limit even though JSON Schema's
  `maxLength` counts Unicode code points. Provider tool `callId` and `parentCallId` instead
  follow the schema: up to 256 Unicode code points, including supplementary characters.
- Session idle is derived from queue/Turn state. QUEUED/RUNNING/WAITING/PAUSING/PAUSED/CANCELLING are nonterminal;
  SUCCEEDED/FAILED/CANCELLED/CONVERTED are terminal. TurnView.output is public JSON; AgentScope returns Message.
- DurableRuntime is Java's sole assembly, business-operation and lifecycle entry. It creates, gets
  and lists Sessions directly. Session/Thread/Turn handles retain rehydratable identities.
- API-only Runtime needs no Agent/model/Executor, scans or claims. Explicit start with execution
  configuration starts Brain; missing execution configuration fails. Closing Runtime/subscription/
  Future never cancels durable tasks or closes borrowed infrastructure.
- Managed Agents uses the same contract as other applications; Durable has no platform dependency.

Public requests, privileged Backend requests, Hands ExecutionMessages and native JournalEvent
are separate boundaries. Public facts are not commands to execute. MQ is not required for user requests.

## 2. Envelopes, scopes and operations

Protocol is `durable.v1`. Requests are `{version, operation, payload}`; success is
`{version, result}`; errors are `{version, code, message}`. One schema validates fields,
nulls, portable numbers and event types. Reject unknown fields/operations/reserved types,
version mismatches and duplicate JSON keys. RFC 8785 digests use [vectors.json](vectors.json);
never round a number before computing identity.

Public HTTP accepts only userRequest, never claim/commit/Frame/object contents/result writes.
All page limits are 1..1000; cursor is explicitly string or null. List cursors differ from
event cursors and bind query scope. Pagination is not a cross-page snapshot; newly admitted
entries can appear on subsequent pages.

| operation | payload (required unless schema says otherwise) | result |
| --- | --- | --- |
| capabilities | `{}` | protocolVersion, operations, registered definitions, checkpointHarnesses |
| createSession | session, definition (registered name), metadata (nullable) | SessionView; atomically creates the primary Thread and pins its binding |
| getSession / closeSession | session | SessionView; missing lookup is NOT_FOUND, never implicit creation |
| listSessions | namespace, cursor, limit | SessionPage(items, cursor), namespace-scoped |
| createThread | session, threadId, definition | ThreadView with pinned definition versions |
| getThread / closeThread | session, threadId | ThreadView |
| listThreads | session, cursor, limit | ThreadPage(items, cursor) |
| listTurns / history | session, threadId, cursor, limit | TurnPage / HistoryPage, Thread admission order / first-message order |
| submit | session, threadId, requestId, input | TurnReceipt(thread, requestId, turnId) |
| getTurn | session, threadId, turnId | TurnView |
| getThreadState | session, threadId, name | Latest Thread-owned business value, definition version and revision, or null before its first write |
| getUsage | session, optionally narrowed by threadId, turnId and runId | Calls, requests, retries and known tokens by provider, model and purpose, with tool reports kept separate |
| getTaskGraph | session, threadId, turnId | Blockers, Runs, Steps, model calls, tool positions and delegation links at one committed revision |
| getTurnProgress | session, threadId, turnId | TurnProgress with a consistent cursor, blockers and retained verification facts |
| getJob | session, parent threadId, jobId, nullable turnId | JobView with the child Turn, waits and interaction IDs. Remote jobs include the last observed remote state and its confirmation flag |
| listJobs | session, parent threadId, nullable status, cursor, limit | JobPage scoped to the originating Thread. Status filters local child Turns |
| commandJob | session, parent threadId, command | JobCommandReceipt for an admitted control or follow-up Turn |
| getRun / listRuns | session, threadId, turnId, runId / cursor, limit | RunView / RunPage; read-only invocation history |
| getStep / listSteps | session, threadId, turnId, runId, stepId / cursor, limit | StepView / StepPage scoped to the Run |
| getModelCall / listModelCalls | session, threadId, turnId, runId, modelCallId / nullable stepId, cursor, limit | ModelCallView / ModelCallPage; read-only request provenance and usage |
| control | session, threadId, command | CommandReceipt including requestId, turnId, operation, status, cursor, and acceptedAt for accepted commands |
| cancelActiveTurns | session, requestId, optional threadId | ActiveTurnCancellation with the selected started Turn identities and acceptance time |
| interactions | session, threadId, turnId, optional answerableOnly | Pending interactions by default. Set true for requests still open to manual responses. Submission checks for conflicts again |
| snapshot | session, optional filter | Scoped Snapshot consistent with sequence/cursor |
| events | session, cursor, limit, optional filter | EventPage with events, cursor, highWatermark, scannedSequence, and highWatermarkSequence |
| eventsBefore | session, cursor, limit | EventPage newest first, strictly before the cursor. A null cursor starts at the latest retained event |
| getToolExecution | session, threadId, turnId, and exactly one of callId or executionId | Committed tool execution view |
| checkpoints | session, threadId, after, limit | CheckpointMetadata list; after is a Thread checkpoint position, not event cursor |
| checkpointHistory | session, threadId, after, limit | Same pagination. Returns metadata, settled and eligibility. CANDIDATE requires validation at restore time. Other values are UNSETTLED, RESTRICTED, INCOMPATIBLE_BINDING and RESTORER_UNAVAILABLE |
| restore | session, threadId, position, expectedPosition, requestId | CommitReceipt |
| fork | session, threadId, position, target (ThreadKey), requestId | ThreadView; another Thread in the same namespace, inheriting the source binding |
| forkSession | session, threadId, position, target (SessionKey), requestId | SessionView; a new Session in the same namespace whose main Thread inherits the source binding and selected checkpoint |

Creation with identical identity/parameters is idempotent; changed definitions or Session metadata conflict.
Retrying creation after closure does not reopen the object. Admission and the `control` operation share
`ThreadKey + requestId` for deduplication. Within a Thread, retrying the same request returns the original
receipt. A change to the operation, target Turn or content returns CONFLICT. Different Threads in one
Session can use the same requestId independently. The `cancelActiveTurns` receipt is scoped to the Session.
SessionKey/threadId/turnId suffice for lookup from another process. Reads never claim/execute.
Session submit/call are primary Thread conveniences, normalized to the same operation.
Session getTurn/listTurns/history also target the primary Thread by default. Callers obtain a
specific Thread handle before addressing any other Thread. Protocol requests always carry an
explicit threadId; Session conveniences do not change the storage scope.
Session/Thread creation needs registered definition/definitionResolver; existing lookup needs no local Agent.
Fork can create a target Thread in an existing Session, but never implicitly creates a Session;
use `forkSession` for a new destination. It commits the Session and its baseline together.
The original request can be retried against that destination after a lost response.
Authorize namespace listings and every Session operation; fork
checks source and target separately. Cursors do not replace authorization.

`getUsage` reads a committed snapshot. `total` and `models` cover the same consumption.
A `model.call.started` event with `collecting=true` receives a queued reply. The dispatch Run owns the call count and the receiving Run owns the reported tokens.
`tools` counts each tool call once by name and takes the latest `usage` reported via `tool.call.updated`, separately from model totals.

Model calls are diagnostic records under Run/Step, with no new scheduling or control object.
`model.call.started/ended` describe logical calls; `model.request.started/usage/ended` describe
individually observed requests. They share the checkpoint/native-fact/public-event transaction.
Each transport retry has its own requestId and increasing attempt. Committed-result replay creates
no call or request; inspect the original Run. ModelCallView sums known token counts once per requestId,
including reported portions of failed requests. usageComplete requires a successful call and complete
input/output totals for every request. Missing counts stay null; details are subsets, never additional
tokens. These facts do not infer prices or final provider bills.
PROVIDER_ATTEMPTS observes the shared provider-request boundary. MODEL_CALL means a custom model
exposes only the logical call: an empty requests list does not mean no external request, and
usageComplete remains false. Opaque SDK retries are outside this boundary. Calls/requests lacking an
end fact become LOST in queries after their Run ends or loses ownership, retaining known usage
without fabricated completion times. Nullable stepId accommodates auxiliary calls outside a Step
without placeholder steps. List cursors bind Thread/Turn/Run/Step scope. These records/events expose
neither raw model input nor private reasoning.

## 3. Typed controls and state conditions

ControlCommand contains turnId, requestId, kind, target, value, expectedRevision.
Unused target/value are null. expectedRevision is the Turn revision for RESUME, the
input revision for EDIT_QUEUED and STEER_QUEUED, and zero for other controls. Java methods hide
these placeholders. Deduplicate by `ThreadKey + requestId` using the entire command digest.
Identical retries return the original receipt. A changed command returns CONFLICT.
Validation, signal, public input and receipt commit in one authoritative transaction.

| kind / Java method | target / value | Condition and effect |
| --- | --- | --- |
| STEER / `turn.steer(requestId, Input)` | null / Input | Active nonterminal Turn; instructions at the next native reasoning boundary |
| EDIT_QUEUED / `thread.editQueuedInput(requestId, turnId, expectedInputRevision, input)` | null / Input | Updates an unstarted user Turn at the observed input revision and preserves message identity and position |
| STEER_QUEUED / `thread.convertQueuedToSteer(requestId, sourceTurnId, targetTurnId, expectedInputRevision)` | Source Turn ID / null | Moves the observed queued input to the active Turn in the same Thread. The source becomes CONVERTED |
| INJECT / `turn.inject(requestId, Input)` | null / Input | Same condition, context input; no system elevation or immediate model interruption |
| WITHDRAW / `turn.withdraw(requestId, signalId)` | Original control requestId / null | Existing unapplied signal; atomic race with apply, already applied is CONFLICT |
| CANCEL / `turn.cancel(requestId)` | null / null | QUEUED cancels immediately; active cancellation verifies outcome; terminal result stays unchanged |
| RESPOND / `turn.respond(requestId, interactionId, response)` | Interaction.id / JSON | Same Turn, pending, non-automatic; boolean confirmation or JSON external_execution |
| PAUSE / `turn.pause(requestId)` | null / null | Without an active owner, immediately PAUSED; active execution becomes PAUSING until a safe-boundary handoff |
| RESUME / `turn.resume(requestId, expectedRevision)` | null / null | Only PAUSED with the observed revision; unsatisfied tool/interaction/signal conditions remain WAITING; never reopens terminal work |
| SIGNAL / `turn.signal(requestId, key, value)` | `x.*` key / JSON | Extension only; cannot forge internal/input/interaction controls |

Except CANCEL and identical retries, terminal/cancelling controls conflict. A second
response with a different requestId also conflicts until the first is validly withdrawn.
User responses cannot overwrite automatic Worker results. Clients do not assemble internal
signal keys: Control.requestId is signalId; Interaction.id is the response target;
Interaction.requestId identifies the native request.
When AgentScope records a tool interaction, it preserves the provider's call ID in
`Interaction.requestId` and writes a compact wait key if the literal key would exceed
256 UTF-16 code units. A manual result requested after approval has its own interaction `id`
and wait key for the same call. Within a Turn, compare `Interaction.key` with
`signal.accepted.data.key` to correlate a response with its interaction. Snapshots, replay and
live delivery expose the same opaque key. After withdrawing an unapplied response, answer
the same interaction using its original `id` and a new control `requestId`.

A matching key or a replayed approval receipt does not tell you what is answerable now.
Read `turn.answerableInteractions()` after reconnecting. For an `external_execution`
interaction awaiting a manual result, call `turn.respondTool` with its `id`, a new control
`requestId`, and the tool response. Retrying that submission uses the same control `requestId`.

Receipt status=accepted acknowledges admission, with the owning Thread cursor after that transaction.
The public `editQueuedInput` and `convertQueuedToSteer` operations return `messageId` and
`inputRevision`. Conversion also returns `sourceTurnId` alongside the target `turnId`.
Model reply controls in the reserved `x.model:` namespace return status=ignored for superseded generations, sealed calls, and completed or cancelling Turns. Consumers acknowledge these deliveries. Model generation begin commands receive a transactionally assigned epoch, and collectors seal the current epoch atomically before dispatching tools.
signal.applied/withdrawn, interaction.resolved and Turn terminal events report subsequent facts.
A SUCCEEDED commit requires accepted steer/inject input to be applied or withdrawn. Input admission and success compete at the same transaction boundary: input admitted first cannot be discarded when an invocation returns normally, and a Turn completed first rejects new controls. AgentScope retains turnId and uses a new Run when more input needs processing.
Backend admission defines FIFO within each Thread: WAITING/PAUSING/PAUSED block later tasks. Queued cancellation need not wait for the head.
A PAUSE receipt acknowledges intent; observe PAUSED to confirm that the invocation stopped. Pause does not cancel
dispatched Hands operations. Tool results, signals and answers remain durable without automatically resuming.
RESUME no longer takes waitingKey or creates a wakeup signal: it removes explicit pause and checks the original
waiting conditions again. Pause and completion compete transactionally; cancellation prevents resume.

## 4. Operations, public messages and events

Input is `{schemaVersion, content[]}`; Message is `{schemaVersion, messageId, role, content[]}`.
Content supports text/image/audio/video with URL/base64 sources; a URL does not promise upload/access.
PublicEvent has schemaVersion/eventId/session/threadId/turnId/runId/stepId/sequence/cursor/occurredAt/type/data.
occurredAt is the storage transaction timestamp in Unix milliseconds and stays the same during replay.
runId/stepId are null when inapplicable; task admission does not invent invocation identity, and Step
events identify their Run. sequence is a decimal position in the selected stream. cursor is opaque
and bound to a Thread stream or the merged Session stream. Checkpoint positions, output byte offsets
and Hands sequences are separate. Public views never expose native checkpoints or reasoning state.

| Operation/fact | Public messages and events |
| --- | --- |
| submit | Atomic turn.queued + user message.completed. AgentScope emits input.applied with the original Message identity when native input enters a checkpoint |
| steer / inject | signal.accepted + user message.completed; later applied or withdrawn |
| convert queued to steer | signal.accepted + turn.converted in one transaction; turn.converted is visible to both Turns and carries the relocated message with its original ID |
| respond | Same, with interactionId in message data; emits confirmation.applied on committed approval consumption and later interaction.resolved |
| cancel | turn.cancel_requested; queued cancelled in the same transaction, active cancellation verifies real outcome |
| cancelActiveTurns | turns.cancel_requested records the selected set, then turns.cancel_applied when all selected Turns settle |
| Session activity | session.activity_changed records running, idle, exhausted recovery, or the outstanding manual interaction IDs |
| pause / resume | turn.pause_requested, turn.paused, turn.resumed; no user chat message |
| extension signal | signal.accepted; execution advances only after its waiting condition is satisfied |
| restore / fork / forkSession | checkpoint.restored after settled/version validation and target checks |

Public input message ID is `input:` + hash([turnId, requestId, inputKind]) using the current
DurableJson canonical digest. inputKind is submit/steer/inject/respond and requires requestId
and Message; respond requires interactionId. A structured manual tool response
`{type:"tool_response",error,content[]}` retains its content and reports `toolError` in history.
Other JSON responses are represented as JSON text. These messages record admission. Withdrawal retains history,
with signal.withdrawn marking non-application. History reads the backend's public projection,
not republished native user logs. Event pruning preserves projected messages.

One Turn can have multiple assistant messages. AgentScope identifies reasoning messages by logical
reasoning position within the Turn: a new Run/Step does not change messageId, while a new reasoning
round creates a different message. Actually requesting the model again at the same position increments
attempt. Replaying a committed model response retains attempt and replaces incomplete presentation
text with a higher revision. Final content edits also increment revision; recording the same completed
message again emits no duplicate. A newer committed attempt or revision replaces the projected message.
`message.completed` carries the complete public presentation. AgentScope commits the middleware-processed
native presentation atomically with the journal. Message projections may include runId/stepId. The first
committed sequence orders history. See [projection-vector.json](projection-vector.json).

Tool-call views share snapshot.projection.tools, keyed by `tool:` + hash([threadId, turnId, callId])
using the same DurableJson canonical digest. Local and Hands tools use the same call view; only real
external executions carry executionId. Views retain threadId, turnId, available Run/Step links, first
sequence and merged data. In data, name/arguments describe the public request, content contains the
result. Native execution parameters must not expose
host-injected credentials or configuration. Received results remain distinct from applied results.

Hands `ExecutionRequest.call.origin` identifies the original tool intent with `{runId, stepId}`.
Custom execution outside an invocation may explicitly use null; auxiliary operations may have a null stepId.
The AgentScope adapter takes provenance from each native interaction, so a batch covering multiple Steps
never attributes every call to its last Step. Origin participates in the full request digest and survives
redelivery, takeover, batch expansion and Sandbox routing. Changing it under the same executionId is rejected.
`tool.requested/dispatching/result.accepted` correlate with that original position.

Result application commits use `appliedResults: [{executionId, appliedAt: {runId, stepId}}]`, stored atomically
with the checkpoint. An active invocation requires an application position; host settlement after an invocation
ends uses null without inventing a Run/Step. `ToolExecution.appliedAt`,
`tool.result.applied` and the tool projection's `data.appliedAt` identify where the result actually entered
native state, often a new Run/Step after recovery; `data.origin` remains unchanged. Receipt does not mean
application, and a stopped original invocation does not prevent accepting late Hands results. This contract
replaces string appliedResults directly, without old-format readers or writers.

| Call event | Payload and behavior |
| --- | --- |
| tool.call.updated | callId, status; optional name, arguments, messageId, content, reason. Status is REQUESTED/RUNNING/WAITING/SUCCEEDED/FAILED/CANCELLED/DENIED/UNKNOWN |

The tool.requested/dispatching/result.accepted/result.applied facts describe external
execution and merge by callId into the same view. UNKNOWN means the execution outcome is
unconfirmed, never that retrying is safe or cancellation is complete.

Core event families: session.created/closed; thread.created/closed; turn.*; run.prepared/started/ended/lost; step.started/phase_changed/ended;
signal.accepted/applied/withdrawn; interaction.requested/resolved;
message.completed; tool.call.updated; tool.requested/dispatching/progress/result.accepted/result.applied;
artifact.published; checkpoint.restored; turn.recovery.

For a suspended Run that requires external input, `run.ended.data.interrupts` is an optional,
non-empty snapshot of its pending manual interactions. The snapshot is fixed at commit time and
does not change after a reply. Older events may omit it. `turn.waiting` is a separate Turn-level fact.

Hands sends display-only stdout and progress directly to opted-in subscribers using
`tool.output.delta` and `tool.progress.delta`. Output carries Base64 bytes and offsets.
The execution ID, worker generation and preview sequence identify the live stream.
Reconnecting clients resume committed decisions by cursor. Display frames have no
resume cursor. Tools that require retained output can return an artifact reference.
Application extensions use `x.<namespace>.<name>` and cannot replace core lifecycle facts.

Session/Thread creation and closure emit events within the resource transaction. Creating a Session
also emits thread.created for its primary Thread. Repeated creation/closure adds no lifecycle event;
failed commits leave neither resources nor events. Retry a lost receipt with the same creation spec
or closure target. Payloads are SessionView/ThreadView, OPEN for created and CLOSED for closed.
These events carry no Turn/Run/Step; Session events also have null threadId. Agent commits cannot
inject them. Notifications follow commit, with polling compensating for lost notifications.

Snapshot projection.session contains the session resource view; projection.threads maps threadId
to ThreadView. They share sequence/cursor with message projection. Resource replay and snapshots
agree with direct queries; event pruning retains resource state. A Thread filter retains only that
Thread resource and sets projection.session to null. Turn/Run filters exclude resource lifecycles,
with projection.session null and projection.threads empty. Query getSession/getThread for current
parent resources rather than treating a view without parent-event subscriptions as live parent state.

`session.subscribeEvents(options, callback)` with `fromSnapshot()` delivers a consistent snapshot
followed by events after its cursor. Use `after(cursor)` to resume replay. By default, replay starts at
the retained beginning. An expired cursor produces a `SnapshotReset`. Successful callbacks
acknowledge and failed callbacks redeliver, so external effects must be idempotent. `filter` is `{threadId, turnId, runId}`, with nullable fields; omitting it selects the entire Session.
A non-null turnId requires threadId, and runId requires turnId. Validate full ownership: wrong targets
return NOT_FOUND and missing parent identities return INVALID. Selection does not extend the host's
Session authorization. Java uses EventFilter; Thread/Turn shortcuts delegate to the same public
operation, with identical local and HTTP behavior.

Each Thread has an independent sequence, cursor, watermark and retention boundary. With a threadId,
limit bounds scanned events on that Thread. An empty Turn or Run selection can still advance that
Thread's cursor. `scannedSequence` and `highWatermarkSequence` are decimal strings in the selected
stream. Replay reaches a captured watermark when its scanned sequence reaches or passes it.
The unfiltered Session view merges the streams at read time and encodes their offsets in a separate
cursor. The merged sequence is computed from these offsets when reading. Resume with a cursor from
the same stream.
Turn snapshots exclude sibling Turns. Run snapshots retain their
Turn's logical state and projection records currently associated with that Run; they are not complete
historical task snapshots. Select messages, tools, artifacts and interactions by explicit associations
rather than inferring cross-Run ownership.

Use `new EventProjection(sessionKey, filter)` and the same filter for resynchronization. Whole-Session
streams still require consecutive sequences; filtered streams are sparse and rely on server cursors
for completeness. Sequence gaps alone cannot prove loss. A filter within the same Thread can reuse its
cursor. Fetch a snapshot when changing streams or backfilling records previously excluded by the filter.

SSE accepts namespace/sessionId, cursor and optional threadId/turnId/runId. Reject duplicate and
unknown parameters. Last-Event-ID takes precedence; validate ownership and the initial cursor before
HTTP 200. `durable` frames carry PublicEvent. When a page ends with excluded records, a `cursor` frame
uses the scanned cursor as its id and `{}` as data to advance reconnection. This is transport control,
not a public event, and allocates no sequence. Midstream expiry sends `resync`; fetch a snapshot using
the same filter before reconnecting. Disconnecting never controls the Turn.

session.call is submit + await; session.stream is submit + Turn observation. await/result return
full TurnView, retaining failures/cancellations; nonterminal result is CONFLICT. Timeout ends only
the wait and retains task identity. Fork records the target Thread restoration in the target Session timeline;
inherited native history is private recovery state, never fabricated past public events.

## 5. Delivery guarantees

Public `message.completed` events are persisted and replayable. Opted-in live `message.delta`
and `tool.arguments.delta` previews have no durable sequence or cursor.
Consumers resume with a cursor and snapshot from the same stream when necessary;
they do not reconstruct state from private native logs. A control receipt confirms
admission, while application events or the resulting Turn state confirm processing.
User input does not acquire system privileges, and public events exclude private reasoning.

## 6. Capabilities, errors and recovery

Public capabilities reports operations, registered definition names and checkpoint bindings;
it does not enumerate every dynamic resolver configuration. `runtime.executionCapabilities()` exposes
Harness recovery/media/events and Executor query/cancel/output. API-only Runtime can bind codecs;
unbound restore is INCOMPATIBLE. Native checkpoints must match harness/definitionVersion/stateVersion.
Portable public protocols do not imply native cross-Harness checkpoint conversion.

| Error | Handling |
| --- | --- |
| INVALID | Fix fields/types/ranges/cursors/operation rather than blind retry |
| NOT_FOUND | Session/Thread/Turn/interaction is absent in the requested scope |
| CONFLICT | State/revision/definition/idempotency mismatch; query before choosing a new action |
| INCOMPATIBLE | Current Harness/codec/protocol capability is unsupported; no downgrade or effect replay |
| CURSOR_EXPIRED | Obtain a consistent snapshot/new cursor, without task resubmission |
| UNAVAILABLE | Outcome can be uncertain; retry the same requestId/content or query, never assume non-admission |
| FENCED | Internal ownership lost; stale executor stops writing, not a request to resubmit user work |

Authentication/authorization belongs to the HTTP host and must prevent unauthorized invocation.
Durable state is authoritative; notifications only prompt checks. Brain scans/lease takeover run
independently of queries/SSE/resume and progress without users. Hands UNKNOWN requires checking the
original executionId, not issuing a new start to invent success.

Invocation failure recovery is part of the public Turn view: nullable `recovery` contains
`failures`, the frozen `policy` (`maxRetries`, `initialDelayMillis`, `maxDelayMillis`), `retryable`,
nullable `retryAt` (absolute Backend time in milliseconds), and `message`. The `turn.recovery`
event carries the same record. `maxRetries` counts additional attempts; a retryable failure allows
another invocation only while `failures <= maxRetries`. `retryAt` is null when recovery has stopped.
The first recorded failure fixes policy for the Turn; successful intermediate work, new hosts and
pause/resume do not clear its cumulative failure count. Backoff does not bypass existing waits.

Privileged Backend operation `recordFailure(lease, failure)` records at most one failure per lease
epoch. Same content returns the original receipt even after owner replacement; changed content
conflicts, and an unrecorded stale owner is fenced. The failure report contains `retryable`, `message`
and `policy`. Counters, invocation facts, recovery/wait events and ready scheduling commit together.
This operation is not a public user control or a license to re-execute an external effect.
Stopped recovery reconciles/cancels original tools and reaches FAILED only after their outcomes
are known; pause/cancel still take precedence. WAITING may therefore have no `waiting` condition
when a recovery record or outstanding tools explain it. Java defaults to 3 retries with 1s initial
and 30s maximum delay. Other implementations must preserve the persisted policy and these semantics.

HarnessAdapter uses settle(context, status, error) for failed/cancelled native settlement. AgentScope atomically commits interaction cleanup, real result application, checkpoint and terminal Turn; a failed write cannot acknowledge applied early.

## 7. Conformance vectors and Harness checklist

[user-workflows.json](user-workflows.json) covers executable admission/retry/history/events/queued
cancellation/content conflicts/unknown fields/internal-operation rejection. `$turn` binds the actual
generated identity. [vectors.json](vectors.json) covers digests/numbers/identities;
[projection-vector.json](projection-vector.json) covers attempt replacement, late deltas, large
sequences and public input. Java local/HTTP share UserApiContract, including control races,
interactions, recovery and lifecycle. Shared vectors are conformance targets for other implementations;
the supplied language binding is Java. Other implementations must validate the same contract independently.

| Harness concern | AgentScope Java mapping/constraint |
| --- | --- |
| Input/output | DurableMessages ↔ Msg; final public Message, no native objects in user protocol |
| Scheduling identity | ThreadKey isolates state; Durable Turn → turnId; native AgentRun shares RunView's runId, no AgentSession dispatcher |
| steer/inject | Invocation-scoped AgentExecutionHost applies/records consumption before reasoning, retaining user role |
| Approval/manual tools | Pending interaction → atomic respond → native recovery; no forged automatic results |
| Tool handoff | Atomic checkpoint/intent; Backend result resumes original Turn; native checkpoint precedes applied |
| Recovery | Codec checks versions/settled and restores logs/state/allowed resources; no replay of unverifiable effects |
| Public projection | Input published once; assistant attempt/revision replacement, no private state |
| Unsupported capability | Explicit rejection, never changed semantics or fabricated terminal outcomes |

## Child delegation protocol

Delegation uses the Executor boundary. Backend `delegate`, `delegation` and `cancelDelegation` are privileged
infrastructure operations. `delegate` atomically persists the target Thread, child Turn, frozen target/input
and parent/child mapping. The target may be new or explicitly reused, within the parent's Session and with a
matching ThreadBinding. One parent executionId identifies one mapping; retries consult persisted facts.

`TurnView.parent` is `{thread, turnId, executionId, origin}` or null; origin uses RunStepRef.
`ToolExecution.delegation` and the public tool projection's `data.child` are `{thread, turnId}` or null.
A null child in DelegationView is valid only for cancellation before admission with cancelRequested=true;
it is neither a successful result nor an omitted child. Parent pause does not propagate to children. Parent
cancellation affects only the mapped child Turn. Cancellation arriving first resolves no target and creates
no Thread/Turn. Original Run/Step and request digests stay fixed. Reject cross-Session targets, same-Thread
queues and dependency cycles formed by unfinished delegations.

| Event | Scope and payload |
| --- | --- |
| tool.delegated | Parent Thread/Turn and original Run/Step; executionId, callId, child |
| tool.delegation.cancel_requested | Parent scope; executionId, callId, nullable child. Acknowledges intent, not proof that the child stopped |
| turn.delegated | Child Thread/Turn with null Run/Step; payload is the parent reference, never the parent's Run misattributed to the child |

A child terminal transaction also records the result in a durable outbox. The parent applies delivery
to its persistent inbox once per child Turn ID. The outbox is acknowledged after the inbox commits.
A crash in between can replay the same message safely. RocketMQ carries a parent Thread notification.
Repair discovers pending outbox records after lost hints or restarts. The embedded runtime uses the
same records without MQ. The parent still commits the result's application with its checkpoint.

`DelegationTarget.detached=true` admits a detached Job on the dedicated child Thread derived
from the parent execution ID. That execution ID also identifies the Job. The privileged
Backend operations `job`, `jobs`, `commandJob` and `awaitJob` are privileged and scoped to the
originating Thread. `job` reads the latest admitted child Turn unless a specific Turn ID is
supplied. The Job list applies its optional status filter to the scanned page and advances the
cursor by scanned entries. `commandJob` records a stable receipt on the child Thread. `STEER`
targets the active child Turn at a reasoning boundary. `ENQUEUE` admits another Turn on the same
child Thread with the same Job identity. `CANCEL` cancels the selected child Turn.

A wait is tied to an admitted `await_job` execution and its frozen arguments. The latest child Turn
ID and the storage-clock deadline are fixed on the first registration. Parent-side delivery records the wait
outcome and the originating Thread's scheduling work together.
Timeout ends the wait. The child Turn owns the lifecycle of an admitted Job.

The detached target freezes `wakeOnCompletion` at admission. The parent Thread retains
the Job ID, child reference, terminal status, and a bounded preview until a reasoning
checkpoint consumes the notice or applies the matching terminal `await_job` result.
An idle, open Thread can admit an automatic Turn when wakeup is enabled. Its
`turn.queued` event has `data.source = "background"`, and its `inputMessageId` is null.

`INTERRUPT` requires the target Turn ID. Cancellation and replacement admission commit in
one transaction. The replacement follows the child Thread's FIFO queue and runs after the
old Turn settles. Terminal settlement closes pending interactions. If a background reporting
Turn fails before applying a result, the result can trigger one more wakeup. Explicit
cancellation leaves the result available to a later user Turn.
