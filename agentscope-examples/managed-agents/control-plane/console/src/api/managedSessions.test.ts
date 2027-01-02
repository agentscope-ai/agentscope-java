import { afterEach, expect, it, vi } from 'vitest';
import { createManagedSession, listManagedSessions, normalizeManagedSession, updateManagedSession, type ManagedSessionWire } from './managedSessions';
import { answerAgentActions, cancelAgentTurn, canAnswerConfirmation, canControlTurn, injectAgentContext, submitAgentTurn } from './agentSessions';
vi.mock('./auth', () => ({ getToken: () => null }));
afterEach(() => vi.unstubAllGlobals());
const resource: ManagedSessionWire = { id: 's', agentId: 'a', environmentId: 'e', lifecycle: 'active', definitionVersion: 'frozen', createdAt: 1, metadata: { metadata: { purpose: 'test' } }, resource: { agentVersion: 2 }, snapshot: { runs: [{ status: 'RUNNING' }] } };
it('uses frozen definitions and the single request endpoint for metadata', async () => {
  const send = vi.fn(async (_url: string, _init?: RequestInit) => new Response(JSON.stringify(resource))); vi.stubGlobal('fetch', send);
  expect(await createManagedSession({ agent: { id: 'a', version: 2 }, environmentId: 'e' })).toMatchObject({ agentId: 'a', status: 'active', runtimeStatus: 'running' });
  expect(send.mock.calls[0][0]).toBe('/v1/sessions');
  expect(JSON.parse(String(send.mock.calls[0][1]?.body))).toEqual({
    agent: { type: 'agent', id: 'a', version: 2 }, environmentId: 'e',
  });
  await updateManagedSession('s', { title: 'Named' });
  expect(send.mock.calls[1][0]).toBe('/v1/sessions/s/requests');
  expect(JSON.parse(String(send.mock.calls[1][1]?.body))).toEqual({ operation: 'metadata', payload: { title: 'Named' } });
  expect(() => normalizeManagedSession({ id: 'old' } as ManagedSessionWire)).toThrow('Unsupported');
});
it('pages the new registry and filters products without confusing cursors', async () => {
  const send = vi.fn(async () => new Response(JSON.stringify({ data: [resource], nextCursor: send.mock.calls.length === 1 ? 'opaque' : null }))); vi.stubGlobal('fetch', send);
  expect(await listManagedSessions('a', 'active')).toHaveLength(2);
  expect(String((send.mock.calls as unknown[][])[1][0])).toContain('after=opaque');
});
it('submits Runs, sends typed controls, and authorizes only boolean confirmations', async () => {
  const send = vi.fn(async (_url: string, init?: RequestInit) => {
    const request = JSON.parse(String(init?.body));
    return new Response(JSON.stringify(request.operation === 'run' ? { runId: 'r', status: 'QUEUED', revision: 1 } : { runId: 'r', requestId: 'key' }));
  }); vi.stubGlobal('fetch', send);
  expect(await submitAgentTurn('s', 'hello', 'submit')).toMatchObject({ id: 'r', status: 'queued' });
  await injectAgentContext('s', 'r', { message: 'context' }, 'inject');
  await cancelAgentTurn('s', 'r', 'cancel');
  await answerAgentActions('s', 'r', [{ request_id: 'tool', allow: true }], 'approve');
  expect(send.mock.calls.every(call => call[0] === '/v1/sessions/s/requests')).toBe(true);
  expect(JSON.parse(String(send.mock.calls[4][1]?.body))).toEqual({ operation: 'respond', payload: { runId: 'r', interactionId: 'tool', response: true } });
  await expect(answerAgentActions('s', 'r', [{ request_id: 'tool', output: 'invented' }], 'bad')).rejects.toThrow('Only confirmation');
});

it.each([
  ['requires_action', true], ['running', true], ['pausing', true], ['paused', true],
  ['completed', false], ['cancelled', false], ['cancelling', false], ['converted', false],
] as const)('uses the unanswered interaction, not a wait key, for a %s turn', (status, actionable) => {
  const turn = { id: 'r', sessionId: 's', createdAt: 0, status };
  const action = { type: 'required_action.created', session_id: 's', data: { turn_id: 'r', kind: 'confirmation', request_id: 'decision' } };
  expect(canAnswerConfirmation(['respond'], turn, action)).toBe(actionable);
  expect(canAnswerConfirmation([], turn, action)).toBe(false);
  expect(canAnswerConfirmation(['respond'], { ...turn, cancellationRequested: true }, action)).toBe(false);
  expect(canAnswerConfirmation(['respond'], { ...turn, id: 'other' }, action)).toBe(false);
  expect(canAnswerConfirmation(['respond'], turn, { ...action, data: { ...action.data, automatic: true } })).toBe(false);
});

it.each([
  ['queued', true, false], ['running', true, true], ['requires_action', true, true],
  ['pausing', true, true], ['paused', true, true], ['cancelling', false, false],
  ['completed', false, false], ['converted', false, false], ['unknown', false, false],
])('filters cancel and supplemental input by Turn status %s', (status, cancel, adjust) => {
  const turn = { id: 'r', sessionId: 's', createdAt: 0, status: String(status) };
  for (const command of ['cancel', 'steer', 'inject'] as const) {
    const eligible = command === 'cancel' ? cancel : adjust;
    expect(canControlTurn([command], turn, command)).toBe(eligible);
    expect(canControlTurn(undefined, turn, command)).toBe(eligible ? undefined : false);
    expect(canControlTurn([], turn, command)).toBe(false);
    expect(canControlTurn([command], { ...turn, cancellationRequested: true }, command)).toBe(false);
  }
});
