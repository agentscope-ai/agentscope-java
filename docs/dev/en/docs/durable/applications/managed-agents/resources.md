---
title: "Publish agents and manage memory"
description: "Configure models, workspaces, skills and MCP for new sessions. Understand how releases, preferences and task history interact."
zh_link: /dev/zh/docs/durable/applications/managed-agents/resources
---

One agent can have many conversations. A release selects the starting configuration, a memory store makes authorized information available across conversations, and Durable records progress on each task. Choose what to edit based on which conversations should see the change.

| Change | Where to edit | When it takes effect |
| --- | --- | --- |
| Default model and instructions | **Design → Agents → Definition → Behavior** | When you create a session with the updated agent version |
| Files, skills, MCP and tool permissions | **Definition → Edit workspace & memory** | New sessions use the workspace revision after publication and adoption |
| Persistent personal preferences | `profile.md` in the default personal memory store | Loaded once when a new personal session starts |
| Instructions for an active task | Steer the task in its session | When the current Turn can next accept input |

## Identify the assistant

Sign in using the [quickstart](/dev/en/docs/durable/applications/managed-agents/quickstart). Run these commands from `agentscope-examples/managed-agents`. Replace `AGENT_ID` with the target ID from the list. Record the current version and available tools. Keep an existing session for comparison.

```bash
export AGENTSCOPE_BACKEND=managed
tools/managed-native.sh cli agents
export AGENTSCOPE_AGENT=AGENT_ID
tools/managed-native.sh cli agent show
tools/managed-native.sh cli agent tools
```

A personal namespace controls resource access. A workspace holds files and tool configuration for an agent. In managed mode `--workspace` selects a platform workspace ID. In local mode it selects a project path.

## Publish reusable tools

After editing the workspace in the console, select **Publish and apply** to create a snapshot and update the binding. To review the revision before adoption, use the CLI instead. Choose any of the first three commands, provide the corresponding files and replace the sample URL with an MCP server the platform can reach.

```bash
tools/managed-native.sh cli workspace write AGENTS.md ./AGENTS.md
tools/managed-native.sh cli skill put review ./review/SKILL.md
tools/managed-native.sh cli mcp set docs https://example.org/mcp
tools/managed-native.sh cli workspace publish
tools/managed-native.sh cli workspace revisions
```

Saving a custom skill commits its Markdown and all supplied resource files together. Omitted resources keep their existing contents. If PostgreSQL rejects a file, the previous draft and published revision are still available. Deleting the skill removes it from the draft and hides its old files on other replicas, including local attachments shown through a linked Agent.

The YAML header of `SKILL.md` needs `name: review` and `description`. Newly added MCP servers request approval on each call by default. Configure managed command and file access separately in the workspace sandbox permissions.

Moving or deleting a private Agent’s text file or directory updates the paths used for the next publication. Existing published versions keep their files. Binary uploads stay on the replica that received them.

Replace `REVISION` with the published revision. Check the agent's tools and verify the release in a new session. Return to the previous session to see that its binding is unchanged.

```bash
tools/managed-native.sh cli workspace adopt REVISION
tools/managed-native.sh cli agent show
tools/managed-native.sh cli agent tools
tools/managed-native.sh cli new "Review"
```

For a workspace draft file, keep the `revision` returned alongside the content by `GET /api/workspaces/{id}/file?path=AGENTS.md`. Pass it as `expectedRevision` in the JSON body of the next PUT or in the query of a DELETE. To create a missing file, send `createOnly: true`. A conditional PUT returns the saved revision. A stale condition returns HTTP 409. Upgrade every control-plane replica before using conditional file edits. Older servers may ignore the condition.

PostgreSQL holds the committed draft. If the API reports `draft committed; local mirror update failed`, read the file through the API to check the committed content and revision before retrying.

If another editor updates the agent, adoption can conflict after publication. Read the latest agent version, review the change and run `workspace adopt` with the published revision. Use `workspace apply` to publish and adopt in one step.

## Reuse preferences across conversations

Write your preferences to a local `profile.md` of up to 8,192 bytes. The `0` below creates a new document. For an existing document, read it first, merge the contents and pass the returned `headVersion` when writing.

```bash
tools/managed-native.sh cli stores
tools/managed-native.sh cli memory list
tools/managed-native.sh cli memory put profile.md ./profile.md 0
tools/managed-native.sh cli memory get profile.md
tools/managed-native.sh cli memory versions profile.md
```

Only the user maintains `profile.md` in the default store. Session mounts and permissions control access to other memory documents. Use `memory bind STORE_ID` to mount a store for subsequent sessions. Changing or removing memory leaves previously recorded messages, tool results and events intact.

For joint work, assign roles in a [shared session](/dev/en/docs/durable/applications/personal-agent/collaboration). Sharing a session link keeps the default personal memory store private.
