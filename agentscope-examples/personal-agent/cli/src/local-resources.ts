// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import type { LocalResources } from "@agentscope-ai/personal-agent-sdk";
import { readFileSync } from "node:fs";

export const localCommands = new Set([
  "workspace",
  "tools",
  "skill",
  "shared-skill",
  "mcp",
  "memory",
]);

export async function localResources(
  r: LocalResources,
  cmd: string,
  args: string[],
  options: {
    yes?: boolean;
    allow?: boolean;
    transport?: string;
    tools?: string;
    bearer?: boolean;
    agent?: string;
    version?: string;
    store?: string;
  },
) {
  const [operation, a, b, extra] = args;
  const store = cmd === "shared-skill" ? r.sharedSkills : r.skills;
  if (cmd === "shared-skill") cmd = "skill";
  const op = operation ?? (cmd === "workspace" ? "show" : "list");
  function need(value: string | undefined, label: string) {
    if (!value) throw Error("Expected " + label);
    return value;
  }
  const content = (file?: string) => readFileSync(need(file, "file"), "utf8");
  if (options.store || options.version)
    throw Error(
      "Local resources belong to this workspace. Use --backend managed for platform resources.",
    );
  if (options.allow)
    throw Error("Local MCP tools require approval for each call");
  if (["remove", "delete", "undo"].includes(op) && !options.yes)
    throw Error("Confirm removal with --yes");
  switch (cmd + "." + op) {
    case "tools.list":
    case "workspace.tools":
      return r.tools();
    case "workspace.diff":
      return r.workspace.diff(need(a, "file"));
    case "workspace.undo":
      return r.workspace.undo(need(a, "file"));
    case "workspace.show":
      return r.workspace.info();
    case "workspace.files":
      return r.workspace.files(a);
    case "workspace.read":
      return r.workspace.read(need(a, "relative path"));
    case "workspace.write":
      return r.workspace.write(need(a, "relative path"), content(b));
    case "workspace.remove":
      return r.workspace.remove(need(a, "relative path"));
    case "memory.list":
      return r.memory.list();
    case "memory.get":
      return r.memory.get(a);
    case "memory.search":
      return r.memory.search(need(args.slice(1).join(" "), "query"));
    case "memory.put":
      return r.memory.put(need(a, "memory path"), content(b));
    case "memory.delete":
    case "memory.remove":
      return r.memory.remove(need(a, "memory path"));
    case "skill.list":
      return store.list();
    case "skill.get":
      return store.get(need(a, "skill name"));
    case "skill.put":
      return store.put(
        need(a, "skill name"),
        content(b),
        extra ? JSON.parse(content(extra)) : undefined,
      );
    case "skill.remove":
      return store.remove(need(a, "skill name"));
    case "mcp.list":
      return r.mcp.list();
    case "mcp.stdio":
      if (!options.yes)
        throw Error(
          "A trusted local process will run on startup. Confirm with --yes",
        );
      return r.mcp.set({
        name: need(a, "server"),
        command: need(b, "executable"),
        args: args.slice(3),
        transport: "stdio",
        tools: options.tools?.split(","),
      });
    case "mcp.set": {
      const transport = options.transport ?? "http";
      if (transport !== "http" && transport !== "sse")
        throw Error("Choose http or sse");
      return r.mcp.set({
        name: need(a, "server name"),
        url: need(b, "server URL"),
        transport,
        bearer: options.bearer,
        tools: options.tools?.split(",").map((s) => s.trim()),
      });
    }
    case "mcp.remove":
      return r.mcp.remove(need(a, "server name"));
    default:
      throw Error("Unsupported local resource command. See agentscope help");
  }
}
