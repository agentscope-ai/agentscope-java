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
