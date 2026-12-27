# Copyright 2024-2026 the original author or authors.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Continue the same waiting Run through the same Gateway after losing replica A."""

import json
import uuid
from contextlib import closing
from itertools import chain

from process_fixture import wait_for


def tool_call(name, arguments):
    return {'role': 'assistant', 'tool_calls': [
        {'index': 0, 'id': 'fixture-' + name, 'type': 'function',
         'function': {'name': name, 'arguments': json.dumps(arguments)}}]}


def run(fx, *, restart_hands=False, drain=False):
    marker = 'workspace-marker-' + uuid.uuid4().hex
    session = fx.session()
    submit = {'input': 'Save the fact, run the execute tool once, then read the saved fact.',
              'maxModelCalls': 10}

    def reply(body, replica):
        results = {m['tool_call_id']: str(m['content']) for m in body['messages'] if m['role'] == 'tool'}
        if 'fixture-memory_save' not in results:
            return tool_call('memory_save', {'content': '- [user] ' + marker})
        if 'fixture-execute' not in results:
            assert 'Saved 1 memory' in results['fixture-memory_save'], results
            return tool_call('execute', {'command': shell, 'timeout_seconds': 180})
        if 'fixture-memory_get' not in results:
            assert 'done' in results['fixture-execute'], results
            return tool_call('memory_get', {'path': 'MEMORY.md', 'startLine': 1, 'endLine': 20})
        assert marker in results['fixture-memory_get'], results
        return {'role': 'assistant', 'content': 'fixture finished'}

    # Submit can start inference before its HTTP response arrives. The nonce ties
    # both the public tool request and its one disk effect to this submission.
    shell = (f'set -e; printf %s {marker} >> durable-once.txt; '
             'while [ ! -f durable-release.txt ]; do sleep 0.1; done; printf done')
    fx.model_reply = reply
    receipt = session.command('submit', submit)
    run_id = receipt['runId']
    target = {'runId': run_id}
    gate, = wait_for(lambda: session.command('interactions', target), 'tool approval')
    assert gate['kind'] == 'confirmation' and gate['call']['name'] == 'execute', gate
    assert gate['call']['arguments']['command'] == shell, gate
    assert session.command('submit', submit) == receipt
    approval = {**target, 'interactionId': gate['id'], 'response': True}

    def effects():
        return list(fx.sandboxes.glob('*/durable-once.txt'))

    def check_waiting():
        state = session.command('run', target)
        assert state['status'] == 'WAITING' and state['runId'] == run_id, state
        assert not any(e['type'] == 'tool.result.accepted' and e['data'].get('executionId') == execution_id
                       for e in session.events()), execution_id

    # Attach to A before approving. Read the new dispatch from this open stream
    # and use the event ID actually delivered on it as the reconnect cursor.
    initial = None
    with closing(session.stream(session.events()[0]['cursor'])) as stream:
        next(e for e in stream if e['type'] == 'interaction.requested' and e['runId'] == run_id
             and e['data']['id'] == gate['id'])
        approved = session.command('respond', approval)
        last = next(e for e in stream if e['type'] == 'tool.requested' and e['runId'] == run_id)
        assert last['data']['call']['arguments']['command'] == shell, last
        execution_id = last['data']['executionId']
        b = fx.start_standby()
        if not drain:
            initial = fx.start_hands()
            effect, = wait_for(effects, 'first Hands side effect')
            assert effect.read_text() == marker and initial.poll() is None, effect
        check_waiting()
        expected_next, = [e for e in session.events() if int(e['sequence']) == int(last['sequence']) + 1]
        if drain:
            ready = fx.route_states('UP', 'UP')
            assert ready['public']['replica-a']['connections'] > 0, ready
            assert all(route['replica-b']['connections'] == 0 for route in ready.values()), ready
        print(json.dumps({'stage': 'waiting-before-crash', 'runId': run_id, 'executionId': execution_id,
                          'lastCursorOnA': last['cursor'], 'lastSequenceOnA': last['sequence'],
                          'gatewayPort': fx.gateway, 'replicaA': fx.a.pid, 'replicaB': b.pid}), flush=True)
        fx.crash_a()

    with closing(session.stream(last['cursor'])) as stream:
        first = next(stream)
        assert first == expected_next and int(first['sequence']) == int(last['sequence']) + 1, first
        check_waiting()
        if drain:
            before_worker = fx.route_states('DOWN', 'UP')
            assert before_worker['public']['replica-b']['connections'] > 0, before_worker
            assert not effects(), effects()
            final = fx.start_hands()
            effect, = wait_for(effects, 'Hands side effect on the surviving route')
        else:
            final = initial
        if restart_hands:
            assert initial.poll() is None
            initial.terminate()
            initial.wait(40)
            check_waiting()
        release = effect.with_name('durable-release.txt')
        release.touch(exist_ok=False)
        if restart_hands:
            final = fx.start_hands()
            assert initial.pid != final.pid
        previous = int(last['sequence'])
        observed = []
        for event in chain((first,), stream):
            assert int(event['sequence']) == previous + 1, event
            previous += 1
            observed.append(event)
            if event['runId'] == run_id:
                assert event['type'] not in ('run.failed', 'run.cancelled'), event
                if event['type'] == 'run.succeeded':
                    break
        else:
            raise AssertionError(f'SSE closed before Run {run_id} succeeded at sequence {previous}')

    assert b.poll() is None and final.poll() is None and fx.gateway_proc.poll() is None
    assert session.command('submit', submit) == receipt
    assert session.command('respond', approval) == approved
    fx.check_foreign_session(session)
    result = session.command('run', target)
    assert result['status'] == 'SUCCEEDED' and result['runId'] == run_id, result
    assert 'fixture finished' in json.dumps(result['output']), result
    assert effects() == [effect] and effect.read_text() == marker, effects()
    history = session.events()
    start = history.index(first)
    assert history[start:start + len(observed)] == observed
    run_events = [e for e in history if e.get('runId') == run_id]
    assert [e['type'] for e in run_events if e['type'] in ('run.succeeded', 'run.failed', 'run.cancelled')] == ['run.succeeded']
    phases = ('tool.requested', 'tool.dispatching', 'tool.result.accepted', 'tool.result.applied')
    actual = [(e['type'], e['data'].get('executionId')) for e in run_events if e['type'] in phases]
    assert actual == [(phase, execution_id) for phase in phases], actual
    evidence = {'runId': run_id, 'sessionId': session.id, 'executionId': execution_id,
                'gatewayPort': fx.gateway, 'replicaA': fx.a.pid, 'replicaB': b.pid,
                'initialHands': initial.pid if initial else None, 'finalHands': final.pid,
                'restartHands': restart_hands, 'lastCursorOnA': last['cursor'],
                'lastSequenceOnA': last['sequence'], 'resumedSequence': first['sequence'],
                'terminalSequence': previous, 'executions': 1}
    if drain:
        # Only the real Worker uses this listener. HAProxy's health checks are
        # separate from its cumulative backend session counter (stot).
        routed = fx.route_states('DOWN', 'UP')
        before = before_worker['hands']['replica-b']['connections']
        after = routed['hands']['replica-b']['connections']
        assert after > before, f'No Hands connection to B from Worker {final.pid}: {before} -> {after}'
        evidence.update(ready=ready, routed=routed, handsWorkerConnectionsOnB={
            'workerPid': final.pid, 'beforeStart': before, 'afterRun': after, 'delta': after - before})
    return evidence
