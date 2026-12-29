// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import type { DeviceJob } from "@agentscope-ai/managed-agents-sdk";
import {
  runDevice,
  type DeviceExecutor,
} from "@agentscope-ai/managed-agents-sdk/node";
import { LocalHost } from "./host.js";
import { LocalResources } from "./resources.js";

export interface HandsOptions {
  localAgent?: string;
  signal?: AbortSignal;
  confirm?: (
    root: string,
    job: DeviceJob,
    signal: AbortSignal,
  ) => Promise<boolean>;
}

export function localHands(options: HandsOptions = {}): DeviceExecutor {
  return async (root, job, renew, signal) => {
    const a = job.arguments || {};
    const denied = { error: "Not authorized on this device" };
    if (
      ![
        "device_list_files",
        "device_write_file",
        "device_execute",
        "device_mcp",
      ].includes(job.tool)
    )
      return denied;
    if (
      job.tool === "device_write_file" &&
      (!/^[^./\\:][^/\\:]*\.(md|txt)$/i.test(job.path) ||
        typeof a.content !== "string" ||
        job.path !== a.path)
    )
      return denied;
    if (job.tool === "device_list_files" && job.path !== ".")
      return { error: "List the paired directory with path ." };
    if (
      job.tool === "device_mcp" &&
      (!a.arguments ||
        typeof a.arguments !== "object" ||
        Array.isArray(a.arguments) ||
        typeof a.tool !== "string" ||
        !a.tool.includes("__"))
    )
      return denied;
    if (job.tool === "device_execute" && typeof a.command !== "string")
      return denied;
    if (!(await options.confirm?.(root, structuredClone(job), signal)))
      return denied;
    const host = new LocalHost({
      workspace: root,
      localAgent: options.localAgent ?? "default",
    });
    await host.start();
    const r = new LocalResources(host);
    await renew();
    signal.throwIfAborted();
    switch (job.tool) {
      case "device_list_files":
        return {
          content: JSON.stringify(
            (await r.workspace.files())
              .map((f) => f.path)
              .filter(
                (path) => !path.startsWith(".") && /\.(txt|md)$/i.test(path),
              ),
          ),
        };
      case "device_write_file":
        return {
          content: JSON.stringify(
            await r.workspace.create(job.path, String(a.content)),
          ),
        };
      case "device_execute":
        return r.approvedDeviceCall("execute", {
          command: a.command,
          timeout: 20,
        });
      case "device_mcp":
        return r.approvedDeviceCall(String(a.tool), a.arguments as object);
      default:
        return denied;
    }
  };
}
export function runLocalHands(deviceId: string, options: HandsOptions = {}) {
  return runDevice(deviceId, options.signal, localHands(options));
}
