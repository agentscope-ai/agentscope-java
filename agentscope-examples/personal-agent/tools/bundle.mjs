// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import {
  chmodSync,
  copyFileSync,
  cpSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  writeFileSync,
} from "node:fs";
import { resolve, join, dirname, basename } from "node:path";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../", import.meta.url));
const win = process.platform === "win32";
const ext = win ? ".exe" : "";
const destination = resolve(process.argv[2] || join(root, ".artifacts"));
mkdirSync(destination, { recursive: true });
const stage = mkdtempSync(join(destination, "personal-"));
const out = join(stage, "agentscope");
const pkg = JSON.parse(readFileSync(join(root, "sdk/typescript/package.json")));
const managed = resolve(root, "../managed-agents/sdk/typescript");
const dependency = JSON.parse(readFileSync(join(managed, "package.json")));
const runtime = join(out, "runtime");
mkdirSync(runtime, { recursive: true });
const copy = (from, to) =>
  cpSync(from, to, {
    recursive: true,
    filter: (f) => !f.endsWith(".map") && !f.endsWith(".tsbuildinfo"),
  });
for (const [source, target] of [
  ["sdk/typescript/dist", "dist"],
  ["cli/dist", "cli"],
  ["acp/dist", "acp"],
  ["local/target/personal-agent-local.jar", "runtime/personal-agent-local.jar"],
  ["../../LICENSE", "LICENSE"],
  ["../../NOTICE", "NOTICE"],
]) {
  if (source === "../../NOTICE" && !existsSync(join(root, source))) continue;
  copy(join(root, source), join(out, target));
}
const bundled = join(out, "node_modules", dependency.name);
copy(join(managed, "dist"), join(bundled, "dist"));
copy(join(managed, "package.json"), join(bundled, "package.json"));
Object.assign(pkg, {
  dependencies: { [dependency.name]: dependency.version },
  bundledDependencies: [dependency.name],
  files: ["dist", "cli", "acp", "runtime", "LICENSE", "NOTICE"],
  engines: { node: ">=22.13" },
  bin: { agentscope: "cli/index.js", "agentscope-acp": "acp/index.js" },
  os: [process.platform],
  cpu: [process.arch],
});
writeFileSync(join(out, "package.json"), JSON.stringify(pkg, null, 2));
const jlink = process.env.JAVA_HOME
  ? join(process.env.JAVA_HOME, "bin", "jlink" + ext)
  : "jlink" + ext;
execFileSync(
  jlink,
  [
    "--add-modules",
    "java.se,jdk.jfr,jdk.crypto.ec,jdk.unsupported,jdk.zipfs,jdk.naming.dns,jdk.charsets,jdk.management,jdk.security.auth,jdk.localedata,jdk.net,jdk.httpserver",
    "--strip-debug",
    "--no-header-files",
    "--no-man-pages",
    "--output",
    join(runtime, "jre"),
  ],
  { stdio: "inherit" },
);
for (const bin of Object.values(pkg.bin)) chmodSync(join(out, bin), 0o755);
const npm = win ? "npm.cmd" : "npm";
const [info] = JSON.parse(
  execFileSync(
    npm,
    ["pack", "--json", "--ignore-scripts", "--pack-destination", stage],
    { cwd: out, encoding: "utf8", shell: win },
  ),
);
if (!info.bundled.includes(dependency.name)) throw Error("Missing Managed SDK");
copyFileSync(process.execPath, join(out, "node" + ext));
const license =
  process.env.NODE_LICENSE ||
  join(dirname(process.execPath), win ? "" : "..", "LICENSE");
if (existsSync(license)) copy(license, join(out, "NODE-LICENSE"));
else throw Error("Set NODE_LICENSE to the license for this Node distribution");
for (const [bin, path] of Object.entries(pkg.bin)) {
  const launcher = win
    ? '@echo off\r\n"%~dp0node.exe" "%~dp0' + path + '" %*\r\n'
    : '#!/bin/sh\nbase=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)\nexec "$base/node" "$base/' +
      path +
      '" "$@"\n';
  writeFileSync(join(out, bin + (win ? ".cmd" : "")), launcher, {
    mode: 0o755,
  });
}
const name = `agentscope-${pkg.version}-${process.platform}-${process.arch}.tar.gz`;
execFileSync("tar", ["-czf", name, basename(out)], {
  cwd: stage,
  env: { ...process.env, COPYFILE_DISABLE: "1" },
});
const checksum = (file) =>
  createHash("sha256")
    .update(readFileSync(join(stage, file)))
    .digest("hex") +
  "  " +
  file +
  "\n";
writeFileSync(
  join(stage, "SHA256SUMS"),
  checksum(name) + checksum(info.filename),
);
console.log(stage);
