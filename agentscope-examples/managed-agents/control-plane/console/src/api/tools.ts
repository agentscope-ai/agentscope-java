import { namespaceHeaders } from "@/lib/namespaceScope";
/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { getToken } from './auth';
import { readApiError } from './http';
import {
  AgentDefinition,
  AgentToolset,
  McpServerSpec,
  ToolConfigEntry,
  builtinToolsetIssue,
  getAgent,
  updateAgent,
} from './agents';

export type ToolPermissionType = 'always_allow' | 'always_ask' | 'deny';

export interface ActiveTool {
  name: string;
  description?: string;
  source: 'built-in' | 'mcp' | string;
  managedFileStatus?: string;
  policy?: ToolPermissionType;
}

export interface ActiveToolsResponse {
  tools: ActiveTool[];
  warnings?: string[];
}

export interface BuiltinToolInfo {
  id: string;
  harnessName?: string;
  requiresExplicitEnable?: boolean;
  description?: string;
  group?: string;
}

export interface McpServerConfig {
  transport: 'stdio' | 'sse' | 'http' | 'streamable-http' | string;
  url?: string;
  command?: string;
  args?: string[];
  env?: Record<string, string>;
  headers?: Record<string, string>;
  queryParams?: Record<string, string>;
  enableTools?: string[];
  timeout?: string;
}

export interface McpCatalogEntry {
  id: string;
  name: string;
  description?: string;
  transport: string;
  url?: string;
  command?: string;
  args?: string[];
  env?: Record<string, string>;
  headers?: Record<string, string>;
  queryParams?: Record<string, string>;
  requiredEnv?: string[];
  docsUrl?: string;
}

function authHeaders(): Record<string, string> {
  const token = getToken();
  return token ? { Authorization: `Bearer ${token}`, ...namespaceHeaders() } : {};
}

function base(agentId: string): string {
  return `/api/agents/${encodeURIComponent(agentId)}/tools`;
}

async function readError(res: Response, fallback: string): Promise<Error> {
  return readApiError(res, fallback);
}

export async function fetchBuiltinCatalog(agentId: string): Promise<BuiltinToolInfo[]> {
  const res = await fetch(`${base(agentId)}/catalog/builtins`, { headers: authHeaders() });
  if (!res.ok) throw await readError(res, 'Failed to load built-in catalog');
  return res.json();
}

export async function fetchMcpCatalog(agentId: string): Promise<McpCatalogEntry[]> {
  const res = await fetch(`${base(agentId)}/catalog/mcp-servers`, { headers: authHeaders() });
  if (!res.ok) throw await readError(res, 'Failed to load MCP catalog');
  return res.json();
}

const executeAliases = new Set(['bash', 'shell', 'execute']);

function matchesBuiltin(tool: BuiltinToolInfo, name: string) {
  return name === tool.id || name === tool.harnessName
    || (executeAliases.has(name) && executeAliases.has(tool.harnessName ?? tool.id));
}

type ConfigLocation = { group: number; entry?: number };
export type BuiltinConfigChange = ToolConfigEntry & { location?: ConfigLocation };

interface NamedBuiltin {
  config: ToolConfigEntry;
  location: ConfigLocation;
  enabled: boolean;
  groupEnabled: boolean;
  policy: string;
}

// Earlier workspace drafts can contain Jackson-compatible string flags.
function enabledFlag(value: unknown, fallback: boolean): boolean {
  if (value == null) return fallback;
  if (typeof value === 'string') {
    const flag = value.trim();
    return flag === '' || flag === 'null' ? fallback : flag.toLowerCase() === 'true';
  }
  return typeof value === 'number' ? value !== 0 : value === true;
}

function resolveBuiltin(tool: BuiltinToolInfo, tools?: AgentToolset[] | AgentToolset | null) {
  const groups = Array.isArray(tools) ? tools : tools ? [tools] : [];
  const matches: NamedBuiltin[] = [];
  let defaultEnabled = true;
  let fallbackPolicy = 'always_allow';
  let groupPolicy = 'always_allow';
  let lastGroup = -1;
  for (const [index, group] of groups.entries()) {
    if (group.type !== 'agent_toolset') continue;
    lastGroup = index;
    defaultEnabled = enabledFlag(group.defaultConfig?.enabled, true);
    const policy = group.defaultConfig?.permissionPolicy?.type;
    // AgentSpecCodec carries the fallback forward, but named policies inherit their own group.
    fallbackPolicy = defaultEnabled ? policy ?? fallbackPolicy : 'deny';
    groupPolicy = policy ?? 'always_allow';
    for (const [entry, config] of (group.configs ?? []).entries()) {
      if (config?.name && matchesBuiltin(tool, config.name)) {
        matches.push({
          config, location: { group: index, entry },
          enabled: enabledFlag(config.enabled, defaultEnabled), groupEnabled: defaultEnabled,
          policy: config.permissionPolicy?.type ?? groupPolicy,
        });
      }
    }
  }
  const owner = matches.at(-1);
  // AgentSpecCodec accumulates ordinary allow/deny lists. A deny beats an allow.
  const enabled = tool.requiresExplicitEnable
    ? owner?.config.enabled === true
    : matches.every(m => m.enabled) && (defaultEnabled || matches.some(m => !m.groupEnabled));
  const type = owner?.policy ?? (enabled ? fallbackPolicy : groupPolicy);
  const policy: ToolPermissionType = type === 'always_ask' || type === 'deny' ? type : 'always_allow';
  return { name: owner?.config.name ?? tool.id, enabled, policy, matches, owner, lastGroup, defaultEnabled, groupPolicy };
}

// Single-group callers also use the configured value and original spelling.
export function builtinSetting(tool: BuiltinToolInfo, tools?: AgentToolset | AgentToolset[]) {
  const { name, enabled, policy } = resolveBuiltin(tool, tools);
  return { name, enabled, policy };
}

/** Availability under the saved parent toolset, before any child grant. */
export function managedFileStatus(tool: BuiltinToolInfo, tools?: AgentToolset[], language: 'en' | 'zh' = 'en'): string | undefined {
  if (!tool.requiresExplicitEnable) return undefined;
  const { matches, owner } = resolveBuiltin(tool, tools);
  if (matches.length > 1) return language === 'zh' ? '不可用（同名工具配置重复）' : 'Unavailable (duplicate named entries)';
  if (tools?.some(group => group.type === 'agent_toolset' && group.configs?.some(
    e => e?.name === '*' && !enabledFlag(e.enabled, enabledFlag(group.defaultConfig?.enabled, true)),
  ))) return language === 'zh' ? '不可用（通配规则已禁用）' : 'Unavailable (disabled by *)';
  if (owner?.config.enabled !== true) return language === 'zh' ? '不可用（需要显式启用）' : 'Unavailable (requires explicit enable)';
  if (owner.policy === 'always_ask') return language === 'zh' ? '可用（需审批）' : 'Available with approval';
  if (owner.policy !== 'always_allow') return language === 'zh' ? '不可用（受权限策略限制）' : 'Unavailable (permission policy)';
  return language === 'zh' ? '可用' : 'Available';
}

/** Apply each edit to its displayed snapshot, retaining group order and opaque fields. */
export function patchBuiltinConfigs(tools: AgentToolset[], updates: BuiltinConfigChange[]): AgentToolset[] {
  if (!updates.length) return tools;
  const issue = builtinToolsetIssue(tools);
  if (issue) throw new Error(issue);
  const next = [...tools];
  let lastGroup = next.findLastIndex(t => t.type === 'agent_toolset');
  if (lastGroup < 0) lastGroup = next.push({ type: 'agent_toolset' }) - 1;
  for (const { location, ...update } of updates) {
    const owner = location?.group ?? next.findLastIndex(t =>
      t.type === 'agent_toolset' && t.configs?.some(c => c?.name === update.name));
    const index = owner < 0 ? lastGroup : owner;
    const group = next[index];
    const configs = [...(group.configs ?? [])];
    const position = location?.entry !== undefined && configs[location.entry]?.name === update.name
      ? location.entry : configs.findLastIndex(c => c?.name === update.name);
    if (position < 0) configs.push(update);
    else {
      const previous = configs[position];
      configs[position] = { ...previous, ...update };
      if (update.permissionPolicy) {
        configs[position].permissionPolicy = { ...previous.permissionPolicy, ...update.permissionPolicy };
      }
    }
    next[index] = { ...group, configs };
  }
  return next;
}

export function computeEnabledBuiltins(catalog: BuiltinToolInfo[], tools?: AgentToolset[]): Set<string> {
  return new Set(catalog.filter(b => builtinSetting(b, tools).enabled).map(b => b.id));
}

function requireVersion(agent: AgentDefinition): number {
  if (agent.version == null || !Number.isSafeInteger(agent.version) || agent.version < 1) {
    throw new Error('A valid Agent definition version is required. Reload before editing tools.');
  }
  return agent.version;
}

/** Per-tool permission policy from Agent body `tools[].configs`. */
export function computeToolPolicies(catalog: BuiltinToolInfo[], tools?: AgentToolset[]): Map<string, ToolPermissionType> {
  return new Map(catalog.map(b => [b.id, builtinSetting(b, tools).policy]));
}

/** Diff the two controls independently so changing one keeps the other's inheritance. */
export function builtinConfigChanges(
  catalog: BuiltinToolInfo[],
  tools: AgentToolset[] | undefined,
  enabled: Set<string> | undefined,
  policies: Map<string, ToolPermissionType>,
): BuiltinConfigChange[] {
  const updates: BuiltinConfigChange[] = [];
  for (const tool of catalog) {
    const current = resolveBuiltin(tool, tools);
    const on = enabled?.has(tool.id);
    const policy = policies.get(tool.id);
    let target = current.owner;
    const update: BuiltinConfigChange = { name: current.name };
    if (on !== undefined && on !== current.enabled) {
      if (on && !tool.requiresExplicitEnable) {
        // A default-off group must explicitly allow the tool. Clear only named denies that block it.
        if (!current.defaultEnabled && current.matches.every(m => m.groupEnabled)) target = undefined;
        for (const match of current.matches) {
          if (!match.enabled && match !== target) {
            updates.push({ location: match.location, name: match.config.name, enabled: true });
          }
        }
        if (!target?.enabled) update.enabled = true;
      } else {
        update.enabled = on;
      }
    }
    if (policy !== undefined && policy !== current.policy) update.permissionPolicy = { type: policy };
    else if (!target && update.enabled !== undefined && current.groupPolicy !== current.policy) {
      // Materializing an inherited setting must not silently change its policy.
      update.permissionPolicy = { type: current.policy };
    }
    if (update.enabled !== undefined || update.permissionPolicy) {
      update.location = target?.location ?? { group: current.lastGroup };
      updates.push(update);
    }
  }
  return updates;
}

export async function saveBuiltinChanges(agent: AgentDefinition, updates: BuiltinConfigChange[]): Promise<AgentDefinition> {
  if (!updates.length) return agent;
  return updateAgent(agent.id, {
    name: agent.name,
    version: requireVersion(agent),
    tools: patchBuiltinConfigs(agent.tools ?? [], updates),
  }, agent);
}

export async function saveBuiltinToolConfig(
  agentId: string,
  catalog: BuiltinToolInfo[],
  enabled: Set<string> | undefined,
  policies: Map<string, ToolPermissionType>,
  snapshot?: AgentDefinition,
): Promise<AgentDefinition> {
  const agent = snapshot ?? await getAgent(agentId);
  return saveBuiltinChanges(agent, builtinConfigChanges(catalog, agent.tools, enabled, policies));
}

/** Persist built-in enablement; preserves existing per-tool permission policies. */
export async function saveBuiltinEnabled(
  agentId: string,
  catalog: BuiltinToolInfo[],
  enabled: Set<string>,
): Promise<AgentDefinition> {
  return saveBuiltinToolConfig(agentId, catalog, enabled, new Map());
}

/** Add/replace an MCP server on Agent body `mcpServers` + `mcp_toolset`. */
export async function installMcpServer(
  agentId: string,
  name: string,
  server: McpServerConfig,
  snapshot?: AgentDefinition,
): Promise<AgentDefinition> {
  const agent = snapshot ?? await getAgent(agentId);
  const mcpServers: McpServerSpec[] = [
    ...(agent.mcpServers ?? []).filter(s => s.name !== name),
    {
      name,
      type: server.url ? 'url' : 'stdio',
      transport: server.transport,
      url: server.url,
      command: server.command,
      args: server.args,
      env: server.env,
      headers: server.headers,
      queryParams: server.queryParams,
      enableTools: server.enableTools,
      timeout: server.timeout,
    },
  ];
  const tools: AgentToolset[] = [
    ...(agent.tools ?? []).filter(
      t => !(t.type === 'mcp_toolset' && t.mcpServerName === name),
    ),
    {
      type: 'mcp_toolset',
      mcpServerName: name,
      defaultConfig: { enabled: true, permissionPolicy: { type: 'always_ask' } },
    },
  ];
  return updateAgent(agentId, {
    name: agent.name,
    version: requireVersion(agent),
    tools,
    mcpServers,
  }, agent);
}

/** Disable a built-in or remove an MCP server via Agent body. */
export async function disableConfiguredTool(
  agentId: string,
  tool: ActiveTool,
  snapshot?: AgentDefinition,
  catalog?: BuiltinToolInfo[],
): Promise<AgentDefinition> {
  const agent = snapshot ?? await getAgent(agentId);
  if (tool.source === 'built-in') {
    const builtins = catalog ?? await fetchBuiltinCatalog(agentId);
    const entry = builtins.find(b => matchesBuiltin(b, tool.name));
    if (!entry) throw new Error('Tool is missing from the built-in catalog: ' + tool.name);
    return saveBuiltinToolConfig(agentId, [entry], new Set(), new Map(), agent);
  }

  const mcpName = tool.source.startsWith('mcp:') ? tool.source.slice(4) : tool.name;
  const tools = agent.tools?.filter(t => !(t.type === 'mcp_toolset' && t.mcpServerName === mcpName));
  const mcpServers = agent.mcpServers?.filter(s => s.name !== mcpName);
  const toolsChanged = tools?.length !== agent.tools?.length;
  const serversChanged = mcpServers?.length !== agent.mcpServers?.length;
  if (!toolsChanged && !serversChanged) return agent;
  return updateAgent(agentId, {
    name: agent.name,
    version: requireVersion(agent),
    ...(toolsChanged && { tools }),
    ...(serversChanged && { mcpServers }),
  }, agent);
}

/**
 * Configured (not live-introspected) active tools from Agent body.
 * Replaces removed GET …/tools/active.
 */
export async function fetchConfiguredActive(
  agentId: string,
  catalog?: BuiltinToolInfo[],
): Promise<ActiveToolsResponse> {
  const [agent, builtins] = await Promise.all([
    getAgent(agentId),
    catalog ? Promise.resolve(catalog) : fetchBuiltinCatalog(agentId),
  ]);
  return configuredActive(agent, builtins);
}

export function configuredActive(agent: AgentDefinition, builtins: BuiltinToolInfo[]): ActiveToolsResponse {
  const issue = builtinToolsetIssue(agent.tools);
  const tools: ActiveTool[] = [];
  if (!issue) {
    for (const tool of builtins) {
      const { enabled, policy } = builtinSetting(tool, agent.tools);
      if (enabled) tools.push({ name: tool.id, description: tool.description, source: 'built-in', policy, managedFileStatus: managedFileStatus(tool, agent.tools) });
    }
  }

  for (const s of agent.mcpServers ?? []) {
    tools.push({
      name: s.name,
      description: s.url || s.command || s.transport,
      source: `mcp:${s.name}`,
    });
  }

  return { tools, warnings: issue ? [issue] : undefined };
}
