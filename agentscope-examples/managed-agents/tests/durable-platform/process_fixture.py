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

"""Owned processes, routes and sessions for the local process fixture."""

import csv
import json
import os
import select
import signal
import socket
import socketserver
import subprocess
import threading
import time
import urllib.parse
import urllib.request
from contextlib import ExitStack


class ModelObservations:
    def __init__(self):
        self._lock = threading.Lock()
        self._counts = {'primary': 0, 'auxiliary': 0, 'cancellation': 0}
        self._steps = []
        self._errors = []

    def begin(self, kind, replica):
        with self._lock:
            self._counts[kind] += 1
            slot = None
            if kind == 'primary':
                slot = len(self._steps)
                self._steps.append((replica, 'pending'))
            return sum(self._counts.values()), slot

    def finish(self, slot, step, error=None):
        with self._lock:
            self._steps[slot] = (self._steps[slot][0], step)
            if error is not None:
                self._errors.append(error)

    def snapshot(self):
        with self._lock:
            return self._counts.copy(), self._steps.copy(), self._errors.copy()


def ports(count):
    with ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(count)]
        for sock in sockets:
            sock.bind(('127.0.0.1', 0))
        return [sock.getsockname()[1] for sock in sockets]


def wait_for(read, description, timeout=60):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        value = read()
        if value:
            return value
        time.sleep(.1)
    raise AssertionError(f'Timed out waiting for {description}')


def spawn(cleanup, argv, log_path, **options):
    with log_path.open('w') as log:
        proc = subprocess.Popen(argv, stdout=log, stderr=subprocess.STDOUT,
                                start_new_session=True, **options)
    cleanup.callback(stop_group, proc)
    return proc


def stop_group(proc):
    # A timed-out Go client, for example, can leave compilers after its parent exits.
    try:
        os.killpg(proc.pid, signal.SIGTERM)
    except ProcessLookupError:
        proc.wait(5)
        return
    try:
        proc.wait(40)
    except subprocess.TimeoutExpired:
        pass
    try:
        os.killpg(proc.pid, signal.SIGKILL)
    except ProcessLookupError:
        proc.wait(10)
        return
    proc.wait(10)

    def group_gone():
        try:
            os.killpg(proc.pid, 0)
        except ProcessLookupError:
            return True
        return False

    wait_for(group_gone, f'cleanup of process group {proc.pid}', 5)


def cancel_tools(sandboxes):
    # The local provider deliberately detaches its launcher and shell. After all
    # producers stop, use the provider's cancel marker and wait for the reaped result.
    pending, errors = [], []
    for job in sandboxes.glob('*/.durable-executions/*'):
        try:
            if not (job / 'request.json').is_file() or (job / 'result.json').exists():
                continue
            (job / 'cancel').touch()
            if any((job / name).exists() for name in ('started', 'launcher.json')):
                pending.append(job / 'result.json')
        except OSError as error:
            errors.append(f'{job}: {error}')
    try:
        wait_for(lambda: all(p.exists() for p in pending), f'cancelled sandbox results {pending}', 10)
    finally:
        if errors:
            raise RuntimeError(f'Could not cancel sandbox jobs: {errors}')


def readonly_directory(directory):
    directory.mkdir(mode=0o555)
    probe = directory / '.write-probe'
    try:
        probe.touch(exist_ok=False)
    except PermissionError:
        return directory
    probe.unlink()
    raise RuntimeError(f'Replica can write to {directory}. Run under an unprivileged account.')


class ForwardConnection(socketserver.BaseRequestHandler):
    def handle(self):
        # Route each TCP connection once, including long-lived Gateway SSE connections.
        try:
            with socket.create_connection(('127.0.0.1', self.server.target), timeout=5) as upstream:
                upstream.settimeout(None)
                peers = {self.request: upstream, upstream: self.request}
                while True:
                    for source in select.select(list(peers), [], [])[0]:
                        data = source.recv(65536)
                        if not data:
                            return
                        peers[source].sendall(data)
        except OSError:
            return


class ManualRoute(socketserver.ThreadingTCPServer):
    daemon_threads = True

    def __init__(self, cleanup, port, primary):
        super().__init__(('127.0.0.1', port), ForwardConnection)
        self.target = primary
        cleanup.callback(self.server_close)
        threading.Thread(target=self.serve_forever, daemon=True).start()
        cleanup.callback(self.shutdown)


class HAProxyRoute:
    def __init__(self, cleanup, directory, name, port, stats, primary, standby):
        self.name, self.stats = name, stats
        check = ('option httpchk GET /actuator/health\n http-check expect status 200'
                 if name == 'public' else 'option tcp-check')
        config = directory / (name + '.cfg')
        config.write_text(f'''global
 stats socket ipv4@127.0.0.1:{stats} level user
 nbthread 1
defaults
 mode tcp
 timeout connect 1s
 timeout client 120s
 timeout server 120s
listen {name}
 bind 127.0.0.1:{port}
 {check}
 default-server inter 250ms fall 2 rise 2
 server replica-a 127.0.0.1:{primary} check
 server replica-b 127.0.0.1:{standby} check backup
''')
        self.log = directory / (name + '.log')
        self.proc = spawn(cleanup, ['haproxy', '-db', '-f', str(config)], self.log)

    def snapshot(self):
        if self.proc.poll() is not None:
            raise RuntimeError(f'HAProxy exited ({self.proc.returncode}), see {self.log}')
        try:
            with socket.create_connection(('127.0.0.1', self.stats), timeout=2) as control:
                control.sendall(b'show stat\n')
                with control.makefile('r') as reply:
                    lines = reply.read().lstrip('# ').splitlines()
        except ConnectionRefusedError:
            return {}
        return {r['svname']: {'state': r['status'], 'connections': int(r['stot']),
                              'check': r['check_status']} for r in csv.DictReader(lines)
                if r['pxname'] == self.name and r['svname'] in ('replica-a', 'replica-b')}


class Session:
    def __init__(self, call, gateway, token):
        self.call, self.gateway, self.token = call, gateway, token
        self.id = call('/v1/sessions', {'agent': 'fixture'})['id']
        self.path = '/v1/sessions/' + self.id

    def command(self, op, payload):
        return self.call(self.path + '/requests', {'operation': op, 'payload': payload})

    def events(self):
        page = self.call(self.path + '/events?limit=1000')
        events = list(page['events'])
        while page['cursor'] != page['highWatermark']:
            cursor = page['cursor']
            page = self.call(self.path + '/events?' + urllib.parse.urlencode({'cursor': cursor, 'limit': 1000}))
            assert page['cursor'] != cursor, page
            events.extend(page['events'])
        return events

    def stream(self, cursor):
        request = urllib.request.Request(f'http://127.0.0.1:{self.gateway}{self.path}/events/stream',
                                         headers={'Authorization': 'Bearer ' + self.token,
                                                  'Accept': 'text/event-stream', 'Last-Event-ID': cursor})
        with urllib.request.urlopen(request, timeout=55) as response:
            frame = {}
            deadline = time.monotonic() + 90
            for raw in response:
                assert time.monotonic() < deadline, 'SSE read deadline expired'
                line = raw.decode().rstrip('\r\n')
                if line:
                    if ':' in line and not line.startswith(':'):
                        key, value = line.split(':', 1)
                        frame[key] = value.lstrip(' ')
                    continue
                assert frame.get('event') != 'resync', frame
                if 'id' in frame and 'data' in frame:
                    event = json.loads(frame['data'])
                    assert frame['id'] == event['cursor'] and frame['event'] == event['type'], frame
                    assert event['session']['sessionId'] == self.id, event
                    paused = time.monotonic()
                    yield event
                    deadline += time.monotonic() - paused
                frame = {}
