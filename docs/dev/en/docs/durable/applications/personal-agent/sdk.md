---
title: "SDK and cross-environment handoff"
description: "Use the TypeScript SDK to connect to either backend, follow a task and carry completed exchanges into another environment."
zh_link: /dev/zh/docs/durable/applications/personal-agent/sdk
---

The Personal Agent SDK provides one session interface for Node.js applications. Locally, it finds or starts a Java process. In managed mode it uses the Managed Agents client to send requests through Gateway. Choose where to run, then decide whether to reopen a session or take completed work to another environment.

## Prepare the client

After the [local build](/dev/en/docs/durable/applications/personal-agent/local), run the source example from `agentscope-examples/personal-agent`. Replace `new` with a session ID to continue a conversation.

```bash
AGENTSCOPE_BACKEND=local node examples/typescript/chat.mjs new "Hello"
```

For your own application, run `pnpm run bundle` in the example directory, then `npm install /absolute/path/to/package.tgz` in your project. The package includes a Java runtime for the build machine's operating system and architecture and requires Node.js 22.13+. Build with a JDK that includes `jlink`. See the [packaging instructions](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/personal-agent/README.md) for standalone CLI and ACP distributions.

## Create a session and follow a task

This example defaults to the local assistant in the current directory. For the platform, set `AGENTSCOPE_BACKEND=managed`, `AGENTSCOPE_URL` to the Gateway URL and `AGENTSCOPE_AGENT` to the published agent ID. The example reads an application key from `AGENTSCOPE_API_KEY`. Omit `apiKey` to reuse a CLI login for the same endpoint.

```ts
import { AgentScopeClient } from "@agentscope-ai/personal-agent-sdk";

const managed = process.env.AGENTSCOPE_BACKEND === "managed";
const client = managed
  ? new AgentScopeClient({
      backend: "managed",
      endpoint: process.env.AGENTSCOPE_URL,
      apiKey: process.env.AGENTSCOPE_API_KEY,
    })
  : new AgentScopeClient({ backend: "local", workspace: process.cwd() });

const session = await client.createSession({
  title: "Project",
  requestId: "project-42-session",
  agentId: managed ? process.env.AGENTSCOPE_AGENT : undefined,
});
const snapshot = await session.snapshot();
const turn = await session.submit("Hello", { requestId: "project-42-msg-01" });
console.log(session.sessionId, turn.turnId);

for await (const update of turn.stream({
  cursor: snapshot.cursor,
  sequence: snapshot.sequence,
})) {
  console.log(update);
}
console.log(await turn.status());
```

Take a snapshot before submitting and subscribe from that position to capture results committed before the connection opens. `turn.stream` follows one task until it reaches a terminal state. Another client can handle an approval while you wait. Replace the fixed request IDs with IDs generated and saved for each operation. On a lost response, retry with the original ID and payload.

## Reopen and control a task

Save the backend, account and namespace or the local project, assistant and revision, together with `sessionId` and `turnId`. Reconnect to the same environment and load the saved IDs. This subscription follows the whole session. Exit the loop when the view closes.

```ts
const reopened = await client.resumeSession(sessionId);
const task = reopened.getTurn(turnId);
console.log(await task.status(), await task.interactions());

for await (const update of reopened.subscribe({ fromSnapshot: true })) {
  console.log(update);
}
```

| Intent | Operation |
| --- | --- |
| Redirect a task | `task.steer(text)` takes effect when the agent can next accept input |
| Approve or reject a tool request | Check the action and ID with `task.interactions()`, obtain the user's decision and call `task.approve(id, approved)` |
| Return a tool result | Use `task.respond(id, response)` for an interaction that expects a result |
| Request cancellation | Call `task.cancel()` and verify the outcome with `task.status()` |

Show actions based on the current connection. `sharing`, `teams` and `devices` indicate managed collaboration capabilities. `localResources` enables local resource operations. Set `localAgent` and `revision` to select a specific local assistant and revision.

```ts
const capabilities = await client.capabilities();
if (capabilities.localResources) {
  const resources = await client.localResources();
  console.log(await resources.workspace.files());
  console.log(await resources.memory.search("language"));
  console.log(await resources.skills.list(), await resources.mcp.list());
}
```

## Carry completed exchanges to another environment

Switching backends leaves the original work in its current environment. To continue a local conversation on the platform, sign in, prepare the target session and set the original workspace and `AGENTSCOPE_URL`. Run the following from the Personal Agent example directory. Review the preview for sensitive information and replace `DIGEST` with the returned digest only after deciding to share the content.

```bash
node cli/dist/index.js --agent atlas sync preview push SOURCE_SESSION
node cli/dist/index.js --agent atlas sync continue push SOURCE_SESSION TARGET_SESSION DIGEST "Continue the review" --yes
```

- `push` sends local content to the platform. `pull` reverses the direction. Finish all tasks and approvals in the source session first. Only successful main Thread exchanges are included, up to 64,000 serialized bytes. Preview again if the content changes.
- The target session receives these exchanges and the new instruction in a **new Turn**. Original task IDs, progress, tools and approvals stay at the source. In the SDK, use `preview` and `continue` on `AgentTransfer`.
- Publish definitions separately. Use `sync publish MODEL_ALIAS ENV_ID --request REQUEST_ID --yes` for the name and prompt, `sync update REMOTE_ID EXPECTED_VERSION --yes` to update and `sync pull REMOTE_ID NEW_LOCAL_ID --yes` to create a local configuration. Transfer skills and text assets separately with `sync skill push WORKSPACE_ID NAME --yes` or `pull`. Each environment manages its own keys, project memory, MCP and device pairings.
