---
title: "Model execution and usage"
description: "Inspect provider attempts and usage, or hand reasoning off to a separate ModelWorker."
zh_link: /dev/zh/docs/durable/core/model-execution
---

By default, Brain invokes the model through the native Agent. Inspect the Run's model records to understand latency, attempts and token usage. Route reasoning to a `ModelWorker` when provider credentials, execution capacity or result handoff need independent management.

## Inspect model calls

Inspect models with `turn.listModelCalls(runId, stepId, cursor, limit)` and
`turn.getModelCall(runId, modelCallId)`; null stepId selects all calls in the Run.
Each call includes observed requests/retries, Step provenance, elapsed time and known token usage.
Recovery replay adds no request or usage. `usageComplete=false` means accounting is partial;
missing counts remain null and details are subsets of total tokens. `PROVIDER_ATTEMPTS` observes
the shared model request boundary. Custom models exposing only the outer call use `MODEL_CALL`,
without inferring hidden retries. Lost requests retain LOST and known usage without invented completion.

Cumulative reasoning position is saved with native checkpoints, so rebuilding Runtime does not
reset a Turn's `maxIters`. A continuation Step applying existing tool results consumes no additional
reasoning iteration; a new Turn receives a fresh budget. Reasoning, result application and
finalization recovery record Steps in the new Run and can link interrupted steps through
`resumedFromStepId`. A Step can advance to FINALIZATION; events retain phase changes.

## Run model reasoning in a Durable Worker

Use `withModelExecutions` to hand off reasoning from a ReAct or Harness Agent to
a `ModelWorker`. The Brain commits the recovery position and model request intent
before handing off the call. The Worker claims the request by route, starts the
provider under a lease, and aggregates chunks in memory. On completion, it stores
the full result and atomically commits its reference, the terminal outcome and
the ready condition for the waiting Thread. The Brain reads the completed result
once and resumes the native loop at the saved position. Later Turns on the same
Thread remain queued until the current Turn settles.

Direct native model calls retain the Agent's `modelExecutionConfig` and
`GenerateOptions.executionConfig`. With a Model Worker, connection settings and
`executionConfig` stay with the Worker: configure provider timeouts and retries on
the Worker's model. `withModelExecutions(executions, route, timeout)` sets the
Brain's reply deadline; `DurableRuntime.recoveryPolicy` controls Turn recovery.

For a local deployment, use SQLite for both records and result bytes:

```java
var records = JdbcRecordStore.sqlite(Path.of("./durable.db"));
var objects = new RecordObjectStore(records);
var wakeups = Wakeups.local();
var backend = new TransactionalSessionBackend(records, objects).withWakeups(wakeups);
var executions = new TransactionalModelExecutionStore(
        records, new ObjectModelOutputStore(objects), wakeups);
var adapter = AgentScopeAdapter.forReAct(
        binding -> ReActAgent.builder().name("assistant").model(model), Map.of())
        .withModelExecutions(executions, "reasoning");
var runtime = DurableRuntime.builder().backend(backend)
        .harness("assistant", "definition-v1", adapter).build();
var worker = new ModelWorker(executions, "reasoning", ModelExecutor.using(name -> model));
worker.start();
runtime.start();
```

Keep the Worker and Runtime running for the lifetime of their hosts and close
them at shutdown. The resolver passed to `ModelExecutor.using` resolves the
requested model name using the Worker's provider configuration.

For separate hosts, share a transactional record database such as PostgreSQL and a
durable object store such as `S3ObjectStore` or `OssObjectStore`. Configure
`RocketMqWakeups` for delivery hints. If a hint is missing, the Worker can still
discover admitted requests and the Brain can repair readiness from committed state.
A custom `ModelOutputStore` must return a stable locator for the complete result and
read it from another instance for as long as the Turn can be recovered.

If a Worker loses its lease after starting the provider and before committing a
result, the execution becomes `UNKNOWN`. Recovery will not automatically repeat
that provider call. A provider failure explicitly classified as retryable can
consume the host retry budget and dispatch a new call on the same Turn. Configure
the reply deadline using `withModelExecutions(executions, route, timeout)`.

A Worker can optionally publish previews through `ModelWorker.Previews`. Supply a
host-approved projector that returns only blocks safe for live viewers. The
preview transport may lose a frame without affecting recovery or the final message.
