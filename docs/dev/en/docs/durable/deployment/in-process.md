---
title: "Run the agent in-process"
sidebarTitle: "In-process deployment"
description: "Run the agent and local tools in your application. Use shared PostgreSQL storage to resume after a restart or on another replica."
zh_link: /dev/zh/docs/durable/deployment/in-process
---

When tools can use the application's network, credentials, and runtime environment, the Session API, agent, and local tools can run in one process. The **Durable Agent** in the diagram combines the Harness agent loop with an embedded `DurableRuntime`. The application calls external models or business APIs as needed and saves execution records in PostgreSQL outside the process.

![The Session API, Durable Agent, and local tools run in one application process. PostgreSQL stores progress outside it.](/imgs/durable-deployment/in-process-en.svg)

**An in-process deployment can have multiple replicas.** For takeover across machines, give compatible replicas access to the same database and workspace. Consider [separating Brain and Hands](/dev/en/docs/durable/deployment/brain-and-hands) when tools need different permissions, a separate runtime environment, or independent scaling.

## How a request runs

A user sends a message to the Session API. The application calls `session.submit(requestId, input)` and the Runtime saves the request as a Turn. The API can return the `turnId` immediately. Once a replica acquires the lease for the ready Turn, Harness calls the model, runs local tools under the permission policy, and feeds results back to the model.

Users can follow progress through the application's [SSE endpoint](/dev/en/docs/durable/features/session-events) or close the page and read the result from the same Session later. The application can continue working after the client disconnects.

## How work resumes after a restart

With one replica, the last committed state remains available while the application is offline. Work resumes when the process restarts. With several replicas, another replica can claim ready work once the previous lease expires or the owner releases it. In both cases the **same Turn** continues. The user does not need to resubmit the request.

The new owner can reuse complete model responses, tool results, and business state that were saved. It may have to repeat a model request if only partial output arrived. A Turn awaiting approval or a callback still needs the original condition to be met. A deliberately paused Turn requires an explicit resume.

### What if a local tool was running?

When the process exits, the function stops and loses its call stack and intermediate values in memory. Recovery depends on the last record the tool saved.

| Progress at interruption | What the new owner does |
| --- | --- |
| A tool result was saved | Apply it to the original call and continue reasoning. |
| A phased tool committed a checkpoint | Continue from the saved phase. Operations before the next commit may run again. |
| A regular tool was dispatched but its result is missing | Replay is disabled by default. Only calls explicitly declared safe to replay can retry automatically. Verify any possible external changes first. |

See [tool execution and result delivery](/dev/en/docs/durable/features/interruption-recovery#tool-execution-and-result-delivery) for replay policies and reconciliation. If a job service already runs the tool, you can [track the original job through an Executor](/dev/en/docs/durable/features/tool-execution#connect-an-existing-job-service) without adding a Hands Worker.

## Deploy multiple replicas

Keep the [quick start](/dev/en/docs/durable/quickstart) Harness adapter. Add `agentscope-extensions-jdbc` and `agentscope-durable-runtime`. Add the PostgreSQL driver `org.postgresql:postgresql` and supply a connection pool and a `DataSource`. Each replica's `dataSource` must point to the same database and schema. Switching backends does not migrate existing SQLite data.

**Initialize the schema at deployment time.** Run this once with an account that can create tables before the first deployment.

```java
import io.agentscope.extensions.jdbc.durable.JdbcDurableBackend;

JdbcDurableBackend.initializeSchema(dataSource);
```

**Start each execution replica.** Use the `adapter` created by `AgentScopeAdapter.forHarness` in the quick start. Normal startup only checks the schema. Each replica creates its own Runtime and calls `start()` to discover and claim ready work. The default database scans require no message queue.

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.extensions.jdbc.durable.JdbcDurableBackend;

var backend = JdbcDurableBackend.from(dataSource);
var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("quickstart-demo", "v1", adapter)
        .build();
runtime.start();
```

**Keep resources available to replacement replicas.** They must support the agent name, definition version, and state version bound to the original Thread and register compatible tools. The local directory in the quick start is visible only on that machine. For access across machines, mount shared storage or [connect `RemoteFilesystem` to the Durable workspace](/dev/en/docs/durable/features/context-compaction#configure-harnessagent). Keep external files, sandbox volumes, and object storage accessible to replacement replicas too.

## Verify takeover

Run two replicas in a test environment and choose a [tool that requires approval](/dev/en/docs/durable/features/tool-execution#approvals-and-execution-hooks).

1. Submit a request and record its Session, Thread, and Turn identifiers. Wait for the Turn to enter `WAITING` and check that the approval request is visible.
2. Stop the replica that requested approval. On the other replica, call `runtime.getSession(key).getThread(threadId).getTurn(turnId)` and use `turn.answerableInteractions()` to confirm that the same approval is pending.
3. Have an authorized user [answer that approval](/dev/en/docs/durable/features/interruption-recovery#answer-an-approval-in-an-authorized-handler) through the remaining replica. Verify that the original Turn resumes and returns a result with no additional user request on the Thread.

Reading a Turn only retrieves progress. A running Runtime takes over automatically. See the [deployment configuration reference](/dev/en/docs/durable/deployment/sse-and-mq#rolling-updates-and-troubleshooting) for rolling updates and troubleshooting.

## Register a database provider

The JDBC extension discovers `AbstractJdbcDialect` providers through `ServiceLoader`. The class implements `DurableRecordDialect`. Only extend a built-in dialect if the database supports its SQL, locking and clock semantics. This example assumes full PostgreSQL compatibility, including array binding, batch CTEs and `SKIP LOCKED`.

```java
package example;

import io.agentscope.extensions.jdbc.dialect.vendor.PostgresDialect;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;

public final class ExampleDialect extends PostgresDialect {
    @Override
    public boolean supports(DatabaseMetaData metadata) throws SQLException {
        return "ExampleDB".equalsIgnoreCase(metadata.getDatabaseProductName());
    }

    @Override
    public String durableName() {
        return "example";
    }
}
```

In your provider JAR, create `META-INF/services/io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect` with the single line `example.ExampleDialect`. Put the JAR and driver on the application classpath. Use `JdbcDurableBackend.from(dataSource)` for discovery or `JdbcDurableBackend.builder().dataSource(dataSource).dialect(new ExampleDialect()).build()` for explicit selection.

For a database with different SQL, subclass `AbstractJdbcDialect`, implement its vendor methods, and override the Durable DDL, insert, upsert, lock, clock and ordered range methods. The first DDL per table creates it. Additional statements create indexes. Writers must lock a scope before checking versions and sample database time after any lock wait. Compare keys and bounds in UTF-8 byte order. Leave `durableBatch()` null and `durablePush()` false unless the driver supports those protocols. Verify both Session and User API contracts on the actual engine before deployment.

`initializeSchema` provisions only `durable_records`, `durable_parts` and `durable_work` and their indexes. Ordinary JDBC builders leave Durable off. Keep the pool open until the runtime and backend have closed. The legacy `agentscope-extensions-durable-jdbc` classes are deprecated. Replace `LocalBackend.open(path)` with `JdbcDurableBackend.local(path)` and `PostgresBackend.builder()` with `JdbcDurableBackend.builder()`. Existing tables and object files stay in place.
