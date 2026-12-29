// Node credential storage shared by the Managed Agents CLI and ACP bridge.
export { setting } from "./env.js";
import { setting } from "./env.js";
import { createHash, randomUUID } from "node:crypto";
import {
  mkdirSync,
  readFileSync,
  renameSync,
  writeFileSync,
  rmSync,
} from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
export * from "./device-worker.js";
import { ManagedAgentClient, type Space } from "./managed.js";
const digest = (key: string) => createHash("sha256").update(key).digest("hex");
const dir = () => join(setting("HOME") || join(homedir(), ".saa"), "managed");
function read(path: string) {
  try {
    return readFileSync(path, "utf8").trim();
  } catch (e) {
    if ((e as NodeJS.ErrnoException).code !== "ENOENT") throw e;
    return "";
  }
}
function save(path: string, value: string) {
  mkdirSync(dir(), { recursive: true, mode: 0o700 });
  const tmp = path + "." + randomUUID();
  writeFileSync(tmp, value + "\n", { flag: "wx", mode: 0o600 });
  renameSync(tmp, path);
}
export function managedProfile(
  url = setting("URL") || "http://127.0.0.1:18080",
) {
  const endpoint = new URL(url);
  if (
    !["http:", "https:"].includes(endpoint.protocol) ||
    endpoint.username ||
    endpoint.password ||
    endpoint.search ||
    endpoint.hash
  )
    throw Error("Invalid Managed Agents URL");
  const base = endpoint.href.replace(/\/$/, "");
  const file = join(dir(), digest(base) + ".token");
  // Persist only routing hints. A scope selection grants no authority. Session
  // access remains subject to Agent Service checks on every request.
  type Route = Pick<Space, "tenant" | "name" | "kind">;
  const routes = (token: string) =>
    join(dir(), digest(JSON.stringify([base, digest(token)])) + ".routes");
  const rememberRoutes = (token: string, spaces: Route[]) =>
    save(
      routes(token),
      JSON.stringify(
        spaces.map(({ tenant, name, kind }) => ({ tenant, name, kind })),
      ),
    );

  return {
    base,
    hasCredentials: () =>
      !!(setting("TOKEN") || setting("TOKEN_FILE") || read(file)),
    store: (token: string, spaces: Space[] = []) => {
      const prior = read(file);
      if (prior && prior !== token) rmSync(routes(prior), { force: true });
      rememberRoutes(token, spaces);
      save(file, token);
    },
    clear: () => {
      const prior = read(file);
      if (prior) rmSync(routes(prior), { force: true });
      rmSync(file, { force: true });
    },
    async connect(options: { tenant?: string; namespace?: string } = {}) {
      const tokenFile = setting("TOKEN_FILE");
      const token = setting("TOKEN") || read(tokenFile || file);
      if (!token)
        throw Error("Run agentscope login or configure AGENTSCOPE_TOKEN_FILE");
      const tenant = options.tenant || setting("TENANT");
      const namespace = options.namespace || setting("NAMESPACE");
      const matches = (spaces: Route[]) =>
        spaces.filter(
          (s) =>
            (!tenant || s.tenant === tenant) &&
            (namespace ? s.name === namespace : s.kind === "personal"),
        );
      let scope: Pick<Route, "tenant" | "name">;
      if (tenant && namespace) {
        scope = { tenant, name: namespace };
      } else {
        let found = matches(JSON.parse(read(routes(token)) || "[]"));
        if (found.length !== 1) {
          const spaces = await ManagedAgentClient.spaces(base, token);
          rememberRoutes(token, spaces);
          found = matches(spaces);
        }
        if (found.length !== 1)
          throw Error("Choose an authorized tenant and namespace explicitly");
        scope = found[0]!;
      }
      const client = new ManagedAgentClient(base, token, scope);
      const selected = join(
        dir(),
        digest(
          JSON.stringify([
            base,
            digest(token),
            client.space.tenant,
            client.space.name,
            process.cwd(),
          ]),
        ) + ".session",
      );
      return {
        client,
        selected: read(selected),
        remember: (id: string) => save(selected, id),
      };
    },
  };
}
