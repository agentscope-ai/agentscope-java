// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
// Test a locally built release in an empty directory, outside the repository.
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdtempSync, readFileSync, mkdirSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve, basename } from "node:path";
import { pathToFileURL } from "node:url";
import { setTimeout as delay } from "node:timers/promises";

if (!process.argv[2])
  throw Error("Pass the directory printed by pnpm run bundle");
const stage = resolve(process.argv[2]);
const sums = readFileSync(join(stage, "SHA256SUMS"), "utf8").trim().split("\n");
const paths = sums.map((line) => {
  const [hash, file] = line.split("  ");
  assert.equal(basename(file), file);
  const path = join(stage, file);
  assert.equal(
    createHash("sha256").update(readFileSync(path)).digest("hex"),
    hash,
  );
  return path;
});
const cwd = mkdtempSync(join(tmpdir(), "agentscope release "));
const win = process.platform === "win32";
const run = (file, args, options = {}) =>
  execFileSync(file, args, {
    cwd,
    encoding: "utf8",
    timeout: 90000,
    ...options,
  });
let sdk;
try {
  const root = join(cwd, "agentscope");
  const project = join(cwd, "sample project");
  mkdirSync(project);
  run("tar", ["-xzf", paths.find((p) => p.endsWith(".tar.gz"))]);
  run(
    win ? "npm.cmd" : "npm",
    [
      "install",
      "--offline",
      "--ignore-scripts",
      "--no-audit",
      "--no-fund",
      paths.find((p) => p.endsWith(".tgz")),
    ],
    { shell: win },
  );
  for (const k in process.env)
    if (/^(AGENTSCOPE_|SAA_|JAVA_HOME$)/.test(k)) delete process.env[k];
  process.env.AGENTSCOPE_HOME = join(cwd, "state");
  process.env.AGENTSCOPE_CWD = project;
  process.env.AGENTSCOPE_BACKEND = "local";
  const env = {
    ...process.env,
    PATH: win ? join(process.env.SystemRoot, "System32") : "/usr/bin:/bin",
  };
  const launch = (name, args, input) =>
    run(join(root, name + (win ? ".cmd" : "")), args, {
      env,
      input,
      shell: win,
    });
  const cli = (...args) =>
    JSON.parse(launch("agentscope", ["--json", ...args]));
  sdk = await import(
    pathToFileURL(
      join(cwd, "node_modules/@agentscope-ai/personal-agent-sdk/dist/index.js"),
    )
  );
  const profile = sdk.localAgents.put({
    id: "reader",
    prompt: "Respond concisely.",
  });
  sdk.localAgents.select(profile.id);
  const { sessionId } = cli("new", "release");
  const { turnId } = cli("--agent", "reader", "send", "hello");
  const { pid } = await sdk.localProcess("status");
  assert.ok(pid > 0);
  const requests = [
    { id: 1, method: "initialize", params: { protocolVersion: 1 } },
    { id: 2, method: "session/list", params: { cwd: project } },
  ];
  const acp = launch(
    "agentscope-acp",
    ["--agent", "reader", "--revision", profile.revision],
    requests
      .map((msg) => JSON.stringify({ jsonrpc: "2.0", ...msg }) + "\n")
      .join(""),
  );
  const sessions = acp
    .trim()
    .split("\n")
    .map(JSON.parse)
    .find((o) => o.id === 2).result.sessions;
  assert.ok(sessions.some((o) => o.sessionId === sessionId));
  const client = new sdk.AgentScopeClient({
    backend: "local",
    localAgent: "reader",
    revision: profile.revision,
  });
  const turn = (await client.resumeSession(sessionId)).getTurn(turnId);
  for (let i = 0; i < 80 && (await turn.status()).status !== "succeeded"; i++)
    await delay(250);
  assert.equal((await turn.status()).status, "succeeded");
  assert.equal((await sdk.localProcess("status")).pid, pid);
  await sdk.localProcess("stop");
  const restored = (
    await new sdk.AgentScopeClient().resumeSession(sessionId)
  ).getTurn(turnId);
  assert.equal((await restored.status()).status, "succeeded");
  assert.notEqual((await sdk.localProcess("status")).pid, pid);
  console.log(
    "PASS packaged CLI, ACP and offline SDK shared a JVM and restored the original Turn",
  );
} finally {
  if (sdk) await sdk.localProcess("stop");
  rmSync(cwd, { recursive: true, force: true });
}
