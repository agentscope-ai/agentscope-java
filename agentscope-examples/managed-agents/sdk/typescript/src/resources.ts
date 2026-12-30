import { Fault, type Data } from "./shared.js";
import type { ManagedAgent, ManagedAgentClient } from "./managed.js";

export const PERSONAL_AGENT = "personal-default";
export interface ManagedDefinition {
  version: number;
  name: string;
  model: string;
  system: string;
  description?: string;
  maxIters: number;
  defaultMemoryStoreIds: string[];
  defaultVaultIds?: string[];
  defaultEnvironmentId?: string;
  workspaceId?: string;
  workspaceBinding?: {
    version: number;
    overrides: string[];
    instructions?: string;
    digest?: string;
  };
  skills?: Data[];
  tools?: Data[];
  mcpServers?: Data[];
  multiagent?: Data;
}
export interface AgentPublication {
  agent: ManagedAgent;
  definition: ManagedDefinition;
}
export interface MemoryStoreInfo {
  id: string;
  name: string;
  description?: string;
}
export interface ManagedMemory {
  id: string;
  path: string;
  storeId: string;
  content: string;
  headVersion: number;
  updatedAt: number;
}
export interface ManagedWorkspaceInfo {
  id: string;
  name: string;
  description?: string;
  version: number;
}
export interface WorkspaceRevision {
  version: number;
  draftVersion: number;
  digest: string;
  createdAt: number;
  files: Record<string, string>;
}
export interface ManagedSkill {
  dirName: string;
  name: string;
  description?: string;
  markdown?: string;
  resources?: Record<string, string>;
}
export interface McpServer extends Data {
  name: string;
  url: string;
  transport: string;
}
export interface WorkspaceTools {
  version?: number;
  tools: Data[];
  mcpServers: McpServer[];
}
type WorkspaceToolsDraft = WorkspaceTools & { version: number };
interface WorkspaceSubagent {
  name: string;
  markdown: string;
  revision: string;
  diagnostics?: { path: string; field: string; message: string }[];
}

function checkSubagentDraft(draft: WorkspaceSubagent) {
  if (typeof draft?.name !== "string" || typeof draft.markdown !== "string" ||
      typeof draft.revision !== "string" || !draft.revision.trim())
    throw new Fault("PROTOCOL", "Missing subagent Markdown or revision. Reload before editing.");
}

type FileRevision = { expectedRevision: string };
type FileWrite = { createOnly: true; expectedRevision?: never } | FileRevision;

function requireRevision(expectedRevision?: string) {
  if (typeof expectedRevision !== "string" || !expectedRevision.trim())
    throw new Fault("VERSION", "Use the opened file revision");
  return expectedRevision;
}

function filePrecondition(condition: FileWrite) {
  if ("createOnly" in condition && condition.createOnly === true) {
    if (condition.expectedRevision !== undefined)
      throw new Fault("VERSION", "Use createOnly or expectedRevision");
    return { createOnly: true as const };
  }
  return { expectedRevision: requireRevision(condition.expectedRevision) };
}

function part(value: string) {
  if (!value || value === "." || value === ".." || /[\\/\x00-\x1f]/.test(value))
    throw new Fault("PATH", "Invalid resource path");
  return encodeURIComponent(value);
}
function relative(value: string) {
  return value.split("/").map(part).join("/");
}

export class ManagedMemoryStore {
  private base: string;
  constructor(
    private client: ManagedAgentClient,
    readonly id: string,
  ) {
    this.base = "/api/memory-stores/" + part(id);
  }
  private path(path: string) {
    if (path.startsWith("versions/"))
      throw new Fault("PATH", "Reserved memory prefix");
    return this.base + "/memories/" + relative(path);
  }
  info() {
    return this.client.call<MemoryStoreInfo>(this.base);
  }
  list() {
    return this.client.call<ManagedMemory[]>(this.base + "/memories");
  }
  get(path: string) {
    return this.client.call<ManagedMemory>(this.path(path));
  }
  put(path: string, content: string, expectedVersion: number) {
    if (!Number.isSafeInteger(expectedVersion) || expectedVersion < 0)
      throw new Fault("VERSION", "Expected a memory version (0 for create)");
    return this.client.call<ManagedMemory>(
      this.path(path),
      { content, expectedVersion },
      undefined,
      undefined,
      "PUT",
    );
  }
  versions(path: string) {
    return this.client.call<
      { version: number; content: string; createdAt: number }[]
    >(this.base + "/memories/versions/" + relative(path));
  }
  delete(path: string, expectedVersion?: number) {
    if (
      expectedVersion !== undefined &&
      (!Number.isSafeInteger(expectedVersion) || expectedVersion < 1)
    )
      throw new Fault("VERSION", "Use the latest memory revision");
    return this.client.call<void>(
      this.path(path) +
        (expectedVersion === undefined
          ? ""
          : "?expectedVersion=" + expectedVersion),
      undefined,
      undefined,
      undefined,
      "DELETE",
    );
  }
  redact(path: string, replacement?: string) {
    return this.client.call<ManagedMemory>(this.base + "/redact", {
      path,
      replacement,
    });
  }
  archive() {
    return this.client.call<Data>(this.base + "/archive", {});
  }
}

export interface TeamManifest {
  instructions?: string;
  knowledge?: string;
  roles: Record<string, { instructions: string; createIssue?: boolean }>;
  maxParallel?: number;
  maxModelCalls?: number;
  timeoutSeconds?: number;
  reviewSeconds?: number;
  approvalSeconds?: number;
}
export class ManagedWorkspace {
  private base: string;
  constructor(
    private client: ManagedAgentClient,
    readonly id: string,
  ) {
    this.base = "/api/workspaces/" + part(id);
  }
  info() {
    return this.client.call<ManagedWorkspaceInfo>(this.base);
  }
  update(name: string, description?: string) {
    return this.client.call<ManagedWorkspaceInfo>(
      this.base,
      { name, description },
      undefined,
      undefined,
      "PATCH",
    );
  }
  private workerPath(name: string) {
    if (!/^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/.test(name))
      throw Error("Invalid Subagent name");
    return "subagents/" + name + ".md";
  }
  putTeam(manifest: TeamManifest) {
    return this.write("team.json", JSON.stringify(manifest, null, 2));
  }
  async subagents() {
    return (await this.files()).files
      .filter((f) => /^subagents\/[A-Za-z0-9_-]+\.md$/.test(f))
      .map((f) => f.slice(10, -3));
  }
  async subagentDrafts() {
    const drafts = await this.client.call<WorkspaceSubagent[]>(this.base + "/subagents");
    if (!Array.isArray(drafts)) throw new Fault("PROTOCOL", "Expected a list of subagent drafts");
    drafts.forEach(checkSubagentDraft);
    return drafts;
  }
  subagent(name: string) {
    return this.read(this.workerPath(name));
  }
  putSubagent(name: string, markdown: string, condition: FileWrite): Promise<WorkspaceSubagent & { path: string }>;
  putSubagent(name: string, markdown: string, condition?: FileWrite): Promise<{ path: string }>;
  putSubagent(name: string, markdown: string, condition?: FileWrite) {
    if (condition === undefined) return this.write(this.workerPath(name), markdown);
    const precondition = filePrecondition(condition);
    const path = precondition.createOnly ? this.workerPath(name) : "subagents/" + name + ".md";
    return this.client.call<WorkspaceSubagent>(
      this.base + "/subagents/" + part(name),
      { markdown, ...precondition },
      undefined,
      undefined,
      "PUT",
    ).then((draft) => {
      checkSubagentDraft(draft);
      return { ...draft, path };
    });
  }
  removeSubagent(name: string, condition?: FileRevision) {
    if (condition === undefined) return this.remove(this.workerPath(name));
    const expectedRevision = requireRevision(condition.expectedRevision);
    return this.client.call<void>(
      this.base + "/subagents/" + part(name) + "?expectedRevision=" + encodeURIComponent(expectedRevision),
      undefined,
      undefined,
      undefined,
      "DELETE",
    );
  }
  files() {
    return this.client.call<{ files: string[] }>(this.base + "/files");
  }
  read(path: string) {
    return this.client.call<{ path: string; content: string; revision?: string }>(
      this.base + "/file?path=" + relative(path),
    );
  }
  write(path: string, content: string, condition: FileWrite): Promise<{ path: string; revision: string }>;
  write(path: string, content: string, condition?: FileWrite): Promise<{ path: string }>;
  write(path: string, content: string, condition?: FileWrite) {
    relative(path);
    const precondition = condition === undefined ? undefined : filePrecondition(condition);
    return this.client.call<{ path: string; revision?: string }>(
      this.base + "/file",
      { path, content, ...precondition },
      undefined,
      undefined,
      "PUT",
    ).then((saved) => {
      if (precondition && (typeof saved?.revision !== "string" || !saved.revision.trim()))
        throw new Fault("PROTOCOL", "Missing saved file revision. Reload before editing.");
      return saved;
    });
  }
  remove(path: string, condition?: FileRevision) {
    const query = condition === undefined ? "" : "&expectedRevision=" + encodeURIComponent(requireRevision(condition.expectedRevision));
    return this.client.call<void>(
      this.base + "/file?path=" + relative(path) + query,
      undefined,
      undefined,
      undefined,
      "DELETE",
    );
  }
  skills() {
    return this.client.call<ManagedSkill[]>(this.base + "/skills");
  }
  skill(name: string) {
    return this.client.call<ManagedSkill>(this.base + "/skills/" + part(name));
  }
  putSkill(name: string, markdown: string, resources?: Record<string, string>) {
    return this.client.call<ManagedSkill>(
      this.base + "/skills/" + part(name),
      { markdown, resources },
      undefined,
      undefined,
      "PUT",
    );
  }
  removeSkill(name: string) {
    return this.client.call<void>(
      this.base + "/skills/" + part(name),
      undefined,
      undefined,
      undefined,
      "DELETE",
    );
  }
  async tools() {
    const v = await this.client.call<WorkspaceToolsDraft>(this.base + "/tools");
    if (!Number.isSafeInteger(v?.version) || v.version < 1 ||
        (v.tools !== null && !Array.isArray(v.tools)) ||
        (v.mcpServers !== null && !Array.isArray(v.mcpServers)))
      throw new Fault("PROTOCOL", "Incomplete workspace tools, MCP servers or draft version. Reload before editing.");
    return { version: v.version, tools: v.tools ?? [], mcpServers: v.mcpServers ?? [] };
  }
  setTools(draft: WorkspaceTools) {
    const { tools, mcpServers, version } = draft;
    if ("version" in draft && (
      typeof version !== "number" || !Number.isSafeInteger(version) || version < 1 ||
      !Array.isArray(tools) || !Array.isArray(mcpServers)
    )) throw new Fault("VERSION", "Use both resource lists and the opened workspace draft version");
    return this.client.call<WorkspaceTools>(
      this.base + "/tools",
      { tools, mcpServers, expectedVersion: version },
      undefined,
      undefined,
      "PUT",
    );
  }
  async setMcp(
    server: McpServer,
    policy: "always_ask" | "always_allow" | "deny" = "always_ask",
    draft?: WorkspaceToolsDraft,
  ) {
    const { version, tools, mcpServers } = draft ?? (await this.tools());
    const name = server.name;
    if (!name.trim() || !server.url)
      throw new Fault("MCP", "A server name and URL are required");
    const entry = mcpServers.find((m) => m.name === name);
    const toolset = tools.find(
      (t) => t.type === "mcp_toolset" && t.mcpServerName === name,
    );
    const updated = {
      ...toolset,
      type: "mcp_toolset",
      mcpServerName: name,
      defaultConfig: {
        ...toolset?.defaultConfig,
        enabled: policy !== "deny",
        permissionPolicy: {
          ...toolset?.defaultConfig?.permissionPolicy,
          type: policy,
        },
      },
    };
    return this.setTools({
      version,
      mcpServers: entry
        ? mcpServers.map((m) => (m === entry ? { ...m, ...server } : m))
        : [...mcpServers, server],
      tools: toolset
        ? tools.map((t) => (t === toolset ? updated : t))
        : [...tools, updated],
    });
  }
  async removeMcp(name: string, draft?: WorkspaceToolsDraft) {
    const { version, tools, mcpServers } = draft ?? (await this.tools());
    return this.setTools({
      version,
      mcpServers: mcpServers.filter((m) => m.name !== name),
      tools: tools.filter(
        (t) => t.type !== "mcp_toolset" || t.mcpServerName !== name,
      ),
    });
  }
  publish() {
    return this.client.call<WorkspaceRevision>(this.base + "/publish", {});
  }
  async revisions() {
    return (
      await this.client.call<{ items: WorkspaceRevision[] }>(
        this.base + "/revisions",
      )
    ).items;
  }
}
