// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { fileURLToPath } from "node:url";
import { test } from "node:test";
import assert from "node:assert/strict";
import { join } from "node:path";
import {
  mkdtempSync,
  mkdirSync,
  rmSync,
  readFileSync,
  writeFileSync,
  existsSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { setTimeout as sleep } from "node:timers/promises";
import { execFileSync } from "node:child_process";
import {
  AgentScopeClient,
  localAgents,
  localProcess,
  localHands,
} from "../../sdk/typescript/dist/index.js";
import { mcpFixture } from "./local-mcp.mjs";
async function until(check) {
  const deadline = Date.now() + 30000;
  while (Date.now() < deadline) {
    const result = await check();
    if (result) return result;
    await sleep(200);
  }
  assert.fail("Change not observed: " + check);
}
test(
  "named identities, background workers, triggers and device tools",
  { timeout: 165000 },
  async (t) => {
    const dir = mkdtempSync(join(tmpdir(), "agent-work-"));
    for (const key in process.env)
      if (/^(AGENTSCOPE_|SAA_)/.test(key) && key !== "AGENTSCOPE_LOCAL_JAR")
        delete process.env[key];
    const a = join(dir, "project A"),
      b = join(dir, "project B");
    mkdirSync(a);
    mkdirSync(b);
    process.env.AGENTSCOPE_CWD = a;
    process.env.AGENTSCOPE_HOME = join(dir, "private");
    process.env.AGENTSCOPE_BACKEND = "local";
    const cli = (...args) =>
      JSON.parse(
        execFileSync(
          process.execPath,
          ["cli/dist/index.js", "--json", ...args],
          { encoding: "utf8", timeout: 60000 },
        ),
      );
    process.env.AGENTSCOPE_MCP_DESK_TOKEN = "fake-fixture-key";
    const fixture = await mcpFixture("Bearer fake-fixture-key");
    const profile = localAgents.put({
      id: "atlas",
      name: "My assistant",
      shell: true,
      workers: { research: "Read references" },
      prompt: "Only report confirmed facts.",
    });
    const options = { localAgent: profile.id, revision: profile.revision };
    try {
      assert.throws(() =>
        localAgents.put({ id: "unsafe", model: "bad", apiKey: "ignored" }),
      );
      assert.equal(cli("agent", "use", "atlas").revision, profile.revision);
      localAgents.preferences("atlas", "Keep it short.");
      const c = new AgentScopeClient({ backend: "local" });
      const r = await c.localResources();
      assert.equal((await c.connect()).client.host?.profile.id, profile.id);
      const s = await c.createSession({ title: "work" });
      const local = await c.local();
      const session = local.open(s.sessionId);
      await r.sharedSkills.put(
        "review",
        "---\nname: review\ndescription: Read changes\n---\nInspect the patch",
      );
      await r.workspace.write("note.md", "private");
      await r.workspace.write("note.md", "version two");
      assert.equal((await r.workspace.diff("note.md")).before, "private");
      await r.workspace.undo("note.md");
      assert.equal((await r.workspace.read("note.md")).content, "private");
      await r.workspace.write("conflict.txt", "first");
      writeFileSync(join(a, "conflict.txt"), "changed outside");
      await assert.rejects(r.workspace.undo("conflict.txt"));
      const command = await s.submit("/shell echo local-only");
      async function allow(turn) {
        const i = await until(async () =>
          (await s.snapshot()).interactions.find(
            (a) => a.turnId === turn.turnId,
          ),
        );
        await turn.approve(i.interactionId, true);
      }
      await allow(command);
      await until(async () => (await command.status()).status === "succeeded");
      assert.match((await command.status()).output, /local-only/);
      const one = await s.submit("/delegate research /slow first");
      await allow(one);
      const two = await s.submit("/delegate research /slow second");
      await allow(two);
      await until(async () => (await session.jobs()).length === 2);
      const jobs = cli("tasks", "--session", s.sessionId);
      assert.equal(jobs.length, 2);
      assert.notDeepEqual(jobs[0].child, jobs[1].child);
      assert.ok(
        (await session.graph(one.turnId)).tools.some(
          (t) => t.name === "start_job",
        ),
      );
      await until(async () =>
        (await session.jobs()).every(
          (j) => j.status === "succeeded" || j.status === "SUCCEEDED",
        ),
      );
      t.diagnostic("Two distinct Durable child threads completed.");
      const trigger = {
        id: "once",
        sessionId: s.sessionId,
        prompt: "wake",
        at: Date.now() + 2000,
      };
      await r.triggers.add(trigger);
      await localProcess("restart");
      const entry = await until(async () =>
        (await r.triggers.list()).find(
          (i) => i.rule.id === "once" && i.lastTurn,
        ),
      );
      assert.equal((await s.getTurn(entry.lastTurn).status()).input, "wake");
      await r.triggers.add({
        id: "file",
        sessionId: s.sessionId,
        prompt: "file changed",
        file: "note.md",
      });
      writeFileSync(join(a, "note.md"), "changed");
      await until(async () =>
        (await r.triggers.list()).find(
          (i) => i.rule.id === "file" && i.lastTurn,
        ),
      );
      await r.triggers.add({
        id: "event",
        sessionId: s.sessionId,
        prompt: "an event",
        event: "sync",
      });
      const result = await r.triggers.emit("sync", "first");
      assert.ok(result.event);
      assert.deepEqual(await r.triggers.emit("sync", "first"), result);
      assert.ok((await local.inbox()).some((v) => v.turnId === result.event));
      assert.equal(
        (await s.snapshot()).turns.filter((t) => t.input === "an event").length,
        1,
      );
      for (const item of await r.triggers.list())
        await r.triggers.remove(item.rule.id);
      t.diagnostic(
        "Restart, file notifications and duplicate signal receipts verified.",
      );
      const doWork = localHands({
        localAgent: "atlas",
        confirm: async () => true,
      });
      const run = (job, execute = doWork) =>
        execute(a, job, async () => {}, new AbortController().signal);
      const write = {
        tool: "device_write_file",
        path: "delivered.md",
        arguments: { path: "delivered.md", content: "delivery" },
      };
      assert.ok((await run(write, localHands())).error);
      assert.ok(!existsSync(join(a, "delivered.md")));
      await run(write);
      assert.equal(readFileSync(join(a, "delivered.md"), "utf8"), "delivery");
      await assert.rejects(run(write));
      assert.match(
        (
          await run({
            tool: "device_execute",
            arguments: { command: "echo remote-work" },
          })
        ).content,
        /remote-work/,
      );
      await r.mcp.set({
        name: "desk",
        transport: "http",
        bearer: true,
        url: fixture.url,
        tools: ["echo"],
      });
      const tool = (await r.tools()).find((t) => t.name.endsWith("__echo"));
      assert.match(
        (
          await run({
            tool: "device_mcp",
            arguments: { tool: tool.name, arguments: { value: "paired" } },
          })
        ).content,
        /fixture-result:paired/,
      );
      assert.equal(fixture.calls.length, 1);
      assert.ok(
        !JSON.stringify(await r.mcp.list()).includes("fake-fixture-key"),
      );
      const server = fileURLToPath(new URL("./local-mcp.mjs", import.meta.url));
      cli(
        "mcp",
        "stdio",
        "terminal",
        process.execPath,
        "--tools",
        "echo",
        "--yes",
        "--",
        server,
        "--stdio",
      );
      const stdio = (await r.tools()).find(
        (t) => t.name.endsWith("__echo") && t.name !== tool.name,
      );
      assert.ok(stdio);
      assert.match(
        (
          await run({
            tool: "device_mcp",
            arguments: { tool: stdio.name, arguments: { value: "from-stdio" } },
          })
        ).content,
        /fixture-result:from-stdio/,
      );
      await r.mcp.remove("terminal");
      t.diagnostic(
        "Personal Agent and paired device share the same approved Java tools.",
      );
      const other = new AgentScopeClient({
        backend: "local",
        localAgent: "atlas",
        workspace: b,
      });
      assert.equal((await other.listSessions()).items.length, 0);
      assert.equal(
        (await (await other.localResources()).sharedSkills.list())[0].name,
        "review",
      );
      assert.equal(localAgents.preferences("atlas"), "Keep it short.");
      await assert.rejects(
        (await other.localResources()).workspace.read("note.md"),
      );
      assert.throws(() => localAgents.put({ id: "atlas" }, true));
      const second = localAgents.put({ id: "atlas", prompt: "updated" });
      assert.notEqual(profile.revision, second.revision);
      assert.equal((await s.snapshot()).sessionId, s.sessionId);
      assert.equal(
        localAgents.get("atlas", profile.revision).name,
        "My assistant",
      );
    } finally {
      fixture.close();
      for (const workspace of [a, b])
        await localProcess("stop", { workspace, ...options });
      rmSync(dir, { recursive: true, force: true });
    }
  },
);
