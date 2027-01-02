// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { mcpFixture } from "./local-mcp.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import { execFile, spawn } from "node:child_process";
import { promisify } from "node:util";
import { createInterface } from "node:readline";
import {
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  symlinkSync,
  writeFileSync,
  existsSync,
} from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { setTimeout as sleep } from "node:timers/promises";
import {
  AgentScopeClient,
  LocalSession,
  backendFor,
  localProcess,
} from "../../sdk/typescript/dist/index.js";

const execute = promisify(execFile);
const cli = async (...args) =>
  JSON.parse(
    (
      await execute(
        process.execPath,
        ["cli/dist/index.js", "--json", ...args],
        { timeout: 60000 },
      )
    ).stdout,
  );
async function until(check, message) {
  const end = Date.now() + 30000;
  do {
    const result = await check();
    if (result) return result;
    await sleep(150);
  } while (Date.now() < end);
  assert.fail(message);
}

function fixture() {
  for (const key in process.env)
    if (/^(AGENTSCOPE_|SAA_)/.test(key) && key !== "AGENTSCOPE_LOCAL_JAR")
      delete process.env[key];
  delete process.env.DASHSCOPE_API_KEY;
  const dir = mkdtempSync(join(tmpdir(), "personal-agent-"));
  const workspace = join(dir, "my-project");
  process.env.AGENTSCOPE_HOME = join(dir, "state");
  process.env.AGENTSCOPE_CWD = workspace;
  mkdirSync(workspace);
  return { dir, workspace };
}

function editor() {
  const child = spawn(
    process.execPath,
    ["acp/dist/index.js", "--backend", "local"],
    { stdio: ["pipe", "pipe", "inherit"] },
  );
  const lines = createInterface({ input: child.stdout })[
    Symbol.asyncIterator
  ]();
  const send = (message) =>
    child.stdin.write(JSON.stringify({ jsonrpc: "2.0", ...message }) + "\n");
  let count = 0;
  async function receive(match) {
    const timer = setTimeout(() => child.kill(), 45000);
    try {
      for (;;) {
        const { done, value } = await lines.next();
        assert.ok(!done, "Editor disconnected");
        const msg = JSON.parse(value);
        assert.ok(!msg.error, msg.error?.message);
        if (match(msg)) return msg;
      }
    } finally {
      clearTimeout(timer);
    }
  }
  return {
    close: () => child.kill(),
    async rpc(method, params = {}, updates = []) {
      const id = ++count;
      send({ id, method, params });
      return (
        await receive((msg) => {
          if (msg.method === "session/update") updates.push(msg.params.update);
          return msg.id === id;
        })
      ).result;
    },
    async approve(sessionId, tool = "workspace_name", expected = "my-project") {
      const req = await receive(
        (msg) => msg.method === "session/request_permission",
      );
      assert.equal(req.params.sessionId, sessionId);
      assert.equal(req.params.toolCall.title, tool);
      send({
        id: req.id,
        result: { outcome: { outcome: "selected", optionId: "allow" } },
      });
      await receive((msg) =>
        msg.params?.update?.content?.text?.includes(expected),
      );
    },
  };
}

test("local SDK exposes a waiting approval as answerable until cancellation", async () => {
  const turn = { turnId: "t1", thread: { threadId: "main" }, status: "WAITING" };
  const prompt = {
    id: "decision",
    turnId: turn.turnId,
    kind: "confirmation",
    status: "pending",
  };
  const session = new LocalSession({
    profile: { id: "default" },
    async invoke(operation, { session: key }) {
      if (operation === "getSession") return { key, metadata: {} };
      assert.equal(operation, "snapshot");
      return {
        session: key,
        turns: [turn],
        projection: { interactions: { prompt } },
      };
    },
  }, "s1");
  const approvals = async () => (await session.snapshot()).interactions.map(
    ({ interactionId, canRespond }) => [interactionId, canRespond],
  );
  assert.deepEqual(await approvals(), [["decision", true]]);
  turn.cancellationRequested = true;
  assert.deepEqual(await approvals(), [["decision", false]]);
});

test(
  "CLI, SDK and ACP share one local Durable host and recover the original turn",
  { timeout: 180000 },
  async (t) => {
    const { dir, workspace } = fixture();
    let ide;
    try {
      assert.equal(backendFor(), "local");
      assert.equal(backendFor({ endpoint: "http://127.0.0.1:1" }), "managed");
      await assert.rejects(
        new AgentScopeClient({
          backend: "managed",
          endpoint: "http://127.0.0.1:1",
          apiKey: "fixture",
        }).listSessions(),
      );
      assert.equal((await localProcess("status")).running, false);
      const [a, b] = await Promise.all([
        cli("local", "start"),
        cli("--backend", "local", "local", "start"),
      ]);
      assert.ok(a.running && a.pid > 0);
      assert.equal(a.pid, b.pid);
      assert.equal(a.model, "demo");
      assert.equal(a.token, undefined);
      const root = join(process.env.AGENTSCOPE_HOME, "local");
      const descriptor = JSON.parse(
        readFileSync(join(root, readdirSync(root)[0], "host.json"), "utf8"),
      );
      assert.equal(descriptor.pid, a.pid);
      assert.equal(
        (
          await fetch("http://127.0.0.1:" + descriptor.port + "/api", {
            method: "POST",
          })
        ).status,
        401,
      );
      t.diagnostic(
        "Concurrent launch reused one JVM. Unauthenticated requests were rejected.",
      );
      assert.equal((await cli("capabilities")).backend, "local");
      process.env.AGENTSCOPE_AGENT = "platform-agent";
      process.env.AGENTSCOPE_DEVICE = "platform-device";
      const { sessionId } = await cli("new", "Shared local session");
      const sdk = new AgentScopeClient({ backend: "local", workspace });
      const session = await sdk.resumeSession(sessionId);
      const receipt = await cli("send", "/approve", "--request", "same-submit");
      const turn = await session.submit("/approve", {
        requestId: "same-submit",
      });
      assert.equal(turn.turnId, receipt.turnId);
      const pending = await until(async () => {
        const s = await session.snapshot();
        return (
          s.interactions.some(
            (i) => i.turnId === turn.turnId && i.canRespond,
          ) && s
        );
      }, "Expected a pending tool approval");
      assert.equal((await turn.interactions()).length, 1);
      assert.equal((await cli("turn", turn.turnId)).turnId, turn.turnId);
      await assert.rejects(
        localProcess("restart", { model: "another" }),
        /different workspace/,
      );
      const queued = await session.submit("queued");
      await queued.cancel();
      await until(
        async () => (await queued.status()).status === "canceled",
        "Queue cancellation",
      );
      assert.equal((await cli("local", "status")).pid, a.pid);
      // Only signal the fixture host discovered in this test's brand new private home.
      process.kill(descriptor.pid, "SIGKILL");
      await until(
        async () => !(await localProcess("status")).running,
        "Host did not exit",
      );
      ide = editor();
      assert.equal(
        (await ide.rpc("initialize", { protocolVersion: 1 })).protocolVersion,
        1,
      );
      const sessions = await ide.rpc("session/list", { cwd: workspace });
      assert.ok(sessions.sessions.some((s) => s.sessionId === sessionId));
      const current = await localProcess("status");
      assert.ok(current.running && current.pid !== a.pid);
      await ide.rpc("session/load", {
        sessionId,
        cwd: workspace,
        mcpServers: [],
      });
      await ide.approve(sessionId);
      const events = [];
      for await (const item of turn.stream({
        cursor: pending.cursor,
        sequence: pending.sequence,
        signal: AbortSignal.timeout(15000),
      })) {
        if (item.type === "committed") events.push(item.event.type);
      }
      assert.equal(events.at(-1), "turn.succeeded");
      const snapshot = await cli("status");
      assert.equal(snapshot.turns.length, 2);
      assert.equal(snapshot.turns[0].turnId, turn.turnId);
      assert.equal(snapshot.turns[0].status, "succeeded");
      assert.equal(snapshot.tools.length, 1);
      assert.match(snapshot.turns[0].output, /my-project/);
      t.diagnostic(
        "ACP resumed an approval after SIGKILL. SDK replay and CLI saw one execution.",
      );
      const answer = await ide.rpc("session/prompt", {
        sessionId,
        prompt: [{ type: "text", text: "from ACP" }],
      });
      assert.equal(answer.stopReason, "end_turn");
      assert.equal(
        (await session.getTurn(answer._meta.turnId).status()).output,
        "[demo] from ACP",
      );
      const second = await ide.rpc("session/new", {
        cwd: workspace,
        mcpServers: [],
      });
      assert.ok(
        (await sdk.listSessions()).items.some(
          (s) => s.sessionId === second.sessionId,
        ),
      );
      ide.close();
      assert.ok((await cli("history")).items.length > 0);
      const otherSession = await sdk.createSession({
        title: "SDK controls",
        requestId: "another-session",
      });
      const same = await sdk.createSession({
        title: "SDK controls",
        requestId: "another-session",
      });
      assert.equal(otherSession.sessionId, same.sessionId);
      const approval = await otherSession.submit("/approve");
      const item = await until(
        async () => (await otherSession.snapshot()).interactions[0],
        "Waiting for SDK approval",
      );
      await approval.approve(item.interactionId, true);
      await until(
        async () => (await approval.status()).status === "succeeded",
        "SDK approval did not complete",
      );
      const detached = await cli("send", "/slow background");
      assert.equal(detached.sessionId, sessionId);
      await until(
        async () =>
          (await session.getTurn(detached.turnId).status()).status ===
          "succeeded",
        "Turn outlives CLI and editor",
      );
      assert.equal((await localProcess("status")).pid, current.pid);
      const restart = await cli("local", "restart");
      assert.ok(restart.running && restart.pid !== current.pid);
      assert.equal(
        (await cli("status")).turns.at(-1).output,
        "[demo] /slow background",
      );
      await (
        await sdk.localResources()
      ).memory.put("MEMORY.md", "private-preference");
      const stream = session.subscribe({
        fromSnapshot: true,
        signal: AbortSignal.timeout(25000),
      });
      await stream.next();
      const watching = stream.next().then(
        () => false,
        (e) => e.code === "STOPPED",
      );
      await sleep(350);
      assert.equal((await cli("local", "stop")).running, false);
      assert.ok(
        await watching,
        "An intentional stop should also stop subscribers",
      );
      assert.equal((await localProcess("status")).running, false);
      t.diagnostic(
        "Background completion, explicit restart, and shutdown with an active subscriber verified.",
      );
      const other = new AgentScopeClient({ backend: "local", workspace: dir });
      assert.deepEqual((await other.listSessions()).items, []);
      await assert.rejects(other.resumeSession(sessionId));
      const isolated = await other.localResources();
      assert.deepEqual(await isolated.memory.list(), []);
      // The parent project contains the host state root. Its project tools must never read it.
      const hostFolder = readdirSync(root).find((name) =>
        existsSync(join(root, name, "host.json")),
      );
      assert.ok(hostFolder);
      await assert.rejects(
        isolated.workspace.read("state/local/" + hostFolder + "/host.json"),
      );
      assert.deepEqual(await cli("--workspace", dir, "memory", "list"), []);
    } finally {
      ide?.close();
      for (const cwd of [workspace, dir])
        await localProcess("stop", { workspace: cwd });
      rmSync(dir, { recursive: true, force: true });
    }
  },
);

test(
  "Local workspace, memory, skills and MCP cross client boundaries",
  { timeout: 150000 },
  async (t) => {
    const { dir, workspace } = fixture();
    const fixtureServer = await mcpFixture();
    let ide;
    try {
      const sdk = new AgentScopeClient({ backend: "local", workspace });
      const r = await sdk.localResources();
      assert.equal((await sdk.capabilities()).localResources, true);
      const path = "notes/welcome.md";
      assert.equal((await r.workspace.info()).model, "demo");
      const input = join(dir, "input.md");
      writeFileSync(input, "workspace-790");
      await cli("workspace", "write", path, input);
      assert.equal((await r.workspace.read(path)).content, "workspace-790");
      assert.equal(
        (await r.workspace.files()).find((f) => f.path === "notes/")
          ?.isDirectory,
        true,
      );
      assert.ok(
        (await r.workspace.files("notes/")).some((f) =>
          f.path.includes("welcome.md"),
        ),
      );
      await assert.rejects(r.workspace.read("../input.md"));
      await assert.rejects(r.workspace.write("../input.md", "overwritten"));
      assert.equal(readFileSync(input, "utf8"), "workspace-790");
      if (process.platform !== "win32") {
        symlinkSync(dir, join(workspace, "outside"));
        await assert.rejects(r.workspace.read("outside/input.md"));
        await assert.rejects(
          r.workspace.write("outside/bad", "outside project"),
        );
        assert.equal(existsSync(join(dir, "bad")), false);
      }
      const session = await sdk.createSession({ title: "Project work" });
      const pending = async (turn) =>
        until(
          async () =>
            (await session.snapshot()).interactions.find(
              (i) => i.turnId === turn.turnId,
            ),
          "Expected a pending action",
        );
      async function finish(turn) {
        await until(
          async () =>
            ["succeeded", "failed", "canceled"].includes(
              (await turn.status()).status,
            ),
          "Expected a completed turn",
        );
        const status = await turn.status();
        assert.equal(status.status, "succeeded", JSON.stringify(status.error));
        return status.output;
      }
      const read = await session.submit("/read " + path);
      const permission = await pending(read);
      assert.equal(permission.name, "read_file");
      await cli(
        "approve",
        read.turnId,
        permission.interactionId,
        "--session",
        session.sessionId,
      );
      assert.match(await finish(read), /workspace-790/);
      const denied = await session.submit("/write denied.txt ignored");
      await denied.approve((await pending(denied)).interactionId, false);
      await finish(denied);
      assert.equal(existsSync(join(workspace, "denied.txt")), false);
      const write = await session.submit("/write answer.md approved-705");
      await write.approve((await pending(write)).interactionId, true);
      await finish(write);
      assert.equal(
        (await cli("workspace", "read", "answer.md")).content,
        "approved-705",
      );
      t.diagnostic(
        "Only approved writes reached the project. Traversal and external symlinks were rejected.",
      );

      const skill = join(dir, "SKILL.md");
      const assets = join(dir, "resources.json");
      writeFileSync(
        skill,
        "---\nname: travel\ndescription: Travel planning\n---\nuse-note-386",
      );
      writeFileSync(
        assets,
        JSON.stringify({ "refs/guide.md": "resource-mark-903" }),
      );
      await cli("skill", "put", "travel", skill, assets);
      assert.equal((await r.skills.list())[0].name, "travel");
      await assert.rejects(
        r.skills.put("different", readFileSync(skill, "utf8")),
      );
      await assert.rejects(
        r.skills.put("travel", readFileSync(skill, "utf8"), {
          "../escape": "bad",
        }),
      );
      assert.match(
        await finish(await session.submit("/skill travel")),
        /use-note-386/,
      );
      assert.match(
        await finish(await session.submit("/skill travel refs/guide.md")),
        /resource-mark-903/,
      );
      const memory = await session.submit("/remember - [user] violet-437");
      await memory.approve((await pending(memory)).interactionId, true);
      await finish(memory);
      assert.match((await cli("memory", "get")).content, /violet-437/);
      assert.match((await r.memory.search("violet")).join(""), /violet-437/);
      assert.equal(existsSync(join(workspace, "MEMORY.md")), false);
      await assert.rejects(r.memory.put("outside.md", "bad"));
      await assert.rejects(
        r.mcp.set({
          name: "auto",
          transport: "stdio",
          url: "file:///etc",
          command: "ignored",
        }),
      );
      await r.workspace.write(
        "tools.json",
        JSON.stringify({
          mcpServers: {
            unexpected: { transport: "http", url: fixtureServer.url },
          },
        }),
      );
      assert.deepEqual(await r.mcp.list(), []);
      assert.ok(!(await r.tools()).some((t) => t.name.includes("unexpected")));
      const server = await cli(
        "mcp",
        "set",
        "desk",
        fixtureServer.url,
        "--tools",
        "echo",
      );
      assert.deepEqual(server.tools, ["echo"]);
      const catalog = (await r.tools()).map((t) => t.name);
      const name = catalog.find(
        (n) => n.startsWith("desk_") && n.endsWith("__echo"),
      );
      assert.ok(name);
      assert.ok(!catalog.some((n) => n.includes("not_selected")));
      const refused = await session.submit(
        '/mcp desk echo {"value":"do-not-run"}',
      );
      await refused.approve((await pending(refused)).interactionId, false);
      await finish(refused);
      assert.equal(fixtureServer.calls.length, 0);
      const receipt = await cli(
        "send",
        '/mcp desk echo {"value":"abc-53"}',
        "--session",
        session.sessionId,
      );
      const turn = session.getTurn(receipt.turnId);
      assert.equal((await pending(turn)).name, name);
      assert.equal(fixtureServer.calls.length, 0);
      await cli("local", "restart");
      ide = editor();
      await ide.rpc("initialize", { protocolVersion: 1 });
      await assert.rejects(
        ide.rpc("session/load", {
          sessionId: session.sessionId,
          cwd: workspace,
          mcpServers: [
            {
              name: "desk",
              type: "http",
              url: fixtureServer.url + "/override",
              headers: [],
            },
          ],
        }),
        /registered by the user/,
      );
      const updates = [];
      await ide.rpc(
        "session/load",
        {
          sessionId: session.sessionId,
          cwd: workspace,
          mcpServers: [
            { name: "desk", type: "http", url: fixtureServer.url, headers: [] },
          ],
        },
        updates,
      );
      assert.ok(
        updates.some((u) =>
          u.availableCommands?.some((c) => c.name === "skills"),
        ),
      );
      await ide.approve(session.sessionId, name, "fixture-result:abc-53");
      assert.match(await finish(turn), /fixture-result:abc-53/);
      assert.equal(fixtureServer.calls.length, 1);
      assert.equal(fixtureServer.calls[0].name, "echo");
      assert.deepEqual(fixtureServer.calls[0].arguments, { value: "abc-53" });
      const lookup = await ide.rpc("_personal/resources", {
        sessionId: session.sessionId,
        kind: "servers",
      });
      assert.equal(lookup.items[0].name, "desk");
      const messages = [];
      await ide.rpc(
        "session/prompt",
        {
          sessionId: session.sessionId,
          prompt: [{ type: "text", text: "/skills" }],
        },
        messages,
      );
      assert.ok(messages.some((m) => m.content?.text?.includes("travel")));
      assert.equal((await session.snapshot()).turns.at(-1).turnId, turn.turnId);
      t.diagnostic(
        "A CLI-submitted MCP call waited through JVM restart, ACP approved it, and SDK saw one result.",
      );
      await r.mcp.remove("desk");
      assert.ok(!(await r.tools()).some((t) => t.name === name));
      const fresh = await sdk.createSession({ title: "Separate session" });
      const recall = await fresh.submit("/recall violet");
      const item = await until(
        async () => (await fresh.snapshot()).interactions[0],
        "Memory lookup",
      );
      await recall.approve(item.interactionId, true);
      assert.match(await finish(recall), /violet-437/);
      assert.match(
        await finish(await fresh.submit("/skill travel")),
        /use-note-386/,
      );
      assert.deepEqual((await r.skills.get("travel")).resources, [
        "refs/guide.md",
      ]);
      const updated = await r.skills.put(
        "travel",
        readFileSync(skill, "utf8"),
        { "refs/new.md": "new reference" },
      );
      assert.deepEqual(updated.resources, ["refs/new.md"]);
      await cli("skill", "remove", "travel", "--yes");
      assert.deepEqual(await r.skills.list(), []);
      await r.workspace.remove("answer.md");
      assert.ok(!existsSync(join(workspace, "answer.md")));
      await assert.rejects(cli("memory", "remove", "MEMORY.md"));
      for (const p of await r.memory.list()) await r.memory.remove(p);
      assert.deepEqual(await r.memory.list(), []);
      t.diagnostic(
        "Memory, skills and attached files survived a new session and JVM restart.",
      );
    } finally {
      ide?.close();
      fixtureServer.close();
      await localProcess("stop", { workspace });
      rmSync(dir, { recursive: true, force: true });
    }
  },
);
