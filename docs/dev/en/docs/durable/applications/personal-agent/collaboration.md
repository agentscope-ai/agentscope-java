---
title: "Collaborate across devices"
description: "Continue a session in the CLI, editor or Web Chat, invite reviewers and control access to personal devices."
zh_link: /dev/zh/docs/durable/applications/personal-agent/collaboration
---

You can follow a managed task from any authorized client. **Switch clients** by opening the same session. **Invite colleagues** by creating a shared session and assigning roles. **Allow access to your computer** by binding a device when creating a personal session.

Follow the [Managed Agents quickstart](/dev/en/docs/durable/applications/managed-agents/quickstart) to start the platform and sign in to the console and CLI. Run the commands from `agentscope-examples/managed-agents`. Replace placeholders with actual IDs. If you selected local mode earlier, run `export AGENTSCOPE_BACKEND=managed` in each terminal.

## Continue in another client

Open a session in **Work → Chat** and copy its ID from the **CLI** tab. Open it from a terminal in the same namespace, keep the subscription active and send a message from the browser.

```bash
tools/managed-native.sh cli open SESSION_ID
tools/managed-native.sh cli watch
```

New session events appear in the terminal. After pressing Ctrl+C, check progress in the browser or with `tools/managed-native.sh cli status`. A joining client can load a snapshot and subscribe to changes. Show live previews as content arrives and rebuild the view from committed messages, tool results and approval state on reconnect.

| Goal | Command after `tools/managed-native.sh cli` |
| --- | --- |
| Find sessions or outstanding work | `recent --unread`, `inbox --pending` |
| Add instructions to work in progress | `steer TURN_ID "List the findings first"` |
| Queue another question | `send "Summarize the findings"` |
| Approve after checking the call and arguments | `approve TURN_ID INTERACTION_ID` |
| Stop work and verify the outcome | `cancel TURN_ID`, then `status` |

For an ACP editor, set the command to the absolute path of `tools/managed-native.sh` with `acp` as the argument. Select the same account, namespace and session ID. Use the CLI's `tasks` command for the current task tree. The cross-session inbox shows summaries. Open the session to check the latest state.

## Invite colleagues

Create a **shared session** in your personal namespace. Invite colleagues by username in **Members and channels**. The following CLI commands assume both accounts exist.

```bash
tools/managed-native.sh cli new "Review" --shared
tools/managed-native.sh cli invite alice contributor --days 7
tools/managed-native.sh cli invite bob approver
tools/managed-native.sh cli members
```

| Role | Actions |
| --- | --- |
| `viewer` | Read the entire history and follow progress |
| `contributor` | Read, submit tasks and add instructions |
| `approver` | Read and approve or reject pending requests |
| `owner` | All of the above, plus cancellation, membership and channel management |

A link identifies the session. Invitees sign in with their own accounts and open **Shared with me**. An ordinary shared session starts with an empty context and uses the selected model. Personal history, memory, workspaces, skills, MCP, credentials and devices stay private. For team resources, enable published team tasks when creating a session.

In an ordinary shared session, `request_review` asks an approver to confirm a proposal. Approval resumes the original task without writing to external systems. Only one decision takes effect. Revoke access with `tools/managed-native.sh cli revoke USER_ID --yes`. Previously copied content remains with the recipient.

After configuring DingTalk or Feishu, each member can obtain a binding code in their personal namespace and send `/bind CODE` to the bot in a direct message. Both the channel identity and session membership must be valid. See the [channel and team task guide in Chinese](https://github.com/agentscope-ai/agentscope-java/blob/main/agentscope-examples/personal-agent/docs/managed-clients.md).

## Let a managed assistant use local tools

Prepare a dedicated directory containing only files you can share. Add a non-sensitive `note.txt`. After pairing, substitute the returned device ID for `DEVICE_ID` and leave the last command running.

```bash
mkdir -p ./notes
tools/managed-native.sh cli device pair laptop --root ./notes
tools/managed-native.sh cli device list
tools/managed-native.sh cli device run DEVICE_ID
```

Create a **personal session** in Web Chat and select **Tool execution → Managed environment + laptop**. Alternatively, run the following commands in another terminal. Choose a model that supports tool calls.

```bash
tools/managed-native.sh cli new "Notes" --device DEVICE_ID
tools/managed-native.sh cli send "Summarize note.txt"
```

Agent Service continues to run the reasoning loop. Check the device and relative path in the session before approving a read. Tool Worker dispatches the request through the platform. The local process claims the request and returns the result. Durable delivers it to the original Turn. **The file content enters the platform's task history and the model context.**

By default, `device_read_file` can only read UTF-8 `.txt` and `.md` files up to 64 KiB inside the directory. Hidden paths, symlinks and hard links are excluded. Select additional capabilities explicitly with `--tools` during pairing.

| Extra tool | Permissions |
| --- | --- |
| `device_search` | Search a single allowed file after session approval |
| `device_list_files`, `device_write_file` | Also require terminal confirmation. List visible text files at the root or create a new file without overwriting |
| `device_mcp`, `device_execute` | Confirm on both sides. MCP uses tools selected in the local configuration. Shell requires explicit enablement and runs with the current user's privileges, including access outside the paired directory |

Use `device run DEVICE_ID --agent atlas` to choose a local tool configuration. Set `AGENTSCOPE_DEVICE` for new ACP sessions. Start a new session to change or remove a binding.

Approved reads can wait for an offline device. Run `device run` again to resume. Verify the outcome of external writes before retrying after a lost response. Closing the terminal stops task pickup. Revoking the pairing with `tools/managed-native.sh cli device revoke DEVICE_ID --yes` fails pending reads and keeps committed content in the session.
