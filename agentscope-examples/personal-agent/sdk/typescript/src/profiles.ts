// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { createHash, randomUUID } from "node:crypto";
import {
  existsSync,
  lstatSync,
  mkdirSync,
  readFileSync,
  realpathSync,
  readdirSync,
  renameSync,
  writeFileSync,
  linkSync,
  unlinkSync,
} from "node:fs";
import { homedir } from "node:os";
import { join, resolve } from "node:path";
import { setting } from "@agentscope-ai/managed-agents-sdk/node";

export type Profile = {
  id: string;
  name?: string;
  prompt?: string;
  provider?: "demo" | "dashscope" | "openai" | "anthropic" | "compatible";
  model?: string;
  baseUrl?: string;
  shell?: boolean;
  web?: boolean;
  autoMemory?: boolean;
  trustedReads?: boolean;
  disabledSkills?: string[];
  workers?: Record<string, string>;
};
export type LocalOptions = {
  workspace?: string;
  model?: string;
  localAgent?: string;
  revision?: string;
};
export function privateDir(path: string) {
  mkdirSync(path, { recursive: true, mode: 0o700 });
  const stat = lstatSync(path);
  if (
    !stat.isDirectory() ||
    (process.getuid && (stat.uid !== process.getuid() || stat.mode & 0o077))
  )
    throw Error("Local state requires a private directory (0700): " + path);
  return path;
}
function atomic(file: string, data: string, create = false) {
  const tmp = file + "." + randomUUID();
  writeFileSync(tmp, data, { flag: "wx", mode: 0o600 });
  if (!create) return renameSync(tmp, file);
  try {
    linkSync(tmp, file);
  } finally {
    unlinkSync(tmp);
  }
}
export function localRoot() {
  return privateDir(
    resolve(setting("HOME") || join(homedir(), ".agentscope"), "local"),
  );
}
export function projectPath(cwd?: string) {
  return realpathSync(cwd || setting("CWD") || process.cwd());
}
export function digest(value: string) {
  return createHash("sha256").update(value).digest("hex");
}
function directory(id: string) {
  if (
    typeof id !== "string" ||
    !/^[a-z][a-z0-9_-]{0,47}$/.test(id) ||
    id === "default"
  )
    throw Error(
      "Choose an agent ID starting with a lowercase letter. default is reserved.",
    );
  return join(localRoot(), "profiles", id);
}
function selection(cwd?: string) {
  return join(localRoot(), "selections", digest(projectPath(cwd)));
}
function validate(p: Profile) {
  for (const key of Object.keys(p))
    if (
      ![
        "id",
        "name",
        "provider",
        "model",
        "baseUrl",
        "prompt",
        "shell",
        "web",
        "autoMemory",
        "trustedReads",
        "disabledSkills",
        "workers",
      ].includes(key)
    )
      throw Error("Unsupported agent option: " + key);
  const provider = p.provider ?? "demo";
  if (
    !["demo", "dashscope", "openai", "anthropic", "compatible"].includes(
      provider,
    )
  )
    throw Error("Unknown model provider");
  for (const opt of [p.shell, p.web, p.autoMemory, p.trustedReads])
    if (opt !== undefined && typeof opt !== "boolean")
      throw Error("Expected a boolean agent option");
  for (const text of [p.name, p.prompt, p.model, p.baseUrl])
    if (text !== undefined && typeof text !== "string")
      throw Error("Expected a string agent option");
  if (
    provider === "demo"
      ? p.model && p.model !== "demo"
      : !p.model?.trim() || p.model === "demo"
  )
    throw Error("Specify a model matching the selected provider");
  if (provider === "compatible") {
    const url = new URL(p.baseUrl || "");
    if (
      url.username ||
      url.password ||
      url.search ||
      url.hash ||
      !(
        url.protocol === "https:" ||
        (url.protocol === "http:" &&
          ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname))
      )
    )
      throw Error("Expected a private HTTPS or loopback model endpoint");
  } else if (p.baseUrl !== undefined)
    throw Error("A custom base URL requires provider compatible");
  if (
    p.disabledSkills !== undefined &&
    (!Array.isArray(p.disabledSkills) ||
      !p.disabledSkills.every((s) => typeof s === "string"))
  )
    throw Error("Invalid disabled skills");
  if (
    p.workers !== undefined &&
    (!p.workers ||
      typeof p.workers !== "object" ||
      Array.isArray(p.workers) ||
      Object.entries(p.workers).some(
        ([k, v]) =>
          !/^[a-z][a-z0-9_-]{0,40}$/.test(k) || !v || typeof v !== "string",
      ))
  )
    throw Error("Expected worker roles and descriptions");
  return { ...p, provider, model: p.model || "demo" };
}
const legacy = {
  id: "default",
  name: "Local Assistant",
  revision: "legacy",
} as const;
export const localAgents = {
  list() {
    const root = join(localRoot(), "profiles");
    return [
      legacy,
      ...(existsSync(root)
        ? readdirSync(root)
            .filter((id) => existsSync(join(root, id, "current")))
            .map((id) => localAgents.get(id))
        : []),
    ];
  },
  get(id: string, revision?: string): Profile & { revision: string } {
    if (id === "default") return legacy;
    const dir = directory(id);
    const rev = revision || readFileSync(join(dir, "current"), "utf8");
    if (!/^[a-f0-9]{64}$/.test(rev)) throw Error("Invalid profile revision");
    const raw = readFileSync(join(dir, rev + ".json"), "utf8");
    const p = validate(JSON.parse(raw));
    if (digest(raw) !== rev || p.id !== id)
      throw Error("Profile does not match its revision");
    return { ...p, revision: rev };
  },
  revisions(id: string) {
    return readdirSync(directory(id))
      .filter((n) => /^[a-f0-9]{64}\.json$/.test(n))
      .map((n) => n.slice(0, -5));
  },
  put(profile: Profile, create = false) {
    const config = validate(profile);
    const dir = privateDir(directory(config.id));
    if (create && existsSync(join(dir, "current")))
      throw Error("Agent already exists");
    const raw = JSON.stringify(config),
      rev = digest(raw);
    atomic(join(dir, rev + ".json"), raw);
    atomic(join(dir, "current"), rev, create);
    return { ...config, revision: rev };
  },
  select(id: string, workspace?: string) {
    const profile = localAgents.get(id);
    privateDir(join(localRoot(), "selections"));
    atomic(selection(workspace), id);
    return profile;
  },
  active(options: LocalOptions = {}) {
    const path = selection(options.workspace);
    return localAgents.get(
      options.localAgent ||
        setting("LOCAL_AGENT") ||
        (existsSync(path) ? readFileSync(path, "utf8") : "default"),
      options.revision,
    );
  },
  preferences(id: string, content?: string) {
    const dir =
      id === "default"
        ? privateDir(join(localRoot(), "preferences"))
        : directory(id);
    const file = join(dir, "preferences.md");
    if (content !== undefined) atomic(file, content);
    return existsSync(file) ? readFileSync(file, "utf8") : "";
  },
};
