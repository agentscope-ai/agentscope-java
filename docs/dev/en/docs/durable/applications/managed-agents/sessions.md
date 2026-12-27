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

## When the control plane is unavailable

Agent Service checks user access and execution grants separately. The control plane distributes permission and version updates through RocketMQ. Sessions retain execution settings while access and execution remain subject to valid grants.

| Situation | Application behavior |
| --- | --- |
| The user has a valid login and access grant | Reopen sessions, submit work, approve requests or resume the stream. Accepted work can continue while its execution grant remains valid |
| The owner's version and grants are ready | Create a session with the prepared configuration. Receiving a version number alone does not establish readiness |
| A new request needs online resolution of an environment, device or credential, or access needs refreshing | For `503`, retry with the original key after recovery. Resolve an explicit denial before retrying |
| A task needs shared memory, a device or a protected credential | The platform preserves the wait and continues when the dependency returns. Verify external writes with an unknown outcome |

Signing in and loading the console for the first time still require the control plane. Session summaries can lag behind live state. See [failure and recovery behavior](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/managed-agents/docs/durable-reconstruction.en.md) for details.

## Give an agent persistent working files

Enable `workspace_read_file` and `workspace_write_file` individually in the agent toolset. For example, this definition lets the model read its files and asks before a write:

```json
{"type":"agent_toolset","configs":[
  {"name":"workspace_read_file","enabled":true},
  {"name":"workspace_write_file","enabled":true,"permissionPolicy":{"type":"always_ask"}}
]}
```

You can declare the read and write tools in separate agent toolsets. Each tool must have a single explicit grant. The order of the groups does not affect which workspace tools the model receives.

Child agents also need the corresponding names in their own `tools` list. A toolset default alone grants neither file capability. Upgrade all Agent Service replicas and Tool Workers before publishing a definition that uses these tools. Older services cannot load the new tool kind.

The tools store ordinary text files in a dedicated namespace of the current Durable thread. They do not expose Harness definition, skill or memory files. A replacement service replica can reopen the files. Use a relative path such as `notes/a.md` and UTF-8 text up to 64 KiB. A read of a missing file returns `found: false` and version zero. Omit `expected_version` to create it. To replace existing content, pass back the opaque version from the last read or successful write. On `version_conflict`, reread the file before deciding how to update it. If an interrupted read never committed its result, retrying may observe a later write.

The Hands tools `read_file` and `write_file` still download and upload sandbox files. The same relative name in the sandbox and in the Durable thread refers to separate files. Published Agent definitions and session attachments have their own APIs.
