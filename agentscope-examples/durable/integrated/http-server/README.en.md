# HTTP Server Spring Web MVC example

[简体中文](README.md) · [Back to overview](../../README.en.md)

This Spring Boot MVC application runs on Tomcat. `HttpServerConfiguration` creates the
`SessionBackend` and `DurableRuntime`, then mounts the public API and its authorization policy
with the `DurableWebMvc` bean from `agentscope-durable-webmvc-spring-boot-starter`.
MVC writes SSE on an asynchronous Servlet task. Durable handles paging, cursor advancement and replay.

```mermaid
flowchart LR
    B[Spring Boot] --> C[HttpServerConfiguration]
    C --> DB[SessionBackend Bean]
    DB --> R[DurableRuntime Bean]
    R --> W[DurableWebMvc]
    W --> API[POST /api]
    W --> SSE[GET /events]
```

The host intentionally starts no Brain. It persists Sessions, Threads, Turns, and public events;
execution hosts can connect to the same backend from other processes. `POST /api` exposes the
public Durable Runtime protocol. `GET /events` streams replayable SSE from the committed Session
event log. Protocol JSON stays under `DurableJson` so Spring Boot 4's Jackson 3 does not alter the
Jackson 2 nodes used by Durable.

SSE names committed frames `durable` and includes their cursor as `id`. If this API host and a Brain
share a `LiveEvents` transport, the same endpoint also emits best-effort `live` preview frames with
no `id`; reconnects therefore replay only committed history. This API-only example has no local
Brain producer, so it normally emits committed frames only.

## Run

From the repository root:

```sh
bash agentscope-examples/durable/integrated/http-server/run.sh
```

Or build and start the application directly:

```sh
mvn -B -ntp -T1C \
  -pl :agentscope-durable-example-http-server -am package

java -jar agentscope-examples/durable/integrated/http-server/target/agentscope-durable-example-http-server.jar
```

The default address is `http://127.0.0.1:8080`.

| Property | Default | Purpose |
| --- | --- | --- |
| `server.address` | `127.0.0.1` | HTTP listening address |
| `server.port` | `8080` | HTTP listening port |
| `durable.http-server.data-directory` | `durable-http-server-data` | SQLite and object storage directory |
| `durable.http-server.namespace` | `demo` | Namespace accepted by this example |

For example:

```sh
java -jar agentscope-examples/durable/integrated/http-server/target/agentscope-durable-example-http-server.jar \
  --server.port=9090 \
  --durable.http-server.data-directory=./http-server-data
```

## Retry a submission

Create a Session in the default namespace, then submit twice with the same key and input.
Both submissions return the same `result.turnId`. Use that ID with `getTurn` to check the task.

```sh
curl -fsS http://127.0.0.1:8080/api -H 'Content-Type: application/json' \
  -d '{"version":"durable.v1","operation":"createSession","payload":{"session":{"namespace":"demo","sessionId":"retry-demo"},"definition":"http-server-demo","metadata":null}}'

for attempt in first retry; do
  curl -fsS http://127.0.0.1:8080/api -H 'Content-Type: application/json' \
    -H 'Idempotency-Key: demo-request' \
    -d '{"version":"durable.v1","operation":"submit","payload":{"session":{"namespace":"demo","sessionId":"retry-demo"},"threadId":"main","input":{"schemaVersion":"1","content":[{"type":"text","text":"hello"}]}}}'
  printf '\n'
done
```

## Verification scenario

```sh
mvn -T1C \
  -pl :agentscope-durable-example-http-server -am \
  -Dtest=HttpServerApplicationTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Djacoco.skip=true test
```

The integration test starts a real Tomcat server on a random port. Client A creates a Session and
submits. Client B reacquires the same `SessionKey`, reads the `QUEUED` Turn and history, and cancels
it. An independent HTTP client subscribes to `/events`, verifies a replayable SSE cursor, and checks
that an unauthorized namespace returns 403.

A production host replaces the example's single-namespace check with real authentication and
authorization and configures a production backend, connection pool, traffic limits, and
observability.
