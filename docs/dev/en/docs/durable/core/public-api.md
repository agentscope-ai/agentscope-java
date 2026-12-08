---
title: "Public API and protocol adapters"
description: "Call the runtime through the SDK, expose it over HTTP or serve clients through the Claude and AG-UI adapters."
zh_link: /dev/zh/docs/durable/core/public-api
---

## Separate API hosts and HTTP

An API-only Runtime needs backend access and definition metadata/definitionResolver
for new sessions. It needs no Agent factory, model or Executor. Looking up an existing
session requires no definition registration.

```java
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpointCodec;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpoints;

var api = DurableRuntime.builder().backend(backend)
        .definition("assistant", "definition-v1", AgentScopeCheckpointCodec.STATE_VERSION)
        .checkpoints("assistant", AgentScopeCheckpoints::restore)
        .build();
// API-only: do not call start(); this Runtime does not claim tasks.
```

Checkpoint restore uses the codec within `agentscope-durable-adapter-harness-agentscope`
without constructing an Agent; the artifact still depends on Harness. Native state is
validated/copied internally; the target must be idle at the expected position. Fork targets another Thread in the same
namespace with the source's pinned definition; its target Session must already exist.
Restoration appears in the target Session timeline. Inherited native conversation history
is private recovery state, not fabricated past public events.

Add one Durable starter to the Spring Boot application that serves HTTP. Use
`io.agentscope:agentscope-durable-webmvc-spring-boot-starter` for a Servlet application or
`io.agentscope:agentscope-durable-webflux-spring-boot-starter` for a reactive application.
Each supplies a route builder (`DurableWebMvc` or `DurableWebFlux`). Register a route bean for each
endpoint your application serves. An embedded runtime, an MQ-only Brain and an outbound Hands worker
can run without either starter. The host checks
trusted identity, namespace and Session in the authorizer, including both fork scopes.
The public routes accept user operations and reject internal operations such as claim, commit
and access to native state.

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

Spring Boot manages the listening address, port and server lifecycle. WebFlux waits asynchronously for SSE data and schedules blocking backend calls on a bounded I/O scheduler. MVC writes SSE on an asynchronous Servlet task. Both use the same Durable event frames and resume cursors. The MVC starter provides a separate pool for up to 64 concurrent streams. Supply an `AsyncTaskExecutor` bean named `durableMvcStreamExecutor` to set a different limit.
An application that embeds the runtime can call it directly.

```java
import io.agentscope.durable.http.DurableHttp;
import java.net.URI;

var web = DurableRuntime.builder()
        .transport(new DurableHttp(URI.create("http://127.0.0.1:8080/api")))
        .build();
var sameSession = web.getSession(new SessionKey("application", "conversation-1"));
```

Configure either a local backend or public transport. `HttpSessionBackend` exposes
trusted internal Backend access for execution hosts, not a public user endpoint.
Calling start without execution configuration fails explicitly. Brain separately
assembles Harness/Executor and starts autonomous scans/claims/recovery. Optional MQ
hints reduce latency; scans of durable state preserve progress when hints are lost.
API/SSE shutdown does not stop other Brain hosts.

## Operate a Turn over HTTP

Once the host mounts public operations at `POST /api`, send `version`, `operation` and `payload`. For example, create a Session for the HTTP example’s registered `http-server-demo` definition and subscribe to its committed events.

```sh
curl -sS http://localhost:8080/api -H 'Content-Type: application/json' \
  -d '{"version":"durable.v1","operation":"createSession","payload":{"session":{"namespace":"demo","sessionId":"ticket-42"},"definition":"http-server-demo","metadata":null}}'
curl -N 'http://localhost:8080/events?namespace=demo&sessionId=ticket-42'
```

The `submit` payload takes `session`, `threadId`, `requestId` and structured `input`. Its receipt contains `turnId`. Pass the original Session, Thread and Turn identities to `getTurn` for status or `getTurnProgress` for blockers. Supply the host’s authentication credentials in a production deployment. [Event frames and reconnection](/dev/en/docs/durable/core/events)

For HTTP `submit`, you can send an `Idempotency-Key` header in place of `payload.requestId`, or send the same value in both. Supply a single non-blank, comma-free header value; an invalid header or mismatch with `payload.requestId` returns HTTP 400. Retrying with the same key, Session, Thread and input returns the original submission receipt, while changing the input under the same key in that Thread returns HTTP 409. Use a persistent backend to keep receipts across process restarts.

## Claude and AG-UI clients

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

## Claude event endpoints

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
