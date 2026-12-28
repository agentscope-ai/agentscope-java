---
title: "Run locally"
description: "Start a project assistant, resume an approval after restart, and configure models, memory, skills, MCP and background work."
zh_link: /dev/zh/docs/durable/applications/personal-agent/local
---

Start with a project directory. The first client launches a Java process in the background. Its Harness calls models and tools, and the Durable SDK records task progress in local SQLite. The CLI, editor and application can share this process. Closing a client leaves the work running.

## Start an assistant

Build from the repository root with JDK 17+, Maven, Node.js 22.13+ and pnpm 11. The build uses client dependencies from Managed Agents. You can leave the platform offline.

```bash
mvn -T1C -pl :personal-agent-local -am package -DskipTests
cd agentscope-examples/personal-agent
pnpm --dir ../managed-agents install --frozen-lockfile
pnpm install --frozen-lockfile
pnpm run build
```

Run the remaining commands from `agentscope-examples/personal-agent`. Set the workspace to an existing project you trust. Set the same variables in each terminal.

```bash
export AGENTSCOPE_BACKEND=local
export AGENTSCOPE_CWD=/absolute/path/to/project
```

Save this configuration as `atlas.json`. The default `demo` model supports preset commands offline. The `research` worker will handle delegated tasks later in this guide.

```json
{
  "name": "Atlas",
  "workers": { "research": "Check sources" }
}
```

```bash
node cli/dist/index.js agent create atlas atlas.json
node cli/dist/index.js agent use atlas
node cli/dist/index.js new "Project"
node cli/dist/index.js send /approve --request confirm-01
node cli/dist/index.js status
```

`send` prints the session and Turn IDs and exits. `/approve` requests permission to read the name of the workspace directory. Wait for `status` to show `waiting`. Record the session ID, Turn ID and pending interaction ID.

## Resume the same task after a restart

Restart the local process and check the status again. Verify that all three IDs match. Review the operation and substitute the actual IDs to approve it.

```bash
node cli/dist/index.js local restart
node cli/dist/index.js status
node cli/dist/index.js approve TURN_ID INTERACTION_ID
node cli/dist/index.js watch
```

The original Turn should reach `succeeded` without resubmitting `/approve`. Press Ctrl+C to stop watching. `status` inspects the session and `local status` inspects the process. After `local stop`, the next connection starts the process again.

In an ACP editor, set the command to `node` with arguments `/absolute/path/to/acp/dist/index.js --backend local --agent atlas`. Open the same project and use `session/list` and `session/load` to select the session. You can also approve the request there.

## Give the assistant project resources

```bash
node cli/dist/index.js workspace files
node cli/dist/index.js tools
node cli/dist/index.js chat
```

In `chat`, enter `/read README.md` and review the path and arguments before approving. Enter `/remember - [user] Prefer Chinese` and approve the save. Leave with `/exit`. Run `node cli/dist/index.js new "Next"`, open `chat` again and enter `/recall Chinese`. The new session can retrieve the saved preference and has its own conversation history.

| Resource | Configuration | Scope |
| --- | --- | --- |
| Project files | Use relative paths. The root `AGENTS.md` supplies project instructions | Inspect the last text change from a file tool with `workspace diff PATH`. Use `workspace undo PATH --yes` if the file has not changed since |
| Memory | `memory list` and `memory search KEYWORD` | Sessions in the same project and assistant revision share memory. Writes require approval by default. Enable `autoMemory` for automatic extraction |
| Skills | Install a `SKILL.md` with `name` and `description` and optional text assets | The assistant loads skills on demand. Use `disabledSkills` to restrict availability |
| MCP | Register servers and choose tools | Users register servers explicitly. Agent calls require approval |

These commands require a skill named `review` and an MCP server offering `echo`. Try `/skill review` or `/mcp desk echo {"value":"hello"}` in an offline chat.

```bash
node cli/dist/index.js skill put review ./SKILL.md
node cli/dist/index.js mcp set desk http://127.0.0.1:8080/mcp --tools echo
```

For authentication, add `--bearer` to `mcp set desk` and set `AGENTSCOPE_MCP_DESK_TOKEN` before starting Java. Run `local restart` after rotating the token. `mcp stdio NAME /absolute/path/to/program --yes -- ARGS` launches the program at registration. Check the executable and arguments first.

## Configure models and revisions

For natural language tasks, set both `provider` and `model` in the assistant configuration, for example `{"provider":"dashscope","model":"qwen-plus"}`. Supply credentials before starting that revision. Inference inputs sent to the provider may include files, memory and tool results.

| `provider` | Key environment variable | Additional configuration |
| --- | --- | --- |
| `dashscope` | `DASHSCOPE_API_KEY` | — |
| `openai` | `OPENAI_API_KEY` | — |
| `anthropic` | `ANTHROPIC_API_KEY` | — |
| `compatible` | `AGENTSCOPE_COMPATIBLE_API_KEY` | `baseUrl` |

Save the changes as `change.json` and run `node cli/dist/index.js agent update atlas change.json` to create a revision. List revisions with `agent revisions atlas`. Prefix a command with `--agent atlas --revision REVISION` to return to unfinished work on a previous revision.

- **Process reuse** depends on the local configuration directory, canonical workspace path, assistant ID and revision. The process listens on loopback only. Protect the database, credentials and logs under `~/.agentscope/local/`. Set `AGENTSCOPE_HOME` to change the configuration root.
- **Revision isolation** covers sessions, project memory, MCP and triggers. Use `agent preferences atlas FILE` and `shared-skill put NAME SKILL.md` to share preferences and skills across projects and revisions of this assistant.
- **Permissions** depend on the configuration and tool policies. `trustedReads` allows project reads, lookup and memory search without prompts. Enable `web` and `shell` explicitly. Approved shell commands run with your system permissions. Their effects are outside the scope of `workspace undo`.

## Delegate and trigger work

In the Atlas session using the offline model, delegate to `research`. Each subtask has its own Thread. Use `tasks` for progress, `job cancel JOB_ID` to cancel a subtask and `inbox --pending` for outstanding work across sessions in this project and revision. See [Super Agent](/dev/en/docs/durable/applications/super-agent).

```bash
node cli/dist/index.js send "/delegate research Check sources"
node cli/dist/index.js tasks
node cli/dist/index.js inbox --pending
```

An event can start a new task in a specific session. Save this rule as `rule.json` and fill in the session ID. Reuse the original event ID `batch-42` if you deliver the same event again.

```json
{"id":"review","sessionId":"SESSION_ID","prompt":"Review the materials","event":"materials-ready"}
```

```bash
node cli/dist/index.js trigger add rule.json
node cli/dist/index.js trigger emit materials-ready batch-42
node cli/dist/index.js trigger list
```

Replace the `event` field with `"file":"notes.md"` to watch a file or `"at":1893456000000` for a Unix timestamp in milliseconds. Add `"everyMs":3600000` for hourly delivery. Rules pause while the process is down. On restart an overdue timer fires once. Stop future deliveries with `trigger remove review --yes`.
