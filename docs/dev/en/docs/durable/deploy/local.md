---
title: "Embedded deployment"
description: "Persist work in SQLite and optionally embed a Hands worker in the same process as Brain."
zh_link: /dev/zh/docs/durable/deploy/local
---

## Components and storage

![The application calls DurableRuntime in the application process. The runtime drives a ReActAgent with an offline model and persists state through LocalBackend.](/imgs/durable-deployment/local-en.svg)

The application hosts Brain and uses the Session API to submit tasks and subscribe to events. Keep the configured data directory accessible after a restart. `LocalBackend` stores records in SQLite. Windows writes new objects to SQLite. Other platforms write them under `objects/`. Both formats can be read on either platform when you reopen the complete data directory copied after shutdown. The [Quick Start](/dev/en/docs/durable/quickstart) shows two launches retrieving the same Turn. To serve browsers, also mount the public HTTP routes. [Public API and protocol adapters](/dev/en/docs/durable/core/public-api)

## Embed a host

Use `io.agentscope:agentscope-durable-adapter-harness-agentscope` and
`io.agentscope:agentscope-extensions-durable-jdbc` at the same version as Core/Harness.
SQLite is the default local persistent backend. PostgreSQL provides shared storage
for multiple compatible hosts. Neither requires a Worker or message queue.

```java
import io.agentscope.core.ReActAgent;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.util.Map;

var backend = LocalBackend.open(Path.of("./durable"));
var adapter = AgentScopeAdapter.forReAct(binding ->
        ReActAgent.builder().name("assistant").model(model), Map.of());
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "definition-v1", adapter).build();
var session = new SessionKey("application", "conversation-1");
runtime.createSession(session, "assistant");
var receipt = runtime.getSession(session).submit("request-1", "Describe this workspace");
runtime.start();
```

The application supplies `model` using its existing configuration. Keep the Runtime
alive for the host lifetime and close it at shutdown. Reusing a request ID with the
same input returns the original Turn; changing the input is a conflict. Query
`receipt.status()` to observe its status.

Use `AgentScopeAdapter.forHarness` for a factory that returns a fresh `HarnessAgent.Builder`
with a configured workspace. Both factories return builders; the adapter injects the
invocation's Thread Journal and builds the Agent. The public binding exposes the definition,
runtime context and Durable workspace. The Runtime owns the durable lease and task scheduling.
ThreadJournal owns native Agent history; Durable scheduling remains in the Durable Runtime.
The namespace maps to `RuntimeContext.userId`; identity is invocation-scoped.

When Harness builds context from a Durable workspace, it reads one committed
resource version for the Turn. The native checkpoint retains that version so
another Brain can reconstruct the same context. Workspace reads use a snapshot,
and mutations retain fenced, idempotent receipts. For an invocation with a workspace
version fixed at claim, the adapter records native startup with the first
durable model or tool boundary. Bootstrap writes that change the prompt
workspace version are checkpointed before the prompt uses it.

For a Harness bound through `forHarness`, inject asynchronous input through the
Durable Thread. Declare external tools and delegate background work through
Durable executors so the parent can receive results after recovery. The adapter
does not start Harness's local file inbox or its local background tool registry.
Standalone Harness keeps its local inbox and background tools.

For models that implement `Model.observesProviderAttempts()`, Durable commits
the checkpoint, request intent, and first attempt before subscribing to the
provider request. Each retry records a distinct attempt before it can send a
request. Implementations that opt in must use the call-scoped request observer
and keep provider I/O deferred.
