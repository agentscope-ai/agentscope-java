// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import {
  Fault,
  ManagedAgentClient,
  ManagedSession,
  type ManagedStreamOptions,
  type Token,
} from "@agentscope-ai/managed-agents-sdk";
import {
  managedProfile,
  setting,
} from "@agentscope-ai/managed-agents-sdk/node";
import { LocalHost, type LocalOptions } from "./host.js";
import { LocalClient, LocalSession } from "./local.js";
export type { LocalOptions };
export { LocalClient, LocalSession };
export * from "./resources.js";
export * from "./hands.js";
export { AgentTransfer } from "./transfer.js";
export { localAgents, type Profile } from "./profiles.js";
export type Session = ManagedSession | LocalSession;
export interface ClientOptions extends LocalOptions {
  backend?: "local" | "managed";
  endpoint?: string;
  apiKey?: Token;
  tenant?: string;
  namespace?: string;
}

export function backendFor(options: ClientOptions = {}) {
  const mode = options.backend ?? setting("BACKEND");
  if (mode !== undefined) {
    if (mode !== "local" && mode !== "managed")
      throw new Fault("BACKEND", "Choose --backend local or managed");
    return mode;
  }
  return options.endpoint ||
    options.apiKey ||
    options.tenant ||
    options.namespace ||
    setting("URL") ||
    managedProfile().hasCredentials()
    ? "managed"
    : "local";
}

export async function localProcess(action: string, options: LocalOptions = {}) {
  const host = new LocalHost(options);
  if (!["start", "stop", "status", "restart"].includes(action))
    throw new Fault("COMMAND", "Use local start|stop|status|restart");
  if (action === "restart") {
    const running = await host.status();
    if (running.running && options.model && options.model !== running.model)
      throw new Fault(
        "MODEL",
        "Select a different workspace for another model.",
      );
  }
  if (action === "stop" || action === "restart") await host.stop();
  if (action === "start" || action === "restart") await host.start();
  return host.status();
}

export async function connectAgent(options: ClientOptions = {}) {
  if (backendFor(options) === "local") {
    if (
      options.apiKey ||
      options.tenant ||
      options.namespace ||
      options.endpoint
    )
      throw new Fault(
        "BACKEND",
        "Endpoint and platform credentials require managed mode",
      );
    const host = new LocalHost(options);
    await host.start();
    return {
      backend: "local" as const,
      client: new LocalClient(host),
      selected: host.selected(),
      remember: (id: string) => host.remember(id),
    };
  }
  const profile = managedProfile(options.endpoint);
  if (options.apiKey) {
    const client = await ManagedAgentClient.connect(
      profile.base,
      options.apiKey,
      options,
    );
    return {
      backend: "managed" as const,
      client,
      selected: "",
      remember: (_id: string) => {},
    };
  }
  return { backend: "managed" as const, ...(await profile.connect(options)) };
}

export function isTerminal(status: string) {
  return ["succeeded", "failed", "canceled"].includes(status);
}
export function isTerminalEvent(type: string) {
  return /^(run|turn)\.(succeeded|failed|cancell?ed)$/.test(type);
}

/** A session handle lives in the client. Its durable Turn survives disconnects. */
export class AgentScopeClient {
  private connection?: ReturnType<typeof connectAgent>;
  constructor(private readonly options: ClientOptions = {}) {}
  connect() {
    return (this.connection ??= connectAgent(this.options).catch((e) => {
      this.connection = undefined;
      throw e;
    }));
  }
  async local() {
    const connection = await this.connect();
    if (connection.backend !== "local")
      throw new Fault("BACKEND", "A local agent is required");
    return connection.client;
  }
  async localResources() {
    const connection = await this.connect();
    if (connection.backend !== "local")
      throw new Fault("BACKEND", "Local resources require local mode");
    return connection.client.resources;
  }
  async capabilities() {
    const { backend } = await this.connect();
    return {
      backend,
      localResources: backend === "local",
      sharing: backend === "managed",
      devices: backend === "managed",
      teams: backend === "managed",
    };
  }
  async listSessions(
    options: Parameters<ManagedAgentClient["recent"]>[0] = {},
  ) {
    return (await this.connect()).client.recent(options);
  }
  async createSession(
    options: { agentId?: string; title?: string; requestId?: string } = {},
  ) {
    const { client } = await this.connect();
    return new AgentSession(
      await client.createSession({
        ...options,
        agentId: options.agentId ?? (await client.resolveAgentId()),
      }),
    );
  }
  async resumeSession(id: string) {
    const { client } = await this.connect();
    const handle = client.open(id);
    await handle.snapshot();
    return new AgentSession(handle);
  }
}

export class AgentSession {
  constructor(private readonly session: Session) {}
  get sessionId() {
    return this.session.sessionId;
  }
  snapshot() {
    return this.session.snapshot();
  }
  history(cursor?: string) {
    return this.session.history(cursor);
  }
  subscribe(options: ManagedStreamOptions = {}) {
    return this.session.watch(options);
  }
  async submit(input: string, options: { requestId?: string } = {}) {
    const receipt = await this.session.submit(input, options);
    return new AgentTurn(this.session, receipt.turnId, receipt.requestId);
  }
  getTurn(turnId: string) {
    return new AgentTurn(this.session, turnId);
  }
}

export class AgentTurn {
  constructor(
    private readonly session: Session,
    readonly turnId: string,
    readonly requestId?: string,
  ) {}
  async status() {
    const turn = (await this.session.snapshot()).turns.find(
      (t) => t.turnId === this.turnId,
    );
    if (!turn) throw new Fault("TURN", "Unknown turn: " + this.turnId, 404);
    return turn;
  }
  steer(text: string, key?: string) {
    return this.session.steer(this.turnId, text, key);
  }
  cancel(key?: string) {
    return this.session.cancel(this.turnId, key);
  }
  interactions() {
    return this.session.interactions(this.turnId);
  }
  approve(id: string, approved: boolean, key?: string) {
    return this.session.approve(this.turnId, id, approved, key);
  }
  resume(expectedRevision: number, key?: string) {
    return this.session.resume(this.turnId, expectedRevision, key);
  }
  respond(id: string, response: unknown, key?: string) {
    return this.session.respond(this.turnId, id, response, key);
  }
  async *stream(options: ManagedStreamOptions = {}) {
    for await (const update of this.session.watch({
      ...options,
      fromSnapshot: options.fromSnapshot ?? !options.cursor,
    })) {
      if (update.type === "snapshot") {
        const turn = update.snapshot.turns.find(
          (t) => t.turnId === this.turnId,
        );
        yield update;
        if (turn && isTerminal(turn.status)) return;
      } else if (update.type === "committed") {
        if ((update.event.turnId ?? update.event.runId) !== this.turnId)
          continue;
        yield update;
        if (isTerminalEvent(update.event.type)) return;
      } else if (update.preview.turnId === this.turnId) yield update;
    }
  }
}
