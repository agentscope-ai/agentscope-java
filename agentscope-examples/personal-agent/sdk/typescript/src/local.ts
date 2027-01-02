// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { createHash, randomUUID } from "node:crypto";
import {
  Fault,
  projectSession,
  watchSession,
  type Data,
  type ManagedAgentClient,
  type ManagedRun,
  type ManagedStreamOptions,
  type ManagedView,
  type RecentSession,
} from "@agentscope-ai/managed-agents-sdk";
import { LocalHost } from "./host.js";
import { localAgents } from "./profiles.js";
import { LocalResources } from "./resources.js";

const namespace = "personal";
type SessionInfo = {
  key: { sessionId: string };
  metadata: { title?: string; createdAt?: number };
  status: string;
};
type Snapshot = Omit<ManagedView["snapshot"], "runs"> & {
  turns: (Omit<ManagedRun, "runId"> & { turnId: string })[];
};
const input = (text: string) => ({
  schemaVersion: "1",
  content: [{ type: "text", text }],
});
const summaries = (s: SessionInfo, agentId: string) => ({
  sessionId: s.key.sessionId,
  title: s.metadata.title || s.key.sessionId,
  agentId,
  version: 1,
  lifecycle: "active",
  createdAt: s.metadata.createdAt ?? 0,
  updatedAt: s.metadata.createdAt ?? 0,
  unread: false,
  unreadCount: 0,
});

export class LocalClient {
  readonly resources: LocalResources;
  constructor(readonly host: LocalHost) {
    this.resources = new LocalResources(host);
  }
  async agents() {
    return localAgents
      .list()
      .map((a) => ({
        id: a.id,
        displayName: a.name || a.id,
        model: "model" in a ? a.model : undefined,
      }));
  }
  async resolveAgentId() {
    return this.host.profile.id;
  }
  open(id: string) {
    return new LocalSession(this.host, id);
  }
  async createSession(
    opts: Parameters<ManagedAgentClient["createSession"]>[0],
  ) {
    if (
      opts.agentId !== this.host.profile.id ||
      opts.collaborative ||
      opts.teamwork ||
      opts.deviceId ||
      opts.environmentId ||
      opts.version ||
      opts.model ||
      opts.metadata
    )
      throw new Fault(
        "UNSUPPORTED",
        "Local sessions use the selected Agent. Shared sessions, versions and devices require managed mode.",
      );
    const id = opts.requestId
      ? createHash("sha256")
          .update(
            JSON.stringify([
              this.host.workspace,
              ...(this.host.profile.id === "default"
                ? []
                : [this.host.profile.id, this.host.profile.revision]),
              opts.requestId,
            ]),
          )
          .digest("hex")
      : randomUUID();
    const session = this.open(id);
    // Reuse identical metadata when a client retries creation after a lost response.
    const title = opts.title || "New session";
    const metadata = opts.requestId
      ? { title }
      : { title, createdAt: Date.now() };
    await this.host.invoke("createSession", {
      session: session.key,
      definition: "default",
      metadata,
    });
    return session;
  }
  async inbox(pending = false) {
    const page = [];
    let after: string | undefined;
    do {
      const batch = await this.recent({ after, limit: 100 });
      for (const info of batch.items) {
        const snapshot = await this.open(info.sessionId).snapshot();
        for (const t of snapshot.turns) {
          if (pending && ["succeeded", "failed", "canceled"].includes(t.status))
            continue;
          page.push({
            sessionId: info.sessionId,
            title: info.title,
            turnId: t.turnId,
            threadId: t.threadId,
            status: t.status,
            output: t.output,
            error: t.error,
            approvals: snapshot.interactions.filter(
              (i) => i.turnId === t.turnId,
            ),
          });
        }
      }
      after = batch.nextCursor;
    } while (after);
    return page;
  }
  async recent(
    options: Parameters<ManagedAgentClient["recent"]>[0] = {},
  ): Promise<{ items: RecentSession[]; nextCursor?: string }> {
    if (options.filter === "unread" || options.lifecycle === "archived")
      throw new Fault(
        "UNSUPPORTED",
        "Inbox and archive filters require managed mode",
      );
    const items: RecentSession[] = [];
    let cursor: string | null = null;
    do {
      const page: { items: SessionInfo[]; cursor: string | null } =
        await this.host.invoke("listSessions", {
          namespace,
          limit: 100,
          cursor,
        });
      items.push(...page.items.map((s) => summaries(s, this.host.profile.id)));
      cursor = page.cursor;
    } while (cursor);
    const found = items
      .filter(
        (s) =>
          (!options.agentId || s.agentId === options.agentId) &&
          (!options.q ||
            s.title.toLowerCase().includes(options.q.toLowerCase())),
      )
      .sort(
        (a, b) =>
          b.createdAt - a.createdAt || a.sessionId.localeCompare(b.sessionId),
      );
    const start = options.after
      ? found.findIndex((x) => x.sessionId === options.after) + 1
      : 0;
    if (options.after && !start)
      throw new Fault("CURSOR", "Unknown local session cursor");
    const result = found.slice(start, start + (options.limit ?? 30));
    return {
      items: result,
      nextCursor:
        start + result.length < found.length
          ? result.at(-1)?.sessionId
          : undefined,
    };
  }
}

export class LocalSession {
  readonly key;
  constructor(
    private host: LocalHost,
    readonly sessionId: string,
  ) {
    if (!sessionId) throw new Fault("SESSION", "Missing session ID");
    this.key = { namespace, sessionId };
  }
  private call<T>(operation: string, params: Data = {}) {
    return this.host.invoke<T>(operation, {
      session: this.key,
      threadId: "main",
      ...params,
    });
  }
  async view(signal?: AbortSignal) {
    const s = await this.host.invoke<SessionInfo>(
      "getSession",
      { session: this.key },
      signal,
    );
    return summaries(s, this.host.profile.id);
  }
  async snapshot(signal?: AbortSignal) {
    const [info, snapshot] = await Promise.all([
      this.view(signal),
      this.host.invoke<Snapshot>("snapshot", { session: this.key }, signal),
    ]);
    if (snapshot.session.sessionId !== this.sessionId)
      throw new Fault("SCOPE", "Unexpected local session");
    return projectSession(
      {
        id: this.sessionId,
        agentId: info.agentId,
        lifecycle: info.lifecycle,
        createdAt: info.createdAt,
        resource: { agentVersion: info.version },
        metadata: { title: info.title },
        snapshot: {
          ...snapshot,
          runs: snapshot.turns.map((t) => ({ ...t, runId: t.turnId })),
        },
      },
      { commands: ["respond"] },
    );
  }
  async bootstrap() {
    return { snapshot: await this.snapshot() };
  }
  watch(options: ManagedStreamOptions = {}) {
    const query = new URLSearchParams(this.key);
    if (options.preview) query.set("deltas", "MESSAGE");
    return watchSession(
      this.sessionId,
      options,
      (s) => this.snapshot(s),
      (cursor) =>
        this.host.fetch("/events?" + query, {
          signal: options.signal,
          headers: {
            Accept: "text/event-stream",
            ...(cursor ? { "Last-Event-ID": cursor } : {}),
          },
        }),
    );
  }
  async submit(text: string, options: { requestId?: string } = {}) {
    if (!text.trim()) throw new Fault("INPUT", "Enter a message");
    const requestId = options.requestId ?? randomUUID();
    const params = { requestId, input: input(text) };
    type Receipt = { requestId: string; turnId: string };
    // Durable deduplicates (thread, requestId). Never invent a new ID on transport loss.
    try {
      return await this.call<Receipt>("submit", params);
    } catch (e) {
      if (e instanceof Fault && e.status < 500) throw e;
      try {
        return await this.call<Receipt>("submit", params);
      } catch {
        throw new Fault(
          "UNCERTAIN",
          "Submission unconfirmed. Reuse request ID " + requestId,
          503,
        );
      }
    }
  }
  async jobs() {
    const result: Data[] = [];
    let cursor: string | null = null;
    do {
      const page: { items: Data[]; cursor: string | null } = await this.call(
        "listJobs",
        { limit: 100, cursor, status: null },
      );
      result.push(...page.items);
      cursor = page.cursor;
    } while (cursor);
    return result;
  }
  graph(turnId: string) {
    return this.call<Data>("getTaskGraph", { turnId });
  }
  commandJob(
    jobId: string,
    action: "CANCEL" | "STEER" | "ENQUEUE" | "INTERRUPT",
    text?: string,
    turnId?: string,
    requestId: string = randomUUID(),
  ) {
    return this.call<Data>("commandJob", {
      command: {
        requestId,
        jobId,
        action,
        turnId: turnId ?? null,
        input: text ? input(text) : null,
      },
    });
  }
  run(turnId: string) {
    return this.call<Data>("getTurn", { turnId });
  }
  history(cursor?: string) {
    return this.call<Data>("history", { cursor: cursor ?? null, limit: 100 });
  }
  interactions(turnId: string) {
    return this.call<Data[]>("interactions", { turnId, answerableOnly: true });
  }
  private async control(
    kind: string,
    turnId: string,
    requestId: string = randomUUID(),
    value: unknown = null,
    target: string | null = null,
    expectedRevision = 0,
  ) {
    const threadId =
      (await this.snapshot()).turns.find((t) => t.turnId === turnId)
        ?.threadId ?? "main";
    return this.call<Data>("control", {
      threadId,
      command: { turnId, requestId, kind, target, value, expectedRevision },
    });
  }
  steer(turnId: string, text: string, key?: string) {
    return this.control("STEER", turnId, key, input(text));
  }
  cancel(turnId: string, key?: string) {
    return this.control("CANCEL", turnId, key);
  }
  respond(turnId: string, id: string, response: unknown, key?: string) {
    return this.control("RESPOND", turnId, key, response, id);
  }
  approve(turnId: string, id: string, approved: boolean, key?: string) {
    return this.respond(turnId, id, approved, key);
  }
  resume(turnId: string, revision: number, key?: string) {
    return this.control("RESUME", turnId, key, null, null, revision);
  }
}
