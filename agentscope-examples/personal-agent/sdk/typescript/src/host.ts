// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import {
  closeSync,
  existsSync,
  lstatSync,
  openSync,
  readFileSync,
  renameSync,
  writeFileSync,
} from "node:fs";
import {
  localAgents,
  localRoot,
  projectPath,
  privateDir,
  digest,
  type LocalOptions,
} from "./profiles.js";
import { join, resolve } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { Fault } from "@agentscope-ai/managed-agents-sdk";
import { setting } from "@agentscope-ai/managed-agents-sdk/node";

export type { LocalOptions } from "./profiles.js";
interface Descriptor {
  port: number;
  pid: number;
  instance: string;
  token: string;
  model: string;
  version: number;
}

function read(path: string) {
  try {
    return readFileSync(path, "utf8").trim();
  } catch (err) {
    if ((err as NodeJS.ErrnoException).code === "ENOENT") return "";
    throw err;
  }
}

function url(host: Descriptor) {
  return "http://127.0.0.1:" + host.port;
}

// The JVM holds the OS file lock. The descriptor is only a discovery hint, never a PID to kill.
export class LocalHost {
  readonly workspace: string;
  readonly home: string;
  private readonly requested?: string;
  private connectedInstance?: string;
  private starting?: Promise<Descriptor>;

  readonly profile: ReturnType<typeof localAgents.active>;
  constructor(options: LocalOptions = {}) {
    this.workspace = projectPath(options.workspace);
    if (!lstatSync(this.workspace).isDirectory())
      throw Error("Expected a workspace directory");
    const profile = (this.profile = localAgents.active(options));
    const named = profile.id !== "default";
    this.home = privateDir(
      join(
        localRoot(),
        digest(
          named
            ? JSON.stringify([this.workspace, profile.id, profile.revision])
            : this.workspace,
        ),
      ),
    );
    if (named && options.model && options.model !== profile.model)
      throw Error("Set the model on the named agent profile");
    this.requested = named
      ? profile.model
      : options.model || setting("LOCAL_MODEL");
  }

  selected() {
    return read(join(this.home, "selected"));
  }
  remember(id: string) {
    const tmp = join(this.home, randomUUID());
    writeFileSync(tmp, id, { flag: "wx", mode: 0o600 });
    renameSync(tmp, join(this.home, "selected"));
  }

  private descriptor(): Descriptor | undefined {
    const raw = read(join(this.home, "host.json"));
    if (!raw) return;
    const host: Descriptor = JSON.parse(raw);
    if (
      !Number.isInteger(host.port) ||
      !host.token ||
      !host.instance ||
      host.version !== 1
    )
      throw Error("Invalid local host descriptor");
    return host;
  }

  private async probe() {
    const host = this.descriptor();
    if (!host) return;
    try {
      const health = await fetch(url(host) + "/health", {
        redirect: "error",
        signal: AbortSignal.timeout(1500),
      });
      if (health.ok && (await health.text()) === host.instance) return host;
    } catch {
      /* Stale descriptor after a crash. */
    }
  }

  async status() {
    const host = await this.probe();
    return {
      running: !!host,
      workspace: this.workspace,
      agentId: this.profile.id,
      revision: this.profile.revision,
      pid: host?.pid,
      model: host?.model,
    };
  }

  async stop() {
    const host = await this.probe();
    if (!host) return;
    const response = await fetch(url(host) + "/stop", {
      method: "POST",
      headers: { Authorization: "Bearer " + host.token },
      redirect: "error",
      signal: AbortSignal.timeout(5000),
    });
    if (!response.ok) throw Error("Local stop failed: " + response.status);
    writeFileSync(join(this.home, "stopped"), host.instance, { mode: 0o600 });
    for (let i = 0; i < 200; i++) {
      if (this.descriptor()?.instance !== host.instance) return;
      await sleep(100);
    }
    throw Error("Local host did not stop in time");
  }

  async start() {
    const host = await (this.starting ??= this.ensure().finally(() => {
      this.starting = undefined;
    }));
    if (this.requested && this.requested !== host.model)
      throw Error(
        "Workspace already uses " +
          host.model +
          ". Select a different workspace for another model.",
      );
    this.connectedInstance = host.instance;
    return host;
  }

  private async ensure() {
    const current = await this.probe();
    if (current) return current;
    // A disconnected subscriber may restart a crashed JVM, but must respect an explicit stop.
    if (
      this.connectedInstance &&
      read(join(this.home, "stopped")) === this.connectedInstance
    )
      throw new Fault(
        "STOPPED",
        "Local host stopped. Start a new connection to resume.",
        409,
      );
    const runtime = fileURLToPath(new URL("../runtime/", import.meta.url));
    const embedded = join(runtime, "personal-agent-local.jar");
    const jar = resolve(
      setting("LOCAL_JAR") ||
        (existsSync(embedded) ? embedded : "") ||
        fileURLToPath(
          new URL(
            "../../../local/target/personal-agent-local.jar",
            import.meta.url,
          ),
        ),
    );
    if (!existsSync(jar))
      throw Error(
        "Missing local host. Run mvn -T1C -pl :personal-agent-local -am package -DskipTests or set AGENTSCOPE_LOCAL_JAR",
      );
    const saved = read(join(this.home, "model"));
    if (saved && this.requested && this.requested !== saved)
      throw Error(
        "Workspace already uses " +
          saved +
          ". Select a different workspace for another model.",
      );
    const model = this.requested || saved || "demo";
    const provider =
      this.profile.provider || (model === "demo" ? "demo" : "dashscope");
    const credential = {
      dashscope: "DASHSCOPE_API_KEY",
      openai: "OPENAI_API_KEY",
      anthropic: "ANTHROPIC_API_KEY",
      compatible: "AGENTSCOPE_COMPATIBLE_API_KEY",
      demo: "",
    }[provider];
    if (credential && !process.env[credential])
      throw Error("Set " + credential + " to use " + model);
    const log = join(this.home, "host.log");
    const fd = openSync(log, "a", 0o600);
    let failure: Error | undefined;
    try {
      const bundled = join(
        runtime,
        "jre",
        "bin",
        process.platform === "win32" ? "java.exe" : "java",
      );
      const java = existsSync(bundled)
        ? bundled
        : process.env.JAVA_HOME
          ? join(process.env.JAVA_HOME, "bin", "java")
          : "java";
      const child = spawn(java, ["-XX:ActiveProcessorCount=2", "-jar", jar], {
        detached: true,
        cwd: this.home,
        stdio: ["ignore", fd, fd],
        // Platform tokens, JVM flags and Spring overrides belong to the calling process.
        env: {
          PATH: process.env.PATH,
          HOME: process.env.HOME,
          JAVA_HOME: existsSync(bundled)
            ? join(runtime, "jre")
            : process.env.JAVA_HOME,
          LANG: process.env.LANG,
          LC_ALL: process.env.LC_ALL,
          TMPDIR: process.env.TMPDIR,
          SystemRoot: process.env.SystemRoot,
          TEMP: process.env.TEMP,
          TMP: process.env.TMP,
          AGENTSCOPE_LOCAL_WORKSPACE: this.workspace,
          AGENTSCOPE_LOCAL_MODEL: model,
          AGENTSCOPE_PROFILE: JSON.stringify(this.profile),
          AGENTSCOPE_MODEL_KEY: credential
            ? process.env[credential]
            : undefined,
          ...Object.fromEntries(
            Object.entries(process.env).filter(([key]) =>
              /^AGENTSCOPE_MCP_[A-Z0-9_]+_TOKEN$/.test(key),
            ),
          ),
        },
      });
      child.on("error", (e) => {
        failure = e;
      });
      child.on("exit", (code, signal) => {
        if (code !== 0)
          failure = Error(
            "Local host exited (" + (code ?? signal) + "). See " + log,
          );
      });
      child.unref();
    } finally {
      closeSync(fd);
    }
    for (let i = 0; i < 450; i++) {
      if (failure) throw failure;
      await sleep(100);
      const host = await this.probe();
      if (host) return host;
    }
    throw Error("Local host startup timed out. See " + log);
  }

  async fetch(path: string, init: RequestInit = {}) {
    const host = await this.start();
    return fetch(url(host) + path, {
      ...init,
      redirect: "error",
      headers: { ...init.headers, Authorization: "Bearer " + host.token },
    });
  }

  async invoke<T>(
    operation: string,
    payload: object,
    signal?: AbortSignal,
  ): Promise<T> {
    const response = await this.fetch("/api", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ version: "durable.v1", operation, payload }),
      signal: signal ?? AbortSignal.timeout(30000),
    });
    const envelope = await response.json();
    if (!response.ok)
      throw new Fault(
        envelope.code ?? "LOCAL",
        envelope.message ?? "Local request failed",
        response.status,
      );
    if (envelope.version !== "durable.v1")
      throw new Fault("PROTOCOL", "Unknown local session protocol");
    return envelope.result;
  }
}
