import test from "node:test";
import assert from "node:assert/strict";
import { ManagedAgentClient } from "../sdk/typescript/dist/index.js";
const base = "https://managed.test";
const space = { tenant: "a", name: "personal", kind: "personal" };
const client = new ManagedAgentClient(base, "access", space);
const session = client.open("session1");
const view = (sequence = "1") => ({
  id: "session1",
  namespace: "personal",
  tenant: "a",
  lifecycle: "active",
  metadata: { title: "conversation" },
  resource: { agentVersion: 3 },
  agentId: "agent",
  snapshot: {
    cursor: "at" + sequence,
    sequence,
    session: { sessionId: "session1" },
    runs: [
      {
        runId: "turn",
        thread: { threadId: "main" },
        status: "WAITING",
        inputMessageId: "in",
      },
    ],
    projection: {
      messages: { in: { text: "Build" } },
      interactions: {
        prompt: {
          kind: "confirmation",
          status: "pending",
          id: "decision",
          runId: "attempt",
          turnId: "turn",
          call: { name: "execute" },
        },
        automatic: { kind: "confirmation", automatic: true, status: "pending" },
        internal: { kind: "external_execution", status: "pending" },
      },
    },
  },
});
const event = (sequence, sessionId = "session1") => ({
  session: { sessionId },
  sequence,
  eventId: "e" + sequence,
  cursor: "at" + sequence,
  schemaVersion: "1",
  type: "run.started",
  data: {},
});
const stream = (...values) => {
  const wire = values
    .map(
      (v) => "event: " + v.type + "\r\ndata: " + JSON.stringify(v) + "\r\n\r\n",
    )
    .join("");
  const bytes = new TextEncoder().encode(wire);
  return new Response(
    new ReadableStream({
      start(controller) {
        for (let i = 0; i < bytes.length; i += 3)
          controller.enqueue(bytes.slice(i, i + 3));
        controller.close();
      },
    }),
    { headers: { "Content-Type": "text/event-stream" } },
  );
};
test("default Agent naming preserves the resource key and explicit names", async (t) => {
  const names = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (url.endsWith("/api/v1/me/scope"))
      return Response.json({ namespaces: [space] });
    assert.equal(url, base + "/api/v1/agents");
    const body = JSON.parse(init.body);
    assert.equal(body.agentKey, "personal-default");
    assert.equal(body.personalDefaults, true);
    assert.equal(body.displayName, body.definition.name);
    names.push(body.displayName);
    return Response.json({});
  });
  await client.ensurePersonalAgent();
  await client.ensurePersonalAgent({ name: "  Helios  " });
  assert.deepEqual(names, ["Assistant", "Helios"]);
});

test("personal namespace selection and tenant-qualified catalog", async (t) => {
  const spaces = [{ ...space, name: "team", kind: "shared" }, space];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (url.endsWith("/api/v1/me/scope"))
      return Response.json({ namespaces: spaces });
    assert.equal(url, base + "/api/v1/agents?tenant=a&namespace=personal");
    assert.equal(init.headers["X-Managed-Agents-Namespace"], "personal");
    return Response.json({ items: [] });
  });
  const platform = await ManagedAgentClient.connect(base, "access");
  await platform.agents();
  await assert.rejects(
    ManagedAgentClient.connect(base, "access", { namespace: "other" }),
    (e) => e.status === 403,
  );
  spaces.pop();
  await assert.rejects(
    ManagedAgentClient.connect(base, "access"),
    (e) => e.status === 403,
  );
});
test("only pending human confirmations address the logical turn", async (t) => {
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (init.method === "GET") return Response.json(view());
    assert.equal(init.headers["Idempotency-Key"], "decision1");
    assert.deepEqual(JSON.parse(init.body), {
      operation: "respond",
      payload: { runId: "turn", interactionId: "decision", response: false },
    });
    return Response.json({});
  });
  const snap = await session.snapshot();
  assert.equal(snap.turns[0].input, "Build");
  assert.equal(snap.interactions.length, 1);
  const a = snap.interactions[0];
  await session.approve(a.turnId, a.interactionId, false, "decision1");
});
test("split SSE frames, duplicate suppression, preview and cursor continuity", async (t) => {
  let attempt = 0;
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (init.method === "GET") return Response.json(view());
    assert.equal(init.headers["Last-Event-ID"], attempt === 0 ? "at1" : "at2");
    if (attempt++ === 0)
      return stream(
        event("1"),
        { type: "message.delta", data: { text: "你好" } },
        event("2"),
      );
    return stream(event("2"), event("3"));
  });
  const result = [];
  for await (const u of session.watch({
    preview: true,
    fromSnapshot: true,
    signal: AbortSignal.timeout(3000),
  })) {
    result.push(
      u.type === "preview"
        ? u.preview.data.text
        : u.type === "snapshot"
          ? u.snapshot.cursor
          : u.event.cursor,
    );
    if (result.at(-1) === "at3") break;
  }
  assert.deepEqual(result, ["at1", "你好", "at2", "at3"]);
});
test("an event gap requires a new snapshot before later events", async (t) => {
  let attempts = 0;
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (init.method === "GET") return Response.json(view("5"));
    if (!attempts++) return stream(event("4"));
    assert.equal(init.headers["Last-Event-ID"], "at5");
    return stream(event("6"));
  });
  const values = [];
  for await (const u of session.watch({
    cursor: "at1",
    sequence: "1",
    signal: AbortSignal.timeout(3000),
  })) {
    values.push(u.type === "snapshot" ? u.snapshot.cursor : u.event.cursor);
    if (values.length === 2) break;
  }
  assert.deepEqual(values, ["at5", "at6"]);
});
test("scope mismatch and lost authorization stop the reader", async (t) => {
  const fetch = t.mock.method(globalThis, "fetch", async () =>
    stream(event("1", "different")),
  );
  await assert.rejects(session.watch().next(), (e) => e.code === "PROTOCOL");
  fetch.mock.mockImplementation(async () =>
    Response.json({ error: "forbidden" }, { status: 403 }),
  );
  await assert.rejects(session.watch().next(), (e) => e.status === 403);
  assert.equal(fetch.mock.callCount(), 2);
});

test("a lost submit response is reconciled against the same request, without replay", async (t) => {
  const operations = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    assert.equal(url, base + "/v1/sessions/session1/requests");
    const cmd = JSON.parse(init.body);
    operations.push(cmd.operation);
    if (cmd.operation === "submit") {
      assert.equal(init.headers["Idempotency-Key"], "stable");
      throw new TypeError("connection closed");
    }
    assert.equal(cmd.payload.requestId, "stable");
    return Response.json({
      status: "applied",
      result: { runId: "first", requestId: "stable" },
    });
  });
  assert.equal(
    (await session.submit("hello", { requestId: "stable" })).turnId,
    "first",
  );
  assert.deepEqual(operations, ["submit", "receipt"]);
});
test("unverified and rejected submissions never start another run", async (t) => {
  const fetch = t.mock.method(globalThis, "fetch", async (_url, init) => {
    if (JSON.parse(init.body).operation === "submit")
      return new Response(null, { status: 503 });
    return Response.json({
      result: { requestId: "somebody-else", runId: "wrong" },
    });
  });
  await assert.rejects(
    session.submit("hello", { requestId: "id" }),
    (err) => err.code === "UNCERTAIN",
  );
  fetch.mock.mockImplementation(async () =>
    Response.json({ error: "unsupported" }, { status: 409 }),
  );
  await assert.rejects(session.submit("hello"), (err) => err.status === 409);
  assert.equal(fetch.mock.callCount(), 3);
});
test("bootstrap accepts an empty projection and keeps capability errors visible", async (t) => {
  const initial = view();
  initial.snapshot.projection = null;
  initial.snapshot.runs = [];
  const fetch = t.mock.method(globalThis, "fetch", async (url, init) =>
    init.method === "GET"
      ? Response.json(initial)
      : Response.json({ fork: false, commands: ["submit"] }),
  );
  const { snapshot, capabilities } = await session.bootstrap();
  assert.equal(snapshot.cursor, "at1");
  assert.equal(snapshot.turns.length, 0);
  assert.equal(capabilities.fork, false);
  fetch.mock.mockImplementation(async () =>
    Response.json({ error: "unavailable" }, { status: 409 }),
  );
  await assert.rejects(session.fork(3), (err) => err.status === 409);
});
test("private resources reject invalid paths and stale agent publications", async (t) => {
  const fetch = t.mock.method(globalThis, "fetch", async () =>
    Response.json({ definition: { version: 2 } }),
  );
  for (const path of [
    "../notes",
    "/notes",
    "notes//file",
    "versions/private",
    "notes/./file",
  ]) {
    assert.throws(() => client.memory("store").get(path));
  }
  assert.throws(() => client.memory("store").put("profile.md", "hello", -1));
  assert.equal(fetch.mock.callCount(), 0);
  await assert.rejects(
    client.adoptWorkspace("a", "w", 1, 1),
    (err) => err.status === 409,
  );
  assert.equal(fetch.mock.callCount(), 1);
});
test("workspace MCP editing preserves other tools and defaults to explicit approval", async (t) => {
  const tools = [{ type: "agent_toolset", defaultConfig: { enabled: false } }];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (init.method === "GET")
      return Response.json({
        version: 7,
        tools,
        mcpServers: [{ name: "old", url: "https://old.test/mcp" }],
      });
    assert.equal(init.method, "PUT");
    const value = JSON.parse(init.body);
    assert.equal(value.expectedVersion, 7);
    assert.deepEqual(value.tools[0], tools[0]);
    assert.equal(value.mcpServers.length, 2);
    assert.equal(
      value.tools[1].defaultConfig.permissionPolicy.type,
      "always_ask",
    );
    return Response.json({ ...value, version: 8 });
  });
  const updated = await client
    .workspace("w")
    .setMcp({ name: "new", url: "https://new.test/mcp", transport: "http" });
  assert.equal(updated.mcpServers[1].name, "new");
  assert.equal(updated.version, 8);
});

test("workspace MCP edits reject incomplete snapshots before writing", async (t) => {
  const w = client.workspace("w");
  const fetch = t.mock.method(globalThis, "fetch");
  for (const draft of [
    { tools: [], mcpServers: [] },
    { version: 1, tools: [] },
    { version: 2, tools: {}, mcpServers: [] },
  ]) {
    fetch.mock.mockImplementation(async (_, init) => {
      assert.equal(init.method, "GET");
      return Response.json(draft);
    });
    await assert.rejects(w.removeMcp("docs"), (err) => err.code === "PROTOCOL");
    assert.throws(() => w.setTools({ ...draft, version: draft.version }), (err) => err.code === "VERSION");
  }
  fetch.mock.mockImplementation(async () => Response.json({ version: 4, tools: null, mcpServers: null }));
  assert.deepEqual(await w.tools(), { version: 4, tools: [], mcpServers: [] });
});

test("workspace file conditions use the revision returned with the exact content", async (t) => {
  const w = client.workspace("w");
  const path = "AGENTS.md";
  const route = base + "/api/workspaces/w/file";
  const fetch = t.mock.method(globalThis, "fetch", async (url) => {
    assert.equal(url, route + "?path=AGENTS.md");
    return Response.json({ path, content: "draft\r\n", revision: "r1" });
  });
  const opened = await w.read(path);
  fetch.mock.mockImplementation(async (url, init) => {
    assert.equal(url, route);
    assert.deepEqual(JSON.parse(init.body), { path, content: "", expectedRevision: "r1" });
    return Response.json({ path, revision: "r2" });
  });
  const saved = await w.write(path, "", { expectedRevision: opened.revision });
  assert.equal(saved.revision, "r2");
  fetch.mock.mockImplementation(async (url, init) => {
    assert.equal(init.method, "DELETE");
    assert.equal(url, route + "?path=AGENTS.md&expectedRevision=r2");
    return Response.json({ error: "changed" }, { status: 409 });
  });
  await assert.rejects(w.remove(path, { expectedRevision: saved.revision }), (err) => err.status === 409);
  fetch.mock.mockImplementation(async (_, init) => {
    assert.deepEqual(JSON.parse(init.body), { path, content: "new", createOnly: true });
    return Response.json({ path });
  });
  await assert.rejects(w.write(path, "new", { createOnly: true }), (err) => err.code === "PROTOCOL");
  assert.throws(() => w.write(path, "", { createOnly: true, expectedRevision: "r2" }), (err) => err.code === "VERSION");
});

test("workspace child files use raw Markdown and the opened child revision", async (t) => {
  const w = client.workspace("w");
  const markdown = "---\r\n# keep this comment\r\nx-vendor: true\r\n---\r\n\r\nReview.\r\n";
  const child = { name: "review", markdown, revision: "r1" };
  const fetch = t.mock.method(globalThis, "fetch", async (url, init) => {
    assert.equal(url, base + "/api/workspaces/w/subagents");
    assert.equal(init.method, "GET");
    return Response.json([child]);
  });
  assert.deepEqual(await w.subagentDrafts(), [child]);
  const writes = [];
  fetch.mock.mockImplementation(async (url, init) => {
    writes.push([init.method, url, init.body && JSON.parse(init.body)]);
    return Response.json({ error: "changed" }, { status: 409 });
  });
  await assert.rejects(w.putSubagent("review", markdown, { expectedRevision: "r1" }), (err) => err.status === 409);
  await assert.rejects(w.putSubagent("review", markdown, { createOnly: true }), (err) => err.status === 409);
  await assert.rejects(w.removeSubagent("review", { expectedRevision: "r1" }), (err) => err.status === 409);
  assert.throws(() => w.putSubagent("review", markdown, { expectedRevision: "" }), (err) => err.code === "VERSION");
  assert.throws(() => w.putSubagent("review", markdown, {}), (err) => err.code === "VERSION");
  assert.throws(() => w.removeSubagent("review", { expectedRevision: undefined }), (err) => err.code === "VERSION");
  const url = base + "/api/workspaces/w/subagents/review";
  assert.deepEqual(writes, [
    ["PUT", url, { markdown, expectedRevision: "r1" }],
    ["PUT", url, { markdown, createOnly: true }],
    ["DELETE", url + "?expectedRevision=r1", undefined],
  ]);
  for (const draft of [{ markdown }, { revision: "r1" }]) {
    fetch.mock.mockImplementation(async () => Response.json([{ name: "review", ...draft }]));
    await assert.rejects(w.subagentDrafts(), (err) => err.code === "PROTOCOL");
    fetch.mock.mockImplementation(async () => Response.json({ name: "review", ...draft }));
    await assert.rejects(w.putSubagent("review", markdown, { createOnly: true }), (err) => err.code === "PROTOCOL");
  }
  fetch.mock.mockImplementation(async () => Response.json(child));
  assert.deepEqual(await w.putSubagent("review", markdown, { createOnly: true }), {
    ...child, path: "subagents/review.md",
  });
});

test("unversioned SDK callers can still upsert and delete a child or replace tools", async (t) => {
  const w = client.workspace("w");
  const path = "subagents/review.md";
  const resources = { tools: [], mcpServers: [] };
  const writes = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    writes.push([init.method, url.slice(base.length), init.body && JSON.parse(init.body)]);
    return init.method === "DELETE" ? new Response(null, { status: 204 }) : Response.json({ path });
  });
  await w.putSubagent("review", "new");
  assert.deepEqual(await w.putSubagent("review", "replacement"), { path });
  await w.removeSubagent("review");
  await w.setTools(resources);
  assert.deepEqual(writes, [
    ["PUT", "/api/workspaces/w/file", { path, content: "new" }],
    ["PUT", "/api/workspaces/w/file", { path, content: "replacement" }],
    ["DELETE", "/api/workspaces/w/file?path=" + path, undefined],
    ["PUT", "/api/workspaces/w/tools", resources],
  ]);
});

test("inbox follows empty pages and batches read receipts across sessions", async (t) => {
  const batches = [];
  const read = new Set();
  const ids = Array.from({ length: 1001 }, (_, i) => String(i));
  t.mock.method(globalThis, "fetch", async (url, init) => {
    assert.equal(url, base + "/v1/sessions/inbox");
    const body = JSON.parse(init.body);
    assert.ok(body.read.length <= 1000);
    if (!body.after) {
      batches.push(body.read.length);
      return Response.json({
        items: [],
        nextCursor: "root:first",
        notifications: true,
      });
    }
    assert.equal(body.after, "root:first");
    body.read.forEach((id) => read.add(id));
    return Response.json({
      notifications: body.notifications ?? true,
      items: [
        { id: "done", unread: false },
        { id: "active", unread: true },
        { id: "review", interactionId: "review-me", unread: false },
      ],
    });
  });
  const inbox = await client.inbox({ read: ids, notifications: false });
  assert.deepEqual(batches, [1000, 1]);
  assert.deepEqual([...read], ids);
  assert.equal(inbox.notifications, false);
  assert.deepEqual(
    inbox.items.map((n) => n.id),
    ["review", "active", "done"],
  );
});

test("subagent commands use the root URL and only pass the child reference", async (t) => {
  const ref = {
    sessionId: "child-1",
    runId: "child-turn",
    rootRunId: "main-turn",
  };
  const task = { ...ref, output: "sensitive result" };
  const bodies = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    assert.equal(url, base + "/v1/sessions/session1/requests");
    bodies.push(JSON.parse(init.body));
    return Response.json({});
  });
  await session.respondTask(task, "confirmation", true);
  await session.steerTask(task, "continue");
  await session.cancelTask(task);
  assert.deepEqual(bodies, [
    {
      operation: "respondTask",
      payload: { ...ref, interactionId: "confirmation", response: true },
    },
    { operation: "steerTask", payload: { ...ref, input: "continue" } },
    { operation: "cancelTask", payload: ref },
  ]);
});
