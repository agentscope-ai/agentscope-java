// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { test, expect, type Page } from '@playwright/test';
import { mockConsoleApi } from './console-fixture';

type CreateBody = { agent: string; title: string; environmentId?: string };
type Session = CreateBody & { id: string };

async function personalChat(page: Page, firstReply: 'lost' | Promise<void>) {
  const attempts: { key: string; body: CreateBody }[] = [];
  const accepted = new Map<string, Session>();
  const existing = { id: 'existing', agent: 'writer', title: 'Existing conversation' };
  const sessions = () => [existing, ...accepted.values()];
  await mockConsoleApi(page, async (path, route, json) => {
    if (path === '/api/user/devices') {
      await json([{ id: 'laptop', name: 'Laptop', online: true }]);
      return true;
    }
    if (path === '/api/user/devices/laptop' && route.request().method() === 'DELETE') {
      await route.fulfill({ status: 204 });
      return true;
    }
    if (path !== '/api/v1/agents') return false;
    await json({ items: ['writer', 'reviewer'].map(id => ({
      id, displayName: id, agentKey: id, status: 'active', tenant: 'default', namespace: 'default',
    })) });
    return true;
  }, { kind: 'personal' });
  await page.route(url => url.pathname === '/v1/sessions', async route => {
    const request = route.request();
    expect(request.method()).toBe('POST');
    const key = request.headers()['idempotency-key'];
    const body: CreateBody = request.postDataJSON();
    attempts.push({ key, body });
    const session = accepted.get(key) ?? { ...body, id: 'created-' + (accepted.size + 1) };
    accepted.set(key, session);
    // The session is committed before the client receives (or loses) the acknowledgment.
    if (attempts.length === 1) {
      if (firstReply === 'lost') return route.abort('connectionreset');
      await firstReply;
    }
    return route.fulfill({ status: 201, json: { id: session.id } });
  });
  await page.route('**/v1/sessions/**', route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/v1/sessions/inbox') {
      if (route.request().postDataJSON().view !== 'recent') return route.fulfill({ json: { items: [] } });
      return route.fulfill({ json: { items: sessions().map(s => ({
        sessionId: s.id, title: s.title, agentId: s.agent, version: 1, lifecycle: 'active', updatedAt: 1,
      })) } });
    }
    const [, , , id, resource] = path.split('/');
    if (resource === 'events') return route.fulfill({ contentType: 'text/event-stream', body: ': heartbeat\n\n' });
    if (resource === 'requests') return route.fulfill({ json: {} });
    const session = sessions().find(s => s.id === id);
    if (!session) return route.fulfill({ status: 404 });
    return route.fulfill({ json: { id, agentId: session.agent, tenant: 'default', namespace: 'default',
      lifecycle: 'active', metadata: { title: session.title }, resource: { agentVersion: 1 },
      snapshot: { session: { sessionId: id }, cursor: 'cursor', sequence: '0', runs: [] },
    } });
  });
  await page.goto('/work/chat');
  return {
    attempts, create: page.getByRole('button', { name: '创建会话', exact: true }),
    title: page.getByRole('textbox', { name: '会话标题' }),
    agent: page.getByRole('combobox', { name: 'Agent', exact: true }),
    history: page.getByRole('navigation', { name: '会话记录' }),
  };
}

test('personal Chat retries a lost create response with the same key and starts a fresh session on demand', async ({ page }) => {
  const { attempts, create, title, history } = await personalChat(page, 'lost');
  await title.fill('Daily review');
  await create.click();
  await expect(page.getByRole('alert')).toBeVisible();
  expect(attempts).toHaveLength(1);
  const first = attempts[0];
  expect(first.key).toBeTruthy();
  expect(first.body).toMatchObject({ agent: 'writer', title: 'Daily review' });

  await title.fill('Unsubmitted edit');
  await title.fill('Daily review');
  await create.click();
  await expect.poll(() => attempts.length).toBe(2);
  expect(attempts[1]).toEqual(first);
  await expect(page).toHaveURL(url => url.searchParams.get('session') === 'created-1');
  const reviews = history.getByRole('button', { name: /Daily review/ });
  await expect(reviews).toHaveCount(1);

  await page.getByRole('button', { name: '新建会话', exact: true }).click();
  await title.fill('Daily review');
  await create.click();
  await expect(page).toHaveURL(url => url.searchParams.get('session') === 'created-2');
  expect(attempts).toHaveLength(3);
  expect(attempts[2].body).toEqual(first.body);
  expect(attempts[2].key).toBeTruthy();
  expect(attempts[2].key).not.toBe(first.key);
  await expect(reviews).toHaveCount(2);
});

async function startWithDelayedReply(page: Page, prepare?: () => Promise<unknown>) {
  const reply = Promise.withResolvers<void>();
  const form = await personalChat(page, reply.promise);
  await prepare?.();
  await form.create.click();
  await expect.poll(() => form.attempts.length).toBe(1);
  async function deliverReply() {
    const received = page.waitForResponse(response => new URL(response.url()).pathname === '/v1/sessions' && response.status() === 201);
    reply.resolve();
    await (await received).finished();
  }
  return { ...form, deliverReply };
}

test('restoring the original Agent retries its request without accepting its late receipt', async ({ page }) => {
  const { agent, create, attempts, deliverReply } = await startWithDelayedReply(page);
  await agent.selectOption('reviewer');
  await agent.selectOption('writer');
  await deliverReply();
  await create.click();
  await expect(page).toHaveURL(url => url.searchParams.get('session') === 'created-1');
  expect(attempts).toHaveLength(2);
  expect(attempts[1]).toEqual(attempts[0]);
});

test('changing the personal Chat Agent while creating preserves the new target and uses a fresh key', async ({ page }) => {
  const { agent, create, attempts, deliverReply } = await startWithDelayedReply(page);
  await agent.selectOption('reviewer');
  await deliverReply();
  await expect(agent).toHaveValue('reviewer');
  await create.click();
  await expect(page).toHaveURL(url => url.searchParams.get('session') === 'created-2');
  expect(attempts.map(a => a.body.agent)).toEqual(['writer', 'reviewer']);
  expect(attempts[1].key).toBeTruthy();
  expect(attempts[1].key).not.toBe(attempts[0].key);
});

test('personal Chat explains an explicit self-hosted selection and submits either environment unchanged', async ({ page }) => {
  const reply = Promise.withResolvers<void>();
  const { attempts, create } = await personalChat(page, reply.promise);
  await page.route('**/api/v1/agents/writer/versions', route => route.fulfill({ json: { versions: [] } }));
  await page.route('**/api/environments', route => route.fulfill({ json: [
    { id: 'env-42', name: '计算节点 A', type: 'self_hosted' },
    { id: 'env-17', name: '计算节点 B', type: 'local' },
  ] }));
  await page.getByText('版本与执行环境', { exact: true }).click();
  const environment = page.getByRole('combobox', { name: '执行环境' });
  const hint = /Managed Durable 支持 cloud 和 local.*自托管.*服务端支持/;
  await expect(environment.getByRole('option', { name: '计算节点 A' })).toBeAttached();
  await expect(environment).toHaveValue('');
  await expect(page.getByText(hint)).toHaveCount(0);
  await expect(environment).toHaveAccessibleDescription('');

  await environment.selectOption('env-42');
  await expect(page.getByText(hint)).toBeVisible();
  await expect(environment).toHaveAccessibleDescription(hint);
  await create.click();
  await expect.poll(() => attempts.map(a => a.body.environmentId)).toEqual(['env-42']);

  // Keep the same form mounted while the compatible service acknowledges the first create.
  await environment.selectOption('env-17');
  await expect(page.getByText(hint)).toHaveCount(0);
  await expect(environment).toHaveAccessibleDescription('');
  const hostedReply = page.waitForResponse(r => new URL(r.url()).pathname === '/v1/sessions' && r.status() === 201);
  reply.resolve();
  expect(await (await hostedReply).json()).toEqual({ id: 'created-1' });
  await create.click();
  await expect(page).toHaveURL(url => url.searchParams.get('session') === 'created-2');
  expect(attempts.map(a => a.body.environmentId)).toEqual(['env-42', 'env-17']);
});

test('switching to an existing personal Chat stays there after a late create response', async ({ page }) => {
  const { history, attempts, deliverReply } = await startWithDelayedReply(page);
  const existing = history.getByRole('button', { name: /Existing conversation/ });
  await existing.click();
  await expect(existing).toHaveAttribute('aria-current', 'true');
  await deliverReply();
  await page.getByRole('button', { name: '会话管理' }).click();
  await expect(page).toHaveURL(url => url.searchParams.get('session') === 'existing');
  await expect(existing).toHaveAttribute('aria-current', 'true');
  expect(attempts).toHaveLength(1);
});

test('returning from CLI can open the accepted personal Chat without creating another one', async ({ page }) => {
  const { create, attempts, deliverReply } = await startWithDelayedReply(page);
  const cli = page.getByRole('tab', { name: 'CLI', exact: true });
  await cli.click();
  await deliverReply();
  await page.getByRole('button', { name: '返回 Web Chat' }).click();
  await create.click();
  await expect(page).toHaveURL(url => url.searchParams.get('session') === 'created-1');
  expect(attempts).toHaveLength(2);
  expect(attempts[1]).toEqual(attempts[0]);
});

test('a late create receipt respects device revocation in the personal Chat form', async ({ page }) => {
  const device = page.getByRole('combobox', { name: '工具执行位置' });
  const { create, attempts, deliverReply } = await startWithDelayedReply(page, () => device.selectOption('laptop'));
  page.once('dialog', dialog => dialog.accept());
  await page.getByRole('button', { name: '撤销配对' }).click();
  await expect(device).toHaveValue('');
  await deliverReply();
  await create.click();
  await expect(page).toHaveURL(url => url.searchParams.get('session') === 'created-2');
  expect(attempts[0].body).toHaveProperty('deviceId', 'laptop');
  expect(attempts[1].body).not.toHaveProperty('deviceId');
  expect(attempts[1].key).not.toBe(attempts[0].key);
});
