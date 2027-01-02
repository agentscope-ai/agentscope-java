// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { test, expect, type Page } from '@playwright/test';

// The same page reads the SDK inbox and the selected native session.
async function nativeSession(page: Page, submit: (key: string, body: unknown) => boolean) {
  await page.route('**/v1/sessions/**', route => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    if (!path.startsWith('/v1/')) return route.fallback();
    if (path.endsWith('/inbox')) return route.fulfill({ json: { items: [] } });
    if (path.endsWith('/events/stream')) return route.fulfill({ contentType: 'text/event-stream', body: ': heartbeat\n\n' });
    if (path === '/v1/sessions/native') return route.fulfill({ json: {
      id: 'native', agentId: 'worker', tenant: 'default', namespace: 'default', definitionVersion: 'v1', lifecycle: 'active', resource: {}, metadata: {},
      snapshot: { session: { sessionId: 'native' }, cursor: 'cursor', sequence: '1', runs: [
        { runId: 'previous', thread: { threadId: 'main' }, status: 'SUCCEEDED', output: { content: [{ type: 'text', text: 'Committed native answer' }] } },
      ], projection: { messages: {
        answer: { messageId: 'answer', sequence: '1', text: 'Committed native answer', complete: true },
      } } },
    } });
    const body = request.postDataJSON();
    switch (body.operation) {
      case 'capabilities': return route.fulfill({ json: {
        commands: ['submit', 'steer', 'convertQueuedToSteer', 'inject', 'respond', 'resume', 'signal', 'cancel', 'withdraw'],
        files: true, artifacts: true, checkpoints: true, restore: true, fork: true, budget: true, webhooks: false,
      } });
      case 'submit':
        return submit(request.headers()['idempotency-key'], body)
          ? route.fulfill({ json: { runId: 'turn' }, status: 202 })
          : route.fulfill({ json: { error: 'Ambiguous submit' }, status: 503 });
      case 'run': return route.fulfill({ json: { runId: 'turn', status: 'SUCCEEDED', revision: 2 } });
      case 'runs': return route.fulfill({ json: { items: [], cursor: null } });
      case 'artifacts': return route.fulfill({ json: { data: [], nextCursor: null } });
      default: return route.fulfill({ json: {} });
    }
  });
}

for (const archived of [false, true]) {
  test(`Managed Chat uses native snapshots and turns (${archived ? 'archived' : 'active'})`, async ({ page }) => {
    const token = `test.${Buffer.from(JSON.stringify({ username: 'alice', roles: ['admin'] })).toString('base64url')}.test`;
    await page.addInitScript(t => localStorage.setItem('managed_agents_token', t), token);
    const errors: string[] = [], legacyReads: string[] = [], turns: unknown[] = [];
    const keys: string[] = [];
    let exists = archived;
    page.on('pageerror', error => errors.push(error.message));
    const chat = { id: 'chat', tenant: 'default', namespace: 'default', creatorRef: 'alice',
      agentId: 'worker', agentName: 'Worker', sessionId: 'descriptor', runtimeSessionId: 'native',
      runtimeKind: 'managed', title: 'Native conversation', pinned: false, version: 1,
      status: archived ? 'archived' : 'active', createdAt: new Date().toISOString(), updatedAt: new Date().toISOString() };
    await page.route('**/api/**', async route => {
      const path = new URL(route.request().url()).pathname;
      if (!path.startsWith('/api/')) return route.continue();
      const json = (data: unknown, status = 200) => route.fulfill({ json: data, status });
      if (path === '/api/auth/dev-session') return route.fulfill({ status: 404 });
      if (path === '/api/auth/me') return json({ userId: 'alice', username: 'alice', roles: ['admin'], isAdmin: true });
      if (path === '/api/v1/me/scope') return json({ tenant: 'default', namespace: 'default', mode: 'single', selectorVisible: false,
        namespaces: [{ tenant: 'default', name: 'default', roles: ['admin'] }] });
      if (path === '/api/v1/chats' && route.request().method() === 'POST') { exists = true; return json({ chat }, 201); }
      if (path === '/api/v1/chats') {
        const query = new URL(route.request().url()).searchParams;
        return json({ items: exists && !query.has('deleted') && query.has('archived') === archived ? [chat] : [] });
      }
      if (path === '/api/v1/chat-agents') return json({ items: [{ id: 'worker', name: 'Worker', capability: { state: 'available' } }] });
      if (path === '/api/v1/chats/chat') return json({ chat });
      if (path === '/api/v1/sessions/descriptor') return json({ id: 'descriptor', sessionId: 'native',
        agentName: 'Worker', framework: 'managed', runtime: { kind: 'managed' }, namespace: 'default',
        phase: archived ? 'archived' : 'idle', capabilities: ['context-query', 'tasks-query', 'subagent-tasks-query'] });
      if (path.startsWith('/api/v1/sessions/') && path.includes('/events')) legacyReads.push(path);
      return json({ items: [], preferences: {} });
    });
    await nativeSession(page, (key, body) => {
      keys.push(key);
      turns.push(body);
      return turns.length > 1;
    });
    await page.goto(archived ? '/work/chat?chat=chat' : '/work/chat?new=1&agent=worker');
    if (!archived) {
      await page.getByPlaceholder('What would you like to work through?').fill('First message');
      await page.getByRole('button', { name: 'Send message', exact: true }).click();
      await expect(page.getByLabel('消息', { exact: true })).toHaveValue('First message');
      await page.getByRole('button', { name: '发送', exact: true }).click();
      await expect.poll(() => turns.length).toBe(2);
      expect(keys[0]).toBeTruthy();
      expect(keys[0]).toBe(keys[1]);
      expect(turns[0]).toEqual(turns[1]);
      await expect(page.getByLabel('消息', { exact: true })).toHaveValue('');
    }
    await expect(page.getByText('Committed native answer', { exact: true })).toBeVisible();
    await expect(page.getByRole('link', { name: 'Create issue' })).toBeVisible();
    if (archived) await expect(page.getByLabel('消息', { exact: true })).toHaveCount(0);
    else {
      await page.getByLabel('消息', { exact: true }).fill('Follow up');
      await page.getByRole('tab', { name: 'CLI' }).click();
      await expect(page.getByRole('tabpanel')).toContainText("cli open 'native'");
      await page.getByRole('tab', { name: 'CLI' }).press('ArrowRight');
      await expect(page.getByRole('tabpanel', { name: 'Agent SDK' })).toContainText('client.open("native")');
      await page.getByRole('button', { name: 'Java', exact: true }).click();
      await expect(page.getByRole('tabpanel')).toContainText('var id = "native"');
      await page.getByRole('tab', { name: 'ACP' }).click();
      await expect(page.getByRole('tabpanel')).toContainText('session/load');
      await page.getByRole('tab', { name: 'App' }).click();
      await expect(page.getByRole('tabpanel')).toContainText('/session native status');
      await page.getByRole('tab', { name: 'Web Chat' }).click();
      await expect(page.getByLabel('消息', { exact: true })).toHaveValue('Follow up');
      await page.getByRole('button', { name: '发送', exact: true }).click();
      await expect.poll(() => turns.length).toBe(3);
      expect(keys[2]).not.toBe(keys[1]);
      expect(turns[2]).toEqual({ operation: 'submit', payload: { input: { schemaVersion: '1', content: [{ type: 'text', text: 'Follow up' }] } } });
    }
    await page.getByRole('button', { name: '执行详情', exact: true }).click();
    const details = page.getByRole('dialog');
    await expect(details.getByText('Committed native answer', { exact: true })).toBeVisible();
    if (archived) await expect(details.getByLabel('New turn message')).toHaveCount(0);
    await page.keyboard.press('Escape');
    await expect(details).toHaveCount(0);
    expect(legacyReads).toEqual([]);
    await page.getByRole('link', { name: 'Session diagnostics' }).click();
    await expect(page.getByText('Committed native answer', { exact: true })).toBeVisible();
    expect(legacyReads).toEqual([]);
    expect(errors).toEqual([]);
  });
}

test('a session can become the source of a private issue without copying its messages', async ({ page }) => {
  const token = `test.${Buffer.from(JSON.stringify({ username: 'alice', roles: ['admin'] })).toString('base64url')}.test`;
  await page.addInitScript(t => localStorage.setItem('managed_agents_token', t), token);
  const createdAt = new Date().toISOString();
  let issue: Record<string, unknown> | undefined;
  await page.route('**/api/**', async route => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    if (!path.startsWith('/api/')) return route.continue();
    const json = (data: unknown) => route.fulfill({ json: data });
    if (path === '/api/auth/dev-session') return route.fulfill({ status: 404 });
    if (path === '/api/auth/me') return json({ userId: 'alice', username: 'alice', roles: ['admin'], isAdmin: true });
    if (path === '/api/v1/me/scope') return json({ tenant: 'default', namespace: 'default', mode: 'single',
      namespaces: [{ tenant: 'default', name: 'default', roles: ['admin'] }] });
    if (path === '/api/v1/issues' && request.method() === 'POST') {
      issue = { ...request.postDataJSON(), id: 'goal', identifier: 'WORK-1', kind: 'user_work',
        status: 'open', creator: { type: 'human', ref: 'alice' }, version: 1, createdAt, updatedAt: createdAt };
      return json({ issue });
    }
    if (path === '/api/v1/issues/goal') return json({ issue });
    return json({ items: [], runs: [], events: [], summary: {}, agents: [] });
  });
  await page.goto('/work/issues?new=1&fromSession=native');
  const draft = page.getByRole('dialog');
  await expect(draft.getByLabel('New issue sharing')).toHaveValue('private');
  await expect(draft.getByRole('textbox', { name: 'Description' })).toHaveValue('');
  await draft.getByPlaceholder('What needs to be done?').fill('Publish the result');
  expect(issue).toBeUndefined();
  await draft.getByRole('button', { name: 'Create issue' }).click();
  await expect(page.getByRole('link', { name: 'View original chat' })).toHaveAttribute('href', /[?&]session=native(&|$)/);
  expect(issue).toMatchObject({ access: { mode: 'private' }, title: 'Publish the result', description: '',
    sourceType: 'managed-session', sourceRef: 'native', contextRefs: { sessionId: 'native' } });
});

test('native execution keeps an initial draft after mount', async ({ page }) => {
  const submissions: Array<{ key: string | undefined; body: unknown }> = [];
  await page.route('**/api/**', route => new URL(route.request().url()).pathname.startsWith('/api/')
    ? route.fulfill({ json: { localDev: true, items: [] } }) : route.continue());
  await nativeSession(page, (key, body) => {
    submissions.push({ key, body });
    return submissions.length > 1;
  });
  await page.goto('/');
  await page.evaluate(async () => {
    const { default: React } = await import('/node_modules/.vite/deps/react.js');
    const { default: ReactDOM } = await import('/node_modules/.vite/deps/react-dom_client.js');
    const { default: SessionExecution } = await import('/src/components/SessionExecution.tsx');
    const container = document.createElement('div'); document.body.replaceChildren(container);
    ReactDOM.createRoot(container).render(React.createElement(SessionExecution, { sessionId: 'native', initialMessage: 'Retained retry draft', initialRequestKey: 'original-submit-key' }));
  });
  await expect(page.getByLabel('New turn message')).toHaveValue('Retained retry draft');
  await page.getByRole('button', { name: 'Send', exact: true }).click();
  await expect(page.getByRole('alert')).toHaveText('Ambiguous submit');
  await page.getByRole('button', { name: 'Send', exact: true }).click();
  await expect.poll(() => submissions.length).toBe(2);
  expect(submissions[0].key).toBe('original-submit-key');
  expect(submissions[0]).toEqual(submissions[1]);
});

async function openApprovalHistory(page: Page, exportResponse?: Promise<void>) {
  let commands: string[] = [];
  const sessions = [
    { id: 'review', title: 'Review report', tool: 'read_report' },
    { id: 'export', title: 'Export summary', tool: 'export_summary' },
    { id: 'readonly', title: 'Read-only review', tool: 'review_only' },
    { id: 'waiting', title: 'Await delivery', tool: '' },
  ];
  const decisions = new Map<string, boolean>();
  const writes: { session: string; body: unknown; key: string }[] = [];
  const errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/api/**', route => {
    const path = new URL(route.request().url()).pathname;
    if (!path.startsWith('/api/')) return route.continue();
    if (path === '/api/auth/dev-session' || path === '/api/auth/me')
      return route.fulfill({ json: { token: 'local-test', userId: 'reviewer', username: 'reviewer', roles: ['admin'] } });
    if (path === '/api/v1/me/scope') return route.fulfill({ json: { tenant: 'default', namespace: 'default',
      mode: 'single', namespaces: [{ tenant: 'default', name: 'default', roles: ['admin'] }] } });
    return route.fulfill({ json: { items: [], preferences: {} } });
  });
  await page.route('**/v1/sessions/**', async route => {
    const request = route.request(), path = new URL(request.url()).pathname;
    if (path === '/v1/sessions/inbox') return route.fulfill({ json: { items: sessions.map(s => ({
      sessionId: s.id, title: s.title, agentId: 'worker', version: 1, lifecycle: 'active', updatedAt: 1,
    })) } });
    const [, , , id, resource] = path.split('/');
    const session = sessions.find(s => s.id === id);
    if (!session) throw Error('Unexpected session: ' + path);
    const runId = 'turn-' + id, interactionId = 'confirm-' + id;
    if (resource === 'events') return route.fulfill({ contentType: 'text/event-stream', body: ': heartbeat\n\n' });
    if (resource === 'requests') {
      const body = request.postDataJSON();
      if (body.operation === 'capabilities') return route.fulfill({ json: { commands: id === 'readonly' ? commands : ['respond', 'respondTask', 'steerTask'] } });
      if (body.operation === 'taskTree') return route.fulfill({ json: { active: 1, succeeded: 0, failed: 0, cancelled: 0, pending: 1,
        tasks: [{ sessionId: id, runId, rootRunId: runId, worker: 'router', status: 'WAITING', pending: [] },
          { sessionId: 'child', runId: 'child-turn', rootRunId: runId, parentId: id, parentRunId: runId, worker: 'worker', status: 'PAUSED',
            pending: [{ id: 'child-confirm', kind: 'confirmation', call: { name: 'review_child' } }] }] } });
      expect(body.operation).toBe('respond');
      writes.push({ session: id, body, key: request.headers()['idempotency-key'] });
      if (id === 'review' && writes.length === 1)
        return route.fulfill({ status: 503, json: { message: 'Approval response unavailable' } });
      if (id === 'export') await exportResponse;
      decisions.set(id, body.payload.response);
      return route.fulfill({ status: 202, json: { runId } });
    }
    const pending = !decisions.has(id), sequence = pending ? '1' : '2';
    return route.fulfill({ json: { id, tenant: 'default', namespace: 'default', lifecycle: 'active',
      agentId: 'worker', metadata: { title: session.title }, resource: { agentVersion: 1 },
      snapshot: { session: { sessionId: id }, cursor: 'cursor-' + sequence, sequence,
        runs: [...(id === 'readonly' ? [{ runId: 'queued', thread: { threadId: 'main' }, status: 'QUEUED', inputRevision: 1 }] : []),
          { runId, thread: { threadId: 'main' }, status: pending ? 'WAITING' : 'SUCCEEDED',
          ...(pending ? { waiting: { key: session.tool ? 'interaction:' + interactionId : 'delivery-ready', deadline: 0 } }
            : { output: { content: [{ type: 'text', text: session.title + (decisions.get(id) ? ' allowed' : ' denied') }] } }) }],
        projection: { interactions: session.tool ? { [interactionId]: { id: interactionId, turnId: runId, requestId: 'call-' + id,
          kind: 'confirmation', status: pending ? 'pending' : 'resolved', call: { name: session.tool, arguments: { report: id } } } } : {} },
      } } });
  });

  await page.goto('/work/chat');
  const history = page.getByRole('navigation', { name: '会话记录' });
  const open = (name: string) => history.getByRole('button', { name: new RegExp(name) }).click();
  return { open, writes, errors, setCommands: (next: string[]) => { commands = next; } };
}

test('distinguishes a pending approval from a turn waiting for an external result', async ({ page }) => {
  const { open, writes } = await openApprovalHistory(page);
  await open('Await delivery');
  await expect(page.getByText('等待外部结果', { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: '允许一次' })).toHaveCount(0);
  await open('Review report');
  await expect(page.getByText('等待审批', { exact: true })).toBeVisible();
  await expect(page.getByText('允许执行 read_report 吗？')).toBeVisible();
  await expect(page.getByText('等待外部结果', { exact: true })).toHaveCount(0);
  expect(writes).toEqual([]);
});

test('a private read-only user sees the pending approval without reply controls', async ({ page }) => {
  const { open, writes } = await openApprovalHistory(page);
  await open('Export summary');
  await expect(page.getByRole('button', { name: '允许一次' })).toBeVisible();
  await open('Read-only review');
  await expect(page.getByText('允许执行 review_only 吗？')).toBeVisible();
  await expect(page.getByText('等待有权限的成员审批')).toBeVisible();
  await expect(page.getByRole('button', { name: '允许一次' })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '拒绝', exact: true })).toHaveCount(0);
  expect(writes).toEqual([]);
});

test('Personal Chat follows individual command grants even when the private session stays active', async ({ page }) => {
  const { open, writes, setCommands } = await openApprovalHistory(page);
  const message = page.getByRole('textbox', { name: '消息', exact: true });
  const button = (name: string) => page.getByRole('button', { name, exact: true });
  const steer = button('给当前任务补充指令'), convert = button('改为补充指令'), cancel = button('取消任务');
  await open('Read-only review');
  await expect(page.getByText('允许执行 review_only 吗？')).toBeVisible();
  for (const control of [message, button('发送'), steer, convert, cancel]) await expect(control).toHaveCount(0);

  setCommands(['steer', 'cancel']);
  await button('重新同步').click();
  await expect(cancel).toHaveCount(2);
  await expect(convert).toHaveCount(0);
  await expect(message).toHaveCount(0);
  await steer.click();
  await message.fill('A steering draft');
  await expect(button('发送')).toBeEnabled();

  setCommands(['submit', 'convertQueuedToSteer']);
  await button('重新同步').click();
  await expect(convert).toBeVisible();
  await expect(steer).toHaveCount(0);
  await expect(cancel).toHaveCount(0);
  await message.press('Enter');
  await expect(page.getByRole('alert')).toContainText('再次发送将作为新问题');
  await expect(message).toHaveValue('A steering draft');
  setCommands([]);
  await button('重新同步').click();
  for (const control of [message, button('发送'), steer, convert, cancel]) await expect(control).toHaveCount(0);
  expect(writes).toEqual([]);
});

for (const [name, grant] of [['Export summary', true], ['Read-only review', false]] as const) {
  test(`child approvals in ${name} respect the root respondTask grant`, async ({ page }) => {
    const { open, writes } = await openApprovalHistory(page);
    await open(name);
    await page.getByRole('button', { name: '任务中心', exact: true }).click();
    await expect(page.getByText('review_child', { exact: true })).toBeVisible();
    for (const name of ['同意子任务', '拒绝子任务'])
      await expect(page.getByRole('button', { name, exact: true })).toHaveCount(grant ? 1 : 0);
    await expect(page.getByRole('button', { name: '补充指令', exact: true })).toHaveCount(grant ? 1 : 0);
    await expect(page.getByRole('button', { name: '取消子任务', exact: true })).toHaveCount(0);
    expect(writes).toEqual([]);
  });
}

test('retries the same approval after reopening its session without changing the other decision', async ({ page }) => {
  let releaseExport!: () => void;
  const exportResponse = new Promise<void>(resolve => { releaseExport = resolve; });
  const { open, writes, errors } = await openApprovalHistory(page, exportResponse);
  const allow = page.getByRole('button', { name: '允许一次' });
  const deny = page.getByRole('button', { name: '拒绝', exact: true });
  await open('Review report');
  await expect(page.getByText('等待审批', { exact: true })).toBeVisible();
  await expect(page.getByText('允许执行 read_report 吗？')).toBeVisible();
  await allow.click();
  await expect(page.getByRole('alert')).toHaveText('Approval response unavailable');

  await open('Export summary');
  await expect(page.getByText('允许执行 export_summary 吗？')).toBeVisible();
  await expect(page.getByText('允许执行 read_report 吗？')).toHaveCount(0);
  await deny.dblclick();
  await expect(deny).toBeDisabled();
  await open('Review report');
  await expect(page.getByText('允许执行 read_report 吗？')).toBeVisible();
  const replied = page.waitForResponse(response => response.url().endsWith('/export/requests') && response.status() === 202);
  releaseExport();
  await replied;
  await expect(page.getByText('Export summary denied')).toHaveCount(0);
  await page.reload();
  await expect(page.getByText('允许执行 read_report 吗？')).toBeVisible();
  await allow.click();
  await expect(page.getByText('Review report allowed')).toBeVisible();
  await page.reload();
  await expect(page.getByText('Review report allowed')).toBeVisible();
  await expect(allow).toHaveCount(0);
  await open('Export summary');
  await expect(page.getByText('Export summary denied')).toBeVisible();
  await expect(deny).toHaveCount(0);
  expect(errors).toEqual([]);
  expect(writes.map(w => [w.session, w.body])).toEqual(['review', 'export', 'review'].map(id => [id, {
    operation: 'respond', payload: { runId: 'turn-' + id, interactionId: 'confirm-' + id, response: id === 'review' },
  }]));
  expect(writes[0].key).toBeTruthy();
  expect(writes[1].key).toBeTruthy();
  expect(writes[1].key).not.toBe(writes[0].key);
  expect(writes[2].key).toBe(writes[0].key);
});

test('reuses the approval key after a 202 while the snapshot is still pending', async ({ page }) => {
  const { open } = await openApprovalHistory(page);
  const writes: { key: string; body: unknown }[] = [];
  await page.route('**/v1/sessions/export/requests', route => {
    const request = route.request(), body = request.postDataJSON();
    if (body.operation !== 'respond') return route.fallback();
    writes.push({ key: request.headers()['idempotency-key'], body });
    return route.fulfill({ status: 202, json: { runId: 'turn-export' } });
  });
  await open('Export summary');
  const deny = page.getByRole('button', { name: '拒绝', exact: true });
  await deny.click();
  await expect(deny).toBeEnabled();
  await deny.click();
  await expect.poll(() => writes.length).toBe(2);
  expect(writes[0].key).toBeTruthy();
  expect(writes[1]).toEqual(writes[0]);
});

test('a withdrawal retires only the matching unacknowledged approval key', async ({ page }) => {
  const { open } = await openApprovalHistory(page);
  const runId = 'turn-export', interactionId = 'confirm-export', key = 'interaction:native';
  const signals: Record<string, { turnId: string; key: string; signalId: string; status: string }> = {};
  const requests: string[] = [];
  let sequence = 1;
  await page.route(url => url.pathname === '/v1/sessions/export', route => route.fulfill({ json: {
    id: 'export', tenant: 'default', namespace: 'default', lifecycle: 'active',
    agentId: 'worker', metadata: { title: 'Export summary' }, resource: { agentVersion: 1 },
    snapshot: { session: { sessionId: 'export' }, cursor: 'cursor-' + sequence, sequence: String(sequence),
      runs: [{ runId, thread: { threadId: 'main' }, status: 'PAUSED' }],
      projection: { signals, interactions: { [interactionId]: {
        id: interactionId, turnId: runId, requestId: 'native', key, kind: 'confirmation',
        status: 'pending', call: { name: 'export_summary' },
      } } },
    },
  } }));
  await page.route('**/v1/sessions/export/requests', route => {
    const body = route.request().postDataJSON();
    if (body.operation !== 'respond') return route.fallback();
    expect(body.payload).toEqual({ runId, interactionId, response: false });
    const signalId = route.request().headers()['idempotency-key'];
    requests.push(signalId);
    if (requests.length === 2)
      return route.fulfill({ status: 503, json: { message: 'Replacement response unavailable' } });
    signals['entry-' + requests.length] = { turnId: runId, key, signalId, status: 'accepted' };
    sequence++;
    if (requests.length === 1)
      return route.fulfill({ status: 503, json: { message: 'Approval acknowledgement lost' } });
    return route.fulfill({ status: 202, json: { runId } });
  });
  await open('Export summary');
  const deny = page.getByRole('button', { name: '拒绝', exact: true });
  await deny.click();
  await expect(page.getByRole('alert')).toHaveText('Approval acknowledgement lost');
  await page.reload();
  await expect(page.locator('article[data-turn="turn-export"]')).toBeVisible();
  await expect(page.getByText('等待审批', { exact: true })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '允许一次' })).toHaveCount(0);
  await expect(deny).toHaveCount(0);
  expect(requests).toHaveLength(1);
  expect(requests[0]).toBeTruthy();

  signals['entry-1'].status = 'withdrawn';
  sequence++;
  await page.reload();
  await expect(page.getByText('允许执行 export_summary 吗？')).toBeVisible();
  await deny.click();
  await expect(page.getByRole('alert')).toHaveText('Replacement response unavailable');
  expect(requests[1]).toBeTruthy();
  expect(requests[1]).not.toBe(requests[0]);
  await page.reload();
  await deny.click();
  await expect(deny).toHaveCount(0);
  expect(requests).toEqual([requests[0], requests[1], requests[1]]);
});
