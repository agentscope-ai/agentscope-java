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

import { afterEach, expect, it, vi } from 'vitest';
import { getAgent, updateAgent, type AgentDefinition, type AgentDefinitionPayload } from './agents';
import {
  builtinConfigChanges, computeEnabledBuiltins, computeToolPolicies, disableConfiguredTool, fetchConfiguredActive,
  installMcpServer, patchBuiltinConfigs, saveBuiltinToolConfig,
} from './tools';

const read = 'workspace_read_file';
const write = 'workspace_write_file';
const catalog = [
  { id: 'read', harnessName: 'read_file' },
  { id: 'write', harnessName: 'write_file' },
  { id: read, requiresExplicitEnable: true },
  { id: write, requiresExplicitEnable: true },
];

afterEach(() => vi.unstubAllGlobals());

it('requires a named boolean opt-in independently of the built-in toolset default', () => {
  expect([...computeEnabledBuiltins(catalog, [])]).toEqual(['read', 'write']);
  for (const enabled of [true, false]) {
    const toolset = { type: 'agent_toolset', defaultConfig: { enabled } };
    const hands = enabled ? ['read', 'write'] : [];
    expect([...computeEnabledBuiltins(catalog, [toolset])]).toEqual(hands);
    for (const [on, off] of [[read, write], [write, read]]) {
      expect([...computeEnabledBuiltins(catalog, [{
        ...toolset, configs: [{ name: on, enabled: true }, { name: off }],
      }])]).toEqual([...hands, on]);
    }
  }
});

const builtins = {
  type: 'agent_toolset',
  defaultConfig: { enabled: true, permissionPolicy: { type: 'always_ask' } },
  configs: [
    { name: 'read_file', legacy: 'keep' },
    { name: 'write', permissionPolicy: { type: 'deny' } },
    { name: 'custom_tool', enabled: true },
  ],
};
const mcp = { type: 'mcp_toolset', mcpServerName: 'docs', configs: [{ name: write, enabled: true }] };
const legacy = {
  name: 'Agent', description: 'Review tasks', system: 'Instructions', model: 'model', maxIters: 7,
  tools: [mcp, builtins], mcpServers: [{ name: 'docs', command: 'docs', args: ['serve'] }],
  skills: [{ type: 'workspace', name: 'review' }], workspaceId: 'w', workspacePath: '/agent',
  workspaceBinding: { version: 2, overrides: ['tools'], digest: 'digest', instructions: 'Instructions' },
  defaultEnvironmentId: 'env', defaultVaultIds: ['vault'], defaultMemoryStoreIds: ['store'],
  version: 3,
};
const multiagent = { type: 'multiagent', agents: [
  { type: 'agent', id: 'planner', version: 2 }, { type: 'agent', id: 'reviewer', version: 7 },
], metadata: { delegation: ['review'] } };

// Model the definition endpoint's replacement write and compare-and-swap contract.
function serveDefinition(initial: Partial<AgentDefinitionPayload>) {
  let definition = structuredClone(initial);
  const identity = { id: 'a', displayName: 'Agent', version: 91 };
  const patches: Partial<AgentDefinition>[] = [];
  vi.stubGlobal('localStorage', { getItem: () => null });
  vi.stubGlobal('fetch', async (path: string, options?: RequestInit) => {
    if (path === '/api/v1/agents/a/definition') {
      if (options?.method === 'PATCH') {
        const body = JSON.parse(String(options.body));
        patches.push(body);
        if (body.version !== definition.version) return Response.json({ error: 'Version conflict' }, { status: 409 });
        definition = { ...body, version: body.version + 1 };
      }
      return Response.json({ agent: identity, definition });
    }
    if (path === '/api/v1/agents/a') return Response.json({ agent: identity });
    if (path.includes('/bindings?')) return Response.json({ items: [] });
    if (path.endsWith('/tools/catalog/builtins')) return Response.json(catalog);
    throw new Error('Unexpected request ' + path);
  });
  return patches;
}

it.each<[string, Partial<AgentDefinition>]>([
  ['legacy', legacy],
  ['multiagent', { ...legacy, multiagent }],
])('round trips the complete %s definition through save, policy change and disable', async (_name, definition) => {
  const patches = serveDefinition(definition);
  const agent = await getAgent('a');
  const enabled = computeEnabledBuiltins(catalog, agent.tools);
  const policies = computeToolPolicies(catalog, agent.tools);
  enabled.add(read);
  const saved = await saveBuiltinToolConfig('a', catalog, enabled, policies, agent);
  const configs = [...builtins.configs, { name: read, enabled: true }];
  expect(patches[0]).toEqual({ ...definition, tools: [mcp, { ...builtins, configs }] });
  expect(saved.version).toBe(4);
  expect(await saveBuiltinToolConfig('a', catalog, enabled, policies, saved)).toBe(saved);

  policies.set('read', 'deny');
  const denied = await saveBuiltinToolConfig('a', catalog, enabled, policies, saved);
  const alias = { ...builtins.configs[0], permissionPolicy: { type: 'deny' } };
  const withPolicy = [alias, ...configs.slice(1)];
  expect(patches[1]).toEqual({ ...definition, tools: [mcp, { ...builtins, configs: withPolicy }], version: 4 });
  const active = await fetchConfiguredActive('a', catalog);
  expect(active.tools).toContainEqual(expect.objectContaining({ name: 'read', policy: 'deny' }));
  expect(active.tools.map(t => t.name)).toContain(read);
  expect(active.tools.map(t => t.name)).not.toContain(write);

  const target = { name: 'read', source: 'built-in' };
  const disabled = await disableConfiguredTool('a', target, denied, catalog);
  const afterDisable = [{ ...alias, enabled: false }, ...configs.slice(1)];
  expect(patches[2]).toEqual({ ...definition, tools: [mcp, { ...builtins, configs: afterDisable }], version: 5 });
  expect(await getAgent('a')).toEqual(disabled);
  expect(disabled.version).toBe(6);
  expect(await disableConfiguredTool('a', target, disabled, catalog)).toBe(disabled);
  expect(patches).toHaveLength(3);
});

it('disables an inherited ordinary tool without creating a default config or a policy', async () => {
  const patches = serveDefinition({ name: 'Agent', version: 2 });
  await disableConfiguredTool('a', { name: 'read', source: 'built-in' });
  expect(patches).toEqual([{ name: 'Agent', version: 2, tools: [
    { type: 'agent_toolset', configs: [{ name: 'read', enabled: false }] },
  ] }]);
});

it('reports a conflict using the displayed definition version and preserves the newer definition', async () => {
  const patches = serveDefinition({ ...legacy, multiagent });
  const stale = await getAgent('a');
  const enabled = computeEnabledBuiltins(catalog, stale.tools);
  enabled.add(read);
  const newer = await saveBuiltinToolConfig('a', catalog, enabled, new Map(), stale);
  await expect(disableConfiguredTool('a', { name: 'read', source: 'built-in' }, stale, catalog))
    .rejects.toMatchObject({ status: 409 });
  expect(patches.map(p => p.version)).toEqual([3, 3]);
  expect(await getAgent('a')).toEqual(newer);
});

it('preserves a concurrently installed MCP server when the open catalog was stale', async () => {
  serveDefinition({ name: 'Agent', version: 3, mcpServers: [], tools: [] });
  const opened = await getAgent('a');
  const patches = serveDefinition({ ...legacy, version: 4 });
  await expect(installMcpServer('a', 'docs', { transport: 'http', url: 'https://docs.example' }, opened))
    .rejects.toThrow(/conflict/i);
  expect(patches.map(p => p.version)).toEqual([3]);
  expect((await getAgent('a')).mcpServers).toEqual(legacy.mcpServers);
});

it('keeps duplicate historical groups intact and requests repair before writing', async () => {
  const other = { type: 'agent_toolset', configs: [{ name: read, enabled: true }] };
  const definition = { ...legacy, tools: [builtins, mcp, other], multiagent };
  const patches = serveDefinition(definition);
  const snapshot = await getAgent('a');
  const active = await fetchConfiguredActive('a', catalog);
  expect(active.warnings?.join(' ')).toMatch(/repair.*duplicate/i);
  expect(active.tools.map(t => t.source)).toEqual(['mcp:docs']);
  const enabled = computeEnabledBuiltins(catalog, snapshot.tools);
  enabled.add(write);
  await expect(saveBuiltinToolConfig('a', catalog, enabled, new Map(), snapshot)).rejects.toThrow(/repair/i);
  await expect(disableConfiguredTool('a', { name: 'read', source: 'built-in' }, snapshot, catalog)).rejects.toThrow(/repair/i);
  expect(patches).toEqual([]);
  expect((await getAgent('a')).tools).toEqual(definition.tools);
});

it('keeps other toolset identities and their original order when disabling an alias', async () => {
  const separate = { type: 'agent_toolset', mcpServerName: 'other', configs: [{ name: 'other_tool', enabled: true }] };
  const patches = serveDefinition({ ...legacy, tools: [mcp, builtins, separate] });
  await disableConfiguredTool('a', { name: 'read', source: 'built-in' });
  expect(patches[0].tools).toEqual([mcp, {
    ...builtins, configs: [{ ...builtins.configs[0], enabled: false }, ...builtins.configs.slice(1)],
  }, separate]);
});

it('removes an MCP declaration without adding an unrelated tools override or a redundant revision', async () => {
  const definition = {
    ...legacy, multiagent, tools: [builtins],
    workspaceBinding: { ...legacy.workspaceBinding, overrides: ['mcpServers'] },
  };
  const patches = serveDefinition(definition);
  const target = { name: 'docs', source: 'mcp:docs' };
  const saved = await disableConfiguredTool('a', target);
  expect(patches).toEqual([{ ...definition, mcpServers: [] }]);
  expect(await disableConfiguredTool('a', target, saved)).toBe(saved);
  expect(patches).toHaveLength(1);
});

it('requires the definition version even when a catalog version exists', async () => {
  const patches = serveDefinition({ name: 'Agent' });
  await expect(disableConfiguredTool('a', { name: 'read', source: 'built-in' })).rejects.toThrow(/definition version/);
  expect(patches).toEqual([]);
});

it('edits named configs in their own groups and inherits defaults in definition order', async () => {
  const shell = { id: 'bash', harnessName: 'execute' };
  const ordinary = [...catalog, shell, { id: 'web_search' }];
  const first = {
    ...builtins, configs: [...builtins.configs, { name: 'execute', permissionPolicy: { type: 'always_ask' } }],
  };
  const file = { name: read, enabled: true, extra: 'keep' };
  const alias = { name: 'shell', permissionPolicy: { type: 'deny', note: 'keep' } };
  const second = { type: 'agent_toolset', mcpServerName: 'other', metadata: { owner: 'tools' }, configs: [file, alias] };
  const definition = { ...legacy, tools: [first, mcp, second] };
  const patches = serveDefinition(definition);
  const agent = await getAgent('a');
  const active = await fetchConfiguredActive('a', ordinary);
  expect(active.warnings).toBeUndefined();
  expect(active.tools).toContainEqual(expect.objectContaining({ name: 'bash', policy: 'deny' }));
  expect(active.tools).toContainEqual(expect.objectContaining({ name: read, policy: 'always_allow' }));
  expect(active.tools).toContainEqual(expect.objectContaining({ name: 'web_search', policy: 'always_ask' }));
  expect(active.tools.map(t => t.name)).not.toContain(write);

  const enabled = computeEnabledBuiltins(ordinary, agent.tools);
  enabled.delete(read);
  enabled.add(write);
  const policies = new Map([['read', 'deny'], ['bash', 'always_allow']] as const);
  const saved = await saveBuiltinToolConfig('a', ordinary, enabled, policies, agent);
  const updatedFirst = {
    ...first, configs: [{ ...first.configs[0], permissionPolicy: { type: 'deny' } }, ...first.configs.slice(1)],
  };
  const updatedSecond = {
    ...second, configs: [
      { ...file, enabled: false }, { ...alias, permissionPolicy: { ...alias.permissionPolicy, type: 'always_allow' } },
      { name: write, enabled: true },
    ],
  };
  expect(patches).toEqual([{ ...definition, tools: [updatedFirst, mcp, updatedSecond] }]);
  expect(await saveBuiltinToolConfig('a', ordinary, enabled, policies, saved)).toBe(saved);
  const disabled = await disableConfiguredTool('a', { name: 'bash', source: 'built-in' }, saved, ordinary);
  expect(disabled.tools).toEqual([updatedFirst, mcp, {
    ...updatedSecond, configs: [updatedSecond.configs[0], { ...updatedSecond.configs[1], enabled: false }, updatedSecond.configs[2]],
  }]);
  expect(patches).toHaveLength(2);
});

it('reapplies the same new Durable opt-in without duplicating its name', () => {
  const groups = [builtins, mcp, { type: 'agent_toolset', mcpServerName: 'second' }];
  const updates = builtinConfigChanges([catalog[2]], groups, new Set([read]), new Map());
  const saved = patchBuiltinConfigs(groups, updates);
  expect(saved).toEqual([builtins, mcp, { ...groups[2], configs: [{ name: read, enabled: true }] }]);
  expect(patchBuiltinConfigs(saved, updates)).toEqual(saved);
});

it('merges tool edits into a binding with null overrides', async () => {
  const binding = { ...legacy.workspaceBinding, overrides: null };
  const patches = serveDefinition({ ...legacy, workspaceBinding: binding });
  const agent = await getAgent('a');
  expect(agent.workspaceBinding).toEqual({ ...binding, overrides: [] });
  const saved = await updateAgent('a', { name: agent.name, defaultVaultIds: ['connected'] }, agent);
  expect(patches[0].workspaceBinding).toEqual({ ...binding, overrides: [] });
  await disableConfiguredTool('a', { name: 'read', source: 'built-in' }, saved, catalog);
  expect(patches[1].workspaceBinding).toEqual({ ...binding, overrides: ['tools'] });
});

it.each(['bash', 'execute', 'shell'])('retains the original %s name when editing a single group', async name => {
  const shell = [{ id: 'bash', harnessName: 'execute' }];
  const group = { type: 'agent_toolset', configs: [{ name, permissionPolicy: { type: 'deny' } }] };
  const patches = serveDefinition({ name: 'Agent', version: 1, tools: [group] });
  expect((await fetchConfiguredActive('a', shell)).tools).toContainEqual(expect.objectContaining({ name: 'bash', policy: 'deny' }));
  await saveBuiltinToolConfig('a', shell, undefined, new Map([['bash', 'always_ask']]));
  expect(patches[0].tools).toEqual([{ ...group, configs: [{ name, permissionPolicy: { type: 'always_ask' } }] }]);
});

it('honors accumulated disables and the last default when re-enabling ordinary tools', async () => {
  const first = { type: 'agent_toolset', configs: [
    { name: 'read_file', enabled: false }, { name: 'write_file', permissionPolicy: { type: 'always_ask' } },
  ] };
  const second = { type: 'agent_toolset', mcpServerName: 'second', defaultConfig: { enabled: false }, configs: [
    { name: 'read', enabled: true, permissionPolicy: { type: 'deny' } },
  ] };
  const patches = serveDefinition({ name: 'Agent', version: 1, tools: [first, mcp, second] });
  const agent = await getAgent('a');
  expect([...computeEnabledBuiltins(catalog, agent.tools)]).toEqual([]);
  const on = new Set(['read', 'write']);
  const saved = await saveBuiltinToolConfig('a', catalog, on, new Map(), agent);
  expect(patches[0].tools).toEqual([
    { ...first, configs: [{ name: 'read_file', enabled: true }, first.configs[1]] }, mcp,
    { ...second, configs: [...second.configs, { ...first.configs[1], enabled: true }] },
  ]);
  expect(computeEnabledBuiltins(catalog, saved.tools)).toEqual(on);
  expect(computeToolPolicies(catalog, saved.tools).get('read')).toBe('deny');
  expect(await saveBuiltinToolConfig('a', catalog, on, new Map(), saved)).toBe(saved);
  expect(patches).toHaveLength(1);
});
