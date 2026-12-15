---
title: "Build a multi-client app"
description: "Design approvals, tool callbacks and recovery with an expense assistant and the standalone Session Chat example."
zh_link: /dev/zh/docs/durable/applications/personal-agent/build-client
---

If you are building a chat interface, use this expense assistant to design cross-device approvals, file access and permissions. The Java snippets run in an application that embeds Durable. The Session Chat example at the end runs on its own. For the existing CLI and Web Chat, see [Collaborate across devices](/dev/en/docs/durable/applications/personal-agent/collaboration).

“Prepare this week's expenses and let me review them before you submit.” A user makes the request on a laptop, closes the page and leaves for a meeting. The assistant checks the expense policy in the background and waits for approval on the user's phone. The next day, the user opens the original conversation on their desktop to see the claim number and outcome.

![The cloud assistant embeds DurableRuntime. The user approves an expense on the phone while Hands reads selected invoices on the authorized desktop.](/imgs/durable-applications/personal-agent-en.svg)

The cloud assistant embeds `DurableRuntime` in the application process. You can host the application yourself or use a [Managed Agents](/dev/en/docs/durable/applications/managed-agents) platform. The cloud delegation and local Hands shown here are optional. An assistant that only manages cloud calendars can start with one main agent and a remote service.

## One assistant, several conversations

When the user opens “This week's expenses” on a phone, they need the draft from the laptop. A new conversation about next week's trip can use their travel preferences while keeping a separate message history.

| What the user needs | How to find it | Where the data lives |
| --- | --- | --- |
| My assistant | A product-level `agentId` | The application holds ownership, available versions, memory scope and authorized connections. `definitionVersion` identifies the definition in use |
| This week's expense conversation | `SessionKey` | The app maps channels to the same Session. Durable stores Session events and Thread state |
| Progress on preparation, checks and submission | `threadId` and `turnId` | The main Thread carries the conversation. The Turn records waits, tool calls and results. Resuming work can create another Run |
| A claim awaiting approval | Owning Turn and `interactionId` | Durable records the interaction. The app verifies the approver, document version and amount. The expense system retains the official claim |

**The assistant's memory service manages long-term preferences. Durable stores task progress.** The Harness loads memory and materials permitted in this conversation. Even after [context compaction](/dev/en/docs/durable/features/context-compaction), look up the submission result using the original task and claim identifiers.

## Continue on another device

Closing the desktop page only needs to end its subscription. When the user opens a notification on the phone, the app checks access again and uses the saved key to reopen the Session. A new client loads a snapshot, then follows changes from its cursor.

```java
var session = runtime.getSession(savedSessionKey);
var options = EventStreamOptions.builder().fromSnapshot().build();
var subscription = session.subscribeEvents(options, listener);
```

Use the `listener` in [Session events](/dev/en/docs/durable/features/session-events) to handle snapshots and committed events. A client with a saved view can resume with `.after(savedCursor)`. Live text and tool output are previews. Call `subscription.close()` on departure. Reopening a page requires no `resume` call.

The phone displays tool confirmations from [unanswered interactions](/dev/en/docs/durable/features/multi-client#show-only-unanswered-requests). After the user reviews the claim, the server checks approval rights and original arguments before applying the decision to the Turn that owns the interaction.

```java
var report = session.getThread(threadId).getTurn(turnId);
var receipt = report.respond(responseRequestId, interactionId, approved);
```

- **Two devices respond at once.** A single interaction accepts one effective decision. Retry a lost response with the original `responseRequestId` and decision. A client that finds the request already answered refreshes its view. After approval, wait for the expense system to return the claim number.
- **The user adds a requirement.** Send “Include the taxi receipt too” to the active Turn with `report.steer(...)`. Queue a new question with `session.submit(...)`. If the amount changes after review, the application should verify it and request approval again.
- **The task is paused.** Answers can be saved during a pause. Call `report.resume(requestId, pausedRevision)` to continue. A Turn waiting only for approval is scheduled when its decision arrives.

## Combine cloud work with local tools

The cloud can check policy while invoices remain in a folder on a specific computer. To do both in parallel, the main agent can delegate two background jobs as a [Super Agent](/dev/en/docs/durable/applications/super-agent). One child Thread waits for the device while another checks the policy. The main agent combines the results and requests approval.

| Where the work runs | Integration | After the user leaves |
| --- | --- | --- |
| Cloud model and business services | A long-running host runs the Harness and calls remote tools | Closing a page leaves execution running. A compatible replacement can take over from committed progress |
| A phone capturing a receipt | Register a client tool and deliver the matching result with `turn.respondTool(...)` | The cloud retains the request until the user opens the client and takes the photo |
| A folder on a specific computer | Run a persistent `SseHandsWorker` that connects to the service and checks local directory and operation permissions | A resident process can outlive the CLI. When the device goes offline, work that needs its result follows the tool's wait and timeout policy |

**Switching chat clients leaves dispatched calls on the chosen device.** The app manages pairing, capability registration, revocation and routing. Associate `executionId` with the device and workspace before dispatch. Changing the default computer affects only calls that have yet to bind. Replicas on one Hands route need access to the same execution records and target environment. An arbitrary online device cannot stand in for the original one.

When the device reconnects, Hands can resend recorded results under the original execution ID. If an operation might have succeeded before the receipt was lost, check the device or business system first. Ask the user to verify an uncertain outcome before submitting another claim. See [Tool execution](/dev/en/docs/durable/features/tool-execution) and [Hands deployment](/dev/en/docs/durable/deployment/brain-and-hands).

## Invite people to a specific task

**Sharing an assistant and sharing a Session require separate grants.** A teammate can start their own conversation with the same capabilities. To work on this claim together, the owner grants access to view, speak, steer or approve in the specific Session. When membership changes, recheck subscriptions and subsequent tool calls.

For example, a colleague can confirm the project code in a group chat. The app sends only an approved summary to the group. Original receipts, personal connections and final approval stay in a private channel. Subagents get only the context and permissions needed for their assignment. See [Multi-client collaboration](/dev/en/docs/durable/features/multi-client).

For a weekly expense review, the application's scheduler retains the principal, scope, deadline and notification channel. Derive a stable request ID from the schedule ID and occurrence time and call `session.submit(...)`. Retries of that occurrence keep the same ID. Next week's review gets a new one.

## Try a restart locally

The [Session Chat example](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/agents/agentscope-chat) demonstrates a single user's conversation, pending actions and recovery with an offline model and local storage. The product application supplies device pairing, group chat and expense integrations.

```sh
mvn -B -T1C -pl agentscope-examples/agents/agentscope-chat -am package -DskipTests
java -jar agentscope-examples/agents/agentscope-chat/target/agentscope-chat.jar
```

1. Run these commands at the repository root. Open [Session Chat](http://127.0.0.1:8087), start a conversation and send `/ask`. Note the Turn ID when the form appears.
2. Close the page and stop the service. Keep the default `~/.agentscope/session-chat` directory. Repeat the `java -jar` command and reopen the conversation in another browser window.
3. Answer the original form. The pending request disappears and the same Turn continues. The task count stays at one. `/ask` demonstrates answering a question. Real expense approval also requires a confirmation policy on the submission tool.

The execution history panel shows public events received on the current connection. Open an event for its full `turnId` and query `GET /api/sessions/{sessionId}/turns/{turnId}/runs` in this example. The two Runs have different `runId` values.
