---
title: "Build a Session service with Durable"
description: "Bind versions, handle authorization callbacks and deploy admission and execution in separate Java processes."
zh_link: /dev/zh/docs/durable/applications/managed-agents/custom-service
---

Embed the Durable SDK in a Java application when you need to own the API, run your own execution processes or handle authorization callbacks. A support ticket that spans shifts illustrates which records the application keeps and how to split admission from execution.

For an existing Managed Agents deployment, use the [platform Session API](/dev/en/docs/durable/applications/managed-agents/sessions). The `/api` and `/events` routes and the `durable.v1` protocol below belong to a separate example.

A support representative asks an agent to check a refund. The customer needs to renew access to an account, so the ticket stays open overnight. By the time the customer grants access, the platform has released a new version of the agent. The next representative opens the original ticket and sees the earlier checks, the authorization request and the outcome.

![The platform manages versions, tools and permissions. The Session API calls the embedded DurableRuntime in the host application to schedule the agent and save progress.](/imgs/durable-applications/managed-agents-en.svg)

The diagram shows the Session API and agent [in one process](/dev/en/docs/durable/deployment/in-process). The platform checks permissions, selects a version and routes requests to the right Session. The host application embeds `DurableRuntime` to schedule Turns and record progress and wait conditions. The Harness builds context, calls the model and selects tools. If the API and execution hosts need to scale separately, each execution host still embeds the runtime.

## Publish a recoverable agent version

**Run accepted work with the definition bound to its Thread. Check current permissions on every resource access.** When support changes the default version of `refund-assistant` from `v1` to `v2`, new Sessions use `v2`. A host that supports `v1` handles the original ticket. Revoking account access must take effect even in an older Session.

| Platform resource | At publication or Session creation | When work resumes |
| --- | --- | --- |
| Agent definition | Resolve the release alias and retain instructions, model settings, Harness and adapter versions | Load a compatible definition and read the checkpoint format bound to the Thread |
| Tools, Skills and MCP | Record tool schemas, allowed MCP tools, Skill package versions and execution methods | Combine the manifest with current permissions. Support lookup, callbacks or cancellation by the original remote job ID |
| Identity and connections | Distinguish personal grants from service accounts. Associate the principal, connection reference and approval policy | Retrieve credentials from the connection service under current grants. Keep secrets out of messages and checkpoints |
| Execution environment | Choose the sandbox template, network policy, workspace or device | Reconnect to the workspace and check the outcome of operations already dispatched |

Durable records `harness`, `definitionVersion` and `stateVersion` in `ThreadBinding`. **The platform retains the complete release manifest and artifacts.** A rollout or rollback can change the default for new Sessions while keeping hosts for existing bindings. Surface the reason for a delay if no compatible host is available. Upgrading existing Sessions requires a separate compatibility check and migration plan.

## Map product actions to the Session API

Assign each ticket a stable `SessionKey(namespace, sessionId)` and store ownership, membership and channel mappings. A different representative or API replica can locate the same Session by ticket number.

| User action | Platform responsibility | Durable Java API |
| --- | --- | --- |
| Create or reopen a ticket | Check tenant and membership, resolve the version and maintain the directory mapping | `runtime.createSession(key, definition)` creates a Session and main Thread. `runtime.getSession(key)` opens an existing Session |
| Send a message or schedule a follow-up | Retain the principal and reply channel. Derive a request ID from the message ID or schedule ID and occurrence time | `session.submit(requestId, input)` durably accepts work. Read `turnId()` on the returned Turn |
| Check progress | Show permitted messages, artifacts and pending actions | Use `session.snapshot()` and `session.subscribeEvents(...)` for progress and `turn.progress()` for blockers |
| Revise instructions or ask another question | Identify the work the message concerns | Use `turn.steer(...)` when the adapter supports it. Queue new questions with `submit` |
| Approve or return a result | Verify the actor, original call, arguments or callback source | Use `turn.respond(...)` for confirmation, `respondTool(...)` for a manual tool and `signal(...)` for a custom tool's registered wait key |
| Leave, stop or close | Distinguish leaving the screen, stopping a task and retiring a Session | Close the subscription to leave. Request cancellation with `turn.cancel(requestId)`. Call `session.close()` after all work settles |

**Retry a lost receipt on the original Thread.** Calling `submit` with the same request ID and input returns the original Turn. If Session creation succeeds but the directory write fails, verify ownership and the binding under the original key before repairing the mapping. Build search and list views from committed events and use the Runtime as the authority for task status.

### Handle an authorization callback across a release

1. **Register the wait.** The refund tool finds an expired connection. The application sends a sign-in link to the account owner. A custom durable tool saves the correlation ID and waits for a callback, freeing the execution host.
2. **Receive the callback.** The connection service stores the new credentials. The platform verifies the callback, account and current grants, locates the original Session, Thread and Turn, and calls `turn.signal(requestId, key, payload)` using the registered key. A tool approval instead requires a decision against the original `interactionId`.
3. **Continue the ticket.** A host compatible with `v1` resumes the original Turn. If an operation might already have taken effect, the tool checks the original job first. The next representative sees the outcome through Session events.

The platform handles sign-in. See [Define a resumable tool](/dev/en/docs/durable/features/tool-execution#define-a-resumable-tool) for recording the wait and reconciling an external result.

## Serve several clients from one deployment

A CLI can associate a project directory with an endpoint, agent and recent Session. Web Chat and business applications can resolve the same `SessionKey` through a directory. Build these integrations around the [`durable.v1` public protocol](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-durable/protocol/public-interaction-contract.md).

| Access mode | Client connection | After the client exits |
| --- | --- | --- |
| Embedded | Call the in-process `DurableRuntime` directly | If the only execution process exits, progress stays in the local directory until the next launch |
| Self-hosted | Connect to the organization's Session API | Server-side hosts continue the work. Clients resume reading events when they reconnect |
| Managed | Connect to the product API, which resolves the tenant, agent version and environment | The platform can deliver results to an authorized channel. Users can check progress from another client |

Confirm identity and data scope when switching endpoints. Existing Sessions remain in the original backend until explicitly migrated.

The following setup separates the API and execution hosts. Each opens its own `backend` connection to the same persistent store. Both agree on the definition name, version and state format. Create `adapter` using `AgentScopeAdapter.forHarness` as in the [quickstart](/dev/en/docs/durable/quickstart).

**The Session API host** can accept work with definition metadata alone. It needs neither a model nor a call to `start()`. Reading an existing Session requires no definition registration.

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpointCodec;

var api = DurableRuntime.builder()
        .backend(backend)
        .definition("refund-assistant", "v1", AgentScopeCheckpointCodec.STATE_VERSION)
        .build();

var key = new SessionKey("support", "ticket-42");
var session = api.createSession(key, "refund-assistant");
var turn = session.submit("support:msg-17", "Check the status of this refund");
var turnId = turn.turnId();
```

**The execution host** registers the actual agent and starts scheduling. If the host is offline at submission time, a compatible host can find and claim the accepted work when it starts.

```java
var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("refund-assistant", "v1", adapter)
        .build();
runtime.start();
```

Use `definitionResolver` in place of a fixed registration for dynamic version selection. The platform can also apply [quotas and usage tracking](/dev/en/docs/durable/features/quotas-and-usage) per tenant. Expose authorized Session operations to clients. Reserve `HttpSessionBackend`, task claims, execution commits and native state access for trusted internal services.

### Verify admission and execution separately

Run the [HTTP Server example](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/integrated/http-server) from the repository root. It starts just the API host with the definition `http-server-demo`.

```sh
bash agentscope-examples/durable/integrated/http-server/run.sh
```

In another terminal, create a Session and submit a request. Repeat the second command to see the same `result.turnId`. The last command replays committed events. The Turn stays `QUEUED` because this example has no execution host.

```sh
curl -sS http://127.0.0.1:8080/api -H 'Content-Type: application/json' \
  -d '{"version":"durable.v1","operation":"createSession","payload":{"session":{"namespace":"demo","sessionId":"ticket-42"},"definition":"http-server-demo","metadata":null}}'

curl -sS http://127.0.0.1:8080/api -H 'Content-Type: application/json' \
  -d '{"version":"durable.v1","operation":"submit","payload":{"session":{"namespace":"demo","sessionId":"ticket-42"},"threadId":"main","requestId":"msg-17","input":{"schemaVersion":"1","content":[{"type":"text","text":"Check ticket 42"}]}}}'

curl -N 'http://127.0.0.1:8080/events?namespace=demo&sessionId=ticket-42'
```

## Connect existing applications

<Accordion title="Serve Session operations with Spring MVC or WebFlux">

Use `io.agentscope:agentscope-durable-webmvc-spring-boot-starter` for Servlet applications or `io.agentscope:agentscope-durable-webflux-spring-boot-starter` for reactive applications. Register routes with `DurableWebMvc` or `DurableWebFlux` respectively. This example uses WebFlux.

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.http.DurableHttpApi.Authorizer;
import io.agentscope.extensions.durable.webflux.DurableWebFlux;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

@Bean
RouterFunction<ServerResponse> durableRoutes(
        DurableWebFlux web, DurableRuntime api, Authorizer<ServerRequest> authorizer) {
    return web.publicApi("/api", "/events", api, authorizer);
}
```

Use `Authorizer` to verify identity, operation and Session scope. Apply Turn, approval and field-level permissions in the product API. Authorize both source and destination for a fork. MVC uses a separate pool for up to 64 concurrent streams by default. Customize it with an `AsyncTaskExecutor` named `durableMvcStreamExecutor`. Both routes use the same [Session events and reconnect protocol](/dev/en/docs/durable/features/session-events).

</Accordion>

<Accordion title="Connect a Java client to the public HTTP API">

Configure `transport` on the client and `backend` on the server. This client connects to the HTTP Server example above.

```java
import io.agentscope.durable.http.DurableHttp;
import java.net.URI;

var web = DurableRuntime.builder()
        .transport(new DurableHttp(URI.create("http://127.0.0.1:8080/api")))
        .build();
var sameSession = web.getSession(new SessionKey("demo", "ticket-42"));
```

To expose [checkpoint restore and fork](/dev/en/docs/durable/internals/checkpoints), add `.checkpoints("refund-assistant", AgentScopeCheckpoints::restore)` to the API host builder. `AgentScopeCheckpoints` is in the same package as the codec above. Restoring native state requires an idle target Thread at the expected position and can run without constructing an agent.

</Accordion>

<Accordion title="Integrate Claude events or AG-UI clients">

`agentscope-durable-adapter-claude` maps completed messages and opted-in live message deltas to the
Claude Managed Agents event shape. Enable `EventDeltaType.MESSAGE`, then pass a
`ClaudeEventStreamSink` to `SessionEventStream.forEach`. To submit a Claude `user.message` with text
or URL/base64 images, call `new ClaudeSessionEvents(session).sendMessage(requestId, event)` with an
authorized Session handle. The same request ID retries the original admission. The returned
event has the persisted message ID and a null `processed_at` at admission. The event stream emits
the message with its processing time after the AgentScope native checkpoint applies the input.
For `user.tool_confirmation`, pass a projected `agent.tool_use` ID as `tool_use_id` to
`sendToolConfirmation(requestId, event)`. It sends `allow` or `deny` to the original
Thread and Turn through native approval. The stream reports the response with its original ID once
the response is applied. Pass `user.custom_tool_result` to `sendToolResult` to supply text
or images and an optional `is_error` for a manual tool request.
Pass `user.interrupt` to `sendInterrupt`. Supply `session_thread_id` to target one Thread,
or omit it to target the started Turn of every open Thread. Retries keep the originally selected
Turns. Use `session.cancelActiveTurns(requestId, threadId)` for the same operation through the SDK.
The stream reports the interrupt's processing time when all selected Turns have settled.
Use `listEvents(page, limit, types)` to read Claude-shaped history in commit order. The returned
`next_page` token retains the first page's history boundary and event-type selection.
`agentscope-durable-adapter-agui` maps the same typed stream to the existing AG-UI 1.0
`AguiEvent` types through `DurableAguiEventStreamSink`.

**Claude event endpoints**

Mount `new ClaudeSessionEventHandler(runtime, recordStore, authorizer)` at `/v1/sessions/` on a
JDK `HttpServer`. The authorizer resolves the requested Session into the caller's authorized
namespace. The handler serves `POST /v1/sessions/{id}/events`, `GET /v1/sessions/{id}/events`
and `GET /v1/sessions/{id}/events/stream` under the `managed-agents-2026-04-01` beta.
Use a persistent shared `RecordStore` across API replicas to preserve batch identity. Supply
`Idempotency-Key` to retry a send batch. The handler runs its events in order, and completed
items keep their original receipts if a later item fails.

History supports `order=asc` or `order=desc`, `types[]` and `created_at` bounds on processing time.
Session status reports `requires_action` with the IDs of unanswered manual tool events when the
open Threads are waiting for those responses. A fresh stream starts from the current high-water
mark. Reconnect with the last committed SSE `id` in `Last-Event-ID`. Opt in to message previews
with `event_deltas[]=agent.message`. Preview frames have no resume ID.
[Claude event streams](https://platform.claude.com/docs/en/managed-agents/events-and-streaming)

</Accordion>

See [Personal Agent](/dev/en/docs/durable/applications/personal-agent) for device pairing, permissions, routing and revocation. A managed agent can also [delegate to several subagents](/dev/en/docs/durable/applications/super-agent).
