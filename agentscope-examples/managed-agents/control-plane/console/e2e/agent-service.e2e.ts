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

type Command = { operation: string; payload: { runId?: string; input?: unknown; maxModelCalls?: number; expectedRevision?: number } };
const commands: Record<'private' | 'privateReader' | 'owner' | 'contributor' | 'approver' | 'viewer', string[]> = {
  private: ['submit', 'steer', 'convertQueuedToSteer', 'inject', 'respond', 'resume', 'signal', 'cancel', 'withdraw'],
  privateReader: [], owner: ['submit', 'steer', 'respond', 'cancel'], contributor: ['submit', 'steer'], approver: ['respond'], viewer: [],
};
async function openExecution(page: Page, options: {
  observerUnavailable?: boolean; failFirstWrite?: boolean; finishWithoutObserver?: boolean;
  confirmation?: { key: string; callId: string };
  liveApproval?: boolean; pausedApproval?: boolean;
  resync?: boolean; secondTurn?: 'keep' | 'remove'; role?: keyof typeof commands;
  delayFirstInput?: boolean; failSecondWrite?: boolean;
} = {}) {
  const { observerUnavailable, failFirstWrite, finishWithoutObserver, confirmation } = options;
  const writes: Array<{ path: string; event: Command; key?: string }> = [];
  const requests: string[] = [];
  const streamHeaders: Record<string, string>[] = [];
  const role = options.role ?? 'private', shared = role !== 'private' && role !== 'privateReader';
  let grantedCommands: string[] | undefined = commands[role];
  const user = shared ? { userId: 'member', username: 'member', roles: ['user'], isAdmin: false }
    : { userId: 'u', username: 'local-test', roles: ['admin'], isAdmin: true };
  const namespace = shared ? 'engineering' : 'default';
  let budget = { maxModelCalls: 42, revision: 1 };
  let releaseInput!: () => void;
  const inputGate = new Promise<void>(resolve => { releaseInput = resolve; });
  let attempts = 0, cancelAttempts = 0, turnReads = 0;
  const run = { runId: 't', status: observerUnavailable && !finishWithoutObserver ? 'SUCCEEDED' : 'RUNNING', revision: 1,
    ...(confirmation && (options.pausedApproval ? { status: 'PAUSED' } : { status: 'WAITING', waiting: { key: confirmation.key } })) };
  const admitted = new Map<string, typeof run[]>();
  let sequence = 1, wakeStream: (() => void) | undefined;
  let releaseResync!: () => void;
  const resyncGate = new Promise<void>(resolve => { releaseResync = resolve; });
  const runs = () => options.secondTurn && !(sequence === 8 && options.secondTurn === 'remove') ? [run,
    { runId: 'other', revision: 1, status: confirmation ? 'SUCCEEDED' : 'RUNNING' }] : [run];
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
    if (path === '/api/v1/me/scope') return route.fulfill({ json: { tenant: 'default', namespace, mode: 'single', selectorVisible: false, namespaces: [{ tenant: 'default', name: namespace, ...(shared && { kind: 'shared' }), roles: [shared ? 'member' : 'admin'] }] } });
    return route.fulfill({ json: { items: [], summary: { attentionTotal: 0 }, preferences: {} } });
  });
  await page.route('**/v1/sessions/s**', async route => {
    const request = route.request(), url = new URL(request.url()); requests.push(url.pathname);
    const session = url.pathname.split('/')[3];
    const sessionRuns = () => [...runs(), ...(admitted.get(session) ?? [])];
    if (request.method() === 'POST') {
      const event = request.postDataJSON() as Command;
      requests.push(event.operation);
      if (event.operation === 'artifacts') return shared
        ? route.fulfill({ status: 403, json: { message: 'Artifact access is unavailable' } })
        : route.fulfill({ json: {data:[], nextCursor:null} });
      if (event.operation === 'capabilities' && !grantedCommands) return route.fulfill({ status: 503, json: { message: 'Capabilities unavailable' } });
      if (event.operation === 'capabilities') return route.fulfill({ json: { commands: grantedCommands, files: role === 'private',
        artifacts: !shared, checkpoints: !shared, restore: role === 'private', fork: role === 'private', budget: role === 'private', webhooks: false } });
      if (event.operation === 'budget' && !shared) return route.fulfill({ json: budget });
      if (event.operation === 'runs') return route.fulfill({ json: {items:sessionRuns(), cursor:null} });
      if (event.operation === 'run') {
        turnReads++;
        if (finishWithoutObserver && turnReads >= 2) run.status = 'SUCCEEDED';
        const output = !finishWithoutObserver || turnReads >= 4 ? 'Independent final result' : undefined;
        const requested = sessionRuns().find(value => value.runId === event.payload.runId);
        if (!requested) return route.fulfill({status:404, json:{message:'Run not found'}});
        return route.fulfill({ json: { ...requested, output: requested.status === 'SUCCEEDED' ? output : undefined } });
      }
      const writeNumber = writes.push({ path: url.pathname, event, key: request.headers()['idempotency-key'] });
      if (event.operation === 'budget.set' && !shared) {
        const { maxModelCalls, expectedRevision } = event.payload;
        if (!maxModelCalls || expectedRevision !== budget.revision) return route.fulfill({ status: 409, json: { message: 'Budget revision mismatch' } });
        budget = { maxModelCalls, revision: budget.revision + 1 };
        return route.fulfill({ json: budget });
      }
      if (!grantedCommands?.includes(event.operation)) return route.fulfill({ status: 403, json: { message: 'Unsupported command' } });
      if (options.delayFirstInput && writeNumber === 1) await inputGate;
      if ((options.failSecondWrite && writeNumber === 2) || (failFirstWrite && (event.operation === 'cancel' ? ++cancelAttempts : ++attempts) === 1))
        return route.fulfill({ status: 503, json: { message: 'Temporary admission response failure' } });
      if (event.operation === 'submit') {
        const accepted = { runId: 'accepted-' + writeNumber, status: 'QUEUED', revision: 1 };
        admitted.set(session, [...(admitted.get(session) ?? []), accepted]);
        return route.fulfill({ status: 202, json: { runId: accepted.runId } });
      }
      return route.fulfill({ status: event.operation === 'respond' ? 202 : 200, json: { runId: event.payload.runId } });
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
      ...(shared && { collaborative: true, teamwork: false, role }),
      model:{alias:'default', provider:'openai',id:'fixture'},snapshot:{cursor:'c' + sequence,sequence:String(sequence),runs:sessionRuns(),projection: { ...projection, messages }} } });
  });
  await page.goto('/managed/sessions/s?tab=execution');
  await expect(page.getByRole('heading', { name: 'Execution', exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: 't', exact: true })).toBeVisible();
  return { writes, requests, signal, streamHeaders, releaseResync, releaseInput,
    setCommands: (value: string[] | undefined) => { grantedCommands = value; } };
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

async function switchSession(page: Page) {
  await page.evaluate(() => {
    history.pushState(null, '', '/managed/sessions/s2?tab=execution');
    window.dispatchEvent(new PopStateEvent('popstate'));
  });
}

test('switching sessions starts with the default turn and no previous turn draft', async ({ page }) => {
  const fixture = await openExecution(page, { secondTurn: 'keep' });
  await page.getByRole('button', { name: 'other', exact: true }).click();
  await page.getByLabel('Input operation').selectOption('inject');
  await page.getByLabel('New turn message').fill('Only in the first session');
  await switchSession(page);
  await expect.poll(() => fixture.requests).toContain('/v1/sessions/s2/events/stream');
  await expect(page.getByRole('button', { name: 't', exact: true })).toHaveAttribute('aria-pressed', 'true');
  await expect(page.getByLabel('Input operation')).toHaveValue('submit');
  await expect(page.getByLabel('New turn message')).toHaveValue('');
  await expect(page.getByRole('button', { name: 'Send', exact: true })).toBeDisabled();
});

for (const role of ['private', 'privateReader', 'owner', 'contributor', 'approver', 'viewer'] as const) {
  test(`${role}: execution controls match the session commands and selected turn`, async ({ page }) => {
    const fixture = await openExecution(page, { role, secondTurn: 'keep', confirmation: { key: 'interaction:read', callId: 'read-approval' } });
    const input = page.getByLabel('Input operation'), message = page.getByLabel('New turn message');
    const button = (name: string) => page.getByRole('button', { name, exact: true });
    const canSubmit = ['private', 'owner', 'contributor'].includes(role);
    const canRespond = ['private', 'owner', 'approver'].includes(role);
    const canCancel = ['private', 'owner'].includes(role);
    await expect(page.getByText('read-approval', { exact: false })).toBeVisible();
    if (role === 'private') {
      await page.getByText('Checkpoints and model budget', { exact: true }).click();
      await button('Read limit').click();
      await expect(page.getByLabel('Model call limit')).toHaveValue('42');
      await page.getByLabel('Model call limit').fill('17');
      await button('Save limit').click();
      await expect(page.getByText('Model call limit saved.', { exact: true })).toBeVisible();
      expect(fixture.writes[0].event).toEqual({ operation: 'budget.set', payload: { maxModelCalls: 17, expectedRevision: 1 } });
    } else if (role === 'privateReader') {
      await page.getByText('Checkpoints and model budget', { exact: true }).click();
      await expect(button('Load checkpoints')).toBeVisible();
      for (const name of ['Save limit', 'Read limit', 'Restore checkpoint', 'Fork', 'Publish result file']) {
        await expect(button(name)).toHaveCount(0);
      }
      expect(fixture.requests).not.toContain('budget');
    } else {
      await expect(page.getByText('Checkpoints and model budget', { exact: true })).toHaveCount(0);
      expect(fixture.requests).not.toContain('artifacts');
      expect(fixture.requests).not.toContain('budget');
    }
    await expect(input.locator('option')).toHaveText(canSubmit ? ['New turn', 'Steer selected turn', ...(role === 'private' ? ['Inject context'] : [])] : []);
    await expect(button('Send')).toHaveCount(canSubmit ? 1 : 0);
    await expect(button('Allow')).toHaveCount(canRespond ? 1 : 0);
    await expect(button('Deny')).toHaveCount(canRespond ? 1 : 0);
    await expect(button('Cancel')).toHaveCount(canCancel ? 1 : 0);
    if (canRespond) await button('Allow').click();
    if (canCancel) await button('Cancel').click();
    if (canSubmit) {
      for (const operation of role === 'private' ? ['steer', 'inject'] : ['steer']) {
        await input.selectOption(operation);
        await message.fill(operation);
        await button('Send').click();
        await expect(message).toHaveValue('');
      }
    }
    await button('other').click();
    await expect(page.getByText('Independent final result', { exact: true })).toBeVisible();
    await expect(input.locator('option')).toHaveText(canSubmit ? ['New turn'] : []);
    await expect(button('Cancel')).toHaveCount(0);
    await expect(button('Allow')).toHaveCount(0);
    await expect(button('Deny')).toHaveCount(0);
    await expect(button('Select turn to respond')).toHaveCount(canRespond ? 1 : 0);
    if (canSubmit) {
      await message.fill('Next task');
      await button('Send').click();
      await expect(message).toHaveValue('');
      await expect(button('accepted-' + fixture.writes.length)).toHaveAttribute('aria-pressed', 'true');
      await expect(input.locator('option')).toHaveText(['New turn']);
      await expect(button('Cancel')).toHaveCount(canCancel ? 1 : 0);
    }
    expect(fixture.writes.map(({ event }) => [event.operation, event.payload.runId])).toEqual([
      ...(role === 'private' ? [['budget.set', undefined]] : []),
      ...(canRespond ? [['respond', 't']] : []), ...(canCancel ? [['cancel', 't']] : []),
      ...(canSubmit ? [['steer', 't'], ...(role === 'private' ? [['inject', 't']] : []), ['submit', undefined]] : []),
    ]);
  });
}

test('a submit receipt clears only the sent text after the user selects another turn', async ({ page }) => {
  const fixture = await openExecution(page, { secondTurn: 'keep', delayFirstInput: true });
  const message = page.getByLabel('New turn message');
  const send = page.getByRole('button', { name: 'Send', exact: true });
  const other = page.getByRole('button', { name: 'other', exact: true });
  await message.fill('Sent input');
  await send.click();
  await expect.poll(() => fixture.writes.length).toBe(1);
  await other.click();
  await expect(other).toHaveAttribute('aria-pressed', 'true');
  fixture.releaseInput();
  await expect(page.getByRole('button', { name: 'accepted-1', exact: true })).toBeVisible();
  await expect(message).toHaveValue('');
  await expect(other).toHaveAttribute('aria-pressed', 'true');
  await expect(send).toBeDisabled();
  expect(fixture.writes).toHaveLength(1);
});

for (const operation of ['submit', 'steer'] as const) {
  for (const destination of ['same turn', 'other turn', 'other session'] as const) {
    test(`late ${operation} receipt preserves the draft and retry key on the ${destination}`, async ({ page }) => {
      const fixture = await openExecution(page, { secondTurn: 'keep', delayFirstInput: true, failSecondWrite: true });
      const mode = page.getByLabel('Input operation'), message = page.getByLabel('New turn message');
      const send = page.getByRole('button', { name: 'Send', exact: true });
      const selected = page.getByRole('button', { name: destination === 'other turn' ? 'other' : 't', exact: true });
      await mode.selectOption(operation);
      await message.fill('Original input');
      await send.click();
      await expect.poll(() => fixture.writes.length).toBe(1);
      if (destination === 'other turn') {
        await selected.click();
        await expect(selected).toHaveAttribute('aria-pressed', 'true');
        await expect(mode).toHaveValue('submit');
      }
      if (destination === 'other session') {
        await switchSession(page);
        await expect.poll(() => fixture.requests).toContain('/v1/sessions/s2/events/stream');
        await expect(message).toHaveValue('');
      }
      // Keep the operation and payload identical for a different target, so the key must be scoped.
      // A submit has no turn target: switch to steering before its receipt can select the admitted turn.
      const nextMode = operation === 'submit' && destination === 'other turn' ? 'steer' : operation;
      const nextText = destination === 'same turn' ? 'Edited during admission' : 'Original input';
      if (destination !== 'same turn') await mode.selectOption(nextMode);
      await message.fill(nextText);
      if (destination === 'other session') {
        await send.click();
        await expect(page.getByRole('alert')).toBeVisible();
      }
      const receipt = page.waitForResponse(response => response.url().endsWith('/v1/sessions/s/requests') &&
        response.request().postDataJSON()?.operation === operation);
      fixture.releaseInput();
      await (await receipt).finished();
      await expect(send).toBeEnabled();
      await expect(selected).toHaveAttribute('aria-pressed', 'true');
      await expect(mode).toHaveValue(nextMode);
      await expect(message).toHaveValue(nextText);
      if (destination !== 'other session') {
        await send.click();
        await expect(page.getByRole('alert')).toBeVisible();
      }
      await send.click();
      await expect(message).toHaveValue('');
      const [original, uncertain, retry] = fixture.writes;
      expect(fixture.writes).toHaveLength(3);
      expect(original.path).toBe('/v1/sessions/s/requests');
      expect(original.event).toEqual({ operation, payload: { ...(operation === 'steer' && { runId: 't' }),
        input: { schemaVersion: '1', content: [{ type: 'text', text: 'Original input' }] } } });
      expect(original.key).toBeTruthy();
      expect(uncertain.key).toBeTruthy();
      expect(uncertain.key).not.toBe(original.key);
      expect(retry).toEqual(uncertain);
      expect(uncertain.path).toBe(`/v1/sessions/${destination === 'other session' ? 's2' : 's'}/requests`);
      expect(uncertain.event).toEqual({ operation: nextMode, payload: {
        ...(nextMode === 'steer' && { runId: destination === 'other turn' ? 'other' : 't' }),
        input: { schemaVersion: '1', content: [{ type: 'text', text: nextText }] },
      } });
    });
  }
}

for (const operation of ['steer', 'inject'] as const) {
  test(`${operation}: capability recovery preserves the draft and retry key unless revoked`, async ({ page }) => {
    const fixture = await openExecution(page, { failFirstWrite: true, failSecondWrite: true });
    const mode = page.getByLabel('Input operation'), message = page.getByLabel('New turn message');
    const send = page.getByRole('button', { name: 'Send', exact: true });
    const refresh = page.getByRole('button', { name: 'Refresh', exact: true });
    await mode.selectOption(operation);
    await message.fill('Input for this turn');
    await send.click();
    await expect(page.getByRole('alert')).toBeVisible();

    fixture.setCommands(undefined);
    await refresh.click();
    await expect(send).toHaveCount(0);
    expect(fixture.writes).toHaveLength(1);
    fixture.setCommands(commands.private);
    await refresh.click();
    await expect(mode).toHaveValue(operation);
    await expect(message).toHaveValue('Input for this turn');
    await send.click();
    await expect(page.getByRole('alert')).toBeVisible();
    expect(fixture.writes[0].key).toBeTruthy();
    expect(fixture.writes[1]).toEqual(fixture.writes[0]);

    fixture.setCommands(['submit']);
    await refresh.click();
    await expect(mode).toHaveValue('submit');
    await expect(message).toHaveValue('');
    await expect(send).toBeDisabled();
    expect(fixture.writes).toHaveLength(2);

    fixture.setCommands(commands.private);
    await refresh.click();
    await mode.selectOption(operation);
    await message.fill('Input for this turn');
    await send.click();
    await expect(message).toHaveValue('');
    expect(fixture.writes[2].key).toBeTruthy();
    expect(fixture.writes[2].key).not.toBe(fixture.writes[0].key);
  });
}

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
      failFirstWrite: true, liveApproval: true, pausedApproval: true });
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
