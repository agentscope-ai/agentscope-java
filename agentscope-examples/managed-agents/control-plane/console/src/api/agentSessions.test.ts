import { afterEach, describe, expect, it, vi } from 'vitest';
import { getToken } from './auth';
import { AgentSessionView } from './agentSessionView';
import { streamAgentSession, decodeSessionEvent, getAgentSessionSnapshot, mergeAgentTurns, isAgentTurnOutcome, waitForAgentTurn, listAgentCheckpoints, restoreAgentCheckpoint, forkAgentSession, setAgentBudget, type AgentSessionEvent } from './agentSessions';

vi.mock('./auth', () => ({ getToken: vi.fn(() => null) }));
afterEach(() => { vi.unstubAllGlobals(); vi.mocked(getToken).mockReset(); });

describe('logical turn outcomes', () => {
  const event = (type: string, turn = 't'): AgentSessionEvent => ({
    type, session_id: 's', data: { turn_id: turn, run_id: 'r', status: 'completed' },
  });
  it('does not finish a turn when one execution ends', () => {
    for (const type of ['run.started', 'run.ended', 'turn.ended', 'turn.running', 'required_action.created'])
      expect(isAgentTurnOutcome(event(type), 't')).toBe(false);
  });
  it('waits for the matching durable command outcome', () => {
    for (const type of ['turn.completed', 'turn.failed', 'turn.cancelled', 'turn.interrupted', 'turn.requires_action']) {
      expect(isAgentTurnOutcome(event(type), 't')).toBe(true);
      expect(isAgentTurnOutcome(event(type, 'other'), 't')).toBe(false);
    }
  });
});

describe('Durable resource API', () => {
  it('uses numeric checkpoint positions and keeps restore/fork retries stable', async () => {
    const send = vi.fn(async (_url: string, init?: RequestInit) => new Response(JSON.stringify(JSON.parse(String(init?.body)).operation === 'checkpoints' ? [{ position: '42', digest: 'digest', definitionVersion: 'v' }] : {})));
    vi.stubGlobal('fetch', send);
    expect(await listAgentCheckpoints('s')).toMatchObject([{ position: '42' }]);
    await restoreAgentCheckpoint('s', '42', 'same-restore');
    await forkAgentSession('s', 'target', '42', 'same-fork');
    expect(JSON.parse(String(send.mock.calls[1][1]?.body))).toEqual({ operation: 'restore', payload: { position: 42 } });
    expect(send.mock.calls[1][1]?.headers).toMatchObject({ 'Idempotency-Key': 'same-restore' });
    expect(JSON.parse(String(send.mock.calls[2][1]?.body))).toEqual({ operation: 'fork', payload: { position: 42, targetSessionId: 'target' } });
  });
  it('does not overwrite a newer observed Run with an older registry row', () => {
    const run = { id: 'r', sessionId: 's', createdAt: 0, updatedAt: 3, status: 'running' };
    expect(mergeAgentTurns([run], [{ ...run, updatedAt: 2, status: 'queued' }])).toEqual([run]);
    expect(mergeAgentTurns([run], [{ ...run, status: 'requires_action' }], true)[0].status).toBe('requires_action');
  });
  it('keeps a budget revision in the canonical command', async () => {
    const send = vi.fn(async (_url: string, _init?: RequestInit) => new Response('{}')); vi.stubGlobal('fetch', send);
    await setAgentBudget('s', 20, 7);
    expect(JSON.parse(String(send.mock.calls[0][1]?.body))).toEqual({ operation: 'budget.set', payload: { maxModelCalls: 20, expectedRevision: 7 } });
  });
  it('waits for the authoritative Run outcome without SSE', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ runId: 'target', status: 'SUCCEEDED', revision: 9 }))));
    expect((await waitForAgentTurn('s', 'target', new AbortController().signal)).type).toBe('turn.completed');
  });
});


describe('Durable stream recovery', () => {
  const frame = (sequence: string) => 'data: ' + JSON.stringify({ schemaVersion: '1', session: { namespace: 'n', sessionId: 's' }, runId: 'r', eventId: 'e' + sequence, sequence, cursor: 'c' + sequence, type: 'run.started', data: {} }) + '\n\n';
  const expired = (source: 'SSE' | 'HTTP') => source === 'SSE'
    ? new Response('event: resync\ndata: {}\n\n') : Response.json({ error: 'cursor expired' }, { status: 410 });
  it.each(['SSE', 'HTTP'] as const)('refreshes the snapshot and resumes with fresh headers after %s expiry', async source => {
    const controller = new AbortController();
    const onReady = vi.fn().mockResolvedValueOnce({ cursor: 'c10', sequence: '10' })
      .mockResolvedValueOnce({ cursor: 'c20', sequence: '20' });
    vi.mocked(getToken).mockReturnValueOnce('first').mockReturnValueOnce('renewed');
    const fetcher = vi.fn<typeof fetch>().mockResolvedValueOnce(expired(source))
      .mockResolvedValueOnce(new Response(frame('20') + frame('21') + frame('22')))
      .mockRejectedValue(new Error('Unexpected stream retry'));
    vi.stubGlobal('fetch', fetcher);
    const seen: string[] = [];
    await streamAgentSession('s', { signal: controller.signal, onReady,
      onEvent: event => { seen.push(event.id!); controller.abort(); } });
    expect(onReady).toHaveBeenCalledTimes(2);
    expect(fetcher.mock.calls.map(([, init]) => [new Headers(init?.headers).get('Last-Event-ID'),
      new Headers(init?.headers).get('Authorization')])).toEqual([['c10', 'Bearer first'], ['c20', 'Bearer renewed']]);
    expect(seen).toEqual(['e21']);
  });
  it('propagates a second HTTP 410 rather than cycling through snapshots', async () => {
    const fetcher = vi.fn().mockResolvedValueOnce(expired('HTTP'))
      .mockResolvedValueOnce(Response.json({ error: 'fresh cursor expired' }, { status: 410 }))
      .mockRejectedValue(new Error('Unexpected third stream request'));
    vi.stubGlobal('fetch', fetcher);
    const onReady = vi.fn().mockResolvedValueOnce({ cursor: 'c10', sequence: '10' })
      .mockResolvedValueOnce({ cursor: 'c20', sequence: '20' });
    await expect(streamAgentSession('s', { signal: new AbortController().signal, onReady, onEvent: vi.fn() }))
      .rejects.toMatchObject({ status: 410, message: 'fresh cursor expired' });
    expect(onReady).toHaveBeenCalledTimes(2);
    expect(fetcher).toHaveBeenCalledTimes(2);
  });
  it('rearms resync only after committed progress, not a handshake, duplicate, or preview', async () => {
    const reset = 'event: resync\ndata: {}\n\n';
    const preview = 'event: message.started\ndata: {"threadId":"main","turnId":"t","data":{"messageId":"m","attempt":1,"revision":0}}\n\n';
    const fetcher = vi.fn().mockResolvedValueOnce(new Response(reset))
      .mockResolvedValueOnce(new Response(frame('11') + reset))
      .mockResolvedValueOnce(new Response(frame('11') + preview + reset))
      .mockRejectedValue(new Error('Unexpected fourth stream request'));
    vi.stubGlobal('fetch', fetcher);
    const onReady = vi.fn().mockResolvedValueOnce({ cursor: 'c10', sequence: '10' })
      .mockResolvedValueOnce({ cursor: 'c10', sequence: '10' }).mockResolvedValue({ cursor: 'c11', sequence: '11' });
    const seen: AgentSessionEvent[] = [];
    await expect(streamAgentSession('s', { signal: new AbortController().signal, onReady, onEvent: event => { seen.push(event); } }))
      .rejects.toMatchObject({ status: 410 });
    expect(seen.map(event => event.type)).toEqual(['turn.started', 'item.started']);
    expect(fetcher).toHaveBeenCalledTimes(3);
  });
  it.each([400, 401, 403, 404])('propagates terminal HTTP %i without refreshing again', async status => {
    const fetcher = vi.fn().mockResolvedValueOnce(Response.json({ error: 'stream rejected' }, { status }))
      .mockRejectedValue(new Error('Unexpected stream retry'));
    vi.stubGlobal('fetch', fetcher);
    const onReady = vi.fn().mockResolvedValue({ cursor: 'c10', sequence: '10' });
    await expect(streamAgentSession('s', { signal: new AbortController().signal, onReady, onEvent: vi.fn() }))
      .rejects.toMatchObject({ status, message: 'stream rejected' });
    expect(onReady).toHaveBeenCalledTimes(1);
    expect(fetcher).toHaveBeenCalledTimes(1);
  });
  it.each(['SSE', 'HTTP'] as const)('leaves %s expiry terminal without a snapshot callback', async source => {
    const fetcher = vi.fn().mockResolvedValueOnce(expired(source)).mockRejectedValue(new Error('Unexpected stream retry'));
    vi.stubGlobal('fetch', fetcher);
    await expect(streamAgentSession('s', { signal: new AbortController().signal, onEvent: vi.fn() }))
      .rejects.toMatchObject({ status: 410, message: source === 'SSE' ? expect.stringContaining('reload the snapshot') : 'cursor expired' });
    expect(fetcher).toHaveBeenCalledTimes(1);
  });
  it('delivers thinking previews without advancing the committed cursor', async () => {
    const controller = new AbortController();
    const preview = 'event: thinking.delta\ndata: ' + JSON.stringify({ threadId: 'main', turnId: 't',
      data: { messageId: 'm', attempt: 1, revision: 0, text: 'preview', blockId: 'thinking' },
    }) + '\n\n';
    const fetcher = vi.fn(async () => new Response(frame('11') + preview + frame('12')));
    vi.stubGlobal('fetch', fetcher);
    const seen: AgentSessionEvent[] = [];
    await streamAgentSession('s', { signal: controller.signal, onReady: async () => ({ cursor: 'c10', sequence: '10' }),
      onEvent: event => { seen.push(event); if (event.cursor === 'c12') controller.abort(); } });
    expect(fetcher.mock.calls).toHaveLength(1);
    expect(seen.map(event => event.cursor)).toEqual(['c11', undefined, 'c12']);
    expect(seen[1]).toMatchObject({ ephemeral: true, data: { item_id: 'm',
      content: [{ type: 'thinking', text: 'preview' }] } });
  });
  it('rejects a gap immediately after restoring a snapshot', async () => {
    const fetcher = vi.fn(async (_url: string, _init?: RequestInit) => new Response(frame('12')));
    vi.stubGlobal('fetch', fetcher);
    const onEvent = vi.fn();
    await expect(streamAgentSession('s', { signal: new AbortController().signal, onReady: async () => ({ cursor: 'c10', sequence: '10' }), onEvent })).rejects.toThrow('Event gap');
    expect(onEvent).not.toHaveBeenCalled();
    expect((fetcher.mock.calls[0][1]?.headers as Record<string, string>)['Last-Event-ID']).toBe('c10');
  });
  it('keeps sequences above Number.MAX_SAFE_INTEGER exact and ignores duplicates', async () => {
    const controller = new AbortController();
    vi.stubGlobal('fetch', vi.fn(async () => new Response(frame('9007199254740992') + frame('9007199254740993'))));
    const seen: string[] = [];
    await streamAgentSession('s', { signal: controller.signal, onReady: async () => ({ cursor: 'c9007199254740992', sequence: '9007199254740992' }), onEvent: event => { seen.push(event.id!); controller.abort(); } });
    expect(seen).toEqual(['e9007199254740993']);
  });
});


describe('Durable session snapshots', () => {
  const session = { id: 's', agentId: 'agent', lifecycle: 'active', definitionVersion: 'v', metadata: {}, resource: {},
    snapshot: { cursor: 'snapshot', sequence: '3', runs: [], projection: {} } };
  const mockSnapshotWithoutArtifacts = (wire: typeof session) => {
    const fetcher = vi.fn(async (_url: string, init?: RequestInit) => {
      if (!init?.body) return Response.json(wire);
      const { operation } = JSON.parse(String(init.body));
      if (operation === 'capabilities') return Response.json({ artifacts: false });
      throw new Error(`Unexpected snapshot operation: ${operation}`);
    });
    vi.stubGlobal('fetch', fetcher);
    return fetcher;
  };
  it('uses the logical Turn for messages, tools and approvals after reconnecting', async () => {
    const identity = { turnId: 'turn-A', runId: 'attempt-B' };
    const projection = {
      messages: { m: { ...identity, messageId: 'm', sequence: '1', text: 'Hello' } },
      tools: { t: { ...identity, eventId: 't', sequence: '2', type: 'tool.call.updated', data: { name: 'execute' } } },
      interactions: { i: { ...identity, id: 'i', kind: 'confirmation', status: 'pending', call: { name: 'execute' } } },
    };
    const fetcher = mockSnapshotWithoutArtifacts({ ...session, snapshot: { ...session.snapshot, projection } });
    const snapshot = await getAgentSessionSnapshot('s');
    expect(fetcher.mock.calls.map(([, init]) => init?.body ? JSON.parse(String(init.body)).operation : 'session'))
      .toEqual(['session', 'capabilities']);
    expect(snapshot.artifacts).toEqual([]);
    expect(snapshot.items[0].data.turn_id).toBe('turn-A');
    expect(snapshot.tools?.[0].data.turn_id).toBe('turn-A');
    expect(snapshot.required_actions[0].data).toMatchObject({ turn_id: 'turn-A', request_id: 'i' });
  });
  it('keeps the original action records for unanswered confirmations across snapshots', async () => {
    const call = { name: 'review', arguments: { count: 2 } };
    const approval = { id: 'a', turnId: 'turn', runId: 'attempt', requestId: 'native',
      key: 'interaction:native', kind: 'confirmation', status: 'pending', call };
    const otherTurn = { ...approval, id: 'b', turnId: 'other' };
    const legacy = { id: 'legacy', runId: 'old-turn', kind: 'confirmation', status: 'pending', call };
    const response = { turnId: 'turn', key: approval.key, signalId: 'answer', status: 'accepted' };
    const projection = {
      interactions: { a: approval, b: otherTurn, legacy, automatic: { ...approval, automatic: true },
        tool: { ...approval, kind: 'external_execution' } },
      signals: { response, incomplete: { status: 'accepted' } },
    };
    mockSnapshotWithoutArtifacts({ ...session, snapshot: { ...session.snapshot, projection } });
    const actions = async () => (await getAgentSessionSnapshot('s')).required_actions;
    const originalAction = (row: typeof legacy & { turnId?: string }) => ({ session_id: 's', type: 'required_action.created',
      data: { ...row, turn_id: row.turnId ?? row.runId, request_id: row.id, tool_call: call } });
    expect(await actions()).toEqual([originalAction(otherTurn), originalAction(legacy)]);
    response.status = 'withdrawn';
    expect(await actions()).toEqual([originalAction(approval), originalAction(otherTurn), originalAction(legacy)]);
    response.status = 'applied';
    expect(await actions()).toEqual([originalAction(otherTurn), originalAction(legacy)]);
  });
  it('converges on the same approvals from a live event or a fresh snapshot', async () => {
    const key = 'interaction-ref:' + '9'.repeat(64);
    const approval = { id: 'first', turnId: 't', kind: 'confirmation', status: 'pending', key, call: { name: 'review' } };
    const signals: Record<string, Record<string, unknown>> = {};
    const projection = { interactions: { first: approval, other: { ...approval, id: 'other', turnId: 't2' },
      anotherKey: { ...approval, id: 'last', key: 'interaction:other' } }, signals };
    mockSnapshotWithoutArtifacts({ ...session, snapshot: { ...session.snapshot, projection } });
    let live = new AgentSessionView(await getAgentSessionSnapshot('s')), sequence = 3;
    const update = async (type: string, data: Record<string, unknown>, ids: string[]) => {
      const event = decodeSessionEvent('s', { schemaVersion: '1', session: { namespace: 'n', sessionId: 's' },
        turnId: 't', runId: null, eventId: 'e' + ++sequence, cursor: 'c' + sequence, sequence: String(sequence), type, data });
      live.apply(event); live.apply(event);
      if (type.startsWith('signal.')) signals[String(data.id)] = { ...signals[String(data.id)], turnId: 't', ...data };
      else approval.status = 'resolved';
      const fresh = await getAgentSessionSnapshot('s');
      expect(live.snapshot().required_actions).toEqual(fresh.required_actions);
      expect(fresh.required_actions.map(a => a.data.request_id)).toEqual(ids);
      live = new AgentSessionView(fresh);
    };
    const first = { id: 'hash-one', signalId: 'request-1' }, second = { id: 'hash-two', signalId: 'request-2' };
    await update('signal.accepted', { ...first, key, status: 'accepted' }, ['other', 'last']);
    await update('signal.accepted', { ...second, key, status: 'accepted' }, ['other', 'last']);
    await update('signal.withdrawn', { ...first, status: 'withdrawn' }, ['other', 'last']);
    await update('signal.withdrawn', { ...second, status: 'withdrawn' }, ['first', 'other', 'last']);
    await update('signal.accepted', { id: 'third', key, status: 'accepted' }, ['other', 'last']);
    await update('interaction.resolved', { ...approval, status: 'resolved' }, ['other', 'last']);
    await update('signal.withdrawn', { id: 'third', status: 'withdrawn' }, ['other', 'last']);
  });
  it('reads every nextCursor page and preserves the snapshot sequence', async () => {
    const fetcher = vi.fn(async (_url: string, init?: RequestInit) => {
      if (!init?.body) return new Response(JSON.stringify(session));
      const { operation, payload } = JSON.parse(String(init.body));
      if (operation === 'capabilities') return Response.json({ artifacts: true });
      expect(operation).toBe('artifacts');
      return new Response(JSON.stringify({ data: [{ id: payload.after ? 'second' : 'first', fileId: 'file' }], nextCursor: payload.after ? null : 'page-2' }));
    });
    vi.stubGlobal('fetch', fetcher);
    const snapshot = await getAgentSessionSnapshot('s');
    expect(snapshot.artifacts?.map(event => event.data.artifact_id)).toEqual(['first', 'second']);
    expect(snapshot.sequence).toBe('3');
    expect(fetcher.mock.calls.slice(1).map(([, init]) => JSON.parse(String(init?.body)).operation))
      .toEqual(['capabilities', 'artifacts', 'artifacts']);
    expect(JSON.parse(String(fetcher.mock.calls[3][1]?.body)).payload.after).toBe('page-2');
  });
  it('rejects a repeated artifact cursor instead of looping', async () => {
    vi.stubGlobal('fetch', vi.fn(async (_url: string, init?: RequestInit) => {
      if (!init?.body) return Response.json(session);
      if (JSON.parse(String(init.body)).operation === 'capabilities') return Response.json({ artifacts: true });
      return Response.json({ data: [], nextCursor: 'same' });
    }));
    await expect(getAgentSessionSnapshot('s')).rejects.toThrow('Artifact page did not advance');
  });
  it.each([['session', 404], ['capabilities', 403], ['artifacts', 404], ['artifacts', 503]] as const)(
    'propagates %s request failure (HTTP %i)', async (failing, status) => {
      vi.stubGlobal('fetch', vi.fn(async (_url: string, init?: RequestInit) => {
        const operation = init?.body ? JSON.parse(String(init.body)).operation : 'session';
        if (operation === failing) return Response.json({ error: `${operation} unavailable` }, { status });
        if (operation === 'session') return Response.json(session);
        if (operation === 'capabilities') return Response.json({ artifacts: true });
        return Response.json({ data: [], nextCursor: null });
      }));
      await expect(getAgentSessionSnapshot('s')).rejects.toMatchObject({ status, message: `${failing} unavailable` });
    });
});

it('rejects numeric sequence values before UI projection', () => {
  expect(() => decodeSessionEvent('s', JSON.parse('{"schemaVersion":"1","session":{"sessionId":"s"},"eventId":"e","cursor":"c","sequence":9007199254740993,"type":"run.succeeded","data":{}}'))).toThrow('Unsupported event schema');
});
