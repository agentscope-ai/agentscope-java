# Personal Agent

[中文](README_zh.md) · [Detailed walkthrough in Chinese](docs/managed-clients.md)

The [Personal Agent SDK](sdk/typescript/), CLI and ACP editors can create sessions, submit work, follow progress, approve tools and cancel tasks. In `local` mode, a Java process on your computer runs the Harness and AgentScope Durable SDK. In `managed` mode, clients connect to Managed Agents through the Gateway. Managed sessions also support Web Chat, sharing and device pairing. The two modes have separate stores. Switching modes does not move tasks between them.

## Run locally

Use JDK 17 or later, Maven, Node.js 22.13 or later and pnpm 11. Build once from the repository root.

```bash
mvn -T1C -pl :personal-agent-local -am package -DskipTests
cd agentscope-examples/personal-agent
pnpm --dir ../managed-agents install --frozen-lockfile
pnpm install --frozen-lockfile
pnpm run build
```

```bash
node cli/dist/index.js --backend local new "My project"
node cli/dist/index.js --backend local send "/slow hello"
node cli/dist/index.js local status
node cli/dist/index.js --backend local status
```

`send` returns the session and Turn IDs immediately. The offline `demo` model delays a `/slow` response by about six seconds. Send `/approve` to request approval to read the workspace name. Use `approve TURN_ID INTERACTION_ID` in another terminal or load the session in your ACP editor. Use `chat` for interactive prompts and `watch` to follow events. Closing a terminal leaves accepted work running.

- **Process and storage**. The first connection starts Java automatically. Clients share the process for the same canonical workspace path, agent ID and revision. The default is the current directory or the editor's ACP `cwd`. Set `--workspace /absolute/path` or `AGENTSCOPE_CWD` to share it from other directories. The host binds to a dynamic port on `127.0.0.1`. Keep the database, connection credentials and logs in `~/.agentscope/local/` private and out of version control. Set `AGENTSCOPE_HOME` to change the parent directory.
- **Process controls**. Use `node cli/dist/index.js local start|status|restart|stop` for the current workspace. `local status` checks the process. `status` reads the current session. After a crash the next connection restarts Java and Durable recovers persisted work. After an intentional stop, open a new connection. Set `AGENTSCOPE_LOCAL_JAR` to use a prebuilt JAR.
- **Model and tools**. For a fresh workspace, set `DASHSCOPE_API_KEY` and run `node cli/dist/index.js local start --model qwen-plus`. The workspace keeps this model name. Supply the key again on restart. The model provider receives inference inputs. Choose trusted projects. Project instructions, memory and tool results can be part of the model input. Teams, device pairing and cross-device sharing require managed mode.
- **Editor**. Configure ACP to run `node` with arguments `/absolute/path/acp/dist/index.js --backend local`. Select the same workspace and use `session/list` and `session/load` to resume a conversation. Closing the editor ends the subscription.

## Work with a local project

Replace the path with your project directory. If a previous JAR is running, rebuild and run `node cli/dist/index.js local restart` for that workspace.

```bash
export AGENTSCOPE_BACKEND=local
export AGENTSCOPE_CWD=/absolute/path/to/project
node cli/dist/index.js workspace files
node cli/dist/index.js tools
node cli/dist/index.js chat
```

Ask a configured model to work on the project in `chat`. The offline demo recognizes a fixed set of tool commands. Try `/read README.md`, inspect the arguments and type `y` to approve or press Enter to decline. Enter `/remember - [user] Prefer Chinese`, approve and exit with `/exit`. Create a new session with `new` in the same workspace, open `chat` and enter `/recall Chinese` to retrieve the saved preference.

- **Workspace**. Search, read and edit files using project-relative paths. The agent reads project instructions from the root `AGENTS.md` (up to 64 KiB). Shell access and automatic MCP registration from the project are disabled.
- **Memory**. Sessions in one workspace share private `MEMORY.md` and daily notes. Each session keeps its own task history. Inspect memory with `memory list`, `memory get [PATH]` and `memory search KEYWORD`. The agent saves preferences through approved `memory_save` calls. Automatic extraction is off by default. Removing `MEMORY.md` leaves the separate `memory/YYYY-MM-DD.md` notes intact.
- **Skills**. Use `skill put` to install or replace a complete skill. The example expects a `SKILL.md` with `name: review` and a `description` in its YAML header, followed by instructions. An optional JSON file maps relative resource paths to text. In the demo, enter `/skill review` or `/skill review refs/guide.md` to read the instructions or an installed attachment.
- **MCP**. Replace the URL and tool name with those of a running server. The default is Streamable HTTP. Use `--transport sse` for legacy SSE. Registration saves the selected tools or all currently discovered tools if you omit `--tools`. Use HTTPS or loopback HTTP. Keep credentials out of URLs. Try `/mcp desk echo {"value":"hello"}` in the demo.

```bash
node cli/dist/index.js skill put review ./SKILL.md
node cli/dist/index.js skill list
node cli/dist/index.js mcp set desk http://127.0.0.1:8080/mcp --tools echo
node cli/dist/index.js mcp list
```

**Approvals and handoff**. Explicit CLI and SDK resource writes take effect directly. CLI removal requires `--yes`. The Harness requests approval for agent file writes, memory saves and MCP calls. Load the session in an ACP editor to handle a pending approval. The ACP commands `/workspace`, `/skills`, `/servers`, `/tools` and `/memory` inspect resources without running inference. MCP servers passed by an editor must match a registered name, transport and URL.

## Manage local agents

After building the Java example and clients, run `pnpm run bundle`. This produces two packages for the current OS and CPU. The build needs a JDK with `jlink`, Node.js 22.13+, npm and tar. If the Node installation lacks a license file, point `NODE_LICENSE` to the license for your Node distribution.

- **Standalone archive**. Check `SHA256SUMS`, extract the `.tar.gz` file and run `./agentscope/agentscope doctor`. The directory includes Node, a Java runtime and `agentscope-acp`. Add it to your `PATH` for the commands below.
- **npm package**. Install the SDK with `npm install ./filename.tgz` and run `npx --no-install agentscope doctor`. This package includes the Java runtime and uses your copy of Node. From a source checkout, replace `agentscope` with `node cli/dist/index.js`.

Run `agentscope setup` for interactive configuration, or save this as `atlas.json` to create an assistant that can delegate work.

```json
{
  "name": "Atlas",
  "prompt": "Report conclusions with supporting evidence.",
  "workers": { "research": "Check the material and cite evidence" }
}
```

```bash
agentscope --backend local agent create atlas atlas.json
agentscope --backend local agent use atlas
agentscope --backend local new "Research"
agentscope --backend local send "/delegate research Check the sources"
agentscope --backend local tasks
agentscope --backend local inbox --follow
```

- **Revisions and workspaces**. `agent use` selects the agent for this project. `agent update atlas change.json` merges settings and creates a revision. Each revision has a separate process, sessions, project memory and MCP registry. List revisions with `agent revisions atlas` and reconnect with `--agent atlas --revision HASH`. Existing jobs and triggers stay on their original revision. Use `agent preferences atlas FILE` and `shared-skill put NAME SKILL.md` to share preferences and skills across projects and revisions of this agent. In the SDK, use `localAgents` and pin a connection with `new AgentScopeClient({ backend: "local", localAgent: "atlas", workspace, revision })`.
- **Models**. The default `demo` runs offline. For a hosted model set both `provider` and `model`. Supply the key when starting the process. `dashscope`, `openai` and `anthropic` use `DASHSCOPE_API_KEY`, `OPENAI_API_KEY` and `ANTHROPIC_API_KEY` respectively. Set `baseUrl` and `AGENTSCOPE_COMPATIBLE_API_KEY` for `compatible`. Keep secrets out of profiles and prompts.
- **Permissions**. `shell`, `web`, `autoMemory` and `trustedReads` are off by default. `trustedReads` allows project reads, file searches and memory lookups for this agent revision. Use `disabledSkills` to exclude skills. Approved shell commands run with your OS permissions. Review the most recent file tool change with `workspace diff PATH`. Use `workspace undo PATH --yes` to revert it if the file has not changed since. This does not reverse shell commands or external operations.
- **MCP**. `mcp set desk URL --bearer` reads `AGENTSCOPE_MCP_DESK_TOKEN` from the host's startup environment. Run `local restart` after rotating it. `mcp stdio desk /absolute/executable --yes -- ARGS` starts a program during registration. Only register trusted commands and arguments. Approve each tool call separately.
- **Background work**. Each subagent runs in its own Thread. Use `tasks` for progress, `job cancel JOB_ID` to cancel a job and `inbox --pending` for unfinished work across local sessions of this revision. In ACP, inspect `/jobs` and `/triggers`.

### Trigger work

Save this rule as `rule.json` with a local session ID. Run `agentscope --backend local trigger add rule.json`. Then `trigger emit materials-ready batch-42` submits a request to that session. Reuse the same event ID on redelivery.

```json
{"id":"review","sessionId":"SESSION_ID","prompt":"Review new materials","event":"materials-ready"}
```

Replace `event` with `"file":"notes.md"` to watch a project file, or `"at":1893456000000` for a Unix timestamp in milliseconds. Add `"everyMs":3600000` to repeat. The local process checks rules while running. After downtime it catches up once per overdue timer. Use `trigger list` for the last run and `trigger remove review --yes` to stop future runs.

### Continue across environments

After logging into Managed Agents, run `sync publish MODEL_ALIAS ENVIRONMENT_ID --request REQUEST_ID --yes` to publish the current name and prompt. Run `sync pull REMOTE_ID NEW_LOCAL_ID --yes` to create a local profile or `sync update REMOTE_ID EXPECTED_VERSION --yes` to update a managed definition. Use `sync skill push WORKSPACE_ID NAME --yes` or `pull` to copy a skill and its text attachments separately. Keep credentials, memory, MCP configuration and device pairings in their respective environments.

```bash
agentscope --agent atlas sync preview push SOURCE_SESSION
agentscope --agent atlas sync continue push SOURCE_SESSION TARGET_SESSION DIGEST "Check the conclusions" --yes
```

Review the messages for sensitive information and substitute the returned digest for `DIGEST`. Use `push` from local to managed, or `pull` in reverse. Finish work and resolve approvals in the source session first. Only successful main-thread exchanges enter a new Turn in the target session. Review again if the source changes. SDK callers can use `preview` and `continue` on `new AgentTransfer(localClient, managedClient)`.

## Use the SDK

From the example directory run `AGENTSCOPE_BACKEND=local node examples/typescript/chat.mjs SESSION_ID "hello"` or replace the session ID with `new`. Applications can also choose the backend explicitly.

```ts
import { AgentScopeClient } from "@agentscope-ai/personal-agent-sdk";

const client = new AgentScopeClient({ backend: "local", workspace: process.cwd() });
const session = await client.createSession({ title: "My project" });
const turn = await session.submit("Hello", { requestId: crypto.randomUUID() });
console.log(session.sessionId, turn.turnId);
for await (const update of turn.stream()) console.log(update);
console.log(await turn.status());
```

In local mode, use the SDK to manage workspace resources. Check `(await client.capabilities()).localResources` to detect support.

```ts
const resources = await client.localResources();
console.log(await resources.workspace.files());
console.log(await resources.memory.search("language"));
console.log(await resources.skills.list(), await resources.mcp.list());
console.log(await resources.tools());
```


Reconnect with `client.resumeSession(sessionId)` and `session.getTurn(turnId)`. Reuse the same `requestId` if a submission receipt is lost. Subscribe with `session.subscribe({ fromSnapshot: true })` for the current state and subsequent events. Use `{ backend: "managed", endpoint, apiKey }` or the CLI login for managed sessions. Explicit choices take precedence over `AGENTSCOPE_BACKEND`. Without either, a platform URL or matching credentials select managed mode. Otherwise the client starts locally. A managed connection failure surfaces as an error.

## Continue a managed session

[Start Managed Agents](../managed-agents/README.md), create an Agent and conversation under **Work → Chat**, then copy the session ID from the **CLI** tab. In another terminal, start at the repository root and replace `SESSION_ID` with that ID. The `admin` credentials apply only to a fresh local stack.

```bash
cd agentscope-examples/managed-agents
printf '%s' admin | tools/managed-native.sh cli login --user admin
tools/managed-native.sh cli recent
tools/managed-native.sh cli open SESSION_ID
tools/managed-native.sh cli watch
```

Send a message in Web Chat while `watch` is active. Press Ctrl+C to disconnect the stream. Use `tools/managed-native.sh cli send 'Hello'` to start a turn from the terminal and follow its progress in the same chat.

## Clients and SDKs

- The [CLI](cli/) and [ACP bridge](acp/) share a local profile. Configure your editor to execute the absolute path of `tools/managed-native.sh` with argument `acp`, then load the session.
- The [TypeScript example](examples/typescript/chat.mjs) reuses the login. In the same directory, run `AGENTSCOPE_URL=http://127.0.0.1:18080 node ../personal-agent/examples/typescript/chat.mjs SESSION_ID`. Adjust the port if necessary. Append a message to submit and follow a turn.
- The [Java example](examples/java/PersonalChat.java) uses the [Java SDK](../managed-agents/sdk/java/README.md). The shared [TypeScript SDK](../managed-agents/sdk/typescript/) and [Web Chat](../managed-agents/control-plane/console/) live with the platform.
- For device pairing, local tools, memory, sharing, subtasks and notifications, see the [multi-client guide in Chinese](docs/managed-clients.md).

After building the local JAR and installing the dependencies, run `pnpm run test:local` from the Personal Agent example directory. The test uses a temporary workspace and the offline model.

The binaries are `agentscope` and `agentscope-acp`. The aliases `saa` and `saa-acp` still work. Clients prefer `AGENTSCOPE_URL`, `AGENTSCOPE_HOME` and `AGENTSCOPE_TOKEN_FILE` and fall back to their `SAA_*` equivalents.
