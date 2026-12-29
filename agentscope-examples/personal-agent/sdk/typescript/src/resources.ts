// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { Fault } from "@agentscope-ai/managed-agents-sdk";
import type { LocalHost } from "./host.js";

export interface LocalMcpServer {
  name: string;
  url?: string | null;
  transport: "http" | "sse" | "stdio";
  bearer?: boolean;
  command?: string | null;
  args?: string[];
  tools?: string[];
}
export interface TriggerRule {
  id: string;
  sessionId: string;
  prompt: string;
  at?: number;
  everyMs?: number;
  file?: string;
  event?: string;
}
export interface TriggerEntry {
  rule: TriggerRule;
  next: number;
  lastTurn?: string | null;
  error?: string | null;
}
export type LocalFile = { path: string; content: string };
export type LocalSkill = { name: string; skillId: string; description: string };
export type LocalFileInfo = {
  path: string;
  isDirectory: boolean;
  size: number;
  modifiedAt: string;
};
export type LocalTool = { name: string; description: string };
type Removed = { removed: string };

/** Explicit user operations on this workspace. Agent-initiated changes go through Harness permissions. */
export class LocalResources {
  constructor(private readonly host: LocalHost) {}
  private async call<T>(
    action: string,
    params: object = {},
    timeout = 30000,
  ): Promise<T> {
    const response = await this.host.fetch(
      action.startsWith("trigger.") ? "/triggers" : "/resources",
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          action: action.replace(/^trigger\./, ""),
          ...params,
        }),
        signal: AbortSignal.timeout(timeout),
      },
    );
    if (!response.ok) {
      const error = await response.json().catch(() => ({}));
      throw new Fault(
        "RESOURCE",
        error.message ??
          "Local resource request failed (" + response.status + ")",
        response.status,
      );
    }
    return response.json();
  }
  readonly triggers = {
    list: () => this.call<TriggerEntry[]>("trigger.list"),
    add: (rule: TriggerRule) =>
      this.call<TriggerEntry>("trigger.add", {
        rule: { at: 0, everyMs: 0, ...rule },
      }),
    remove: (id: string) => this.call<Removed>("trigger.remove", { id }),
    emit: (event: string, eventId: string) =>
      this.call<Record<string, string>>("trigger.emit", { event, eventId }),
  };
  tools = () => this.call<LocalTool[]>("tools.list");
  approvedDeviceCall(name: string, args: object) {
    return this.call<{ content: string }>(
      "device.call",
      { path: name, content: JSON.stringify(args) },
      60000,
    );
  }
  readonly workspace = {
    diff: (path: string) =>
      this.call<{ path: string; before: string | null; after: string | null }>(
        "workspace.diff",
        { path },
      ),
    undo: (path: string) =>
      this.call<{ path: string }>("workspace.undo", { path }),
    create: (path: string, content: string) =>
      this.call<{ path: string }>("workspace.create", { path, content }),
    info: () => this.call<{ path: string; model: string }>("workspace.show"),
    files: (path = ".") =>
      this.call<LocalFileInfo[]>("workspace.files", { path }),
    read: (path: string) => this.call<LocalFile>("workspace.read", { path }),
    write: (path: string, content: string) =>
      this.call<{ path: string }>("workspace.write", { path, content }),
    remove: (path: string) => this.call<Removed>("workspace.remove", { path }),
  };
  readonly memory = {
    list: () => this.call<string[]>("memory.list"),
    get: (path = "MEMORY.md") => this.call<LocalFile>("memory.get", { path }),
    put: (path: string, content: string) =>
      this.call<LocalFile>("memory.put", { path, content }),
    search: (query: string) =>
      this.call<string[]>("memory.search", { content: query }),
    remove: (path: string) => this.call<Removed>("memory.remove", { path }),
  };
  readonly skills = this.skillStore("");
  readonly sharedSkills = this.skillStore("shared.");
  private skillStore(prefix: string) {
    return {
      read: async (name: string, file: string) =>
        (
          await this.call<{ content: string }>(prefix + "skill.read", {
            path: name,
            content: file,
          })
        ).content,
      list: () => this.call<LocalSkill[]>(prefix + "skill.list"),
      get: (name: string) =>
        this.call<{
          name: string;
          skillId: string;
          content: string;
          resources: string[];
        }>(prefix + "skill.get", { path: name }),
      put: (
        name: string,
        content: string,
        resources?: Record<string, string>,
      ) =>
        this.call<{
          name: string;
          skillId: string;
          content: string;
          resources: string[];
        }>(prefix + "skill.put", { path: name, content, resources }),
      remove: (name: string) =>
        this.call<Removed>(prefix + "skill.remove", { path: name }),
    };
  }
  readonly mcp = {
    list: () => this.call<Required<LocalMcpServer>[]>("mcp.list"),
    set: (server: LocalMcpServer) =>
      this.call<Required<LocalMcpServer>>("mcp.set", {
        server: { ...server, bearer: server.bearer ?? false },
      }),
    remove: (name: string) => this.call<Removed>("mcp.remove", { path: name }),
  };
}
