import { test, expect, type Page, type Route } from '@playwright/test';

import { mockConsoleApi } from './console-fixture';

function fixture(page: Page, handler: (path: string, route: Route, json: (data: unknown) => Promise<void>) => Promise<boolean | void>, roles?: string[]) {
  return mockConsoleApi(page, handler, { roles });
}

test('Workspace discovers MCP before editing and combines installed skills with marketplace', async ({ page }) => {
  let tools = { tools: [], mcpServers: [] } as any;
  let saves = 0;
  let installed: any[] = [];
  await fixture(page, async (path, route, json) => {
    if (path === '/api/workspaces/pack') { await json({ id: 'pack', name: 'Review workspace', version: 1 }); return true; }
    if (path.endsWith('/file')) { await json({ content: 'Instructions' }); return true; }
    if (path.endsWith('/subagents')) { await json([]); return true; }
    if (path.endsWith('/tools')) { if (route.request().method() === 'PUT') { tools = route.request().postDataJSON(); saves++; } await json(tools); return true; }
    if (path === '/api/toolsets/builtin') { await json([{ id: 'read_file', group: 'files', description: 'Read files' }]); return true; }
    if (path === '/api/toolsets/mcp-catalog') { await json([{ id: 'docs', name: 'Documentation tools', transport: 'http', url: 'https://example.test/mcp' }]); return true; }
    if (path === '/api/workspaces/pack/skills') { await json(installed); return true; }
    if (path === '/api/marketplaces') { await json([{ id: 'market', name: 'Team skills', type: 'git' }]); return true; }
    if (path === '/api/marketplaces/market/skills') { await json([{ name: 'Review', dirName: 'review' }]); return true; }
    if (path.endsWith('/marketplace-install')) { installed = [{ name: 'Review', dirName: 'review', origin: 'marketplace' }]; await json({}); return true; }
    return false;
  });
  await page.goto('/agent-center/workspaces/pack?tab=tools');
  const catalog = page.getByRole('heading', { name: 'MCP catalog' });
  const connections = page.getByRole('heading', { name: 'MCP connections' });
  expect((await catalog.boundingBox())!.y).toBeLessThan((await connections.boundingBox())!.y);
  await page.getByRole('button', { name: 'Configure connection', exact: true }).click();
  await expect(page.getByLabel('Endpoint URL')).toHaveValue('https://example.test/mcp');
  expect(saves).toBe(0);
  await page.getByRole('button', { name: 'Save connection' }).click();
  await expect.poll(() => saves).toBe(1);
  expect(tools.mcpServers[0].name).toBe('docs');
  expect(tools.tools[0].defaultConfig.enabled).toBe(false);
  await expect(page.getByRole('button', { name: 'Configured', exact: true })).toBeDisabled();
  await page.goto('/agent-center/workspaces/pack?tab=marketplace');
  await expect(page).toHaveURL(/tab=skills/);
  await expect(page.getByRole('button', { name: 'Marketplace', exact: true })).toHaveCount(0);
  await page.getByLabel('Marketplace source').selectOption('market');
  await page.getByRole('button', { name: 'Install', exact: true }).click();
  await expect(page.getByRole('button', { name: 'Already installed' })).toBeDisabled();
  await page.getByRole('button', { name: 'Installed skills' }).click();
  await expect(page.getByRole('button', { name: /Review Marketplace/ })).toBeVisible();
  await page.screenshot({ path: '/tmp/managed-agents-skills-unified.png', fullPage: true });
});

test('Task details promote result, recorded input and attempt history above diagnostics', async ({ page }) => {
  const createdAt = '2026-09-09T00:00:00Z';
  await fixture(page, async (path, _route, json) => {
    if (path === '/api/v1/agent-tasks/task') { await json({ task: { id: 'task', agentId: 'worker', issueId: 'issue', orchestrationRunId: 'run', runNodeId: 'node', triggerType: 'mention', status: 'completed', createdAt, version: 1, originator: { type: 'human', ref: 'alice' }, runtimeBinding: { internalMarker: 'raw-binding-marker' }, result: { output: '# Review complete\n\nAll checks passed.' }, inputs: [{ id: 'input', commentId: 'comment', commentVersion: 1, sequence: 1, state: 'processed' }] }, inputSummaries: [{ inputId: 'input', state: 'recorded', content: 'Review the release changes.' }] }); return true; }
    if (path === '/api/v1/execution-attempts') { await json({ attempts: [{ id: 'attempt', attempt: 1, state: 'succeeded', createdAt, startedAt: createdAt, completedAt: '2026-09-09T00:00:10Z', backendKind: 'hosted-runtime', sessionRef: 'session', result: { output: '# Review complete\n\nAll checks passed.' } }] }); return true; }
    return false;
  });
  await page.goto('/work/executions/tasks/task');
  await expect(page.getByRole('heading', { name: 'Review complete' })).toBeVisible();
  await expect(page.getByText('Review the release changes.')).toBeVisible();
  await expect(page.getByText('All checks passed.', { exact: true })).toHaveCount(1);
  await expect(page.getByText('raw-binding-marker', { exact: false })).not.toBeVisible();
  await expect(page.getByRole('link', { name: 'View conversation and events' })).toHaveAttribute('href', '/work/sessions/session');
  await page.screenshot({ path: '/tmp/managed-agents-task-result.png', fullPage: true });
});

test('Hosted Session with no telemetry reports missing data and its actual provider', async ({ page }) => {
  await fixture(page, async (path, _route, json) => {
    if (path === '/api/v1/sessions/session') { await json({ id: 'session', sessionId: 'runtime-session', agentName: 'Review agent', phase: 'idle', capabilities: [], runtime: { kind: 'hosted-runtime', provider: 'codex', source: 'execution_attempt', profile: 'Reviewer', pool: 'Local' } }); return true; }
    return false;
  });
  await page.goto('/work/sessions/session');
  await expect(page.getByText('Hosted · codex', { exact: true })).toBeVisible();
  const usage = page.getByText('Session token usage', { exact: true }).locator('../..');
  await expect(usage.getByText('Not reported', { exact: true })).toBeVisible();
  await expect(page.getByText('unknown', { exact: true })).toHaveCount(0);
  await expect(page.getByText('No instance bound')).toHaveCount(0);
  await expect(page.getByText('This runtime does not provide a context inspection capability.')).toBeVisible();
});

test('Team Agent picker is opaque, scrolls with keyboard and defaults workers to automatic runtime', async ({ page }) => {
  let submitted: any;
  const agents = Array.from({ length: 22 }, (_, index) => ({ id: `worker-${index}`, agentKey: `worker-${index}`, displayName: `Worker ${String(index).padStart(2, '0')} with a long descriptive name`, status: 'active' }));
  await fixture(page, async (path, route, json) => {
    if (path === '/api/v1/teams/team/overview') { await json({ team: { id: 'team', name: 'Review team', status: 'active', leaderAgentId: 'lead', version: 1, members: [], policy: {} }, overview: { readiness: 'ready', reason: 'Ready', members: [], endpoints: { published: 0 } } }); return true; }
    if (path === '/api/v1/agents') { await json({ items: agents }); return true; }
    if (path.endsWith('/bindings')) { await json({ items: [] }); return true; }
    if (path === '/api/v1/teams/team/members') { submitted = route.request().postDataJSON(); await json({ member: { id: 'member', ...submitted } }); return true; }
    return false;
  });
  await page.setViewportSize({ width: 620, height: 900 });
  await page.goto('/agent-center/teams/team?tab=orchestration');
  await page.getByRole('button', { name: 'Add worker', exact: true }).click();
  await page.getByPlaceholder('Unique role, for example researcher').fill('reviewer');
  const picker = page.getByRole('combobox', { name: 'Team member Agent' });
  await picker.click();
  const options = page.getByRole('listbox');
  await expect(options).toHaveCSS('background-color', 'rgb(255, 255, 255)');
  for (let index = 0; index < 16; index++) await picker.press('ArrowDown');
  const activeId = await picker.getAttribute('aria-activedescendant');
  const active = page.locator(`[id="${activeId}"]`);
  await expect(active).toBeInViewport();
  const box = (await options.boundingBox())!;
  expect(box.x).toBeGreaterThanOrEqual(0);
  expect(box.x + box.width).toBeLessThanOrEqual(620);
  await picker.press('Enter');
  await expect(picker).toHaveValue(/Worker 16/);
  await expect(page.getByLabel('Runtime selection', { exact: true })).not.toBeVisible();
  await page.getByRole('button', { name: 'Add member', exact: true }).click();
  await expect.poll(() => submitted?.agentId).toBe('worker-16');
  expect(submitted.runtimeBindingPolicy).toBeUndefined();
  await expect(page.getByRole('heading', { name: 'Channel 工作接待', exact: true })).toHaveCount(0);
});

test('Vault associations distinguish same-name resources by stable identity', async ({ page }) => {
  await fixture(page, async (path, _route, json) => {
    if (path === '/api/vaults') { await json([{ id: 'vault-one', displayName: 'Shared connection' }, { id: 'vault-two', displayName: 'Shared connection' }]); return true; }
    if (path.endsWith('/credentials')) { await json([]); return true; }
    if (path.endsWith('/resources')) { await json({ items: [{ resource: { kind: 'agent', id: 'agent-one', name: 'Review agent', dependencies: ['vault:vault-one'] } }, { resource: { kind: 'agent', id: 'agent-two', name: 'Review agent', dependencies: ['vault:vault-two'] } }] }); return true; }
    return false;
  });
  await page.goto('/agent-center/vaults');
  await page.getByText('vault-one', { exact: true }).click();
  const associations = page.getByRole('region', { name: 'Resource associations' });
  await expect(associations.getByRole('link', { name: 'Review agent' })).toHaveAttribute('href', '/agent-center/agents/agent-one/definition');
  await page.getByText('vault-two', { exact: true }).click();
  await expect(associations.getByRole('link', { name: 'Review agent' })).toHaveAttribute('href', '/agent-center/agents/agent-two/definition');
  await expect(associations.getByText('agent · agent-tw', { exact: true })).toBeVisible();
});

test('Measured zero telemetry remains different from missing telemetry', async ({ page }) => {
  await fixture(page, async (path, _route, json) => {
    if (path === '/api/v1/sessions/session') { await json({ id: 'session', sessionId: 'runtime-session', phase: 'idle', capabilities: [], runtime: { kind: 'managed', source: 'session_report' }, snapshot: { tokenUsageReported: true, contextPressureReported: true, capturedAt: '2026-09-09T00:00:00Z' } }); return true; }
    return false;
  });
  await page.goto('/work/sessions/session');
  const usage = page.getByText('Session token usage', { exact: true }).locator('../..');
  await expect(usage.getByText('0', { exact: true })).toBeVisible();
  await expect(usage.getByText('Input 0 · output 0', { exact: true })).toBeVisible();
  await expect(page.getByText('0%', { exact: true })).toBeVisible();
});

test('Editing a worker preserves its pinned policy until explicitly cleared', async ({ page }) => {
  const policy = { selectionMode: 'ordered', fallbackMode: 'disabled', candidates: [{ binding: { agentId: 'worker', bindingId: 'binding', kind: 'hosted-runtime' }, requiredCapabilities: { approvals: true } }] };
  const team = { id: 'team', name: 'Review team', status: 'active', leaderAgentId: 'lead', version: 1, members: [{ id: 'member', agentId: 'worker', role: 'reviewer', instructions: '', runtimeBindingPolicy: policy as any }], policy: {} };
  const updates: any[] = [];
  await fixture(page, async (path, route, json) => {
    if (path === '/api/v1/teams/team/overview') { await json({ team, overview: { readiness: 'ready', reason: 'Ready', members: [], endpoints: { published: 0 } } }); return true; }
    if (path === '/api/v1/teams/team/members/member') {
      const update = route.request().postDataJSON(); updates.push(update);
      expect(update.expectedTeamVersion).toBe(team.version);
      Object.assign(team.members[0], update); team.version++;
      await json({ member: team.members[0] }); return true;
    }
    return false;
  });
  await page.goto('/agent-center/teams/team?tab=orchestration');
  await page.getByRole('button', { name: 'Edit', exact: true }).last().click();
  await page.getByLabel('Worker role', { exact: true }).fill('senior-reviewer');
  await page.getByRole('button', { name: 'Save', exact: true }).click();
  await expect.poll(() => updates.length).toBe(1);
  expect(updates[0].runtimeBindingPolicy).toEqual(policy);
  await expect(page.getByText(/Pinned runtime selection/)).toBeVisible();
  await page.getByRole('button', { name: 'Edit', exact: true }).last().click();
  await page.getByLabel('Use the Agent’s automatic runtime selection', { exact: true }).check();
  await page.getByRole('button', { name: 'Save', exact: true }).click();
  await expect.poll(() => updates.length).toBe(2);
  expect(updates[1].runtimeBindingPolicy).toBeNull();
  await expect(page.getByText(/Pinned runtime selection/)).toHaveCount(0);
});

test('External agents show reported framework versions and support framework search', async ({ page }) => {
  await fixture(page, async (path, _route, json) => {
    if (path === '/api/v1/agents') { await json({ items: ['a', 'b'].map(id => ({ id, agentKey: id, displayName: 'External ' + id, status: 'active' })) }); return true; }
    if (path.endsWith('/bindings')) { await json({ items: [{ kind: 'external-application', enabled: true }] }); return true; }
    if (path === '/api/v1/agent-instances') { await json({ items: [
      { agentId: 'a', framework: 'agentscope-java', frameworkVersion: '1.2', health: 'healthy' },
      { agentId: 'b', framework: 'deepagents', frameworkVersion: '0.8', health: 'unhealthy' },
    ] }); return true; }
    return false;
  });
  await page.goto('/agent-center/agents');
  await expect(page.getByText('AgentScope Java 1.2', { exact: true })).toBeVisible();
  await expect(page.getByText('DeepAgents 0.8 · offline', { exact: true })).toBeVisible();
  await page.getByPlaceholder('Search agents').fill('deepagents');
  await expect(page.getByText('External b', { exact: true })).toBeVisible();
  await expect(page.getByText('External a', { exact: true })).toHaveCount(0);
});

function sessionResource(id: string, agentId: string, environmentId: string) {
  return { id, agentId, environmentId, lifecycle: 'active', definitionVersion: '1', snapshot: { runs: [] } };
}

test('New Managed session can create a default environment without manual selection', async ({ page }) => {
  let submitted: any;
  let environmentsCreated = 0;
  const autoEnv = { id: 'auto-env', name: 'default-local', type: 'local' };
  let loadUnavailable = true;
  await fixture(page, async (path, route, json) => {
    if (path === '/api/v1/agents') { await json({ items: [{ id: 'managed', displayName: 'Managed', status: 'active' }] }); return true; }
    if (path === '/api/v1/agents/managed') { await json({ agent: { id: 'managed', displayName: 'Managed', status: 'active', definition: {} } }); return true; }
    if (path === '/api/v1/agents/managed/definition') { await json({ definition: {} }); return true; }
    if (path.endsWith('/bindings')) { await json({ items: [{ kind: 'managed', enabled: true }] }); return true; }
    if (path === '/api/environments') {
      if (route.request().method() === 'POST') { environmentsCreated++; await route.abort('connectionreset'); }
      else if (loadUnavailable) await route.fulfill({ status: 503, json: { error: 'Environments temporarily unavailable' } });
      else await json(environmentsCreated ? [autoEnv] : []);
      return true;
    }
    if (['/api/vaults', '/api/memory-stores', '/api/files'].includes(path)) { await json([]); return true; }
    return false;
  });
  const created = sessionResource('created', 'managed', 'auto-env');
  await page.route('**/v1/sessions/created', route => route.fulfill({ json: created }));
  await page.route('**/v1/sessions/created/requests', route => route.fulfill({ json: {} }));
  const keys: string[] = [];
  await page.route(url => url.pathname === '/v1/sessions', async route => {
    submitted = route.request().postDataJSON();
    keys.push(route.request().headers()['idempotency-key']);
    if (keys.length === 1) await route.abort('connectionreset');
    else await route.fulfill({ json: created });
  });
  await page.goto('/managed/sessions/new?agentId=managed');
  await expect(page.getByRole('alert')).toContainText('Environments temporarily unavailable');
  await page.getByRole('textbox', { name: 'Session title' }).fill('Draft during outage');
  await expect(page.getByRole('alert')).toContainText('Environments temporarily unavailable');
  await expect(page.getByRole('button', { name: 'Create session', exact: true })).toBeDisabled();
  expect(environmentsCreated).toBe(0);
  expect(submitted).toBeUndefined();
  loadUnavailable = false;
  await page.getByRole('button', { name: 'Retry loading' }).click();
  await page.getByRole('button', { name: 'Create session', exact: true }).click();
  await expect(page.getByRole('alert')).toBeVisible();
  await page.getByRole('button', { name: 'Create session', exact: true }).click();
  await expect.poll(() => submitted?.environmentId).toBe('auto-env');
  await expect(page.getByRole('alert')).toBeVisible();
  await page.getByRole('button', { name: 'Create session', exact: true }).click();
  await expect(page).toHaveURL(/\/managed\/sessions\/created$/);
  expect(environmentsCreated).toBe(1);
  expect(keys[0]).toBeTruthy();
  expect(keys).toEqual([keys[0], keys[0]]);
});

async function sessionEnvironmentFixture(page: Page, preset?: Promise<void>) {
  const agents = [
    { id: 'managed', displayName: 'Managed', status: 'active' },
    { id: 'other', displayName: 'Other agent', status: 'active' },
  ];
  const environments = ['local', 'self_hosted', 'cloud'].map(type => ({ id: `env-${type}`, type, name: type }));
  await fixture(page, async (path, _route, json) => {
    const agent = agents.find(value => path === `/api/v1/agents/${value.id}`);
    if (path === '/api/v1/agents') await json({ items: agents });
    else if (agent) await json({ agent });
    else if (path === '/api/v1/agents/other/definition') await json({ definition: { defaultEnvironmentId: 'env-cloud' } });
    else if (path === '/api/v1/agents/managed/definition') {
      await preset;
      await json({ definition: { defaultEnvironmentId: 'env-self_hosted' } });
    } else if (path.endsWith('/bindings')) await json({ items: [{ kind: 'managed', enabled: true }] });
    else if (path === '/api/environments') await json(environments);
    else return false;
    return true;
  });
}

test('New Managed session requires an explicit environment when the Agent default is unavailable', async ({ page }) => {
  await sessionEnvironmentFixture(page);
  await page.route('**/api/environments', route => route.fulfill({ json: [{ id: 'env-local', name: 'local', type: 'local' }] }));
  await page.goto('/managed/sessions/new?agentId=managed');
  const select = page.getByRole('combobox', { name: 'Session environment' });
  const create = page.getByRole('button', { name: 'Create session' });
  await expect(page.getByRole('alert')).toContainText('default environment is unavailable');
  await expect(create).toBeDisabled();
  await select.selectOption('env-local');
  await expect(create).toBeEnabled();
  await select.selectOption({ label: 'Agent default environment' });
  await expect(create).toBeDisabled();
});

test('New Managed session resolves the active environment at submit but replays the sent request on retry', async ({ page }) => {
  await sessionEnvironmentFixture(page);
  await page.route('**/api/v1/agents/managed/definition', route => route.fulfill({ json: { definition: {} } }));
  const a = { id: 'a', name: 'A', type: 'self_hosted' };
  const b = { id: 'b', name: 'B', type: 'cloud' };
  const c = { id: 'c', name: 'C', type: 'local' };
  let environments: (typeof a & { archivedAt?: number })[] = [a];
  let reads = 0;
  await page.route('**/api/environments', route => {
    expect(route.request().method()).toBe('GET');
    reads++;
    return route.fulfill({ json: environments });
  });
  const requests: { body: string | null; key: string }[] = [];
  await page.route(url => url.pathname === '/v1/sessions', route => {
    requests.push({ body: route.request().postData(), key: route.request().headers()['idempotency-key'] });
    return route.abort('connectionreset');
  });
  await page.goto('/managed/sessions/new?agentId=managed');
  const select = page.getByRole('combobox', { name: 'Session environment' });
  const create = page.getByRole('button', { name: 'Create session' });
  await expect(select.locator('option:checked')).toHaveText('Automatic (first active environment)');
  await expect(select).toHaveAccessibleDescription(/cloud or local environment for Managed Durable/i);
  environments = [{ ...a, archivedAt: 1 }, b];
  await create.click();
  await expect(page.getByRole('alert')).toBeVisible();
  await expect(select).toHaveAccessibleDescription('');
  expect(requests).toHaveLength(1);
  expect(JSON.parse(requests[0].body!)).toEqual({ agent: 'managed', environmentId: 'b' });
  expect(requests[0].key).toBeTruthy();
  const readsAtSend = reads;
  environments = [c];
  await create.click();
  await expect.poll(() => requests.length).toBe(2);
  expect(requests[1]).toEqual(requests[0]);
  expect(reads).toBe(readsAtSend);

  await page.getByRole('textbox', { name: 'Session title' }).fill('New draft');
  await create.click();
  await expect.poll(() => requests.length).toBe(3);
  expect(JSON.parse(requests[2].body!)).toEqual({ agent: 'managed', environmentId: 'c', title: 'New draft' });
  expect(requests[2].key).not.toBe(requests[0].key);
});

test('New Managed session reuses the automatic request key only for the same explicit environment', async ({ page }) => {
  await sessionEnvironmentFixture(page);
  await page.route('**/api/v1/agents/managed/definition', route => route.fulfill({ json: { definition: {} } }));
  const requests: { body: string | null; key: string }[] = [];
  await page.route(url => url.pathname === '/v1/sessions', route => {
    requests.push({ body: route.request().postData(), key: route.request().headers()['idempotency-key'] });
    return route.abort('connectionreset');
  });
  await page.goto('/managed/sessions/new?agentId=managed');
  const select = page.getByRole('combobox', { name: 'Session environment' });
  const create = page.getByRole('button', { name: 'Create session' });
  await expect(select.locator('option:checked')).toHaveText('Automatic (first active environment)');
  await create.click();
  await expect(page.getByRole('alert')).toBeVisible();
  expect(JSON.parse(requests[0].body!)).toEqual({ agent: 'managed', environmentId: 'env-local' });
  expect(requests[0].key).toBeTruthy();

  await select.selectOption('env-local');
  await create.click();
  await expect(page.getByRole('alert')).toBeVisible();
  expect(requests[1]).toEqual(requests[0]);

  await select.selectOption('env-cloud');
  await create.click();
  await expect(page.getByRole('alert')).toBeVisible();
  expect(requests).toHaveLength(3);
  expect(JSON.parse(requests[2].body!)).toEqual({ agent: 'managed', environmentId: 'env-cloud' });
  expect(requests[2].key).toBeTruthy();
  expect(requests[2].key).not.toBe(requests[0].key);
});

test('New Managed session discovers an environment created after the form opened', async ({ page }) => {
  await sessionEnvironmentFixture(page);
  await page.route('**/api/v1/agents/managed/definition', route => route.fulfill({ json: { definition: {} } }));
  const environment = { id: 'shared', name: 'New shared environment', type: 'self_hosted' };
  let available = false;
  await page.route('**/api/environments', route => {
    expect(route.request().method()).toBe('GET');
    return route.fulfill({ json: available ? [environment] : [] });
  });
  await page.goto('/managed/sessions/new?agentId=managed');
  const select = page.getByRole('combobox', { name: 'Session environment' });
  const create = page.getByRole('button', { name: 'Create session' });
  await expect(create).toBeEnabled();
  available = true;
  let submissions = 0;
  await page.route(url => url.pathname === '/v1/sessions', route => {
    submissions++;
    expect(route.request().postDataJSON().environmentId).toBe(environment.id);
    return route.fulfill({ status: 400, json: { error: 'unsupported' } });
  });
  await create.click();
  await expect(select).toHaveAccessibleDescription(/click Create session to use New shared environment/i);
  expect(submissions).toBe(0);
  await create.click();
  await expect(page.getByRole('alert')).toHaveText('unsupported');
  expect(submissions).toBe(1);
});

test('New Managed session scopes Durable guidance and API errors to the selected environment', async ({ page }) => {
  const preset = Promise.withResolvers<void>();
  await sessionEnvironmentFixture(page, preset.promise);
  let agentUnavailable = true;
  await page.route('**/api/v1/agents/managed/definition', route => agentUnavailable
    ? route.fulfill({ status: 503, json: { error: 'Agent definition temporarily unavailable' } })
    : route.fallback());
  const delayedError = Promise.withResolvers<void>();
  const keys: string[] = [];
  const compatible = sessionResource('compatible', 'managed', 'env-self_hosted');
  await page.route('**/v1/sessions/compatible', route => route.fulfill({ json: compatible }));
  await page.route('**/v1/sessions/compatible/requests', route => route.fulfill({ json: {} }));
  await page.route(url => url.pathname === '/v1/sessions', async route => {
    const request = route.request();
    expect(request.method()).toBe('POST');
    expect(request.postDataJSON()).toEqual({ agent: 'managed', environmentId: 'env-self_hosted' });
    keys.push(request.headers()['idempotency-key']);
    if (keys.length === 2) await delayedError.promise;
    if (keys.length === 2) await route.abort('connectionreset');
    else if (keys.length === 1) await route.fulfill({ status: 400, json: { error: 'invalid_request' } });
    else await route.fulfill({ json: compatible });
  });

  await page.goto('/managed/sessions/new?agentId=managed');
  const select = page.getByRole('combobox', { name: 'Session environment' });
  const create = page.getByRole('button', { name: 'Create session' });
  const hint = /cloud or local environment for Managed Durable/i;
  await expect(page.getByRole('alert')).toContainText('Agent definition temporarily unavailable');
  await expect(create).toBeDisabled();
  expect(keys).toHaveLength(0);
  agentUnavailable = false;
  await page.getByRole('button', { name: 'Retry loading' }).click();
  await expect(create).toBeDisabled();
  preset.resolve();
  await expect(select).toHaveValue('env-self_hosted');
  await expect(select).toHaveAccessibleDescription(hint);
  await create.click();
  await expect(page.getByRole('alert')).toHaveText('invalid_request');
  await select.selectOption('env-local');
  await expect(page.getByRole('alert')).toHaveCount(0);
  await expect(page.getByText(hint)).toHaveCount(0);
  await expect(select).toHaveAccessibleDescription('');

  await select.selectOption({ label: 'Agent default environment' });
  await expect(select).toHaveAccessibleDescription(hint);
  await create.click();
  await expect.poll(() => keys.length).toBe(2);
  await select.selectOption('env-cloud');
  delayedError.resolve();
  await expect(create).toBeEnabled();
  await expect(page.getByRole('alert')).toHaveCount(0);
  await expect(page.getByText(hint)).toHaveCount(0);
  await expect(select).toHaveAccessibleDescription('');

  await select.selectOption('env-self_hosted');
  await create.click();
  await expect(page).toHaveURL(/\/managed\/sessions\/compatible$/);
  expect(keys[0]).toBeTruthy();
  expect(keys).toEqual([keys[0], keys[0], keys[0]]);
});

for (const change of ['environment', 'Agent', 'title']) {
  test(`New Managed session stays on the form after changing ${change} during a successful create`, async ({ page }) => {
    await sessionEnvironmentFixture(page);
    const response = Promise.withResolvers<void>();
    const keys: string[] = [];
    await page.route(url => url.pathname === '/v1/sessions', async route => {
      const request = route.request();
      const { agent, environmentId, title } = request.postDataJSON();
      keys.push(request.headers()['idempotency-key']);
      if (keys.length === 2) {
        expect(title).toBe('Revised title');
        await route.fulfill({ status: 400, json: { error: 'Revised request rejected' } });
        return;
      }
      await response.promise;
      await route.fulfill({ json: sessionResource('old-session', agent, environmentId) });
    });
    await page.goto('/managed/sessions/new?agentId=managed');
    const select = page.getByRole('combobox', { name: 'Session environment' });
    await expect(select).toHaveValue('env-self_hosted');
    const create = page.getByRole('button', { name: 'Create session' });
    await Promise.all([page.waitForRequest(req => new URL(req.url()).pathname === '/v1/sessions' && req.method() === 'POST'), create.click()]);
    const expectedEnv = change === 'title' ? 'env-self_hosted' : 'env-cloud';
    if (change === 'title') await page.getByRole('textbox', { name: 'Session title' }).fill('Revised title');
    else if (change === 'environment') await select.selectOption('env-cloud');
    else {
      await page.getByRole('combobox', { name: 'Session Agent' }).click();
      await page.getByRole('option', { name: /Other agent/ }).click();
    }
    await expect(select).toHaveValue(expectedEnv);
    response.resolve();
    await expect(create).toBeEnabled();
    await expect(page).toHaveURL(/\/managed\/sessions\/new\?/);
    await expect(select).toHaveValue(expectedEnv);
    await expect(page.getByRole('alert')).toHaveCount(0);
    if (change === 'title') {
      await expect(page.getByRole('textbox', { name: 'Session title' })).toHaveValue('Revised title');
      await create.click();
      await expect(page.getByRole('alert')).toHaveText('Revised request rejected');
      expect(keys[1]).toBeTruthy();
      expect(keys[1]).not.toBe(keys[0]);
    }
  });
}

test('Endpoint contract provides authenticated Invocation snapshot, SSE and action examples', async ({ page }) => {
  await page.addInitScript(() => {
    Object.defineProperty(navigator, 'clipboard', { value: { writeText: async (value: string) => { (window as any).__copiedCode = value; } } });
  });
  await fixture(page, async (path, _route, json) => {
    if (path === '/api/v1/endpoints/review/readiness') { await json({ readiness: { state: 'ready' } }); return true; }
    if (path === '/api/v1/endpoints/review') { await json({ endpoint: { id: 'review', name: 'Review API', slug: 'review', maxPayloadBytes: 1048576, timeoutSeconds: 300, eventSchemaVersion: 'v1', status: 'published', invocationMode: 'job', targetType: 'team', targetRef: 'team', activeRelease: 2, authPolicy: { type: 'api_key' }, inputSchema: { type: 'object', properties: { topic: { type: 'string', default: 'release' } } } } }); return true; }
    return false;
  });
  await page.goto('/agent-center/endpoints/review?tab=contract');
  await page.getByText('API integration examples', { exact: true }).click();
  const submission = page.getByRole('heading', { name: '1. Submit a request', exact: true }).locator('..').locator('..');
  await submission.getByRole('button', { name: 'Copy', exact: true }).click();
  const copied = await page.evaluate(() => (window as any).__copiedCode);
  expect(copied).toContain('/invoke/v1/endpoints/review/jobs');
  expect(copied).toContain('X-API-Key: $ENDPOINT_TOKEN');
  expect(copied).toContain('Idempotency-Key: $REQUEST_KEY');
  expect(copied).toContain('"input"');
  await expect(page.getByRole('heading', { name: '2. Restore snapshot' })).toBeVisible();
  await expect(page.getByRole('heading', { name: '3. Stream events' })).toBeVisible();
  await expect(page.getByRole('heading', { name: '4. Respond to a required action' })).toBeVisible();
  await expect(page.locator('pre').filter({ hasText: '/invoke/v1/invocations/INVOCATION_ID/snapshot' }).first()).toBeVisible();
  await expect(page.locator('pre').filter({ hasText: 'Last-Event-ID: $CURSOR' })).toBeVisible();
  await expect(page.getByText('partial_succeeded', { exact: false }).first()).toBeVisible();
  await expect(page.locator('pre').filter({ hasText: '/invoke/v1/jobs/' })).toHaveCount(0);
});

test('Failed task shows its cause, retry errors and results with sibling artifacts', async ({ page }) => {
  let retried = false;
  const createdAt = '2026-09-09T00:00:00Z';
  await fixture(page, async (path, route, json) => {
    if (path === '/api/v1/agent-tasks/failed') { await json({ task: { id: 'failed', agentId: 'worker', issueId: 'issue', status: 'failed', version: 1, createdAt, errorCode: 'runtime_unavailable', errorMessage: 'The runtime disconnected.', result: { output: 'Partial review', artifacts: [{ name: 'review.txt', description: 'Preserved notes' }] }, inputs: [] } }); return true; }
    if (path === '/api/v1/execution-attempts') { await json({ attempts: [{ id: 'a1', attempt: 1, state: 'failed', createdAt, failureMessage: 'Host went offline' }, { id: 'a2', attempt: 2, state: 'failed', createdAt, failureMessage: 'Retry exhausted' }] }); return true; }
    if (path === '/api/v1/agent-tasks/failed/retry') { retried = true; await route.fulfill({ status: 409, contentType: 'application/json', body: JSON.stringify({ error: 'Reconnect the runtime first' }) }); return true; }
    return false;
  });
  await page.goto('/work/executions/tasks/failed');
  await expect(page.getByText('The runtime disconnected.', { exact: false })).toBeVisible();
  await expect(page.getByText('review.txt', { exact: true })).toBeVisible();
  await expect(page.getByRole('heading', { name: 'Attempt 2' })).toBeVisible();
  await expect(page.getByRole('link', { name: '← Execution' })).toHaveAttribute('href', '/work/executions');
  await page.getByRole('button', { name: 'Retry', exact: true }).click();
  await expect.poll(() => retried).toBe(true);
  await expect(page.getByRole('alert').filter({ hasText: 'Reconnect the runtime first' })).toBeVisible();
});


test('Developer can manage self_hosted environments, bind an Agent and select the session environment', async ({ page }) => {
  const environments: any[] = [];
  let definition = { id: 'managed', name: 'Managed reviewer', scope: 'user', version: 1, defaultEnvironmentId: '', defaultVaultIds: [], defaultMemoryStoreIds: [] };
  const agent = { id: 'managed', agentKey: 'managed', displayName: 'Managed reviewer', tenant: 'default', namespace: 'default', status: 'active', ownerRef: 'alice', ownerType: 'user' };
  let savedEnvironment: string | undefined;
  let submitted: unknown;
  await fixture(page, async (path, route, json) => {
    if (path === '/api/environments') {
      if (route.request().method() === 'POST') {
        const body = route.request().postDataJSON();
        environments.push({ id: 'worker-env', name: body.name, type: body.type, config: {}, createdAt: 1, updatedAt: 1 });
        await json(environments[0]);
      } else await json(environments);
      return true;
    }
    if (path === '/api/tool-workers/status') { await json({ harnessRuntimeInstanceId: 'brain', pendingWorkItems: 0, localSandboxRegistrySize: 0, workerHeartbeats: {}, sessionToolWorkerMetrics: {} }); return true; }
    if (path === '/api/v1/agents') { await json({ items: [agent] }); return true; }
    if (path === '/api/v1/agents/managed') { await json({ agent }); return true; }
    if (path === '/api/v1/agents/managed/definition') {
      if (route.request().method() === 'PATCH') {
        const body = route.request().postDataJSON();
        savedEnvironment = body.defaultEnvironmentId;
        definition = { ...definition, ...body, version: definition.version + 1 };
      }
      await json({ agent, definition }); return true;
    }
    if (path.endsWith('/bindings')) { await json({ items: [{ id: 'binding', agentId: 'managed', kind: 'managed', enabled: true, configuration: {} }] }); return true; }
    if (path.endsWith('/overview')) { await json({ readiness: { state: 'ready', reasons: [] }, runtime: {}, activity: {}, inventory: {}, summary: {} }); return true; }
    if (['/api/vaults', '/api/memory-stores', '/api/files'].includes(path)) { await json([]); return true; }
    return false;
  }, ['developer', 'member']);
  await page.goto('/agent-center/environments');
  await expect(page.getByRole('link', { name: 'Environments', exact: true })).toBeVisible();
  await page.getByRole('button', { name: /New environment/ }).click();
  await page.getByLabel('Name', { exact: true }).fill('My worker');
  await page.getByLabel('Type', { exact: true }).selectOption('self_hosted');
  await page.getByRole('button', { name: 'Create', exact: true }).click();
  await expect(page.getByText('My worker', { exact: true })).toBeVisible();
  expect(environments[0].type).toBe('self_hosted');
  await page.goto('/agent-center/agents/managed?tab=runtime');
  await page.getByLabel('Default environment', { exact: true }).selectOption('worker-env');
  await page.getByRole('button', { name: 'Save changes', exact: true }).click();
  await expect.poll(() => savedEnvironment).toBe('worker-env');
  await page.reload();
  await expect(page.getByLabel('Default environment', { exact: true })).toHaveValue('worker-env');
  await expect(page.getByRole('link', { name: 'Manage environments' })).toHaveAttribute('href', /\/agent-center\/environments/);
  const created = sessionResource('created', 'managed', 'worker-env');
  await page.route('**/v1/sessions/created', route => route.fulfill({ json: created }));
  await page.route('**/v1/sessions/created/requests', route => route.fulfill({ json: {} }));
  await page.route(url => url.pathname === '/v1/sessions', async route => {
    expect(route.request().method()).toBe('POST');
    submitted = route.request().postDataJSON();
    await route.fulfill({ json: created });
  });
  await page.goto('/managed/sessions');
  await page.getByRole('combobox', { name: 'Agent', exact: true }).selectOption('managed');
  await page.getByRole('link', { name: 'New session', exact: true }).click();
  const environment = page.getByRole('combobox', { name: 'Session environment' });
  await expect(environment).toHaveValue('worker-env');
  await expect(environment).toHaveAccessibleDescription(/cloud or local environment for Managed Durable/i);
  await page.getByRole('button', { name: 'Create session', exact: true }).click();
  await expect(page).toHaveURL(/\/managed\/sessions\/created$/);
  expect(submitted).toEqual({ agent: 'managed', environmentId: 'worker-env' });
});


test('Workflow session links use only the control-plane reference and never the runtime UUID', async ({ page }) => {
  const runtimeId = '61e1cdf1-dc37-46e0-a246-ffa934a32b6c';
  let sessionRef: string | undefined;
  await fixture(page, async (path, _route, json) => {
    if (path === '/api/v1/orchestration-runs/run/graph') {
      await json({ run: { id: 'run', state: 'waiting', mode: 'dynamic', createdAt: '2026-09-09T00:00:00Z' }, nodes: [{ id: 'node', nodeKey: 'review', type: 'agent', state: 'waiting', role: 'reviewer' }], edges: [], tasks: [{ id: 'task', agentId: 'agent', runNodeId: 'node', status: 'waiting' }], attempts: [{ id: 'attempt', agentTaskId: 'task', nodeId: 'node', runId: 'run', backendKind: 'hosted-runtime', attempt: 1, state: 'waiting', sessionId: runtimeId, sessionRef }] }); return true;
    }
    return false;
  });
  await page.goto('/work/executions/run');
  await expect(page.getByText('Session diagnostics are not available yet. See this task’s execution details.')).toBeVisible();
  await expect(page.locator(`a[href*="/work/sessions/${runtimeId}"]`)).toHaveCount(0);
  sessionRef = 'control-plane-session';
  await page.reload();
  const session = page.getByRole('link', { name: 'Session ↗', exact: true });
  await expect(session).toHaveAttribute('href', '/work/sessions/control-plane-session');
  await expect(page.locator(`a[href*="/work/sessions/${runtimeId}"]`)).toHaveCount(0);
});

test('Endpoint playground restores the submitted invocation after a browser refresh', async ({ page }) => {
  await fixture(page, async (path, _route, json) => {
    if (path === '/api/v1/endpoints/review/readiness') { await json({ readiness: { state: 'ready' } }); return true; }
    if (path === '/api/v1/endpoints/review') { await json({ endpoint: { id: 'review', name: 'Review API', slug: 'review', status: 'published', invocationMode: 'job', targetType: 'agent', targetRef: 'agent', authPolicy: { type: 'api_key' }, inputSchema: { type: 'object' } } }); return true; }
    if (path.endsWith('/credentials')) { await json({ items: [{ id: 'key', status: 'active', recoverable: true }] }); return true; }
    if (path.endsWith('/reveal')) { await json({ secret: 'application-secret' }); return true; }
    return false;
  });
  let submissions = 0;
  let snapshots = 0;
  await page.route('**/invoke/v1/**', async route => {
    const path = new URL(route.request().url()).pathname;
    const json = (value: unknown) => route.fulfill({ contentType: 'application/json', body: JSON.stringify(value) });
    expect(route.request().headers()['x-api-key']).toBe('application-secret');
    if (path.endsWith('/jobs')) { submissions++; return json({ invocationId: 'invocation-one', status: 'accepted' }); }
    if (path.endsWith('/snapshot')) { snapshots++; return json({ as_of: 'opaque-cursor', invocation: { id: 'invocation-one', status: 'completed' }, items: { final: { item: { role: 'assistant', content: [{ type: 'text', text: 'Persisted final answer' }] } } }, tools: {}, required_actions: {}, steps: {}, artifacts: {}, usage: {} }); }
    return json({ available_commands: [] });
  });
  await page.goto('/agent-center/endpoints/review?tab=playground');
  await expect(page.getByLabel('Application API credential')).toHaveValue('application-secret');
  await page.getByLabel('Input JSON').fill('{}');
  await page.getByRole('button', { name: 'Submit', exact: true }).click();
  await expect(page).toHaveURL(/invocation=invocation-one/);
  await expect(page.getByRole('region', { name: 'Invocation execution' })).toContainText('Persisted final answer');
  await page.reload();
  await expect(page.getByRole('region', { name: 'Invocation execution' })).toContainText('Persisted final answer');
  expect(submissions).toBe(1);
  expect(snapshots).toBeGreaterThanOrEqual(2);
  expect(page.url()).not.toContain('application-secret');
});
