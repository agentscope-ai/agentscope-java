---
title: "JEV guide"
sidebarTitle: JEV
description: "Choose a JEV guide for evaluation, context management, tool use, routing, and operations."
zh_link: /v2.1.0-beta2/zh/docs/harness/jev/index
---

<Note>
This is the 2.1.0-beta2 documentation snapshot. For the stable series, see the [2.0.5 documentation](/v2.0.5/en/intro).
</Note>


JEV supplies typed decisions where a Harness needs semantic judgment: which tools fit, whether an answer has evidence, which history to retain or when a task needs verification. Call components directly or integrate them into Agent execution as middleware or read-only tools.

## Getting started

Start with the [decision types and outcomes](/v2.1.0-beta2/en/docs/harness/jev/concepts), then [run the offline example](/v2.1.0-beta2/en/docs/harness/jev/guides/agent-integration-example) to see an agent revise a draft. To make the same calls from your application, follow the [client guide](/v2.1.0-beta2/en/docs/harness/jev/guides/client).

## Capabilities

### Evaluate a run and supervise a task

- Decide what counts as a good answer or a successful tool call. [Review criteria](/v2.1.0-beta2/en/docs/harness/jev/guides/judge-api) · [Reusable metrics](/v2.1.0-beta2/en/docs/harness/jev/guides/metric-definitions)
- Inspect a single run or compare a baseline with a JEV-assisted workflow. [Trace evaluation](/v2.1.0-beta2/en/docs/harness/jev/guides/trace-evaluation-api) · [Batch evaluation](/v2.1.0-beta2/en/docs/harness/jev/guides/evaluator-api) · [Harness and backend benchmarks](/v2.1.0-beta2/en/docs/harness/jev/evaluation)
- Watch for stalled work and check a deliverable before accepting it. [Continuous supervision](/v2.1.0-beta2/en/docs/harness/jev/guides/supervision-api) · [Verification evidence](/v2.1.0-beta2/en/docs/harness/jev/guides/supervision-evidence) · [Checkpoint review](/v2.1.0-beta2/en/docs/harness/jev/guides/task-review)

### Manage context and retrieved evidence

- Keep relevant tool history in the conversation and recover source material on demand. [Context compaction](/v2.1.0-beta2/en/docs/harness/jev/guides/context-compaction-api) · [Retention planning](/v2.1.0-beta2/en/docs/harness/jev/guides/context-planner-api) · [Archive and restore](/v2.1.0-beta2/en/docs/harness/jev/guides/context-archive)
- Check whether a fact belongs in long-term memory and whether it conflicts with an existing entry. [Memory admission](/v2.1.0-beta2/en/docs/harness/jev/guides/memory-api)
- Filter and rank retrieved passages, then check the evidence supporting an answer. [Evidence processing](/v2.1.0-beta2/en/docs/harness/jev/guides/evidence-pipeline-api) · [Relevance and grounding](/v2.1.0-beta2/en/docs/harness/jev/guides/rag-api) · [Connect a Knowledge retriever](/v2.1.0-beta2/en/docs/harness/jev/guides/knowledge-adapter-api)

### Select tools and route work

- Narrow a large tool catalog and check proposed actions such as refunds before execution. [Tool selection](/v2.1.0-beta2/en/docs/harness/jev/guides/tool-selection-api) · [Execution guards](/v2.1.0-beta2/en/docs/harness/jev/guides/tool-guard-api)
- Choose a model for one call or assign a stage to a model or team. [Model routing](/v2.1.0-beta2/en/docs/harness/jev/guides/model-routing-api) · [Stage routing](/v2.1.0-beta2/en/docs/harness/jev/guides/phase-routing-api) · [Team selection](/v2.1.0-beta2/en/docs/harness/jev/guides/team-routing)

### Review content and actions

- Screen content and revise drafts that fail review. [Content guardrails](/v2.1.0-beta2/en/docs/harness/jev/guides/content-guardrail-api) · [Agent answer revision](/v2.1.0-beta2/en/docs/harness/jev/guides/answer-refinement-api) · [Standalone draft review](/v2.1.0-beta2/en/docs/harness/jev/guides/draft-pipeline-api)
- Locate evidence for a finding in a diff or source snapshot. [Code review](/v2.1.0-beta2/en/docs/harness/jev/guides/code-review-api)
- Propose browser actions or follow visible links to verify completion. [Action proposals](/v2.1.0-beta2/en/docs/harness/jev/guides/browser-proposals) · [Read-only browser execution](/v2.1.0-beta2/en/docs/harness/jev/guides/browser-execution-api)
- Classify a request and review the reply for conditions or commitments. [Candidate classification](/v2.1.0-beta2/en/docs/harness/jev/guides/application-api) · [Customer support review](/v2.1.0-beta2/en/docs/harness/jev/guides/support-api)

## SDK and operations

Find Java classes and packages in the [SDK reference](/v2.1.0-beta2/en/docs/harness/jev/sdk-reference). To run checks alongside your agent, [configure execution modes](/v2.1.0-beta2/en/docs/harness/jev/guides/harness-runtime), then [set budgets and inspect decision records](/v2.1.0-beta2/en/docs/harness/jev/operations).

## Combine checks in a support workflow

For “refund me if it hasn't shipped,” keep both lookup and refund tools during selection. Before dispatch, check that current evidence supports the refund. Review the final reply for invented payment or omitted conditions. After the invocation, use trace metrics to assess tool use and answer quality.

Enable each capability independently. Start with the [refund tool guard](/v2.1.0-beta2/en/docs/harness/jev/guides/tool-guard-api) for context, configuration and failure handling, or run the offline example below to see a rejected draft revised without repeating an action.

## Choose an integration

- **Direct API:** If your application already has the input, evidence or draft, call the Judge, evaluator or evidence processor and handle the result.
- **Harness:** Register middleware with `.middleware(...)`, plug into `.compaction(...)`, or register a Toolkit tool at the appropriate execution step.

A JEV decision grants no tool permission and does not prove a business operation succeeded. Your application owns authorization, ACLs, argument validation, idempotency and independent completion checks. Each guide distinguishes recommendations from delivered inputs and actual results.

## Start with an offline example

```bash
mvn -pl agentscope-dependencies-bom,agentscope-distribution/agentscope-bom,agentscope-examples/jev -am install -DskipTests
mvn -pl agentscope-examples/jev dependency:build-classpath -Dmdep.outputFile=/tmp/jev-examples-cp.txt
java -cp "agentscope-examples/jev/target/classes:$(cat /tmp/jev-examples-cp.txt)" io.agentscope.examples.jev.JevIntegrationExample
```

[Run the example](/v2.1.0-beta2/en/docs/harness/jev/guides/agent-integration-example) to see retrieval, review and bounded revision without credentials. Runnable source is under `agentscope-examples/jev` in package `io.agentscope.examples.jev`.

Before connecting a live model, read [Noul, Choice, Score and decision statuses](/v2.1.0-beta2/en/docs/harness/jev/concepts), then configure the [client](/v2.1.0-beta2/en/docs/harness/jev/guides/client) and [execution mode](/v2.1.0-beta2/en/docs/harness/jev/guides/harness-runtime). Calibrate example thresholds on your own samples.

## Adopt decisions explicitly

Middleware defaults to OFF. SHADOW records recommendations while preserving downstream input; ENFORCE applies the component-specific policy. Trace evaluation and ongoing supervision support only OFF/SHADOW. Direct Judge calls evaluate when invoked.
