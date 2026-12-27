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

import { test, expect, type Page } from '@playwright/test';
import { workspaceFile } from './workspace-file-fixture';

// API fixtures keep this check independent of live accounts, credentials and MCP providers.
async function workspaceFixture(page: Page, editable = true) {
  const errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  let definition: { tools: unknown[]; mcpServers: unknown[] } = { tools: [], mcpServers: [] };
  let version = 1;
  let instructions = workspaceFile('AGENTS.md', '');
  const attempts: number[] = [];
  const token = `test.${Buffer.from(JSON.stringify({ username: 'alice', roles: ['admin'] })).toString('base64url')}.test`;
  await page.addInitScript(token => localStorage.setItem('managed_agents_token', token), token);
  await page.route('**/api/**', async route => {
    const path = new URL(route.request().url()).pathname;
    if (!path.startsWith('/api/')) return route.continue();
    const json = (value: unknown) => route.fulfill({ contentType: 'application/json', body: JSON.stringify(value) });
    if (path === '/api/auth/dev-session') return route.fulfill({ status: 404 });
    if (path === '/api/auth/me') return json({ userId: 'alice', username: 'alice', roles: ['admin'], isAdmin: true });
    if (path === '/api/v1/me/scope') return json({ tenant: 'default', namespace: 'default', mode: 'single', selectorVisible: false, namespaces: [{ tenant: 'default', name: 'default', roles: ['admin', 'developer', 'operator', 'member'] }] });
    if (path.endsWith('/resources/workspace/review/access')) return json({ decisions: [{ action: 'edit', allowed: editable }] });
    if (path === '/api/workspaces/review/revisions' || path === '/api/workspaces/review/agents') return json({ items: [] });
    if (path === '/api/workspaces/review') return json({ id: 'review', name: 'Managed MCP review', version });
    if (path === '/api/toolsets/builtin') return json([{ id: 'workspace_read_file', requiresExplicitEnable: true }]);
    if (path === '/api/toolsets/mcp-catalog') return json([{ id: 'docs', name: 'Docs', url: 'https://docs.example/mcp' }]);
    if (path === '/api/workspaces/review/tools') {
      if (route.request().method() === 'PUT') {
        const { expectedVersion, tools, mcpServers } = route.request().postDataJSON();
        attempts.push(expectedVersion);
        if (expectedVersion !== version) {
          return route.fulfill({ status: 409, json: { error: 'Workspace draft changed. Reload the tools and reapply your change.' } });
        }
        definition = { tools, mcpServers };
        version++;
      }
      return json({ ...definition, version });
    }
    if (path === '/api/workspaces/review/file') {
      if (route.request().method() === 'PUT') {
        const { path: name, content, expectedRevision } = route.request().postDataJSON();
        if (expectedRevision !== instructions.revision) return route.fulfill({ status: 409 });
        instructions = workspaceFile(name, content);
        version++;
      }
      return json(instructions);
    }
    return json([]);
  });
  return {
    errors, attempts,
    get definition() { return definition; },
    concurrentSave(next: typeof definition) { definition = next; version++; },
  };
}

test('workspace MCP editor persists scoped policies and removes their server binding', async ({ page }, testInfo) => {
  const state = await workspaceFixture(page);
  await page.goto('/managed/workspaces/review?tab=tools');
  await page.getByRole('button', { name: 'Add connection', exact: true }).click();
  await page.getByLabel('Name', { exact: true }).fill('crm');
  await page.getByLabel('Endpoint URL').fill('https://crm.example/mcp');
  await page.getByRole('button', { name: 'Add tool override' }).click();
  await page.getByRole('textbox', { name: 'Tool 1 name' }).fill('search');
  await page.getByRole('combobox', { name: 'Tool 1 permission' }).selectOption('always_allow');
  await page.screenshot({ path: testInfo.outputPath('managed-mcp-editor.png'), fullPage: true });
  await page.getByRole('button', { name: 'Save connection', exact: true }).click();
  await expect(page.getByText('crm', { exact: true })).toBeVisible();
  expect(state.definition.mcpServers).toEqual([expect.objectContaining({ name: 'crm', transport: 'http', required: true })]);
  expect(state.definition.tools).toEqual([{
    type: 'mcp_toolset', mcpServerName: 'crm',
    defaultConfig: { enabled: false, permissionPolicy: { type: 'always_ask' } },
    configs: [{ name: 'search', enabled: true, permissionPolicy: { type: 'always_allow' } }],
  }]);
  await page.reload();
  await expect(page.getByText('crm', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: 'Remove', exact: true }).click();
  await expect(page.getByText('crm', { exact: true })).toHaveCount(0);
  expect(state.definition).toEqual({ tools: [], mcpServers: [] });
  await page.setViewportSize({ width: 620, height: 900 });
  await page.getByRole('button', { name: 'Add connection', exact: true }).click();
  await page.getByLabel('Name', { exact: true }).fill('local-docs');
  await page.getByRole('combobox', { name: /^Transport/ }).selectOption('stdio');
  await expect(page.getByLabel('Endpoint URL')).toHaveCount(0);
  await page.getByLabel('Command', { exact: true }).fill('node');
  await page.getByLabel('Arguments, one per line').fill('server.js');
  await page.getByRole('button', { name: 'Save connection', exact: true }).click();
  expect(state.definition.mcpServers).toEqual([expect.objectContaining({ name: 'local-docs', transport: 'stdio', command: 'node', args: ['server.js'] })]);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
  expect(state.errors).toEqual([]);
});

test('saving workspace instructions refreshes the tool snapshot for the first toggle', async ({ page }) => {
  const state = await workspaceFixture(page);
  await page.goto('/managed/workspaces/review?tab=agentsmd');
  const instructions = page.getByLabel('AGENTS.md content');
  await expect(instructions).toBeEditable();
  const server = { name: 'shared', transport: 'http', url: 'https://shared.example/mcp' };
  state.concurrentSave({ tools: [], mcpServers: [server] });
  await instructions.fill('Updated instructions');
  await page.getByRole('button', { name: 'Save AGENTS.md' }).click();
  await expect(page.getByText(/v3 · skills/)).toBeVisible();

  await page.getByRole('button', { name: 'Tools', exact: true }).click();
  const toggle = page.getByRole('checkbox', { name: /workspace_read_file/ });
  await toggle.click();
  await expect.poll(() => state.attempts).toEqual([3]);
  await expect(toggle).toBeChecked();
  expect(state.definition.mcpServers).toEqual([server]);

  state.concurrentSave({ tools: [], mcpServers: [] });
  await toggle.click();
  await expect(page.getByRole('alert')).toContainText('Workspace draft changed');
  expect(state.attempts).toEqual([3, 4]);
  expect(state.definition).toEqual({ tools: [], mcpServers: [] });
});

test('failed tool load and stale MCP edits require an explicit reload', async ({ page }) => {
  const state = await workspaceFixture(page);
  let loadUnavailable = true;
  await page.route('**/api/workspaces/review/tools', route => {
    if (loadUnavailable) return route.fulfill({ status: 503 });
    return route.fallback();
  });
  await page.goto('/managed/workspaces/review?tab=tools');
  const toggle = page.getByRole('checkbox', { name: /workspace_read_file/ });
  const configure = page.getByRole('button', { name: 'Configure connection' });
  await expect(page.getByRole('button', { name: 'Reload tools' })).toBeVisible();
  await expect(toggle).toBeDisabled();
  await expect(configure).toBeDisabled();
  await expect(page.getByRole('button', { name: 'Add connection' })).toHaveCount(0);
  expect(state.attempts).toEqual([]);

  loadUnavailable = false;
  await page.getByRole('button', { name: 'Reload tools' }).click();
  await configure.click();
  await expect(page.getByLabel('Name', { exact: true })).toHaveValue('docs');
  const toolset = { type: 'agent_toolset', defaultConfig: { enabled: false, permissionPolicy: { type: 'deny' } },
    configs: [{ name: 'read_file', enabled: false, permissionPolicy: { type: 'deny' } }] };
  const server = { name: 'crm', transport: 'http', url: 'https://crm.example/mcp' };
  state.concurrentSave({ tools: [toolset], mcpServers: [server] });
  await page.getByRole('button', { name: 'Save connection' }).click();
  await expect(page.getByRole('button', { name: 'Reload tools' })).toBeVisible();
  await expect(toggle).toBeDisabled();
  expect(state.definition).toEqual({ tools: [toolset], mcpServers: [server] });
  await page.getByRole('button', { name: 'Reload tools' }).click();
  await expect(page.getByText('crm', { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Save connection' })).toHaveCount(0);
  await toggle.click();
  await expect(toggle).toBeChecked();
  await expect.poll(() => state.attempts).toEqual([1, 2]);
  expect(state.definition.tools).toEqual([{ ...toolset, configs: [...toolset.configs, { name: 'workspace_read_file', enabled: true }] }]);
  expect(state.definition.mcpServers).toEqual([server]);
});

test('editing an MCP endpoint keeps the original toolset position and extension fields', async ({ page }) => {
  const state = await workspaceFixture(page);
  const server = { name: 'docs', url: 'https://old.example/mcp', transport: 'http' };
  const other = { name: 'other', url: 'https://other.example/mcp', transport: 'http' };
  const entry = { name: 'search', permissionPolicy: { type: 'always_ask', note: 'per-tool' } };
  const group = { type: 'mcp_toolset', mcpServerName: 'docs', label: 'keep',
    defaultConfig: { enabled: true, extension: 7, permissionPolicy: { type: 'always_ask', note: 'default' } },
    configs: [entry] };
  const builtin = { type: 'agent_toolset' };
  state.concurrentSave({ tools: [group, builtin], mcpServers: [server, other] });
  await page.goto('/managed/workspaces/review?tab=tools');
  await page.getByRole('button', { name: 'Edit', exact: true }).first().click();
  await page.getByLabel('Endpoint URL').fill('https://new.example/mcp');
  await page.getByRole('combobox', { name: 'Tool 1 permission' }).selectOption('always_allow');
  await page.getByRole('button', { name: 'Save connection', exact: true }).click();
  await expect.poll(() => state.attempts).toEqual([2]);
  expect(state.definition.mcpServers).toEqual([expect.objectContaining({ ...server, url: 'https://new.example/mcp' }), other]);
  expect(state.definition.tools).toEqual([{ ...group, configs: [
    { ...entry, permissionPolicy: { ...entry.permissionPolicy, type: 'always_allow' } },
  ] }, builtin]);
});

test('an open MCP editor cannot recreate a toolset after its server is removed', async ({ page }) => {
  const state = await workspaceFixture(page);
  const server = { name: 'docs', url: 'https://docs.example/mcp', transport: 'http' };
  state.concurrentSave({ tools: [{ type: 'mcp_toolset', mcpServerName: 'docs' }], mcpServers: [server] });
  await page.goto('/managed/workspaces/review?tab=tools');
  const editor = page.getByRole('region', { name: 'Configured MCP connections' });
  await editor.getByRole('button', { name: 'Edit', exact: true }).click();
  await editor.getByLabel('Endpoint URL').fill('https://changed.example/mcp');
  await editor.getByRole('button', { name: 'Remove', exact: true }).click();
  await expect(editor.getByRole('button', { name: 'Remove', exact: true })).toHaveCount(0);
  await editor.getByRole('button', { name: 'Save connection' }).click();
  await expect(editor.getByRole('alert')).toContainText('changed');
  await expect(editor.getByLabel('Endpoint URL')).toHaveValue('https://changed.example/mcp');
  expect(state.attempts).toEqual([2]);
  expect(state.definition).toEqual({ tools: [], mcpServers: [] });
});

test('workspace edit decision gates draft controls', async ({ page }) => {
  const state = await workspaceFixture(page, false);
  await page.goto('/managed/workspaces/review?tab=tools');
  await expect(page.getByRole('checkbox', { name: /workspace_read_file/ })).toBeDisabled();
  await expect(page.getByRole('button', { name: 'Configure connection' })).toBeDisabled();
  await expect(page.getByRole('button', { name: 'Add connection' })).toHaveCount(0);
  await page.getByRole('button', { name: 'Subagents', exact: true }).click();
  await expect(page.getByText('No subagents configured yet.')).toBeVisible();
  await expect(page.getByRole('button', { name: '+ New' })).toHaveCount(0);
  expect(state.attempts).toEqual([]);
});

test('subagent edits round-trip omitted and empty grants, and Add never edits a duplicate', async ({ page }) => {
  await workspaceFixture(page);
  const children = ['inherit', 'none'].map(name => ({
    name, description: 'Original', workspaceMode: 'shared', inlineBody: 'Keep instructions', revision: 'original',
    ...(name === 'none' ? { tools: [] } : {}),
  }));
  const writes: Record<string, unknown>[] = [];
  await page.route('**/api/workspaces/review/subagents', route => route.fulfill({ json: children }));
  await page.route('**/api/workspaces/review/subagents/*', route => {
    const name = new URL(route.request().url()).pathname.split('/').pop();
    const body = route.request().postDataJSON();
    writes.push(body);
    return route.fulfill({ json: { ...body, name, revision: 'saved' } });
  });
  await page.goto('/managed/workspaces/review?tab=subagents');
  for (const child of children) {
    await page.getByText(child.name, { exact: true }).click();
    await expect(page.getByLabel('Tools (comma-separated)')).toHaveValue(child.tools ? '[]' : '');
    await page.getByPlaceholder('What this subagent does', { exact: false }).fill('Updated');
    await page.getByRole('button', { name: 'Save', exact: true }).click();
    await expect(page.getByText('Saved', { exact: true })).toBeVisible();
    expect(writes.at(-1)).toMatchObject({ createOnly: false, expectedRevision: 'original', inlineBody: child.inlineBody });
    if (child.tools) expect(writes.at(-1)?.tools).toEqual([]);
    else expect(writes.at(-1)).not.toHaveProperty('tools');
    await page.getByRole('button', { name: '← Back' }).click();
  }
  await page.getByRole('button', { name: '+ New' }).click();
  await page.getByPlaceholder('e.g. code-reviewer').fill('none');
  await page.getByPlaceholder('What this subagent does', { exact: false }).fill('Duplicate');
  await page.getByRole('button', { name: 'Save', exact: true }).click();
  await expect(page.getByText(/already exists/)).toBeVisible();
  expect(writes).toHaveLength(2);

  await page.getByPlaceholder('e.g. code-reviewer').fill('new-child');
  await page.getByLabel('Tools (comma-separated)').fill('[]');
  await page.getByRole('button', { name: 'Save', exact: true }).click();
  await expect(page.getByText('Saved', { exact: true })).toBeVisible();
  expect(writes.at(-1)).toMatchObject({ createOnly: true, tools: [] });
  expect(writes.at(-1)).not.toHaveProperty('expectedRevision');
  await page.getByRole('button', { name: 'Save', exact: true }).click();
  await expect.poll(() => writes.at(-1)?.expectedRevision).toBe('saved');
});

test('successive subagent saves preserve returned instructions, edits and explicit clears', async ({ page }, testInfo) => {
  await workspaceFixture(page);
  const endpoint = '**/api/workspaces/review/subagents/reviewer';
  let revision = 0;
  await page.route(endpoint, route => {
    const req = route.request().postDataJSON();
    const inlineBody = req.inlineBody ?? req.description;
    return route.fulfill({ json: {
      ...req, name: 'reviewer', inlineBody, hasInlineBody: Boolean(inlineBody), revision: `r${++revision}`,
    } });
  });
  await page.goto('/managed/workspaces/review?tab=subagents');
  await page.getByRole('button', { name: '+ New' }).click();
  const description = 'Review release notes';
  await page.getByPlaceholder('e.g. code-reviewer').fill('reviewer');
  await page.getByPlaceholder('What this subagent does', { exact: false }).fill(description);
  const instructions = page.getByPlaceholder('Optional system prompt', { exact: false });
  const save = async () => {
    const response = page.waitForResponse(endpoint);
    await page.getByRole('button', { name: 'Save', exact: true }).click();
    const request = (await response).request();
    await expect(page.getByText('Saved', { exact: true })).toBeVisible();
    return request.postDataJSON();
  };

  const create = await save();
  expect(create.createOnly).toBe(true);
  expect(create).not.toHaveProperty('inlineBody');
  await expect.soft(instructions).toHaveValue(description);
  const model = page.getByPlaceholder('e.g. qwen3-max (inherit if blank)');
  await model.fill('review-model');
  expect(await save()).toMatchObject({ expectedRevision: 'r1', model: 'review-model', inlineBody: description });
  await expect(model).toHaveValue('review-model');
  await expect(instructions).toHaveValue(description);
  await page.screenshot({ path: testInfo.outputPath('subagent-model-only-save.png'), fullPage: true });

  const edited = 'Check the release notes.\nFlag incompatible changes.';
  await instructions.fill(edited);
  expect(await save()).toMatchObject({ expectedRevision: 'r2', inlineBody: edited });
  await instructions.fill('');
  expect(await save()).toMatchObject({ expectedRevision: 'r3', inlineBody: '' });
  await expect(instructions).toHaveValue('');
});

test('a workspace child clears its legacy path and deletes only the reviewed revision', async ({ page }) => {
  await workspaceFixture(page);
  let child = { name: 'legacy', description: 'Review', workspaceMode: 'isolated', workspacePath: 'previous',
    inlineBody: '', revision: 'r1' };
  let present = true;
  const deletions: (string | null)[] = [];
  await page.route('**/api/workspaces/review/subagents', route => route.fulfill({ json: present ? [child] : [] }));
  await page.route('**/api/workspaces/review/subagents/legacy*', route => {
    if (route.request().method() === 'PUT') {
      const body = route.request().postDataJSON();
      expect(body).toMatchObject({ expectedRevision: 'r1', workspacePath: '', inlineBody: '' });
      child = { ...child, ...body, revision: 'r2' };
      return route.fulfill({ json: child });
    }
    expect(route.request().method()).toBe('DELETE');
    const expected = new URL(route.request().url()).searchParams.get('expectedRevision');
    deletions.push(expected);
    if (expected !== child.revision) return route.fulfill({ status: 409, json: { error: 'Subagent changed' } });
    present = false;
    return route.fulfill({ status: 204 });
  });
  page.on('dialog', dialog => dialog.accept());
  await page.goto('/managed/workspaces/review?tab=subagents');
  await page.getByText('legacy', { exact: true }).click();
  await page.getByPlaceholder('Leave blank to create a separate workspace automatically').fill('');
  await page.getByRole('button', { name: 'Save', exact: true }).click();
  await expect(page.getByText('Saved', { exact: true })).toBeVisible();

  child = { ...child, description: 'Saved by another editor', revision: 'r3' };
  await page.getByRole('button', { name: 'Delete', exact: true }).click();
  await expect(page.getByText('Subagent changed', { exact: true })).toBeVisible();
  expect(deletions).toEqual(['r2']);
  expect(present).toBe(true);
  await page.getByRole('button', { name: '← Back' }).click();
  await expect(page.getByText('Saved by another editor', { exact: true })).toBeVisible();
  await page.getByText('legacy', { exact: true }).click();
  await page.getByRole('button', { name: 'Delete', exact: true }).click();
  await expect(page.getByText('No subagents configured yet.', { exact: false })).toBeVisible();
  expect(deletions).toEqual(['r2', 'r3']);
});

test('existing workspace with null declarations can be edited after both fields load', async ({ page }) => {
  await workspaceFixture(page);
  let incomplete = true;
  let saved: Record<string, unknown> | undefined;
  await page.route('**/api/workspaces/review/tools', route => {
    if (route.request().method() === 'PUT') {
      saved = route.request().postDataJSON();
      return route.fulfill({ json: { ...saved, version: 8 } });
    }
    return route.fulfill({ json: incomplete ? { version: 7, tools: null } : { version: 7, tools: null, mcpServers: null } });
  });
  await page.goto('/managed/workspaces/review?tab=tools');
  const toggle = page.getByRole('checkbox', { name: /workspace_read_file/ });
  await expect(page.getByRole('alert')).toContainText('Incomplete workspace tools');
  await expect(toggle).toBeDisabled();
  incomplete = false;
  await page.getByRole('button', { name: 'Reload tools' }).click();
  await toggle.click();
  await expect(toggle).toBeChecked();
  expect(saved).toEqual({
    expectedVersion: 7, tools: [{ type: 'agent_toolset', configs: [{ name: 'workspace_read_file', enabled: true }] }], mcpServers: [],
  });
});

test('workspace toggles reflect every configured builtin group and keep its named settings', async ({ page }) => {
  const state = await workspaceFixture(page);
  const first = { type: 'agent_toolset', defaultConfig: { enabled: false } };
  const read = { name: 'workspace_read_file', enabled: true, permissionPolicy: { type: 'always_ask' } };
  const second = { type: 'agent_toolset', mcpServerName: 'extra', configs: [read] };
  state.concurrentSave({ tools: [first, second], mcpServers: [] });
  await page.goto('/managed/workspaces/review?tab=tools');
  const toggle = page.getByRole('checkbox', { name: /workspace_read_file/ });
  await expect(toggle).toBeChecked();
  await toggle.click();
  await expect.poll(() => state.definition.tools).toEqual([first, { ...second, configs: [{ ...read, enabled: false }] }]);
  await expect(toggle).not.toBeChecked();
  expect(state.attempts).toEqual([2]);
});

test('switching workspace mode keeps the isolated path after a shared save conflict', async ({ page }) => {
  await workspaceFixture(page);
  const path = ('nested-directory/'.repeat(20)) + 'review';
  const child = { name: 'legacy', description: 'Review', workspaceMode: 'isolated', workspacePath: path, revision: 'r1' };
  const writes: unknown[] = [];
  await page.route('**/api/workspaces/review/subagents', route => route.fulfill({ json: [child] }));
  await page.route('**/api/workspaces/review/subagents/legacy', route => {
    writes.push(route.request().postDataJSON());
    return route.fulfill({ status: 409, json: { error: 'Subagent changed' } });
  });
  await page.goto('/managed/workspaces/review?tab=subagents');
  await page.getByText('legacy', { exact: true }).click();
  const field = page.getByPlaceholder('Leave blank to create a separate workspace automatically');
  const shared = page.getByRole('radio', { name: 'Shared (with parent)' });
  const isolated = page.getByRole('radio', { name: 'Isolated' });
  await expect(field).toHaveValue(path);
  await shared.check();
  await page.getByRole('button', { name: 'Save', exact: true }).click();
  await expect(page.getByText('Subagent changed', { exact: true })).toBeVisible();
  await isolated.check();
  await expect(field).toHaveValue(path);
  expect(writes[0]).toMatchObject({ workspaceMode: 'shared', workspacePath: '', expectedRevision: 'r1' });
});

test('saving a structured child refreshes the full list only when returning to it', async ({ page }) => {
  await workspaceFixture(page);
  let child = { name: 'reviewer', description: 'Original', workspaceMode: 'isolated', revision: 'r1' };
  let reads = 0;
  await page.route('**/api/workspaces/review/subagents', route => {
    reads++;
    return route.fulfill({ json: [child] });
  });
  await page.route('**/api/workspaces/review/subagents/reviewer', route => {
    child = { ...child, ...route.request().postDataJSON(), revision: 'r2' };
    return route.fulfill({ json: child });
  });
  await page.goto('/managed/workspaces/review?tab=subagents');
  await page.getByText('reviewer', { exact: true }).click();
  const opened = reads;
  await page.getByPlaceholder('What this subagent does', { exact: false }).fill('Updated');
  await page.getByRole('button', { name: 'Save', exact: true }).click();
  await expect(page.getByText('Saved', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: '← Back' }).click();
  await expect(page.getByText('Updated', { exact: true })).toBeVisible();
  expect(reads - opened).toBe(1);
});
