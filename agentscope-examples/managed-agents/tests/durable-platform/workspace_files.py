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

"""Model-side assertions for the packaged Managed workspace file tools."""
import base64
import json
import secrets
import time
import uuid

import psycopg

READ = 'workspace_read_file'
WRITE = 'workspace_write_file'
PATH = 'notes/a.md'
GRANTS = {'both': (READ, WRITE), 'approval': (READ, WRITE), 'reader': (READ,), 'writer': (WRITE,), 'legacy': ()}


class WorkspaceFiles:
    def __init__(self):
        self.sessions = {}
        self.agents = {}
        self.runs = {}
        self.files = {}
        self.reply = None
        self.error = None

    def definition(self, agent):
        if not GRANTS[agent]:
            return {}
        configs = [{'name': name, 'enabled': True} for name in GRANTS[agent]]
        if agent == 'approval':
            next(c for c in configs if c['name'] == WRITE)['permissionPolicy'] = {'type': 'always_ask'}
        return {'tools': [{'type': 'agent_toolset', 'configs': configs}]}

    def create(self, call, label, agent):
        # Different titles yield independent create idempotency keys even for the same Agent/owner.
        session = call('/v1/sessions', {'agent': agent, 'title': label})['id']
        assert session not in self.agents, (label, session)
        self.sessions[label] = session
        self.agents[session] = agent
        return session

    def completion(self, body, authorization):
        try:
            return self.reply(body, authorization)
        except (AssertionError, LookupError, TypeError, ValueError) as error:
            # Return a terminal response and surface the original assertion on the test thread.
            self.error = error
            return {'role': 'assistant', 'content': 'fixture assertion failed'}

    def turn(self, call, session, replica, tool, args, *, hidden=(), replace_at_gate=None):
        tag = uuid.uuid4().hex
        prompt = f'Exercise {tool} ({tag}).'
        call_id = 'call_' + uuid.uuid4().hex
        done = 'completed-' + tag
        issued = False
        result = None
        approved = False

        def reply(body, authorization):
            nonlocal issued, result
            assert authorization == 'Bearer fixture-key-' + replica, (replica, tool)
            names = {entry['function']['name'] for entry in body['tools']}
            assert names & {READ, WRITE} == set(GRANTS[self.agents[session]]), (tool, names)
            assert {'read_file', 'write_file'} <= names, names
            messages = body['messages']
            assert all(marker not in json.dumps(messages, ensure_ascii=False) for marker in hidden), session
            inputs = [i for i, msg in enumerate(messages)
                      if msg['role'] == 'user' and prompt in str(msg['content'])]
            assert len(inputs) == 1, (session, prompt)
            # Only the tool response for THIS call, after THIS input, can satisfy a read.
            outputs = [msg['content'] for msg in messages[inputs[0] + 1:]
                       if msg['role'] == 'tool' and msg.get('tool_call_id') == call_id]
            if not issued:
                assert not outputs, (tool, call_id, outputs)
                issued = True
                return {'role': 'assistant', 'tool_calls': [
                    {'index': 0, 'id': call_id, 'type': 'function',
                     'function': {'name': tool, 'arguments': json.dumps(args)}}]}
            assert len(outputs) == 1 and result is None, (tool, call_id, outputs)
            result = outputs[0]
            return {'role': 'assistant', 'content': done}

        def command(op, payload):
            return call('/v1/sessions/' + session + '/requests', {'operation': op, 'payload': payload})

        self.reply = reply
        run = command('submit', {'input': prompt, 'maxModelCalls': 4})['runId']
        assert run not in self.runs, run
        self.runs[run] = session
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            status = command('run', {'runId': run})
            if self.error is not None:
                raise self.error
            if status['status'] == 'WAITING' and replace_at_gate and not approved:
                gates = command('interactions', {'runId': run})
                if gates:
                    gate, = gates
                    assert gate['kind'] == 'confirmation' and gate['requestId'] == call_id, gate
                    assert gate['call']['name'] == tool and gate['call']['arguments'] == args, gate
                    call, replica = replace_at_gate()
                    assert command('interactions', {'runId': run}) == gates
                    approved = True
                    command('respond', {'runId': run, 'interactionId': gate['id'], 'response': True})
            if status['status'] in ('SUCCEEDED', 'FAILED', 'CANCELLED'):
                assert replace_at_gate is None or approved, 'write finished before confirmation'
                assert status['status'] == 'SUCCEEDED' and status['runId'] == run, status
                thread = status['thread']
                assert thread['session']['sessionId'] == session and thread['threadId'] == 'main', thread
                assert done in json.dumps(status['output']) and result is not None, (tool, status, result)
                if tool in (READ, WRITE) and tool not in GRANTS[self.agents[session]]:
                    assert f'Tool not found: {tool}' in result, (tool, result)
                    return
                return json.loads(result)
            time.sleep(.2)
        raise AssertionError(('turn timed out', replica, session, tool, run, status))

    def write(self, call, session, replica, *, expected=None, hidden=(), replace_at_gate=None):
        content = 'note-' + secrets.token_hex(24)
        args = {'path': PATH, 'content': content}
        if expected is not None:
            args['expected_version'] = expected
        result = self.turn(call, session, replica, WRITE, args, hidden=hidden, replace_at_gate=replace_at_gate)
        version = result['version']
        assert result['path'] == PATH and isinstance(version, str) and version, result
        self.files.setdefault(session, []).append((content, version))
        return version

    def read(self, call, session, *, hidden=()):
        result = self.turn(call, session, 'B', READ, {'path': PATH}, hidden=hidden)
        assert result['path'] == PATH, result
        if session in self.files:
            assert result['found'] is True, result
            assert (result['content'], result['version']) == self.files[session][-1], result
        else:
            assert result['found'] is False and result['content'] is None and result['version'] == 0, result

    def seed(self, on_a):
        owner = self.create(on_a, 'owner', 'both')
        self.write(on_a, owner, 'A')
        return owner

    def read_on_b(self, on_b, owner, other_token):
        self.read(on_b, owner)
        for suffix, body in (('', None), ('/requests', {'operation': 'submit', 'payload': {'input': 'foreign'}})):
            try:
                on_b('/v1/sessions/' + owner + suffix, body, bearer=other_token)
            except RuntimeError as error:
                assert 'HTTP Error 403' in str(error), str(error)
            else:
                raise AssertionError(('foreign session accepted', suffix))

        original, first_version = self.files[owner][0]
        other = self.create(on_b, 'same agent, second session', 'both')
        self.read(on_b, other, hidden=[original])
        self.write(on_b, other, 'B', hidden=[original])
        self.read(on_b, other, hidden=[original])
        self.read(on_b, owner, hidden=[self.files[other][0][0]])

        second_version = self.write(on_b, owner, 'B', expected=first_version)
        assert second_version != first_version
        stale = self.turn(on_b, owner, 'B', WRITE, {'path': PATH, 'content': secrets.token_hex(24),
                                                    'expected_version': first_version})
        assert stale['error'] == 'version_conflict', stale
        self.read(on_b, owner)
        reader = self.create(on_b, 'read only', 'reader')
        self.turn(on_b, reader, 'B', WRITE, {'path': PATH, 'content': secrets.token_hex(24)})
        self.read(on_b, reader, hidden=[original])
        writer = self.create(on_b, 'write only', 'writer')
        self.write(on_b, writer, 'B', hidden=[original])
        self.turn(on_b, writer, 'B', READ, {'path': PATH})

    def check_hands(self, on_b, owner, sandboxes):
        # The old Agent sees only the original file tools. On the opted-in Agent the
        # same relative path holds different bytes in the sandbox and Durable workspace.
        for session in (self.create(on_b, 'no workspace opt-in', 'legacy'), owner):
            binary = b'\x00\xff' + secrets.token_bytes(24)
            encoded = base64.b64encode(binary).decode()
            upload = self.turn(on_b, session, 'B', 'write_file', {'path': PATH, 'content': encoded})
            assert upload['path'] == PATH and upload['error'] is None, upload
            download = self.turn(on_b, session, 'B', 'read_file', {'path': PATH})
            assert download['error'] is None and base64.b64decode(download['content'], validate=True) == binary, download
            assert sum(file.read_bytes() == binary for file in sandboxes.glob('*/' + PATH)) == 1
        self.read(on_b, owner)

    def check_postgres(self, dsn, schema):
        with psycopg.connect(dsn, client_encoding='UTF8') as conn:
            conn.execute(psycopg.sql.SQL('SET LOCAL search_path TO {}').format(psycopg.sql.Identifier(schema)))
            # Compare the entire per-thread file history, including its cardinality.
            # Durable positions order writes; the public version is an opaque token.
            rows = conn.execute("""
                SELECT r.payload::jsonb #>> '{execution,definition,key,session,sessionId}',
                       r.payload::jsonb #>> '{execution,definition,key,threadId}',
                       p.payload::jsonb #>> '{value,inline,content}'
                FROM durable_parts p JOIN durable_records r USING (record_key)
                WHERE p.part_key LIKE %s
                  AND p.payload::jsonb -> 'namespace' = '["managed-workspace-files"]'::jsonb
                  AND p.payload::jsonb ->> 'key' = %s
                ORDER BY 1, (p.payload::jsonb ->> 'version')::bigint
                """, ('thread-data:%:resource-history:%', PATH)).fetchall()
            expected = [(sid, 'main', content) for sid in sorted(self.files)
                        for content, _ in self.files[sid]]
            assert rows == expected, (rows, expected)
            terminals = conn.execute("""
                SELECT payload::jsonb ->> 'turnId', payload::jsonb #>> '{session,sessionId}',
                       payload::jsonb ->> 'threadId', payload::jsonb ->> 'type'
                FROM durable_parts
                WHERE part_key LIKE 'event:%%' AND payload::jsonb ->> 'turnId' = ANY(%s)
                  AND payload::jsonb ->> 'type' IN ('turn.succeeded', 'turn.failed', 'turn.cancelled')
                """, (list(self.runs),)).fetchall()
            assert sorted(terminals) == sorted((run, sid, 'main', 'turn.succeeded')
                                               for run, sid in self.runs.items()), terminals
