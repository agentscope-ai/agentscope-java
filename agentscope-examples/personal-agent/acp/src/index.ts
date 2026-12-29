#!/usr/bin/env node
import { createInterface } from "node:readline";
import { stdin, stdout } from "node:process";
import {
  ManagedSession,
  type ManagedTurn,
  type ManagedTask,
  type Data,
  Fault,
} from "@agentscope-ai/managed-agents-sdk";
import { resolve } from "node:path";
import { setting } from "@agentscope-ai/managed-agents-sdk/node";

import {
  connectAgent,
  backendFor,
  isTerminal,
  type Session,
  type LocalResources,
  LocalSession,
} from "@agentscope-ai/personal-agent-sdk";
import { parseArgs } from "node:util";
const { values } = parseArgs({
  options: {
    backend: { type: "string" },
    agent: { type: "string" },
    revision: { type: "string" },
    workspace: { type: "string" },
    model: { type: "string" },
    url: { type: "string" },
  },
});
if (
  values.backend !== undefined &&
  values.backend !== "managed" &&
  values.backend !== "local"
)
  throw Error("Choose --backend managed or local");
const options = {
  backend: values.backend as "local" | "managed" | undefined,
  endpoint: values.url,
  localAgent: values.agent,
  revision: values.revision,
  model: values.model,
};
const mode = backendFor(options);
const connections = new Map<string, ReturnType<typeof connectAgent>>();
function connection(cwd?: string) {
  const workspace = resolve(
    values.workspace || setting("CWD") || cwd || process.cwd(),
  );
  const key = mode === "managed" ? "managed" : workspace;
  let opening = connections.get(key);
  if (!opening) {
    opening = connectAgent({ ...options, backend: mode, workspace }).catch(
      (error) => {
        connections.delete(key);
        throw error;
      },
    );
    connections.set(key, opening);
  }
  return opening;
}
const agent = mode === "managed" ? values.agent || setting("AGENT") : undefined;
type Active = {
  session: Session;
  turn?: string;
  stop: AbortController;
  pending: Set<string>;
  cancel: boolean;
};
const loaded = new Map<string, Session>();
const localResources = new Map<string, LocalResources>();

// ACP lookups never run a model or mutate configuration. Tool calls use request_permission.
const localCommands = [
  { name: "workspace", description: "List files in the current workspace" },
  { name: "skills", description: "List installed skills" },
  { name: "servers", description: "List registered MCP servers" },
  { name: "tools", description: "List available tools" },
  { name: "jobs", description: "Inspect child tasks" },
  { name: "triggers", description: "Inspect local triggers" },
  { name: "memory", description: "List memory files" },
];
async function inspectLocal(resources: LocalResources, command: string) {
  switch (command) {
    case "triggers":
      return resources.triggers.list();
    case "workspace":
      return resources.workspace.files();
    case "skills":
      return resources.skills.list();
    case "servers":
      return resources.mcp.list();
    case "memory":
      return resources.memory.list();
    case "tools":
      return resources.tools();
    default:
      throw Object.assign(Error("Unknown local resource"), { rpc: -32602 });
  }
}
const active = new Map<string, Active>();
const permissions = new Map<
  string,
  { task: Active; resolve: (data: Data) => void }
>();
const send = (fields: Data) =>
  stdout.write(JSON.stringify({ jsonrpc: "2.0", ...fields }) + "\n");
function update(session: Session, change: Data) {
  send({
    method: "session/update",
    params: { sessionId: session.sessionId, update: change },
  });
}
const text = (value: string) => ({ type: "text", text: value });
const chunk = (session: Session, type: string, value: string) =>
  update(session, { sessionUpdate: type, content: text(value) });
const toolStatus = (status: string) =>
  status === "succeeded"
    ? "completed"
    : ["failed", "canceled"].includes(status)
      ? "failed"
      : status === "running"
        ? "in_progress"
        : "pending";
function checkInput(condition: unknown, message: string): asserts condition {
  if (!condition) throw Object.assign(Error(message), { rpc: -32602 });
}
async function permission(
  task: Active,
  interaction: Data,
  child?: ManagedTask,
) {
  const requestId = "permission-" + crypto.randomUUID();
  const response = new Promise<Data>((resolve) =>
    permissions.set(requestId, { task, resolve }),
  );
  send({
    id: requestId,
    method: "session/request_permission",
    params: {
      sessionId: task.session.sessionId,
      toolCall: {
        toolCallId: interaction.executionId,
        title: interaction.name,
        rawInput: interaction.args,
      },
      options: [
        { optionId: "allow", name: "Allow once", kind: "allow_once" },
        { optionId: "reject", name: "Reject", kind: "reject_once" },
      ],
    },
  });
  const { outcome } = await response;
  if (task.cancel || task.stop.signal.aborted || !outcome) return;
  try {
    if (child && task.session instanceof ManagedSession) {
      await task.session.respondTask(
        child,
        interaction.interactionId,
        outcome.optionId === "allow",
      );
      return;
    }
    await task.session.approve(
      interaction.turnId,
      interaction.interactionId,
      outcome.optionId === "allow",
    );
  } catch (error) {
    if (!(error instanceof Fault && error.status === 409)) throw error;
  }
}
// Subagents have their own event stream. Keep the editor's prompt scoped to its root.
async function followChildren(task: Active, session: ManagedSession) {
  const seen = new Map<string, string>();
  while (!task.stop.signal.aborted && !task.cancel) {
    try {
      const tree = await session.taskTree(task.turn);
      if (task.stop.signal.aborted || task.cancel) return;
      for (const child of tree.tasks.filter((t) => t.parentId && !t.detached)) {
        const previous = seen.get(child.sessionId);
        if (previous !== child.status) {
          seen.set(child.sessionId, child.status);
          update(session, {
            sessionUpdate: previous ? "tool_call_update" : "tool_call",
            toolCallId: child.sessionId,
            title: "Subagent · " + child.worker,
            kind: "other",
            status:
              child.status === "SUCCEEDED"
                ? "completed"
                : ["FAILED", "CANCELLED"].includes(child.status)
                  ? "failed"
                  : "in_progress",
            _meta: { runId: child.runId, rootRunId: child.rootRunId },
          });
        }
        for (const item of child.pending) {
          if (item.kind !== "confirmation" || task.pending.has(item.id))
            continue;
          task.pending.add(item.id);
          void permission(
            task,
            {
              interactionId: item.id,
              executionId: child.sessionId,
              name: child.worker + " · " + item.call?.name,
              args: item.call?.arguments,
            },
            child,
          ).catch((e) => console.error("subagent approval failed", e.message));
        }
      }
    } catch (e) {
      if (e instanceof Fault && [401, 403, 404].includes(e.status)) return;
    }
    if (!task.stop.signal.aborted)
      await new Promise((resolve) => setTimeout(resolve, 1500));
  }
}
function stop(task: Active) {
  task.stop.abort();
  for (const [key, p] of permissions)
    if (p.task === task) {
      p.resolve({});
      permissions.delete(key);
    }
  active.delete(task.session.sessionId);
}
function complete(session: Session, t: ManagedTurn) {
  if (t.output) chunk(session, "agent_message_chunk", t.output);
  if (t.status === "failed")
    throw Error("Turn failed: " + (t.output ?? "unknown"));
  return {
    stopReason: t.status === "canceled" ? "cancelled" : "end_turn",
    _meta: { turnId: t.turnId },
  };
}
async function prompt(session: Session, params: Data, existingTurn?: string) {
  const sid = session.sessionId;
  checkInput(!active.has(sid), "a prompt is already active");
  if (!existingTurn)
    checkInput(
      Array.isArray(params.prompt) &&
        params.prompt.every(
          (b: Data) => b.type === "text" && typeof b.text === "string",
        ),
      "only text prompts supported",
    );
  const task: Active = {
    session,
    stop: new AbortController(),
    pending: new Set(),
    cancel: false,
  };
  active.set(sid, task);
  const seen = new Map<string, string>();
  let trackingChildren = false;
  try {
    if (existingTurn) {
      task.turn = existingTurn;
    } else {
      const input = params.prompt.map((b: Data) => b.text).join("\n");
      task.turn = (
        await session.submit(input, { requestId: params._meta?.requestId })
      ).turnId;
    }
    if (task.cancel) await session.cancel(task.turn);
    for await (const ev of session.watch({
      signal: task.stop.signal,
      fromSnapshot: true,
    })) {
      if (
        ev.type === "preview" ||
        (ev.type === "committed" &&
          (ev.event.turnId ??
            ("runId" in ev.event ? ev.event.runId : undefined)) !== task.turn)
      )
        continue;
      const state =
        ev.type === "snapshot" ? ev.snapshot : await session.snapshot();
      const turn = state.turns.find((t) => t.turnId === task.turn);
      if (!turn) continue;
      for (const call of state.tools.filter((c) => c.turnId === task.turn)) {
        if (
          session instanceof ManagedSession &&
          !trackingChildren &&
          call.name.startsWith("agent__")
        ) {
          trackingChildren = true;
          void followChildren(task, session);
        }
        const toolCallId = call.executionId;
        const previous = seen.get(toolCallId);
        if (previous === call.status) continue;
        seen.set(toolCallId, call.status);
        update(session, {
          sessionUpdate: previous ? "tool_call_update" : "tool_call",
          toolCallId,
          title: call.name,
          kind: "other",
          status: toolStatus(call.status),
        });
      }
      for (const item of state.interactions.filter(
        (c) =>
          c.turnId === task.turn && c.canRespond && c.status === "approval",
      )) {
        if (!task.cancel && !task.pending.has(item.interactionId)) {
          task.pending.add(item.interactionId);
          void permission(task, item).catch((e) =>
            console.error("approval failed", e.message),
          );
        }
      }
      if (isTerminal(turn.status)) return complete(session, turn);
    }
    return { stopReason: "cancelled" };
  } finally {
    stop(task);
  }
}
let initialized = false;
async function dispatch(method: string, params: Data) {
  if (method === "initialize") {
    initialized = true;
    return {
      protocolVersion: 1,
      agentInfo: {
        name: "agentscope",
        title: "AgentScope Personal Agent",
        version: "0.1.0",
      },
      agentCapabilities: {
        loadSession: true,
        promptCapabilities: {
          image: false,
          audio: false,
          embeddedContext: false,
        },
        sessionCapabilities: { list: {} },
      },
      authMethods: [],
    };
  }
  checkInput(initialized, "initialize first");
  if (method.startsWith("_managed/") && mode !== "managed")
    throw Object.assign(Error("Requires managed mode"), { rpc: -32601 });
  if (method.startsWith("_managed/")) {
    const scope = await connection();
    if (scope.backend !== "managed") throw Error("Requires managed mode");
    const { client } = scope;
    if (method === "_managed/recent") return client.recent(params);
    if (method === "_managed/unifiedInbox") return client.unifiedInbox(params);
    if (method === "_managed/businessInbox")
      return client.businessInbox(params);
    if (method === "_managed/readBusinessNotice")
      return client.readBusinessNotice(params.id);
    if (method === "_managed/inbox")
      return client.inboxPage({
        after: params.after,
        limit: params.limit,
        q: params.q,
        filter: params.filter,
        read: params.read,
        notifications: params.notifications,
      });
  }
  if (method === "session/list") {
    const { client } = await connection(params.cwd);
    const result = await client.recent({ after: params.cursor });
    return {
      sessions: result.items.map((s) => ({
        sessionId: s.sessionId,
        cwd: resolve(
          values.workspace || setting("CWD") || params.cwd || process.cwd(),
        ),
        title: s.title,
        updatedAt: new Date(s.updatedAt || s.createdAt).toISOString(),
      })),
      nextCursor: result.nextCursor,
    };
  }
  if (method === "session/new" || method === "session/load") {
    const scope = await connection(params.cwd);
    const { client } = scope;
    if (params.mcpServers?.length) {
      checkInput(scope.backend === "local", "Use platform-registered tools");
      const servers = await scope.client.resources.mcp.list();
      for (const server of params.mcpServers) {
        checkInput(
          !server.command &&
            !server.headers?.length &&
            servers.some(
              (s) =>
                s.transport !== "stdio" &&
                s.name === server.name &&
                s.transport === server.type &&
                s.url === server.url,
            ),
          "Reference a local MCP server registered by the user, without command or header overrides",
        );
      }
    }
    const session =
      method === "session/new"
        ? await client.createSession({
            agentId: agent ?? (await client.resolveAgentId()),
            ...(params._meta?.teamwork === true ? { teamwork: true } : {}),
            ...(mode === "managed" && setting("DEVICE")
              ? { deviceId: setting("DEVICE") }
              : {}),
            title: "IDE · " + new Date().toISOString(),
          })
        : client.open(params.sessionId);
    if (method === "session/load") {
      const snap = (await session.bootstrap()).snapshot;
      for (const t of snap.turns) {
        chunk(session, "user_message_chunk", t.input);
        for (const c of snap.tools.filter((c) => c.turnId === t.turnId))
          update(session, {
            sessionUpdate: "tool_call",
            toolCallId: c.executionId,
            title: c.name,
            kind: "other",
            status: toolStatus(c.status),
          });
        if (t.output) chunk(session, "agent_message_chunk", t.output);
      }
      // Observe an admitted Turn on load, including approvals originally requested from another client.
      const current = snap.turns.find(
        (t) => !isTerminal(t.status) && t.threadId === "main",
      );
      if (current && !active.has(session.sessionId)) {
        void prompt(session, {}, current.turnId).catch((e) =>
          console.error("Session follow failed", e.message),
        );
      }
    }
    loaded.set(session.sessionId, session);
    if (scope.backend === "local") {
      localResources.set(session.sessionId, scope.client.resources);
      update(session, {
        sessionUpdate: "available_commands_update",
        availableCommands: localCommands,
      });
    }
    return method === "session/new" ? { sessionId: session.sessionId } : {};
  }
  const session = loaded.get(params.sessionId);
  checkInput(session, "unknown session");
  const resources = localResources.get(params.sessionId);
  if (resources) {
    const inspect = (kind: string) =>
      kind === "jobs" && session instanceof LocalSession
        ? session.jobs()
        : inspectLocal(resources, kind);
    if (method === "_personal/resources")
      return { items: await inspect(params.kind) };
    if (
      method === "session/prompt" &&
      params.prompt?.length === 1 &&
      params.prompt[0]?.type === "text"
    ) {
      const command = localCommands.find(
        (c) => "/" + c.name === params.prompt[0].text.trim(),
      );
      if (command) {
        chunk(
          session,
          "agent_message_chunk",
          JSON.stringify(await inspect(command.name), null, 2),
        );
        return { stopReason: "end_turn" };
      }
    }
  }
  if (session instanceof ManagedSession) {
    if (method === "_managed/reauthorizeTask")
      return session.reauthorizeTask(params.decision, params.requestId);
    if (method === "_managed/reconcileTask")
      return session.reconcileTask(params.decision, params.requestId);
    if (method === "_managed/retryTask")
      return session.retryTask(params.task, params.requestId);
    if (method === "_managed/deliveries")
      return session.deliveries(params.after);
    if (method === "_managed/retryDelivery")
      return session.retryDelivery(params.delivery, params.requestId);
    if (method === "_managed/teamAudit") return session.teamAudit();
    if (method === "_managed/taskTree") return session.taskTree(params.runId);
    if (method === "_managed/triggers") return session.triggers();
    if (method === "_managed/trigger")
      return session.createTrigger(params.spec, params.requestId);
    if (method === "_managed/fireTrigger")
      return session.fireTrigger(
        params.id,
        params.eventId,
        params.text,
        params.requestId,
      );
    if (method === "_managed/disableTrigger")
      return session.disableTrigger(params.id, params.requestId);
    if (method === "_managed/respondTask") {
      checkInput(typeof params.approved === "boolean", "approval required");
      return session.respondTask(
        params.task,
        params.interactionId,
        params.approved,
        params.requestId,
      );
    }
    if (method === "_managed/cancelTask")
      return session.cancelTask(params.task, params.requestId);
    if (method === "_managed/steerTask")
      return session.steerTask(params.task, params.input, params.requestId);
  }
  if (method === "session/prompt") return prompt(session, params);
  if (method === "session/cancel") {
    const task = active.get(session.sessionId);
    if (task) {
      task.cancel = true;
      if (task.turn) await session.cancel(task.turn);
    }
    return {};
  }
  throw Object.assign(Error("method not found"), { rpc: -32601 });
}

const io = createInterface({ input: stdin, crlfDelay: Infinity });
io.on("line", (line) => {
  let req: Data;
  try {
    req = JSON.parse(line);
  } catch {
    send({ id: null, error: { code: -32700, message: "Parse error" } });
    return;
  }
  if (!req.method) {
    const pending = permissions.get(req.id);
    if (pending) {
      permissions.delete(req.id);
      pending.resolve(req.result ?? {});
    }
    return;
  }
  void dispatch(req.method, req.params ?? {})
    .then((result) => {
      if (req.id !== undefined) send({ id: req.id, result });
    })
    .catch((error) => {
      if (req.id !== undefined)
        send({
          id: req.id,
          error: {
            code: error.rpc ?? (error.status === 401 ? -32000 : -32603),
            message: error.message,
          },
        });
    });
});
io.once("close", () => {
  for (const task of active.values()) stop(task);
});
