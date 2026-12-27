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

import { test, expect, type Page, type Route } from '@playwright/test';
import { workspaceFile } from './workspace-file-fixture';
import type { AgentToolset } from '../src/api/agents';

const multiagent = { type: 'multiagent', agents: [{ type: 'agent', id: 'reviewer', version: 4 }] };

async function fixture(page: Page, kind = 'hosted-runtime', edit = true, linked = true, overrides: string[] | null = [], tools: AgentToolset[] = []) {
  const token = `test.${Buffer.from(JSON.stringify({ sub: 'alice', username: 'alice', roles: ['user'] })).toString('base64url')}.test`;
  await page.addInitScript(t => localStorage.setItem('managed_agents_token', t), token);
  const catalog = { id: 'worker', agentKey: 'worker', displayName: 'Review agent', tenant: 'default', namespace: 'personal', ownerRef: 'alice', ownerType: 'user', status: 'active', version: 1 };
  const bindings = [{ id: 'binding', agentId: 'worker', kind, enabled: true, priority: 100, configuration: {} }];
  let definition: Record<string, any> = { id: 'worker', name: 'Review agent', version: 1, tools, multiagent, mcpServers: [], skills: [{ name: 'review' }], workspaceId: 'pack', workspaceBinding: { version: 1, digest: 'old', overrides: [], instructions: 'Be concise' }, definitionDigest: 'agent-digest', system: 'Published one\nBe concise' };
  if (!linked) { definition.workspaceId = ''; definition.workspaceBinding = null; }
  else definition.workspaceBinding.overrides = overrides;
  let draft = 'Private draft';
  const fileWrites: string[] = [];
  const saves: any[] = [], errors: string[] = [];
  page.on('pageerror', e => { errors.push(e.message); console.error(e.message); });
  await page.route('**/api/**', async route => {
    const req = route.request(), path = new URL(req.url()).pathname;
    if (!path.startsWith('/api/')) return route.continue();
    const json = (body: unknown) => route.fulfill({ contentType: 'application/json', body: JSON.stringify(body) });
    if (path === '/api/auth/dev-session') return route.fulfill({ status: 404 });
    if (path === '/api/auth/me') return json({ userId: 'alice', username: 'alice', roles: ['user'] });
    if (path === '/api/v1/me/scope') return json({ tenant: 'default', namespace: 'personal', mode: 'multi', selectorVisible: true, namespaces: [{ tenant: 'default', name: 'personal', displayName: 'Personal', kind: 'personal', owner: 'alice', roles: edit ? ['admin', 'developer', 'member'] : ['member'] }] });
    if (path === '/api/v1/me/preferences') return json({ preferences: {} });
    if (path === '/api/v1/agents/worker') return json({ agent: catalog });
    if (path.endsWith('/tools/catalog/builtins')) return json([
      { id: 'web_search', description: 'Search the web' },
      { id: 'workspace_read_file', requiresExplicitEnable: true },
      { id: 'workspace_write_file', requiresExplicitEnable: true },
    ]);
    if (path.endsWith('/tools/catalog/mcp-servers')) return json([]);
    if (path.endsWith('/bindings')) return json({ items: bindings });
    if (path.endsWith('/definition')) {
      if (req.method() === 'PATCH') {
        const patch = req.postDataJSON();
        if (patch.version !== definition.version) return route.fulfill({ status: 409, json: { error: 'Version conflict' } });
        saves.push(patch);
        definition = { id: 'worker', ...patch, version: definition.version + 1 };
      }
      return json({ agent: catalog, definition });
    }
    if (path.endsWith('/workspace-capabilities')) return json({ bindings: [{ bindingId: 'binding', kind, runtime: kind === 'hosted-runtime' ? 'Codex' : 'External application', status: kind === 'hosted-runtime' ? 'provider-adapted' : 'application-managed', capabilities: [{ name: 'instructions', mode: 'native', requested: true, supported: true }, { name: 'subagents', mode: 'unsupported', requested: true, supported: false }] }], applications: [] });
    if (path.startsWith('/api/v1/agents/worker/versions/')) return json({ version: { version: definition.version, snapshot: { definitionFiles: { 'AGENTS.md': !definition.workspaceBinding && definition.version > 1 ? draft : (!definition.workspaceBinding || definition.workspaceBinding.version === 1) ? 'Published one' : 'Published two', 'skills/review/SKILL.md': 'Review skill' } } } });
    if (path === '/api/agents/worker/workspace/files') return json([{ name: 'AGENTS.md', path: 'AGENTS.md', type: 'file' }]);
    if (path === '/api/agents/worker/workspace/file') {
      if (req.method() === 'PUT') { draft = req.postDataJSON().content; fileWrites.push(draft); return json({}); }
      return route.fulfill({ contentType: 'text/plain', body: draft });
    }
    if (path === '/api/workspaces') return json([{ id: 'pack', name: 'Review pack' }]);
    if (path === '/api/workspaces/pack/revisions') return json({ items: [2, 1].map(version => ({ version, digest: `digest-${version}`, skills: [{ name: 'review' }], files: { 'AGENTS.md': 'Draft must never appear here' } })) });
    if (path.endsWith('/overview')) return json({ readiness: { state: 'ready' }, instances: { healthy: 1 }, usage: {} });
    return json({ items: [], instances: [], events: [], summary: {} });
  });
  return { saves, errors, fileWrites };
}

test('Hosted Agent pins published files and explicitly updates revision and skill selection', async ({ page }, testInfo) => {
  const state = await fixture(page);
  await page.goto('/agent-center/agents/worker/definition/workspace?tenant=default&namespace=personal');
  await expect(page.getByRole('heading', { name: 'Workspace definition', exact: true })).toBeVisible();
  await expect(page.getByText('Published one', { exact: true })).toBeVisible();
  await expect(page.getByText('Draft must never appear here', { exact: true })).toHaveCount(0);
  await expect(page.getByText('Requires a compatible runtime before execution.')).toBeVisible();
  await page.getByLabel('Workspace revision', { exact: true }).selectOption('2');
  await page.getByLabel('Enabled skills', { exact: true }).check();
  await page.getByLabel('review', { exact: true }).uncheck();
  await page.getByRole('button', { name: 'Save definition binding' }).click();
  await expect.poll(() => state.saves.length).toBe(1);
  expect(state.saves[0].workspaceBinding).toMatchObject({ version: 2, overrides: ['skills'], instructions: 'Be concise' });
  expect(state.saves[0].skills).toEqual([]);
  await expect(page.getByText('Published two', { exact: true })).toBeVisible();
  await page.screenshot({ path: testInfo.outputPath('managed-agents-workspace-definition.png'), fullPage: true });
  expect(state.errors).toEqual([]);
});

test('Managed file tools require independent opt-ins in the Agent definition', async ({ page }) => {
  const state = await fixture(page, 'managed', true, false);
  await page.goto('/agent-center/agents/worker/definition/tools?tenant=default&namespace=personal');
  await page.getByRole('button', { name: '+ Add / configure' }).click();
  const dialog = page.getByRole('dialog', { name: 'Configure tools' });
  const read = dialog.getByRole('checkbox', { name: /workspace_read_file/ });
  const write = dialog.getByRole('checkbox', { name: /workspace_write_file/ });
  await expect(read).not.toBeChecked();
  await expect(write).not.toBeChecked();
  const save = dialog.getByRole('button', { name: 'Save' });
  await read.check();
  await read.uncheck();
  await expect(save).toBeDisabled();
  await read.check();
  await save.click();
  await expect.poll(() => state.saves.length).toBe(1);
  expect(state.saves[0].tools[0].configs).toEqual([
    { name: 'workspace_read_file', enabled: true },
  ]);
  await read.uncheck();
  await write.check();
  await dialog.getByRole('button', { name: 'Save' }).click();
  await expect.poll(() => state.saves.length).toBe(2);
  expect(state.saves[1].tools[0].configs).toEqual([
    { name: 'workspace_read_file', enabled: false },
    { name: 'workspace_write_file', enabled: true },
  ]);
  expect(state.saves.map(s => s.version)).toEqual([1, 2]);
  expect(state.saves.map(s => s.multiagent)).toEqual([multiagent, multiagent]);
  await dialog.getByRole('button', { name: 'Close', exact: true }).click();
  await page.getByRole('combobox', { name: 'Permission for workspace_write_file' }).selectOption('deny');
  await expect(page.getByText('Denied', { exact: true })).toBeVisible();
  expect(state.saves[2].version).toBe(3);
  const row = page.getByText('workspace_write_file', { exact: true }).locator('../..');
  await row.getByRole('button', { name: 'Disable' }).click();
  await expect(page.getByText('workspace_write_file', { exact: true })).toHaveCount(0);
  expect(state.saves[3]).toMatchObject({ version: 4, multiagent });
  expect(state.saves[3].tools[0].configs).toEqual([
    { name: 'workspace_read_file', enabled: false },
    { name: 'workspace_write_file', enabled: false, permissionPolicy: { type: 'deny' } },
  ]);
  expect(state.errors).toEqual([]);
});

test('Agent Tools edits the effective shell alias and Durable grant in the second group', async ({ page }) => {
  const first = { type: 'agent_toolset', defaultConfig: { permissionPolicy: { type: 'always_ask' } },
    configs: [{ name: 'execute', permissionPolicy: { type: 'always_allow' } }] };
  const shell = { name: 'shell', permissionPolicy: { type: 'deny' } };
  const read = { name: 'workspace_read_file', enabled: true, description: 'keep' };
  const second = { type: 'agent_toolset', mcpServerName: 'extra', configs: [shell, read] };
  const state = await fixture(page, 'managed', true, false, [], [first, second]);
  await page.route('**/tools/catalog/builtins', route => route.fulfill({ json: [
    { id: 'bash', harnessName: 'execute' }, { id: 'workspace_read_file', requiresExplicitEnable: true },
  ] }));
  await page.goto('/agent-center/agents/worker/definition/tools?tenant=default&namespace=personal');
  const policy = page.getByRole('combobox', { name: 'Permission for bash' });
  await expect(policy).toHaveValue('deny');
  await expect(page.getByText('Denied', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: '+ Add / configure' }).click();
  const dialog = page.getByRole('dialog', { name: 'Configure tools' });
  await expect(dialog.getByRole('combobox', { name: 'Permission for bash' })).toHaveValue('deny');
  const toggle = dialog.getByRole('checkbox', { name: 'workspace_read_file' });
  await expect(toggle).toBeChecked();
  await toggle.uncheck();
  await dialog.getByRole('button', { name: 'Save', exact: true }).click();
  const off = { ...read, enabled: false };
  await expect.poll(() => state.saves.map(s => s.tools)).toEqual([[first, { ...second, configs: [shell, off] }]]);
  await dialog.getByRole('button', { name: 'Close' }).click();
  await expect(page.getByText('workspace_read_file', { exact: true })).toHaveCount(0);

  await policy.selectOption('always_ask');
  const ask = { ...shell, permissionPolicy: { type: 'always_ask' } };
  await expect.poll(() => state.saves[1]?.tools).toEqual([first, { ...second, configs: [ask, off] }]);
  await page.reload();
  await expect(policy).toHaveValue('always_ask');
  await page.getByRole('button', { name: 'Disable', exact: true }).click();
  await expect.poll(() => state.saves[2]?.tools).toEqual([first, { ...second, configs: [{ ...ask, enabled: false }, off] }]);
  await expect(policy).toHaveCount(0);
  expect(state.errors).toEqual([]);
});

test('null overrides inherit tools until the workspace binding enables local edits', async ({ page }) => {
  const state = await fixture(page, 'managed', true, true, null);
  const definition = '/agent-center/agents/worker/definition/';
  const scope = '?tenant=default&namespace=personal';
  await page.goto(definition + 'tools' + scope);
  await expect(page.getByRole('link', { name: 'Edit in Workspace →' })).toBeVisible();
  const configure = page.getByRole('button', { name: '+ Add / configure' });
  await expect(configure).toHaveCount(0);
  await expect(page.getByRole('button', { name: 'Add connection' })).toHaveCount(0);
  expect(state.saves).toEqual([]);

  await page.goto(definition + 'workspace' + scope);
  const override = page.getByRole('checkbox', { name: 'Tools', exact: true });
  await expect(override).not.toBeChecked();
  await override.check();
  await page.getByRole('button', { name: 'Save definition binding' }).click();
  await expect.poll(() => state.saves[0]?.workspaceBinding.overrides).toEqual(['tools']);
  await page.goto(definition + 'tools' + scope);
  await configure.click();
  const dialog = page.getByRole('dialog', { name: 'Configure tools' });
  await dialog.getByRole('checkbox', { name: /web_search/ }).uncheck();
  await dialog.getByRole('button', { name: 'Save', exact: true }).click();
  await expect.poll(() => state.saves[1]?.tools).toEqual([{ type: 'agent_toolset', configs: [{ name: 'web_search', enabled: false }] }]);
  expect(state.saves[1].workspaceBinding.overrides).toEqual(['tools']);
  expect(state.errors).toEqual([]);
});

test('duplicate historical groups show a repair action without rewriting the definition', async ({ page }) => {
  const state = await fixture(page, 'managed', true, false, [], [
    { type: 'agent_toolset', configs: [{ name: 'workspace_read_file', enabled: true }] },
    { type: 'agent_toolset', defaultConfig: { enabled: false } },
  ]);
  await page.goto('/agent-center/agents/worker/definition/tools?tenant=default&namespace=personal');
  await expect(page.getByRole('alert').filter({ hasText: 'Repair the duplicate groups' })).toBeVisible();
  await expect(page.getByRole('button', { name: '+ Add / configure' })).toBeDisabled();
  await expect(page.getByRole('button', { name: 'Disable', exact: true })).toHaveCount(0);
  expect(state.saves).toEqual([]);
});

test('read-only tools show the effective Deny policy', async ({ page }) => {
  await fixture(page, 'managed', false, false, [], [
    { type: 'agent_toolset', defaultConfig: { permissionPolicy: { type: 'deny' } } },
  ]);
  await page.goto('/agent-center/agents/worker/definition/tools?tenant=default&namespace=personal');
  await expect(page.getByText('Denied', { exact: true })).toBeVisible();
  await expect(page.getByRole('combobox', { name: 'Permission for web_search' })).toHaveCount(0);
});

test('Agent resource editor uses catalog metadata and the opened workspace draft version', async ({ page }) => {
  const state = await fixture(page, 'managed', true, false);
  const configs = [{ name: 'sandbox_stat', permissionPolicy: { type: 'deny' } }];
  const mcp = { type: 'mcp_toolset', mcpServerName: 'docs' };
  const mcpServers = [{ name: 'docs', url: 'https://docs.example.test/mcp' }];
  const draft = { type: 'agent_toolset', defaultConfig: { enabled: true }, configs };
  let tools: AgentToolset[] = [mcp, draft];
  let version = 8;
  const writes: unknown[] = [];
  await page.route('**/api/toolsets/builtin', route => route.fulfill({ json: [
    { id: 'stat', harnessName: 'sandbox_stat', group: 'filesystem' },
    { id: 'new_workspace_tool', requiresExplicitEnable: true, group: 'workspace', description: 'Read files' },
    { id: 'memory_only', group: 'memory' },
  ] }));
  await page.route('**/api/workspaces/pack/files', route => route.fulfill({ json: { files: [] } }));
  await page.route('**/api/workspaces/pack/tools', route => {
    if (route.request().method() === 'PUT') {
      const body = route.request().postDataJSON();
      writes.push(body);
      if (body.expectedVersion !== version) return route.fulfill({ status: 409, json: { error: 'Workspace draft changed' } });
      tools = body.tools;
      version++;
    }
    return route.fulfill({ json: { tools, mcpServers, version } });
  });
  await page.goto('/agent-center/agents/worker/definition/tools?tenant=default&namespace=personal');
  await page.getByRole('button', { name: 'Edit workspace & memory' }).click();
  const dialog = page.getByRole('dialog', { name: '工作区与记忆' });
  const summary = dialog.getByText('沙箱与 Durable 工作区文件权限', { exact: true });
  await summary.click();
  const stat = dialog.getByRole('checkbox', { name: 'stat', exact: true });
  const optIn = dialog.getByRole('checkbox', { name: 'new_workspace_tool', exact: true });
  const save = dialog.getByRole('button', { name: '保存工具权限' });
  await expect(stat).toBeChecked();
  await expect(dialog.getByRole('combobox', { name: 'stat 权限' })).toHaveValue('deny');
  await expect(optIn).not.toBeChecked();
  await expect(optIn).toHaveAccessibleDescription('Managed（已保存） · 不可用（需要显式启用） Read files');
  await expect(dialog.getByText('memory_only')).toHaveCount(0);
  await stat.uncheck();
  await stat.check();
  await expect(save).toBeDisabled();
  await optIn.check();
  await save.click();
  await expect(dialog.getByText('工具权限已保存到草稿')).toBeVisible();
  const expected = [mcp, { ...draft, configs: [...configs, { name: 'new_workspace_tool', enabled: true }] }];
  expect(writes).toEqual([{ tools: expected, mcpServers, expectedVersion: 8 }]);
  await summary.click();
  await expect(optIn).toBeChecked();
  await expect(optIn).toHaveAccessibleDescription('Managed（已保存） · 可用 Read files');
  await expect(save).toBeDisabled();
  version++; // Another editor advances the draft after the form opens.
  await stat.uncheck();
  await save.click();
  await expect(dialog.getByRole('alert')).toContainText('Workspace draft changed');
  expect(writes[1]).toMatchObject({ expectedVersion: 9 });
  expect(tools).toEqual(expected);
  expect(state.saves).toHaveLength(0);
  expect(state.errors).toEqual([]);
});

for (const entry of [
  { name: 'local definition', linked: false, edit: true, overrides: [], editable: true },
  { name: 'inherited definition', linked: true, edit: true, overrides: [], editable: false },
  { name: 'tools override', linked: true, edit: true, overrides: ['tools'], editable: true },
  { name: 'read-only member', linked: true, edit: false, overrides: ['tools'], editable: false },
]) {
  test(`tool configuration respects ${entry.name}`, async ({ page }) => {
    const state = await fixture(page, 'hosted-runtime', entry.edit, entry.linked, entry.overrides);
    await page.goto('/agent-center/agents/worker/definition/tools?tenant=default&namespace=personal');
    const configure = page.getByRole('button', { name: '+ Add / configure', exact: true });
    if (!entry.editable) {
      await expect(configure).toHaveCount(0);
      await expect(page.getByRole('button', { name: 'Disable', exact: true })).toHaveCount(0);
    } else {
      await configure.click();
      const dialog = page.getByRole('dialog', { name: 'Configure tools' });
      await expect(dialog).toBeVisible();
      if (entry.linked) await expect(dialog.getByRole('button', { name: 'MCP servers', exact: true })).toHaveCount(0);
      await dialog.getByRole('checkbox').first().uncheck();
      await dialog.getByRole('button', { name: /Save/ }).click();
      await expect.poll(() => state.saves.length).toBe(1);
      expect(state.saves[0].tools[0].configs).toContainEqual(expect.objectContaining({ name: 'web_search', enabled: false }));
      await dialog.getByRole('button', { name: 'Close', exact: true }).click();
      await expect(dialog).toHaveCount(0);
    }
    if (entry.linked) await expect(page.getByRole('link', { name: 'Edit in Workspace →' })).toHaveAttribute('href', /namespace=personal/);
    expect(state.errors).toEqual([]);
  });
}

test('External member sees compatibility and fixed definition without edit controls', async ({ page }) => {
  const state = await fixture(page, 'external-application', false);
  await page.goto('/agent-center/agents/worker/definition/workspace?tenant=default&namespace=personal');
  await expect(page.getByText('External applications must explicitly enable', { exact: false })).toBeVisible();
  await expect(page.getByLabel('Definition workspace')).toBeDisabled();
  await expect(page.getByRole('button', { name: 'Save definition binding' })).toHaveCount(0);
  await expect(page.getByText('Published one', { exact: true })).toBeVisible();
  expect(state.errors).toEqual([]);
});


test('Private file edits stay draft until explicitly published', async ({ page }) => {
  const state = await fixture(page, 'managed', true, false);
  await page.goto('/agent-center/agents/worker/definition/workspace?tenant=default&namespace=personal');
  await page.getByRole('button', { name: 'Private definition draft' }).click();
  await page.getByText('AGENTS.md', { exact: true }).click();
  await expect(page.getByLabel('Definition file content')).toHaveValue('Private draft');
  await page.getByLabel('Definition file content').fill('Edited private draft');
  await page.getByRole('button', { name: 'Save draft', exact: true }).click();
  await expect.poll(() => state.fileWrites).toEqual(['Edited private draft']);
  expect(state.saves).toHaveLength(0);
  await page.getByRole('button', { name: 'Publish private files' }).click();
  await expect.poll(() => state.saves.length).toBe(1);
  await expect(page.locator('pre').filter({ hasText: 'Edited private draft' })).toBeVisible();
  expect(state.errors).toEqual([]);
});

async function openResourceEditor(page: Page, files: string[] = []) {
  await page.route('**/api/toolsets/builtin', route => route.fulfill({ json: [] }));
  await page.route('**/api/workspaces/pack/files', route => route.fulfill({ json: { files } }));
  await page.goto('/agent-center/agents/worker/definition/tools?tenant=default&namespace=personal');
  await page.getByRole('button', { name: 'Edit workspace & memory' }).click();
  return page.getByRole('dialog', { name: '工作区与记忆' });
}

test('published workspace history loads on expansion and refreshes for the next selection', async ({ page }) => {
  const { saves } = await fixture(page, 'managed');
  let version = 2;
  const reads: number[] = [];
  await page.route('**/api/workspaces/pack/revisions', route => {
    reads.push(version);
    return route.fulfill({ json: { items: [{ version, createdAt: '2026-01-01T00:00:00Z' }] } });
  });
  const dialog = await openResourceEditor(page);
  const history = dialog.locator('details').filter({ has: page.locator('summary', { hasText: '已发布版本' }) });
  const summary = history.locator('summary');
  await expect(dialog.getByLabel('文件路径')).toBeVisible();
  await expect(history).toHaveJSProperty('open', false);
  expect(reads).toEqual([]);

  await summary.click();
  await expect(history.getByText(/v2 ·/)).toBeVisible();
  await summary.click();
  await summary.click();
  await expect(history.getByText(/v2 ·/)).toBeVisible();
  expect(reads).toEqual([2]);

  await summary.click();
  version = 3;
  await Promise.all([
    page.waitForResponse(response => new URL(response.url()).pathname === '/api/workspaces/pack/files'),
    dialog.getByRole('button', { name: '刷新设置' }).click(),
  ]);
  await expect(history).toHaveJSProperty('open', false);
  expect(reads).toEqual([2]);
  await summary.click();
  await expect(history.getByText(/v3 ·/)).toBeVisible();
  expect(reads).toEqual([2, 3]);
  await history.getByRole('button', { name: '应用此版本' }).click();
  await expect.poll(() => saves.map(s => s.workspaceBinding.version)).toEqual([3]);
});

test('resource MCP form saves and removes only against the opened tools version', async ({ page }) => {
  const state = await fixture(page, 'managed');
  const builtin = { type: 'agent_toolset', configs: [{ name: 'workspace_read_file', enabled: true }] };
  const group = { type: 'mcp_toolset', mcpServerName: 'docs', configs: [{ name: 'search', enabled: false }] };
  const server = { name: 'docs', url: 'https://docs.example.test/mcp', transport: 'sse', headers: { 'X-Project': 'review' } };
  const other = { name: 'other', url: 'https://other.example.test/mcp' };
  let draft = { version: 5, tools: [group, builtin], mcpServers: [server, other] };
  const writes: any[] = [];
  await page.route('**/api/workspaces/pack/tools', route => {
    if (route.request().method() === 'PUT') {
      const body = route.request().postDataJSON();
      writes.push(body);
      if (body.expectedVersion !== draft.version) return route.fulfill({ status: 409, json: { error: 'Workspace draft changed' } });
      draft = { version: draft.version + 1, tools: body.tools, mcpServers: body.mcpServers };
    }
    return route.fulfill({ json: draft });
  });
  const dialog = await openResourceEditor(page);
  await dialog.getByRole('button', { name: 'MCP', exact: true }).click();
  const select = dialog.getByLabel('MCP 服务');
  await select.selectOption('docs');
  const url = dialog.getByLabel('服务地址');
  const edited = 'https://edited.example.test/mcp';
  await url.fill(edited);
  draft = { ...draft, version: 6, mcpServers: [server, { ...other, url: 'https://concurrent.example.test/mcp' }] };
  await dialog.getByRole('button', { name: '保存草稿' }).click();
  await expect(dialog.getByRole('alert')).toContainText('Workspace draft changed');
  await expect(url).toHaveValue(edited);
  page.once('dialog', d => d.accept());
  await dialog.getByRole('button', { name: '移除服务' }).click();
  await expect.poll(() => writes.map(w => w.expectedVersion)).toEqual([5, 5]);
  expect(draft.mcpServers[0]).toEqual(server);

  await dialog.getByRole('button', { name: '刷新设置' }).click();
  await select.selectOption('docs');
  await url.fill(edited);
  await dialog.getByRole('button', { name: '保存草稿' }).click();
  await expect(dialog.getByRole('status')).toContainText('MCP 配置已保存');
  expect(writes[2]).toEqual({
    expectedVersion: 6,
    tools: [{ ...group, defaultConfig: { enabled: true, permissionPolicy: { type: 'always_ask' } } }, builtin],
    mcpServers: [{ ...server, url: edited }, { ...other, url: 'https://concurrent.example.test/mcp' }],
  });
  expect(state.saves).toEqual([]);
  expect(state.errors).toEqual([]);
});

test('a new child draft restores its editable name when returning to the tab', async ({ page }) => {
  await fixture(page, 'managed');
  await page.route('**/api/workspaces/pack/subagents', route => route.fulfill({ json: [] }));
  const name = 'weekly-review';
  const markdown = 'Weekly draft';
  const writes: unknown[] = [];
  await page.route('**/api/workspaces/pack/subagents/' + name, route => {
    writes.push(route.request().postDataJSON());
    return route.fulfill({ json: { name, markdown, revision: 'v1' } });
  });
  const dialog = await openResourceEditor(page);
  const childTab = dialog.getByRole('button', { name: '子 Agent', exact: true });
  await childTab.click();
  const nameField = dialog.getByLabel('子 Agent 名称');
  const definition = dialog.getByLabel('子 Agent 定义');
  await nameField.fill(name);
  await definition.fill(markdown);
  await dialog.getByRole('button', { name: '工作区', exact: true }).click();
  await childTab.click();
  await expect(nameField).toHaveValue(name);
  await expect(nameField).toBeEditable();
  const backup = dialog.getByLabel('未保存的草稿 · subagents/' + name + '.md');
  await expect(backup).toHaveValue(markdown);
  await definition.fill(await backup.inputValue());
  await dialog.getByRole('button', { name: '保存子 Agent' }).click();
  await expect(dialog.getByRole('status')).toHaveText('子 Agent 草稿已保存');
  expect(writes).toEqual([{ markdown, createOnly: true }]);
});

test('resource child editors preserve raw Markdown and reject conflicting saves and deletes', async ({ page }) => {
  const state = await fixture(page, 'managed');
  const header = '---\r\n# keep the comment\r\nx-custom: "01"\r\ntools: []\r\n---\r\n\r\n';
  let child = { name: 'review', revision: 'v1', markdown: header + 'Initial body.\r\n' };
  const writes: any[] = [];
  const file = 'subagents/review.md';
  await page.route('**/api/workspaces/pack/tools', route => route.fulfill({ json: { version: 1, tools: [], mcpServers: [] } }));
  await page.route('**/api/workspaces/pack/subagents', route => route.fulfill({ json: [child] }));
  await page.route(url => url.pathname === '/api/workspaces/pack/file' && url.searchParams.get('path') === file,
    route => route.fulfill({ json: { path: file, content: child.markdown, revision: child.revision } }));
  await page.route('**/api/workspaces/pack/subagents/review*', route => {
    const req = route.request();
    const body = req.method() === 'DELETE'
      ? { deleteRevision: new URL(req.url()).searchParams.get('expectedRevision') }
      : req.postDataJSON();
    writes.push(body);
    if (body.createOnly || (body.expectedRevision ?? body.deleteRevision) !== child.revision)
      return route.fulfill({ status: 409, json: { error: 'Child changed' } });
    child = { ...child, markdown: body.markdown, revision: 'v3' };
    return route.fulfill({ json: child });
  });
  const dialog = await openResourceEditor(page, [file]);
  await dialog.getByRole('button', { name: '子 Agent', exact: true }).click();
  const save = dialog.getByRole('button', { name: '保存子 Agent' });
  const definition = dialog.getByLabel('子 Agent 定义');
  await dialog.getByLabel('子 Agent 名称').fill('review');
  await definition.fill('New draft');
  await save.click();
  await expect(dialog.getByRole('alert')).toContainText('Child changed');
  expect(writes[0]).toEqual({ createOnly: true, markdown: 'New draft' });

  await dialog.getByRole('combobox', { name: '子 Agent' }).selectOption('review');
  await expect(definition).toHaveValue(child.markdown.replaceAll('\r\n', '\n'));
  const edited = header + 'Edited body.\r\n';
  await definition.fill(edited);
  child = { ...child, revision: 'v2', markdown: header + 'Concurrent edit.\r\n' };
  await save.click();
  await expect.poll(() => writes[1]).toEqual({ expectedRevision: 'v1', markdown: edited });
  await expect(dialog.getByRole('alert')).toContainText('Child changed');
  await expect(definition).toHaveValue(edited.replaceAll('\r\n', '\n'));
  page.once('dialog', d => d.accept());
  await dialog.getByRole('button', { name: '删除子 Agent' }).click();
  await expect.poll(() => writes[2]).toEqual({ deleteRevision: 'v1' });
  expect(child.markdown).toBe(header + 'Concurrent edit.\r\n');

  await dialog.getByRole('button', { name: '工作区', exact: true }).click();
  await dialog.getByLabel('工作区文件').selectOption(file);
  const text = dialog.getByLabel('文件内容');
  await expect(text).toHaveValue(child.markdown.replaceAll('\r\n', '\n'));
  await text.fill(edited);
  await dialog.getByRole('button', { name: '保存草稿' }).click();
  await expect(dialog.getByRole('status')).toContainText('已保存到工作区草稿');
  expect(writes[3]).toEqual({ expectedRevision: 'v2', markdown: edited });
  expect(child.markdown).toBe(edited);
  await dialog.getByLabel('工作区文件').selectOption(file);
  await expect(text).toHaveValue(edited.replaceAll('\r\n', '\n'));
  child = { ...child, revision: 'v4', markdown: header + 'Keep this edit.\r\n' };
  page.once('dialog', d => d.accept());
  await dialog.getByRole('button', { name: '移除', exact: true }).click();
  await expect(dialog.getByRole('alert')).toContainText('Child changed');
  expect(writes[4]).toEqual({ deleteRevision: 'v3' });
  expect(child.markdown).toBe(header + 'Keep this edit.\r\n');
  expect(state.saves).toEqual([]);
  expect(state.errors).toEqual([]);
});

const rawChildPath = 'subagents/review.md';
async function rawChildFixture(page: Page, tab: string, markdown: string) {
  const { errors } = await fixture(page, 'managed');
  const child = { name: 'review', revision: 'v1', markdown };
  const writes: { expectedRevision?: string; markdown: string }[] = [];
  await page.route('**/api/workspaces/pack/subagents', route => route.fulfill({ json: [child] }));
  await page.route(url => url.pathname === '/api/workspaces/pack/file' && url.searchParams.get('path') === rawChildPath,
    route => route.fulfill({ json: { path: rawChildPath, content: child.markdown, revision: child.revision } }));
  await page.route('**/api/workspaces/pack/subagents/review', route => {
    const body = route.request().postDataJSON();
    writes.push(body);
    if (body.expectedRevision !== child.revision)
      return route.fulfill({ status: 409, json: { error: 'Child changed' } });
    child.markdown = body.markdown;
    child.revision += '-saved';
    return route.fulfill({ json: child });
  });
  const dialog = await openResourceEditor(page, [rawChildPath]);
  const file = tab === '工作区';
  await dialog.getByRole('button', { name: tab, exact: true }).click();
  const select = dialog.getByRole('combobox', { name: file ? '工作区文件' : '子 Agent', exact: true });
  const open = () => select.selectOption(file ? rawChildPath : 'review');
  await open();
  const editor = dialog.getByLabel(file ? '文件内容' : '子 Agent 定义');
  await expect(editor).toHaveValue(markdown.replace(/\r\n?/g, '\n'));
  const save = dialog.getByRole('button', { name: file ? '保存草稿' : '保存子 Agent' });
  return { child, writes, dialog, editor, save, open, errors };
}

for (const tab of ['子 Agent', '工作区']) {
  test(`raw Markdown in ${tab} keeps the conflicting draft across refresh for manual merge`, async ({ page }) => {
    const { child, writes, dialog, editor, save, errors } = await rawChildFixture(page, tab, 'base\r\n');
    await editor.fill('我的更改\n');
    Object.assign(child, { revision: 'v2', markdown: '对方的更改\n' });
    await save.click();
    await expect(dialog.getByRole('alert')).toContainText('Child changed');
    await save.click();
    await expect.poll(() => writes).toEqual(Array(2).fill({ expectedRevision: 'v1', markdown: '我的更改\r\n' }));
    await expect(dialog.getByRole('alert')).toContainText('Child changed');
    await editor.fill('我的更改和补充\n');
    await dialog.getByRole('button', { name: '刷新设置' }).click();
    await expect(editor).toHaveValue('对方的更改\n');
    const backup = dialog.getByRole('textbox', { name: '冲突前的草稿 · ' + rawChildPath });
    await expect(backup).toHaveValue('我的更改和补充\n');
    await expect(backup).not.toBeEditable();
    expect(child.markdown).toBe('对方的更改\n');
    expect(writes).toHaveLength(2);

    await editor.fill(await editor.inputValue() + await backup.inputValue());
    await save.click();
    await expect(dialog.getByRole('status')).toContainText('已保存');
    expect(writes[2]).toEqual({ expectedRevision: 'v2', markdown: '对方的更改\n我的更改和补充\n' });
    expect(errors).toEqual([]);
  });

  test(`raw Markdown in ${tab} preserves untouched bytes during line insertion and deletion`, async ({ page }) => {
    const original = '相同\r\n相同\n---\r\nx-custom: "01"\n---\r\n\n末行';
    const { child, editor, save, open, dialog, errors } = await rawChildFixture(page, tab, original);
    await editor.press('Control+Home');
    await page.keyboard.insertText('相同\n');
    await editor.press('Control+End');
    await page.keyboard.insertText('！');
    await save.click();
    await expect(dialog.getByRole('status')).toContainText('已保存');
    expect(Buffer.from(child.markdown)).toEqual(Buffer.from('相同\r\n' + original + '！'));

    await open();
    await expect(editor).toHaveValue(child.markdown.replaceAll('\r\n', '\n'));
    await editor.press('Control+Home');
    await editor.press('Shift+ArrowDown');
    await editor.press('Backspace');
    await save.click();
    await expect.poll(() => child.revision).toBe('v1-saved-saved');
    expect(Buffer.from(child.markdown)).toEqual(Buffer.from(original + '！'));
    expect(errors).toEqual([]);
  });
}

test('both resource tabs keep distinct conflict backups for the same child until explicitly discarded', async ({ page }) => {
  const { child, writes, dialog, editor, save, errors } = await rawChildFixture(page, '子 Agent', 'base\n');
  const refresh = dialog.getByRole('button', { name: '刷新设置' });
  const backups = dialog.getByRole('textbox', { name: '冲突前的草稿 · ' + rawChildPath, exact: true });
  const first = '子 Agent 的草稿\n';
  const second = '工作区的草稿\n';

  async function conflictAndRefresh(text: typeof editor, button: typeof save, draft: string, revision: string) {
    const expectedRevision = child.revision;
    await expect(text).toHaveValue(child.markdown);
    await text.fill(draft);
    Object.assign(child, { revision, markdown: `服务端 ${revision}\n` });
    await button.click();
    await expect(dialog.getByRole('alert')).toContainText('Child changed');
    expect(writes.at(-1)).toEqual({ expectedRevision, markdown: draft });
    await refresh.click();
    await expect(text).toHaveValue(child.markdown);
  }

  await conflictAndRefresh(editor, save, first, 'v2');
  await expect(backups).toHaveValue(first);
  await dialog.getByRole('button', { name: '工作区', exact: true }).click();
  await dialog.getByLabel('工作区文件').selectOption(rawChildPath);
  const file = dialog.getByLabel('文件内容');
  const saveFile = dialog.getByRole('button', { name: '保存草稿' });
  for (const revision of ['v3', 'v4']) {
    await conflictAndRefresh(file, saveFile, second, revision);
    await expect(backups).toHaveCount(2);
  }

  const merged = child.markdown + second;
  await file.fill(merged);
  await saveFile.click();
  await expect(dialog.getByRole('status')).toContainText('已保存');
  expect(writes.at(-1)).toEqual({ expectedRevision: 'v4', markdown: merged });
  await expect(backups).toHaveCount(2);
  const values = await backups.evaluateAll(nodes => nodes.map(node => (node as HTMLTextAreaElement).value));
  expect([...values].sort()).toEqual([first, second].sort());
  const discard = dialog.getByRole('button', { name: '移除草稿副本', exact: true });
  await expect(discard).toHaveCount(2);
  await discard.nth(values.indexOf(first)).click();
  await expect(backups).toHaveCount(1);
  await expect(backups).toHaveValue(second);
  await expect(backups).not.toBeEditable();
  await expect(file).toHaveValue(merged);
  expect(writes).toHaveLength(4);
  expect(errors).toEqual([]);
});

const mixedFile = '相同\r\n相同\n---\rx-custom: "01"\n---\r\n\n末行';
const editedFile = '相同\r\n' + mixedFile + '！';

async function editMixedFile(page: Page, label: string) {
  const editor = page.getByRole('textbox', { name: label, exact: true });
  await expect(editor).toHaveValue(mixedFile.replace(/\r\n?/g, '\n'));
  await editor.press('Control+Home');
  await page.keyboard.insertText('相同\n');
  await editor.press('Control+End');
  await page.keyboard.insertText('！');
}

test('ordinary workspace file notes.md preserves mixed line endings on save', async ({ page }) => {
  const { errors } = await fixture(page, 'managed');
  const file = 'notes.md';
  const writes: unknown[] = [];
  await page.route('**/api/workspaces/pack/file?path=notes.md', route =>
    route.fulfill({ json: workspaceFile(file, mixedFile) }));
  await page.route('**/api/workspaces/pack/file', route => {
    if (route.request().method() !== 'PUT') return route.fallback();
    writes.push(route.request().postDataJSON());
    return route.fulfill({ json: { path: file, revision: workspaceFile(file, editedFile).revision } });
  });
  const dialog = await openResourceEditor(page, [file]);
  await dialog.getByLabel('工作区文件').selectOption(file);
  await editMixedFile(page, '文件内容');
  await dialog.getByRole('button', { name: '保存草稿' }).click();
  await expect(dialog.getByRole('status')).toContainText('已保存到工作区草稿');
  expect(writes).toEqual([{ path: file, content: editedFile, expectedRevision: workspaceFile(file, mixedFile).revision }]);
  expect(errors).toEqual([]);
});

test('private draft WorkspaceEditor preserves mixed line endings in subagents/review.md', async ({ page }) => {
  const { errors, saves } = await fixture(page, 'managed', true, false);
  await page.route('**/api/agents/worker/workspace/files?recursive=true', route => route.fulfill({ json: [
    { name: 'subagents', path: 'subagents', type: 'dir', children: [{ name: 'review.md', path: rawChildPath, type: 'file' }] },
  ] }));
  const writes: unknown[] = [];
  await page.route('**/api/agents/worker/workspace/file?path=' + encodeURIComponent(rawChildPath), route => {
    if (route.request().method() === 'GET') return route.fulfill({ contentType: 'text/plain', body: mixedFile });
    if (route.request().method() !== 'PUT') return route.fallback();
    writes.push(route.request().postDataJSON());
    return route.fulfill({ json: {} });
  });
  await page.goto('/agent-center/agents/worker/definition/workspace?tenant=default&namespace=personal');
  await page.getByRole('button', { name: 'Private definition draft' }).click();
  await page.getByTitle(rawChildPath, { exact: true }).click();
  await editMixedFile(page, 'Definition file content');
  await page.getByRole('button', { name: 'Save draft', exact: true }).click();
  await expect.poll(() => writes).toEqual([{ content: editedFile }]);
  expect(saves).toEqual([]);
  expect(errors).toEqual([]);
});

test('private file read failure cannot offer the previous file for saving', async ({ page }) => {
  const state = await fixture(page, 'managed', true, false);
  await page.route('**/workspace/files?recursive=true', route => route.fulfill({ json:
    ['one.md', 'two.md'].map(name => ({ name, path: name, type: 'file' })) }));
  let fail = true;
  await page.route('**/workspace/file?path=two.md', route => route.fulfill(fail ? { status: 500 } : { body: 'file two' }));
  await page.goto('/agent-center/agents/worker/definition/workspace?tenant=default&namespace=personal');
  await page.getByRole('button', { name: 'Private definition draft' }).click();
  await page.getByTitle('one.md').click();
  await expect(page.getByLabel('Definition file content')).toHaveValue('Private draft');
  await page.getByTitle('two.md').click();
  await expect(page.getByText('Failed to read file', { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Save draft', exact: true })).toBeDisabled();
  await expect(page.getByLabel('Definition file content')).toHaveCount(0);
  expect(state.fileWrites).toEqual([]);
  fail = false;
  await page.getByRole('button', { name: 'Reload file' }).click();
  await expect(page.getByLabel('Definition file content')).toHaveValue('file two');
});

async function workspacePageFixture(page: Page, kind = 'hosted-runtime') {
  await fixture(page, kind);
  await page.route('**/api/workspaces/pack/file?path=AGENTS.md', route => route.fulfill({ json: workspaceFile('AGENTS.md', 'Instructions') }));
  await page.route('**/resources/workspace/pack/access*', route => route.fulfill({ json: { decisions: [{ action: 'edit', allowed: true }] } }));
  await page.route('**/api/workspaces/pack', route => route.fulfill({ json: { id: 'pack', name: 'Review pack', version: 1 } }));
  await page.route('**/api/workspaces/pack/skills', route => route.fulfill({ json: ['first','second'].map(name => ({ name, dirName: name })) }));
  await page.route('**/api/marketplaces', route => route.fulfill({ json: [] }));
  await page.route('**/api/toolsets/*', route => route.fulfill({ json: [] }));
}

test('workspace skill save uses the selected file when an earlier read finishes last', async ({ page }) => {
  await workspacePageFixture(page);
  const first = Promise.withResolvers<void>();
  const writes: unknown[] = [];
  await page.route('**/api/workspaces/pack/skills/first', async route => {
    await first.promise;
    await route.fulfill({ json: { markdown: 'first text' } });
  });
  await page.route('**/api/workspaces/pack/skills/second', route => {
    if (route.request().method() === 'PUT') writes.push(route.request().postDataJSON());
    return route.fulfill({ json: { markdown: 'second text\r\n' } });
  });
  await page.goto('/agent-center/workspaces/pack?tab=skills&tenant=default&namespace=personal');
  const started = page.waitForRequest('**/skills/first');
  await page.getByRole('button', { name: /first Custom/ }).click();
  await started;
  await page.getByRole('button', { name: /second Custom/ }).click();
  const editor = page.locator('textarea');
  await expect(editor).toHaveValue('second text\n');
  await editor.fill('edited second\n');
  const late = page.waitForResponse('**/skills/first');
  first.resolve();
  await (await late).finished();
  await page.getByRole('button', { name: 'Save', exact: true }).click();
  await expect.poll(() => writes).toEqual([{ markdown: 'edited second\r\n' }]);
});

// Both pages use the same file. Legacy unconditional mutations succeed just as they do in Go.
function ordinaryFileRoutes(path: string, initial?: string) {
  let content = initial;
  const attempts: unknown[] = [];
  async function handle(route: Route) {
    const req = route.request(), query = new URL(req.url()).searchParams;
    const current = content === undefined ? undefined : workspaceFile(path, content);
    if (req.method() === 'GET') {
      expect(query.get('path')).toBe(path);
      return route.fulfill(current ? { json: current } : { status: 404, json: { error: 'file not found' } });
    }
    const deleting = req.method() === 'DELETE';
    const body = deleting ? Object.fromEntries(query) : req.postDataJSON();
    attempts.push(body);
    expect(body.path).toBe(path);
    if ((body.createOnly && current) ||
        (body.expectedRevision !== undefined && body.expectedRevision !== current?.revision)) {
      return route.fulfill({ status: 409, json: { error: 'File changed' } });
    }
    if (deleting) {
      content = undefined;
      return route.fulfill({ status: 204 });
    }
    expect(req.method()).toBe('PUT');
    content = body.content;
    const conditional = body.createOnly || body.expectedRevision !== undefined;
    return route.fulfill({ json: conditional ? { path, revision: workspaceFile(path, body.content).revision } : { path } });
  }
  return {
    install: (page: Page) => page.route(url => url.pathname === '/api/workspaces/pack/file', handle),
    attempts, get content() { return content; },
  };
}

test('ordinary workspace editors reject stale saves and deletes, retain drafts and reopen the current file', async ({ page, context }) => {
  const detail = await context.newPage();
  const path = 'AGENTS.md', initial = '说明  \r\n第二行\n', winner = '新版  \r\n第二行\n';
  const file = ordinaryFileRoutes(path, initial);
  await fixture(page, 'managed');
  await workspacePageFixture(detail);
  await file.install(page);
  await file.install(detail);
  const dialog = await openResourceEditor(page, [path]);
  await dialog.getByLabel('工作区文件').selectOption(path);
  const modalText = dialog.getByLabel('文件内容');
  await expect(modalText).toHaveValue('说明  \n第二行\n');
  await detail.goto('/agent-center/workspaces/pack?tab=agentsmd');
  const instructions = detail.locator('textarea').first(), save = detail.getByRole('button', { name: 'Save AGENTS.md' });
  await expect(instructions).toHaveValue('说明  \n第二行\n');
  await instructions.fill('我的草稿  \n第二行\n');
  await modalText.fill('新版  \n第二行\n');
  const modalSave = dialog.getByRole('button', { name: '保存草稿' });
  await modalSave.click();
  await expect(dialog.getByRole('status')).toContainText('已保存到工作区草稿');
  expect(file.content).toBe(winner);
  await dialog.getByLabel('工作区文件').selectOption(path);
  await expect(modalText).toHaveValue('新版  \n第二行\n');

  const response = detail.waitForResponse(r => r.request().method() === 'PUT');
  await save.click();
  expect((await response).status()).toBe(409);
  const originalRevision = workspaceFile(path, initial).revision;
  expect(file.attempts.slice(0, 2)).toEqual([
    { path, content: winner, expectedRevision: originalRevision },
    { path, content: '我的草稿  \r\n第二行\n', expectedRevision: originalRevision },
  ]);
  await expect(instructions).toHaveValue('我的草稿  \n第二行\n');
  expect(file.content).toBe(winner);
  await detail.getByRole('button', { name: 'Reload AGENTS.md' }).click();
  await expect(detail.getByLabel('Draft before reload')).toHaveValue('我的草稿  \n第二行\n');
  await expect(instructions).toHaveValue('新版  \n第二行\n');
  await instructions.fill('手工合并  \n第二行\n');
  await save.click();
  const merged = '手工合并  \r\n第二行\n';
  await expect.poll(() => file.content).toBe(merged);
  // The next save must use the receipt, even without an intervening read.
  await instructions.fill('最终版  \n第二行\n');
  await save.click();
  const latest = '最终版  \r\n第二行\n';
  await expect.poll(() => file.content).toBe(latest);
  expect(file.attempts[3]).toEqual({ path, expectedRevision: workspaceFile(path, merged).revision, content: latest });

  await modalText.fill('弹窗草稿\n');
  await modalSave.click();
  await expect(dialog.getByRole('alert')).toContainText('File changed');
  await expect(modalText).toHaveValue('弹窗草稿\n');
  const remove = dialog.getByRole('button', { name: '移除', exact: true });
  page.once('dialog', d => d.accept());
  await remove.click();
  await expect(dialog.getByRole('alert')).toContainText('File changed');
  expect(file.attempts.at(-1)).toEqual({ path, expectedRevision: workspaceFile(path, winner).revision });
  expect(file.content).toBe(latest);
  await dialog.getByRole('button', { name: '刷新设置' }).click();
  await expect(dialog.getByLabel('冲突前的草稿 · AGENTS.md')).toHaveValue('弹窗草稿\n');
  await expect(modalText).toHaveValue('最终版  \n第二行\n');
  page.once('dialog', d => d.accept());
  await remove.click();
  await expect(dialog.getByRole('status')).toContainText('已从草稿移除');
  expect(file.attempts.at(-1)).toEqual({ path, expectedRevision: workspaceFile(path, latest).revision });
  expect(file.content).toBeUndefined();
});

test('ordinary workspace file creation from a stale list and a 404 is create-only', async ({ page }) => {
  await fixture(page, 'managed');
  const path = '新 文件.md';
  const file = ordinaryFileRoutes(path);
  await file.install(page);
  const dialog = await openResourceEditor(page, [path]);
  await dialog.getByLabel('工作区文件').selectOption(path);
  await expect(dialog.getByLabel('文件内容')).toHaveValue('');
  await expect(dialog.getByRole('button', { name: '移除', exact: true })).toHaveCount(0);
  await dialog.getByLabel('文件内容').fill('新建');
  const save = dialog.getByRole('button', { name: '保存草稿' });
  await save.click();
  await expect(dialog.getByRole('status')).toContainText('已保存到工作区草稿');
  expect(file.attempts).toEqual([{ path, content: '新建', createOnly: true }]);

  // Simulate a stale list that does not show the newly created file.
  await page.route('**/api/workspaces/pack/files', route => route.fulfill({ json: { files: [] } }));
  await dialog.getByRole('button', { name: '刷新设置' }).click();
  await dialog.getByLabel('文件路径').fill(path);
  await dialog.getByLabel('文件内容').fill('并发创建');
  await save.click();
  await expect(dialog.getByRole('alert')).toContainText('File changed');
  expect(file.attempts.at(-1)).toEqual({ path, content: '并发创建', createOnly: true });
  await expect(dialog.getByLabel('文件内容')).toHaveValue('并发创建');
  expect(file.content).toBe('新建');
});

test('a retitled new file keeps its intended path when switching workspaces after a conflict', async ({ page }) => {
  await fixture(page, 'managed');
  const original = 'planning/agenda.md', alternate = 'planning/agenda-personal.md';
  const file = ordinaryFileRoutes(original, 'team agenda');
  await file.install(page);
  await page.route('**/api/workspaces', route => route.fulfill({ json: [
    { id: 'pack', name: 'Planning' }, { id: 'other', name: 'Other' },
  ] }));
  await page.route('**/api/workspaces/other/files', route => route.fulfill({ json: { files: [] } }));
  const dialog = await openResourceEditor(page);
  const path = dialog.getByLabel('文件路径'), text = dialog.getByLabel('文件内容');
  await path.fill(original);
  await text.fill('personal notes');
  await dialog.getByRole('button', { name: '保存草稿' }).click();
  await expect(dialog.getByRole('alert')).toContainText('File changed');
  await path.fill(alternate);
  await text.fill('revised personal notes');

  await page.route('**/api/workspaces/pack/files', route => route.fulfill({ json: { files: [original] } }));
  const workspace = dialog.getByLabel('Workspace', { exact: true });
  await workspace.selectOption('other');
  await expect(text).toHaveValue('');
  await expect(dialog.getByRole('button', { name: '移除草稿副本' })).toHaveCount(0);
  await workspace.selectOption('pack');
  await expect(path).toHaveValue(alternate);
  await expect(dialog.getByLabel('未保存的草稿 · ' + alternate)).toHaveValue('revised personal notes');
  expect(file.attempts).toEqual([{ path: original, content: 'personal notes', createOnly: true }]);
  expect(file.content).toBe('team agenda');
});

test('ordinary workspace file editors reject incomplete reads and ambiguous save receipts', async ({ page }) => {
  const path = 'AGENTS.md', content = 'original';
  await workspacePageFixture(page, 'managed');
  const writes: unknown[] = [];
  let valid = false;
  await page.route(url => url.pathname === '/api/workspaces/pack/file', route => {
    if (route.request().method() === 'GET') {
      return route.fulfill({ json: valid ? workspaceFile(path, content) : { path, content } });
    }
    writes.push(route.request().postDataJSON());
    return route.fulfill({ json: { path } });
  });
  const dialog = await openResourceEditor(page, [path]);
  await dialog.getByLabel('工作区文件').selectOption(path);
  await expect(dialog.getByRole('alert')).toContainText(/revision/i);
  await expect(dialog.getByRole('button', { name: '保存草稿' })).toHaveCount(0);
  await expect(dialog.getByRole('button', { name: '移除', exact: true })).toHaveCount(0);

  await page.goto('/agent-center/workspaces/pack?tab=agentsmd');
  const save = page.getByRole('button', { name: 'Save AGENTS.md' });
  await expect(page.getByRole('alert')).toContainText(/revision/i);
  await expect(save).toBeDisabled();
  expect(writes).toEqual([]);
  valid = true;
  await page.getByRole('button', { name: 'Reload AGENTS.md' }).click();
  const editor = page.locator('textarea').first();
  await expect(editor).toHaveValue(content);
  await editor.fill('my draft');
  await save.click();
  await expect(page.getByRole('alert')).toContainText(/revision/i);
  await expect(editor).toHaveValue('my draft');
  await expect(save).toBeDisabled();
  expect(writes).toEqual([{ path, content: 'my draft', expectedRevision: workspaceFile(path, content).revision }]);
});

test('workspace instructions wait for a successful read and distinguish missing files', async ({ page }) => {
  await workspacePageFixture(page);
  let fail = true;
  const writes: unknown[] = [];
  await page.route('**/api/workspaces/pack/file?path=AGENTS.md', route =>
    route.fulfill({ status: fail ? 500 : 404, json: { error: fail ? 'Read failed' : 'file not found' } }));
  await page.route('**/api/workspaces/pack/file', route => {
    const body = route.request().postDataJSON();
    writes.push(body);
    return route.fulfill({ json: { path: body.path, revision: workspaceFile(body.path, body.content).revision } });
  });
  await page.goto('/agent-center/workspaces/pack?tab=agentsmd&tenant=default&namespace=personal');
  const save = page.getByRole('button', { name: 'Save AGENTS.md' });
  await expect(page.getByRole('heading', { name: 'Review pack', exact: true })).toBeVisible();
  await expect(page.getByText(/Read failed/)).toBeVisible();
  await expect(save).toBeDisabled();
  fail = false;
  await page.getByRole('button', { name: 'Reload AGENTS.md' }).click();
  await expect(save).toBeEnabled();
  await page.locator('textarea').fill('new instructions');
  await save.click();
  await expect.poll(() => writes).toEqual([{ path: 'AGENTS.md', content: 'new instructions', createOnly: true }]);
  await page.locator('textarea').fill('second save');
  await save.click();
  await expect.poll(() => writes[1]).toEqual({
    path: 'AGENTS.md', content: 'second save', expectedRevision: workspaceFile('AGENTS.md', 'new instructions').revision,
  });
});

test('editing Skill markdown leaves concurrently edited companion files alone', async ({ page }) => {
  await fixture(page, 'managed');
  await page.route('**/api/workspaces/pack/skills', route => route.fulfill({ json: [{ dirName: 'review' }] }));
  let guide = 'original guide';
  const writes: unknown[] = [];
  await page.route('**/api/workspaces/pack/skills/review', route => {
    if (route.request().method() === 'PUT') {
      const body = route.request().postDataJSON();
      writes.push(body.markdown);
      if (body.resources?.['guide.md'] !== undefined) guide = body.resources['guide.md'];
    }
    return route.fulfill({ json: { markdown: 'original', resources: { 'guide.md': guide } } });
  });
  const dialog = await openResourceEditor(page);
  await dialog.getByRole('button', { name: 'Skill', exact: true }).click();
  await dialog.getByLabel('Skill', { exact: true }).selectOption('review');
  await expect(dialog.getByLabel('SKILL.md')).toHaveValue('original');
  guide = 'other editor updated guide';
  await dialog.getByLabel('SKILL.md').fill('updated instructions');
  await dialog.getByRole('button', { name: '保存草稿' }).click();
  await expect.poll(() => writes).toEqual(['updated instructions']);
  expect(guide).toBe('other editor updated guide');
});

test('a file draft can be saved after clearing its last character', async ({ page }) => {
  await fixture(page, 'managed');
  const writes: unknown[] = [];
  await page.route('**/api/workspaces/pack/file?path=notes.md', route => route.fulfill({ json: workspaceFile('notes.md', 'x') }));
  await page.route('**/api/workspaces/pack/file', route => {
    const body = route.request().postDataJSON();
    writes.push(body);
    return route.fulfill({ json: { path: body.path, revision: workspaceFile(body.path, body.content).revision } });
  });
  const dialog = await openResourceEditor(page, ['notes.md']);
  await dialog.getByLabel('工作区文件').selectOption('notes.md');
  const editor = dialog.getByLabel('文件内容');
  await expect(editor).toHaveValue('x');
  await editor.fill('');
  await dialog.getByRole('button', { name: '保存草稿' }).click();
  await expect.poll(() => writes).toEqual([{ path: 'notes.md', content: '', expectedRevision: workspaceFile('notes.md', 'x').revision }]);
});

test('switching child after a conflict keeps the failed draft under its original name', async ({ page }) => {
  const { child, editor, dialog, save } = await rawChildFixture(page, '子 Agent', 'initial\n');
  await editor.fill('my draft\n');
  Object.assign(child, { revision: 'v2', markdown: 'remote\n' });
  await save.click();
  await expect(dialog.getByRole('alert')).toContainText('Child changed');
  await editor.fill('my revised draft\n');
  await dialog.getByRole('combobox', { name: '子 Agent', exact: true }).selectOption('');
  await dialog.getByLabel('子 Agent 名称').fill('unrelated');
  await dialog.getByRole('button', { name: '刷新设置' }).click();
  await expect(dialog.getByRole('textbox', { name: '冲突前的草稿 · ' + rawChildPath })).toHaveValue('my revised draft\n');
  await expect(dialog.getByRole('textbox', { name: /冲突前的草稿.*unrelated/ })).toHaveCount(0);
});

test('cancelling the subagent picker during loading leaves the new form open', async ({ page }) => {
  await fixture(page, 'managed', true, false);
  await page.route('**/api/agents/worker/workspace/subagents', route => route.fulfill({ json: [] }));
  const agents = Promise.withResolvers<void>();
  let requestedNamespace: string | null = null;
  await page.route('**/api/v1/agents?*', async route => {
    requestedNamespace = new URL(route.request().url()).searchParams.get('namespace');
    await agents.promise;
    await route.fulfill({ json: { items: [] } });
  });
  await page.goto('/agent-center/agents/worker/definition/subagents?tenant=default&namespace=personal');
  await page.getByRole('button', { name: '+ From agent' }).click();
  const cancel = page.getByRole('button', { name: 'Cancel', exact: true });
  await expect.poll(() => requestedNamespace).toBe('personal');
  await expect(cancel).toBeVisible();
  await cancel.click();
  await page.getByRole('button', { name: '+ New' }).click();
  const done = page.waitForResponse('**/api/v1/agents?*');
  agents.resolve();
  await (await done).finished();
  await page.getByPlaceholder('e.g. code-reviewer').fill('new-child');
  await expect(page.getByPlaceholder('e.g. code-reviewer')).toHaveValue('new-child');
});

test('marketplace source changes discard results from the previous source', async ({ page }) => {
  await workspacePageFixture(page);
  await page.route('**/api/marketplaces', route => route.fulfill({ json: ['a','b'].map(id => ({ id, name: id, type: 'git' })) }));
  const a = Promise.withResolvers<void>();
  await page.route('**/api/marketplaces/a/skills', async route => {
    await a.promise;
    await route.fulfill({ json: [{ name: 'only on A', dirName: 'item-a' }] });
  });
  await page.route('**/api/marketplaces/b/skills', route => route.fulfill({ json: [{ name: 'only on B', dirName: 'item-b' }] }));
  await page.goto('/agent-center/workspaces/pack?tab=marketplace&tenant=default&namespace=personal');
  const source = page.getByLabel('Marketplace source');
  const started = page.waitForRequest('**/api/marketplaces/a/skills');
  await source.selectOption('a');
  await started;
  await source.selectOption('b');
  await expect(page.getByText('only on B')).toBeVisible();
  const done = page.waitForResponse('**/api/marketplaces/a/skills');
  a.resolve();
  await (await done).finished();
  await page.getByRole('button', { name: 'Manage sources' }).click();
  await page.getByRole('button', { name: 'Install from marketplace' }).click();
  await expect(page.getByText('only on B')).toBeVisible();
  await expect(page.getByText('only on A')).toHaveCount(0);
});

test('reopening a structured subagent waits for its refreshed revision', async ({ page }) => {
  await workspacePageFixture(page);
  const child = { name: 'review', description: 'first version', workspaceMode: 'shared', revision: 'original', hasInlineBody: false };
  const reload = Promise.withResolvers<void>();
  let wait = false;
  await page.route('**/api/workspaces/pack/subagents', async route => {
    if (wait) await reload.promise;
    await route.fulfill({ json: [child] });
  });
  await page.goto('/agent-center/workspaces/pack?tab=subagents&tenant=default&namespace=personal');
  const name = page.getByText('review', { exact: true });
  await name.click();
  const description = page.getByPlaceholder('What this subagent does', { exact: false });
  await expect(description).toHaveValue('first version');
  Object.assign(child, { description: 'refreshed version', revision: 'latest' });
  wait = true;
  const started = page.waitForRequest('**/api/workspaces/pack/subagents');
  await page.getByRole('button', { name: '← Back' }).click();
  await started;
  await expect(name).toHaveCount(0);
  reload.resolve();
  await name.click();
  await expect(description).toHaveValue('refreshed version');
});

test('a late private save failure stays with the file that was being saved', async ({ page }) => {
  await fixture(page, 'managed', true, false);
  const response = Promise.withResolvers<void>();
  await page.route('**/workspace/files?recursive=true', route => route.fulfill({ json:
    ['first.md', 'second.md'].map(name => ({ name, path: name, type: 'file' })) }));
  await page.route('**/workspace/file?path=first.md', async route => {
    if (route.request().method() === 'GET') return route.fulfill({ body: 'one' });
    await response.promise;
    await route.fulfill({ status: 500 });
  });
  await page.goto('/agent-center/agents/worker/definition/workspace?tenant=default&namespace=personal');
  await page.getByRole('button', { name: 'Private definition draft' }).click();
  await page.getByTitle('first.md').click();
  const text = page.getByLabel('Definition file content');
  await expect(text).toHaveValue('one');
  const saving = page.waitForRequest(request => request.method() === 'PUT' && request.url().endsWith('path=first.md'));
  await page.getByRole('button', { name: 'Save draft', exact: true }).click();
  await saving;
  await page.getByTitle('second.md').click();
  await expect(text).toHaveValue('Private draft');
  await expect(text).toBeEditable();
  const done = page.waitForResponse(r => r.request().method() === 'PUT' && r.url().endsWith('path=first.md'));
  response.resolve();
  expect((await done).status()).toBe(500);
  await text.fill('second draft');
  await expect(page.getByText(/Failed to write file/)).toHaveCount(0);
});

test('switching workspace files keeps unsaved text with the full source path', async ({ page }) => {
  await fixture(page, 'managed');
  const prefix = 'notes/' + ('读稿 & # '.repeat(12) + '/').repeat(4);
  const first = prefix + 'plan+A.md', second = prefix + 'plan+B.md';
  const file = ordinaryFileRoutes(first, 'first\r\n');
  await file.install(page);
  await page.route(url => url.searchParams.get('path') === second,
    route => route.fulfill({ json: workspaceFile(second, 'second\n') }));
  const dialog = await openResourceEditor(page, [first, second]);
  const select = dialog.getByLabel('工作区文件');
  const text = dialog.getByLabel('文件内容');
  await select.selectOption(first);
  await expect(text).toHaveValue('first\n');
  await text.fill('unsaved\n');
  await select.selectOption(second);
  await expect(text).toHaveValue('second\n');
  const copy = dialog.getByRole('textbox', { name: '未保存的草稿 · ' + first, exact: true });
  await expect(copy).toHaveValue('unsaved\n');
  await select.selectOption(first);
  await expect(text).toHaveValue('first\n');
  expect(file.attempts).toEqual([]);
  await text.fill(await copy.inputValue());
  await dialog.getByRole('button', { name: '保存草稿' }).click();
  await expect(dialog.getByRole('status')).toContainText('已保存');
  expect(file.attempts).toEqual([{ path: first, content: 'unsaved\r\n', expectedRevision: workspaceFile(first, 'first\r\n').revision }]);
});

test('browsing listed child files reads only the selected content', async ({ page }) => {
  await fixture(page, 'managed');
  const children = ['one', 'two'].map(name => ({ name, markdown: name + '\n', revision: 'rev-' + name }));
  let lists = 0;
  await page.route('**/api/workspaces/pack/subagents', route => {
    lists++;
    return route.fulfill({ json: children });
  });
  const reads: string[] = [];
  await page.route(url => url.pathname === '/api/workspaces/pack/file', route => {
    const path = new URL(route.request().url()).searchParams.get('path')!;
    const child = children.find(c => path === 'subagents/' + c.name + '.md')!;
    reads.push(path);
    return route.fulfill({ json: { path, content: child.markdown, revision: child.revision } });
  });
  const paths = children.map(c => 'subagents/' + c.name + '.md');
  const dialog = await openResourceEditor(page, paths);
  for (const [i, path] of paths.entries()) {
    await dialog.getByLabel('工作区文件').selectOption(path);
    await expect(dialog.getByLabel('文件内容')).toHaveValue(children[i].markdown);
  }
  expect(lists).toBe(0);
  expect(reads).toEqual(paths);

  children[0].markdown = 'updated one\n';
  children[0].revision = 'rev-one-updated';
  await dialog.getByLabel('工作区文件').selectOption(paths[0]);
  await expect(dialog.getByLabel('文件内容')).toHaveValue(children[0].markdown);
  expect(reads).toEqual([...paths, paths[0]]);
  expect(lists).toBe(0);
});
