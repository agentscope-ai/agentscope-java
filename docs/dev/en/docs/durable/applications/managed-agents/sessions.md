---
title: "Use and recover managed sessions"
description: "Use Java or HTTP to create sessions, submit tasks, resume events and handle approvals or a control plane outage."
zh_link: /dev/zh/docs/durable/applications/managed-agents/sessions
---

When integrating [Managed Agents](/dev/en/docs/durable/applications/managed-agents), store the platform session ID with the business record. When a teammate takes over, the page refreshes or a user switches clients, check the current user's access and reopen that session. Create a session when you need separate history or different bindings.

## Choose an API

Set `BASE_URL` to the platform Gateway address. Use `/api/**` to manage agents, models and releases. Agent Service handles live session operations through the following routes.

| Purpose | HTTP | Java client |
| --- | --- | --- |
| Bind a session to an agent and its default resources | `POST /v1/sessions` | `create` |
| Read current state and pending interactions | `GET /v1/sessions/{id}` | `session` |
| Submit, inspect, steer or approve work | `POST /v1/sessions/{id}/requests` | `submit`, `run`, `steer`, `cancel`, `respond` |
| Fetch committed events | `GET /v1/sessions/{id}/events` | A session snapshot can also rebuild the view |
| Follow the session | `GET /v1/sessions/{id}/events/stream` | `stream` |

For direct HTTP requests, send `Authorization: Bearer TOKEN` and select the space with `X-Managed-Agents-Tenant` and `X-Managed-Agents-Namespace` when creating a session. Supply a stable `Idempotency-Key` for each write. See the [HTTP quickstart](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/managed-agents/docs/api-quickstart.en.md) for complete requests.

## Submit a task

This example uses the [Managed Agents Java client](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/managed-agents/sdk/java/README.md). Run `mvn -T1C -Pmanaged-agents -pl :managed-agents-client -am install` from the repository root and add the matching version of `io.ma.managed:managed-agents-client` to your application. These calls block, so run them on application worker threads.

Set the environment variables for the signed-in user's token, tenant, namespace and published agent ID. Use `apiKey(...)` for application credentials. Run both snippets in the same method with the required exception handling.

```java
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ma.managed.client.ServiceClient;
import java.util.Set;

var client = ServiceClient.builder(System.getenv("BASE_URL"))
        .apiToken(System.getenv("TOKEN"))
        .tenant(System.getenv("TENANT"))
        .namespace(System.getenv("NAMESPACE"))
        .build().managedSessions();

var mapper = new ObjectMapper();
var definition = mapper.createObjectNode().put("agent", System.getenv("AGENT_ID"));
var session = client.create(definition, "create-order-123");
var sessionId = session.required("id").asText();
var cursor = session.required("snapshot").required("cursor").asText();

var input = mapper.getNodeFactory().textNode("Summarize order 123");
var receipt = client.submit(sessionId, input, 20, "order-123-msg-01");
var turnId = receipt.required("runId").asText();
```

`create` returns a session ID and initial snapshot. `submit` sends the first message. The value `20` limits the number of model calls for this Turn. The receipt confirms admission. **The managed API identifies the Turn with `runId` in the receipt.** Use this value to query and control the task. The Personal Agent SDK exposes it as `turnId`.

Creation and submission are separate writes. The two keys identify the order session and its first message. Generate and save each key before sending its request. If the response is lost, retry that operation with the original identity, body and key. Give each new message a distinct key even when it belongs to the same order.

## Track and control work

Start from the cursor in the pre-submission snapshot to include events committed between submission and connection. The example prints session events and checks the task after it reaches a terminal state.

```java
try (var events = client.stream(sessionId, cursor)) {
    for (var event = events.nextEvent(); event != null; event = events.nextEvent()) {
        System.out.println(event);
        cursor = event.required("cursor").asText();
        if (turnId.equals(event.path("turnId").asText())
                && Set.of("run.succeeded", "run.failed", "run.cancelled")
                        .contains(event.path("type").asText())) {
            break;
        }
    }
}
var latest = client.run(sessionId, turnId);
```

The stream covers the entire session and may include other tasks. Save the cursor only after successfully processing an event. Reconnect with `stream(sessionId, cursor)` or the HTTP `Last-Event-ID` header. If the cursor is invalid, fetch a fresh snapshot. Live previews may be lost. Use [committed events](/dev/en/docs/durable/features/session-events) to restore the view.

When work needs a decision, inspect pending items in `projection.interactions` in the snapshot. Check the arguments, owning Turn and current user's approval rights, then respond with the original interaction ID. If two clients respond, refresh the snapshot to see the accepted decision. Use `steer` to adjust active work or `submit` to queue another question. Check the final state after a `cancel` request is accepted.

The Console's Execution view uses the session's `capabilities` response and the selected Turn's state to show controls. In a private session, read-only access lets you follow progress without command or budget controls. In a shared session, contributors can submit and steer, approvers can answer confirmations, and owners can do both and cancel; viewers can follow progress. Each command also requires the corresponding grant: an owner with read-only access can only follow progress. Shared sessions do not support context injection or model budget changes.

If you select another Turn while a submission is in flight, acceptance clears the sent draft but keeps your selection. If you start a new draft before acceptance, the new draft stays in the editor. If capabilities are temporarily unavailable, you cannot send a steer or inject command, but your draft and retry key are preserved for the same eligible Turn.

Personal Chat also checks each command separately: sending a new question, steering a Turn, converting a queued question to a steer, and cancelling a Turn each require their own grant. With no commands, you can follow the conversation but cannot send messages or control Turns.

A paused Turn can still accept a decision for its pending human confirmation; pausing does not resolve it. Read-only users can inspect the confirmation in Personal Chat but cannot answer it. In TypeScript, check the projected interaction's `canRespond` rather than inferring permission from the session role or Turn status.

An accepted response hides the matching approval in both the live view and the snapshot. Withdrawing the response makes the approval available again if the interaction is still pending and has no other active response. If Personal Chat loses the acknowledgement, reopen the session in the same tab and retry the same decision: Chat reuses the request key unless the snapshot confirms that response was withdrawn. Answering after withdrawal uses a fresh key.

## When the control plane is unavailable

Agent Service checks user access and execution grants separately. The control plane distributes permission and version updates through RocketMQ. Sessions retain execution settings while access and execution remain subject to valid grants.

| Situation | Application behavior |
| --- | --- |
| The user has a valid login and access grant | Reopen sessions, submit work, approve requests or resume the stream. Accepted work can continue while its execution grant remains valid |
| The owner's version and grants are ready | Create a session with the prepared configuration. Receiving a version number alone does not establish readiness |
| A new request needs online resolution of an environment, device or credential, or access needs refreshing | For `503`, retry with the original key after recovery. Resolve an explicit denial before retrying |
| A task needs shared memory, a device or a protected credential | The platform preserves the wait and continues when the dependency returns. Verify external writes with an unknown outcome |

Signing in and loading the console for the first time still require the control plane. Session summaries can lag behind live state. See [failure and recovery behavior](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/managed-agents/docs/durable-reconstruction.en.md) for details.
