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

import { expect, test, type Page } from '@playwright/test';

type Command = { operation: string; payload: { runId?: string; input?: unknown } };
async function openExecution(page: Page, options: {
  observerUnavailable?: boolean; failFirstWrite?: boolean; finishWithoutObserver?: boolean;
  confirmation?: { key: string; callId: string };
  liveApproval?: boolean;
  resync?: boolean; secondTurn?: 'keep' | 'remove'; sharedMember?: boolean;
} = {}) {
  const { observerUnavailable, failFirstWrite, finishWithoutObserver, confirmation } = options;
  const writes: Array<{ path: string; event: Command; key?: string }> = [];
  const requests: string[] = [];
  const streamHeaders: Record<string, string>[] = [];
  const user = options.sharedMember ? { userId: 'member', username: 'member', roles: ['user'], isAdmin: false }
    : { userId: 'u', username: 'local-test', roles: ['admin'], isAdmin: true };
  const namespace = options.sharedMember ? 'engineering' : 'default';
  let attempts = 0, cancelAttempts = 0, turnReads = 0;
  const run = { runId: 't', status: observerUnavailable && !finishWithoutObserver ? 'SUCCEEDED' : 'RUNNING', revision: 1,
    ...(confirmation && { status: 'WAITING', waiting: { key: confirmation.key } }) };
  let sequence = 1, wakeStream: (() => void) | undefined;
  let releaseResync!: () => void;
  const resyncGate = new Promise<void>(resolve => { releaseResync = resolve; });
  const runs = () => options.secondTurn && !(sequence === 8 && options.secondTurn === 'remove') ? [run, { ...run, runId: 'other' }] : [run];
  const frames: string[] = [], signals: Record<string, Record<string, unknown>> = {};
  function signal(status: 'accepted' | 'withdrawn', signalId: string) {
    const data = { id: `signal-${signalId}`, signalId, turnId: 't', status,
      ...(status === 'accepted' && { key: confirmation!.key }) };
    signals[data.id] = { ...signals[data.id], ...data };
    sequence++;
    frames.push('data: ' + JSON.stringify({ schemaVersion: '1', session: { sessionId: 's' }, turnId: 't',
      eventId: 'e' + sequence, sequence: String(sequence), cursor: 'c' + sequence, type: 'signal.' + status, data }) + '\n\n');
    wakeStream?.();
  }
  const projection = confirmation ? { signals, interactions: { approval: {
    id: 'approval', turnId: 't', key: confirmation.key, kind: 'confirmation', status: 'pending', call: { name: 'read', callId: confirmation.callId },
  } } } : {};
  await page.route('**/api/**', route => {
    const path = new URL(route.request().url()).pathname;
    if (!path.startsWith('/api/')) return route.continue();
    if (path === '/api/auth/dev-session') return route.fulfill({ json: { token: 'local-test', ...user } });
    if (path === '/api/auth/me') return route.fulfill({ json: user });
    if (path === '/api/v1/me/scope') return route.fulfill({ json: { tenant: 'default', namespace, mode: 'single', selectorVisible: false, namespaces: [{ tenant: 'default', name: namespace, ...(options.sharedMember && { kind: 'shared' }), roles: [options.sharedMember ? 'member' : 'admin'] }] } });
    return route.fulfill({ json: { items: [], summary: { attentionTotal: 0 }, preferences: {} } });
  });
  await page.route('**/v1/sessions/s**', async route => {
    const request = route.request(), url = new URL(request.url()); requests.push(url.pathname);
    if (request.method() === 'POST') {
      const event = request.postDataJSON() as Command;
      requests.push(event.operation);
      if (event.operation === 'artifacts') return options.sharedMember
        ? route.fulfill({ status: 403, json: { message: 'Artifact access is unavailable' } })
        : route.fulfill({ json: {data:[], nextCursor:null} });
      if (event.operation === 'capabilities') return route.fulfill({ json: {files:false, artifacts:false, checkpoints:false, restore:false, fork:false} });
      if (event.operation === 'runs') return route.fulfill({ json: {items:runs(), cursor:null} });
      if (event.operation === 'run') {
        turnReads++;
        if (finishWithoutObserver && turnReads >= 2) run.status = 'SUCCEEDED';
        const output = !finishWithoutObserver || turnReads >= 4 ? 'Independent final result' : undefined;
        const requested = runs().find(value => value.runId === event.payload.runId);
        if (!requested) return route.fulfill({status:404, json:{message:'Run not found'}});
        return route.fulfill({ json: { ...requested, output: requested.status === 'SUCCEEDED' ? output : undefined } });
      }
      writes.push({ path: url.pathname, event, key: request.headers()['idempotency-key'] });
      if (failFirstWrite && (event.operation === 'cancel' ? ++cancelAttempts : ++attempts) === 1)
        return route.fulfill({ status: 503, json: { message: 'Temporary admission response failure' } });
      return route.fulfill({ status: event.operation === 'respond' ? 202 : 200, json: { runId: 't' } });
    }
    if (url.pathname.endsWith('/events/stream')) {
      streamHeaders.push(request.headers());
      if (options.resync) {
        if (streamHeaders.length === 1) {
          if (options.secondTurn) await resyncGate;
          sequence = 8;
          // Rotate the browser credential before recovery to catch reuse of stale stream headers.
          await page.evaluate(() => localStorage.setItem('managed_agents_token', 'renewed-test'));
          return route.fulfill({ contentType: 'text/event-stream', body: 'event: resync\ndata: {}\n\n' });
        }
        const event = { schemaVersion: '1', session: { namespace, sessionId: 's' }, runId: 't', turnId: 't',
          eventId: 'e9', sequence: '9', cursor: 'c9', type: 'message.completed', data: { messageId: 'live', text: 'Message after reattach' } };
        return route.fulfill({ contentType: 'text/event-stream', body: `id: c9\nevent: message.completed\ndata: ${JSON.stringify(event)}\n\n` });
      }
      if (observerUnavailable) return route.fulfill({status:503, json:{message:'Disconnected'}});
      if (options.liveApproval) {
        const after = Number(request.headers()['last-event-id'].slice(1));
        if (after === sequence) await new Promise<void>(resolve => { wakeStream = resolve; });
        return route.fulfill({ contentType: 'text/event-stream', body: frames.slice(after - 1).join('') });
      }
      return route.fulfill({contentType:'text/event-stream',body:': connected\\n\\n'});
    }
    if (!['/v1/sessions/s', '/v1/sessions/s2'].includes(url.pathname)) return route.fulfill({ status: 404 });
    const messages = options.resync && sequence === 8 ? { restored: { messageId: 'restored', turnId: 't', text: 'Recovered from snapshot', complete: true } } : {};
    await route.fulfill({ json: { id:url.pathname.split('/').pop(), tenant:'default', namespace, agentId:'a', definitionVersion:'v1', lifecycle:'active', createdAt:1, resource:{agentVersion:1},
      model:{alias:'default', provider:'openai',id:'fixture'},snapshot:{cursor:'c' + sequence,sequence:String(sequence),runs:runs(),projection: { ...projection, messages }} } });
  });
  await page.goto('/managed/sessions/s?tab=execution');
  await expect(page.getByRole('heading', { name: 'Execution', exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: 't', exact: true })).toBeVisible();
  return { writes, requests, signal, streamHeaders, releaseResync };
}

test('Execution restores a snapshot after resync and consumes events on the authenticated reattach', async ({ page }) => {
  const fixture = await openExecution(page, { resync: true });
  await expect(page.getByText('Recovered from snapshot', { exact: true })).toBeVisible();
  await expect(page.getByText('Message after reattach', { exact: true })).toBeVisible();
  expect(fixture.streamHeaders.slice(0, 2)).toMatchObject([
    { 'last-event-id': 'c1', authorization: 'Bearer local-test' },
    { 'last-event-id': 'c8', authorization: 'Bearer renewed-test' },
  ]);
});

for (const secondTurn of ['keep', 'remove'] as const) {
  test(`resync: ${secondTurn} a selected second turn with a steering draft`, async ({ page }) => {
    const fixture = await openExecution(page, { resync: true, secondTurn });
    const first = page.getByRole('button', { name: 't', exact: true });
    const second = page.getByRole('button', { name: 'other', exact: true });
    const operation = page.getByLabel('Input operation'), message = page.getByLabel('New turn message');
    const send = page.getByRole('button', { name: 'Send', exact: true });
    await expect(first).toHaveAttribute('aria-pressed', 'true');
    await second.click();
    await operation.selectOption('steer');
    await message.fill('Only for the second turn');
    fixture.releaseResync();
    await expect(page.getByText('Message after reattach', { exact: true })).toBeVisible();
    if (secondTurn === 'keep') {
      await expect(second).toHaveAttribute('aria-pressed', 'true');
      await expect(operation).toHaveValue('steer');
      await expect(message).toHaveValue('Only for the second turn');
      await send.click();
      await expect.poll(() => fixture.writes.map(write => write.event)).toEqual([
        { operation:'steer', payload:{runId:'other', input:{schemaVersion:'1', content:[{type:'text',text:'Only for the second turn'}]}} },
      ]);
    } else {
      await expect(second).toHaveCount(0);
      await expect(first).toHaveAttribute('aria-pressed', 'true');
      await expect(message).toHaveValue('');
      await expect(send).toBeDisabled();
      expect(fixture.writes).toHaveLength(0);
    }
  });
}

test('switching sessions starts with the default turn and no previous turn draft', async ({ page }) => {
  const fixture = await openExecution(page, { secondTurn: 'keep' });
  await page.getByRole('button', { name: 'other', exact: true }).click();
  await page.getByLabel('Input operation').selectOption('inject');
  await page.getByLabel('New turn message').fill('Only in the first session');
  await page.evaluate(() => {
    history.pushState(null, '', '/managed/sessions/s2?tab=execution');
    window.dispatchEvent(new PopStateEvent('popstate'));
  });
  await expect.poll(() => fixture.requests).toContain('/v1/sessions/s2/events/stream');
  await expect(page.getByRole('button', { name: 't', exact: true })).toHaveAttribute('aria-pressed', 'true');
  await expect(page.getByLabel('Input operation')).toHaveValue('submit');
  await expect(page.getByLabel('New turn message')).toHaveValue('');
  await expect(page.getByRole('button', { name: 'Send', exact: true })).toBeDisabled();
});

test('a shared namespace member sees pending approvals without requesting unsupported artifacts', async ({ page }) => {
  const fixture = await openExecution(page, { sharedMember: true, confirmation: { key: 'interaction:read', callId: 'shared-read-approval' } });
  await expect(page.getByRole('heading', { name: 'Required actions' })).toBeVisible();
  await expect(page.getByText('shared-read-approval', { exact: false })).toBeVisible();
  expect(fixture.requests).toContain('capabilities');
  expect(fixture.requests).not.toContain('artifacts');
});

test('supported controls use session commands and retain the key after an uncertain response', async ({ page }) => {
  const fixture = await openExecution(page, { failFirstWrite: true });
  await page.getByLabel('Input operation').selectOption('steer');
  await page.getByLabel('New turn message').fill('Check the database first');
  await page.getByRole('button', { name: 'Send', exact: true }).click();
  await expect(page.getByRole('alert')).toBeVisible();
  await page.getByRole('button', { name: 'Send', exact: true }).click();
  await expect(page.getByLabel('New turn message')).toHaveValue('');
  expect(fixture.writes).toHaveLength(2);
  expect(fixture.writes[0].key).toBeTruthy(); expect(fixture.writes[0].key).toBe(fixture.writes[1].key);
  expect(fixture.writes[0].path).toBe('/v1/sessions/s/requests');
  expect(fixture.writes[0].event).toMatchObject({ operation: 'steer', payload: {runId:'t', input:{content:[{type:'text',text:'Check the database first'}]}} });
  await page.getByRole('button', { name: 'Cancel', exact: true }).click();
  await expect.poll(() => fixture.writes.length).toBe(3);
  await expect(page.getByRole('alert')).toBeVisible();
  await page.getByRole('button', { name: 'Cancel', exact: true }).click();
  await expect.poll(() => fixture.writes.length).toBe(4);
  expect(fixture.writes[2].key).toBe(fixture.writes[3].key);
  expect(fixture.writes[2].event).toEqual({ operation:'cancel',payload:{runId:'t'} });
  await expect(page.getByLabel('Attach a file')).toHaveCount(0);
  await expect(page.getByRole('button', { name: 'Resume', exact: true })).toHaveCount(0);
});

test('final output remains readable while the live observer is unavailable', async ({ page }) => {
  const fixture = await openExecution(page, { observerUnavailable: true });
  await expect(page.getByText('Independent final result', { exact: true })).toBeVisible();
  expect(fixture.requests.some(path => path.includes('/snapshot'))).toBe(false);
  expect(fixture.requests.some(path => path === 'run')).toBe(true);
  await page.getByRole('button', { name: 'Refresh result', exact: true }).click();
  await expect(page.getByText('Independent final result', { exact: true })).toBeVisible();
  await page.screenshot({ path: 'test-results/session-protocol-output.png', fullPage: true });
});


test('polls Turn completion and retries output projection while SSE remains unavailable', async ({ page }) => {
  const fixture = await openExecution(page, { observerUnavailable: true, finishWithoutObserver: true });
  await expect(page.getByText('Independent final result', { exact: true })).toBeVisible({ timeout: 15000 });
  expect(fixture.writes).toHaveLength(0);
  expect(fixture.requests).toContain('/v1/sessions/s/events/stream');
  expect(fixture.requests.filter(path => path === 'run').length).toBeGreaterThanOrEqual(4);
});

test('can answer a pending confirmation with a compact wait key', async ({ page }) => {
  const callId = 'c'.repeat(256);
  const fixture = await openExecution(page, { confirmation: { key: 'interaction-ref:' + 'a'.repeat(64), callId } });
  await expect(page.getByText(callId, { exact: false })).toBeVisible();
  await page.getByRole('button', { name: 'Deny', exact: true }).click();
  await expect.poll(() => fixture.writes.map(write => write.event)).toEqual([
    { operation: 'respond', payload: { runId: 't', interactionId: 'approval', response: false } },
  ]);
});

for (const acknowledged of [true, false]) {
  test(`withdrawal permits another decision after ${acknowledged ? 'an acknowledged' : 'an ambiguous'} response`, async ({ page }) => {
    const fixture = await openExecution(page, { confirmation: { key: 'interaction-ref:' + 'a'.repeat(64), callId: 'call' },
      failFirstWrite: true, liveApproval: true });
    const deny = page.getByRole('button', { name: 'Deny', exact: true });
    await expect.poll(() => fixture.requests.filter(path => path.endsWith('/events/stream')).length).toBe(1);
    await deny.click();
    await expect(page.getByRole('alert')).toBeVisible();
    const original = fixture.writes[0].key!;
    expect(original).toBeTruthy();
    if (acknowledged) {
      await deny.click();
      await expect(deny).toBeEnabled();
      expect(fixture.writes[1].key).toBe(original);
      // The command returned 202, but the observer still shows the pending form.
      await deny.click();
      await expect(deny).toBeEnabled();
      expect(fixture.writes[2]).toEqual(fixture.writes[1]);
    }
    fixture.signal('accepted', original);
    await expect(deny).toHaveCount(0);
    // Wait for the next live reader: the withdrawal must restore the original
    // form from the accepted snapshot, not be picked up by another reload.
    await expect.poll(() => fixture.requests.filter(path => path.endsWith('/events/stream')).length).toBe(2);
    fixture.signal('withdrawn', original);
    await deny.click();
    await expect.poll(() => fixture.writes.length).toBe(acknowledged ? 4 : 2);
    const last = fixture.writes.at(-1)!;
    expect(last.key).toBeTruthy();
    expect(last.key).not.toBe(original);
    expect(last.event).toEqual(fixture.writes[0].event);
  });
}
