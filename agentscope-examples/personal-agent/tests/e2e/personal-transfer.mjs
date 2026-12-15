// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
// Run against an isolated Compose fixture with the local model only.
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import {
  mkdtempSync,
  mkdirSync,
  rmSync,
  existsSync,
  readFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { ManagedAgentClient } from "../../../managed-agents/sdk/typescript/dist/index.js";
import { pairDirectory } from "../../../managed-agents/sdk/typescript/dist/node.js";
import {
  AgentScopeClient,
  AgentTransfer,
  localAgents,
  localProcess,
  runLocalHands,
} from "../../sdk/typescript/dist/index.js";

const compose = (...args) =>
  execFileSync("tools/managed-native.sh", args, { encoding: "utf8" }).trim();
const address = compose("port", "gateway", "18080");
assert.match(address, /^127\.0\.0\.1:\d+$/);
assert.ok(compose("ps", "-q", "model"));
const dir = mkdtempSync(join(tmpdir(), "transfer-"));
const project = join(dir, "project");
mkdirSync(project);
process.env.AGENTSCOPE_HOME = join(dir, "state");
const opts = { backend: "local", workspace: project, localAgent: "test" };
const name = "sync-" + crypto.randomUUID().slice(0, 8);
const agent = localAgents.put({
  id: "test",
  name,
  prompt: "Use concise answers.",
});
const completed = async (session, turnId) => {
  for (let i = 0; i < 100; i++) {
    const t = (await session.snapshot()).turns.find((t) => t.turnId === turnId);
    if (t?.status === "succeeded") return t;
    if (t?.status === "failed") throw Error(t.error);
    await sleep(300);
  }
  throw Error("Turn did not complete");
};
try {
  const url = "http://" + address;
  const { token } = await ManagedAgentClient.login(
    url,
    process.env.CONTROL_PLANE_BOOTSTRAP_ADMIN,
    process.env.CONTROL_PLANE_BOOTSTRAP_PASSWORD,
  );
  const cloud = await ManagedAgentClient.connect(url, token);
  const local = await new AgentScopeClient(opts).local();
  const bridge = new AgentTransfer(local, cloud);
  const workspace = await cloud.createWorkspace(name);
  const sandbox = await cloud.call("/api/environments", {
    name,
    type: "local",
  });
  const requestId = crypto.randomUUID();
  const publication = await bridge.publish("fixture", sandbox.id, requestId);
  assert.equal(
    (await bridge.publish("fixture", sandbox.id, requestId)).agent.id,
    publication.agent.id,
  );
  const remote = publication.agent.id;
  const version = await cloud.definition(remote);
  assert.equal(version.system, agent.prompt);
  const pulled = await bridge.pull(remote, "copy");
  assert.equal(pulled.profile.prompt, agent.prompt);
  assert.equal(pulled.profile.provider, "demo");
  await assert.rejects(bridge.pull(remote, "copy"));
  await assert.rejects(bridge.pushDefinition(remote, version.version + 1));
  await local.resources.skills.put(
    "verify",
    "---\nname: verify\ndescription: Check an answer\n---\nInspect the result.",
    { "refs/help.md": "reference text" },
  );
  await bridge.copySkill("push", workspace.id, "verify");
  await assert.rejects(bridge.copySkill("push", workspace.id, "verify"));
  await local.resources.skills.remove("verify");
  await bridge.copySkill("pull", workspace.id, "verify");
  assert.equal(
    await local.resources.skills.read("verify", "refs/help.md"),
    "reference text",
  );
  const file = join(project, "receipt.txt");
  const device = await pairDirectory(cloud, "paired-dir", project, [
    "device_write_file",
  ]);
  const controller = new AbortController();
  let confirmed = 0;
  try {
    const paired = await cloud.createSession({
      agentId: remote,
      title: "Device probe",
      deviceId: device.id,
    });
    const { turnId } = await paired.submit("device-write-probe");
    let confirmation;
    for (let i = 0; i < 80; i++) {
      confirmation = (await paired.interactions(turnId)).find(
        (c) => c.call?.name === "device_write_file",
      );
      if (confirmation) break;
      await sleep(250);
    }
    assert.ok(confirmation, "Missing cloud confirmation for device_write_file");
    await paired.approve(turnId, confirmation.id, true);
    assert.equal(existsSync(file), false);
    const worker = runLocalHands(device.id, {
      localAgent: opts.localAgent,
      signal: controller.signal,
      confirm: async (root, job) => {
        if (
          job.tool !== "device_write_file" ||
          job.path !== "receipt.txt" ||
          existsSync(file)
        )
          return false;
        confirmed++;
        return true;
      },
    });
    try {
      await Promise.race([
        completed(paired, turnId),
        worker.then(() => {
          throw Error("Device stopped");
        }),
      ]);
      assert.equal(confirmed, 1);
      assert.equal(readFileSync(file, "utf8"), "managed-hands-marker");
      console.log(
        "PASS: managed approval, local confirmation, single device write and Turn completion",
      );
    } finally {
      controller.abort();
      await worker.catch((e) => {
        if (e.name !== "AbortError") throw e;
      });
    }
  } finally {
    await cloud.revokeDevice(device.id);
  }
  const src = await local.createSession({
    agentId: "test",
    title: "local work",
  });
  const dst = await cloud.createSession({
    agentId: remote,
    title: "remote work",
  });
  const first = await src.submit("handoff marker");
  await completed(src, first.turnId);
  const review = await bridge.preview("push", src.sessionId);
  await assert.rejects(
    bridge.continue(
      "push",
      src.sessionId,
      dst.sessionId,
      "mismatch",
      "continue",
    ),
  );
  const push = () =>
    bridge.continue(
      "push",
      src.sessionId,
      dst.sessionId,
      review.digest,
      "continue",
    );
  const admission = await push();
  assert.equal((await push()).turnId, admission.turnId);
  assert.match(
    (await completed(dst, admission.turnId)).input,
    /handoff marker/,
  );
  const back = await bridge.preview("pull", dst.sessionId);
  const pulledTurn = await bridge.continue(
    "pull",
    dst.sessionId,
    src.sessionId,
    back.digest,
    "review",
  );
  assert.match(
    (await completed(src, pulledTurn.turnId)).input,
    /handoff marker/,
  );
  console.log(
    "PASS: agent publication, skill round trip, explicit continuation and deduplication",
  );
} finally {
  await localProcess("stop", opts);
  rmSync(dir, { recursive: true, force: true });
}
