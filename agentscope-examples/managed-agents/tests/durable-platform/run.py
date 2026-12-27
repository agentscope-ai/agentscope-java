#!/usr/bin/env python3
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

# Isolated test PostgreSQL and RocketMQ only; never point this fixture at production.
import argparse
import base64
import hashlib
import hmac
import json
import os
import pathlib
import shutil
import signal
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from contextlib import ExitStack
from functools import partial
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from process_fixture import (HAProxyRoute, ManualRoute, ModelObservations, Session, cancel_tools, ports, readonly_directory,
                             spawn, wait_for)

parser = argparse.ArgumentParser(description='Run the Managed Durable platform process fixture.')
modes = parser.add_mutually_exclusive_group()
for name, help_text in [
    ('workspace-files', 'exercise workspace tools across two Agent Service JVMs'),
    ('gateway-failover', 'reconnect to the same Gateway after killing the waiting replica'),
    ('haproxy-drain', 'verify automatic health-based routing for Gateway and Hands'),
    ('active-lease', 'kill the active lease owner and verify takeover by the running standby'),
]:
    modes.add_argument('--' + name, dest='scenario', action='store_const', const=name, help=help_text)
parser.set_defaults(scenario='default')
parser.add_argument('--restart-hands', action='store_true', help='replace Hands before tool release in --gateway-failover')
args = parser.parse_args()
if not __debug__:
    parser.error('run without -O so fixture assertions execute')
if args.restart_hands and args.scenario != 'gateway-failover':
    parser.error('--restart-hands requires --gateway-failover')
restart_hands = args.scenario == 'gateway-failover' and (
    args.restart_hands or os.getenv('DURABLE_TEST_RESTART_HANDS') == '1')
auto_route = args.scenario in ('haproxy-drain', 'active-lease')
if args.scenario != 'default' and os.geteuid() == 0:
    parser.error('run replica scenarios as a non-root user for read-only working directories')
if (args.scenario == 'gateway-failover' or auto_route) and pathlib.Path('/workspace').exists():
    parser.error('run replica scenarios without a /workspace mount')
if auto_route and not shutil.which('haproxy'):
    parser.error('haproxy must be on PATH for this scenario')

import psycopg
from workspace_files import WorkspaceFiles

workspace = WorkspaceFiles() if args.scenario == 'workspace-files' else None
ROOT=pathlib.Path(__file__).resolve().parents[3]
RUN=pathlib.Path(tempfile.mkdtemp(prefix='managed-durable-process-'))
schema='managed_test_'+uuid.uuid4().hex
dsn=os.environ['DURABLE_TEST_PG_DSN']
pg=psycopg.conninfo.conninfo_to_dict(dsn)
(service, internal, hands, fixture, standby, standby_internal, gateway,
 public_route, hands_route, public_stats, hands_stats) = ports(11)
actor={'user':'owner','key_hash':'','internal':False}
policy={'tenant':'tenant','namespace':'default','scope_id':'a'*64,'enabled':True,'revision_policy':True,'valid_until':int(time.time()*1000)+600000,'humans':{'owner':['read','invoke','approve','cancel','interact']}}
resolved={'session':{'ownerId':'owner','agentVersion':1,'environmentId':'local-fixture'},'agentSnapshot':{'name':'process-fixture','model':'fixture','system':'private fixture prompt','maxIters':6},'definitionFiles':{'skills/fixture/SKILL.md':'---\nname: fixture\ndescription: Integration fixture\n---\nTest skill.'},'environment':{'type':'local','config':{}}}
observations = ModelObservations()
fx = None

def model_snapshot():
 counts, steps, errors = observations.snapshot()
 if errors:
  raise errors[0]
 return counts, steps

cancelling=threading.Event()
cancelled=threading.Event()
class Fixture(BaseHTTPRequestHandler):
 def log_message(self,*args): pass
 def do_GET(self):
  path = urllib.parse.urlsplit(self.path).path
  if path == '/api/internal/agent-revisions/models':
   return self.reply({'revision': 1, 'defaultAlias': 'fixture', 'providers': [], 'models': []})
  if path == '/api/internal/agent-revisions/heads': return self.reply([])
  if path == '/api/internal/agent-revisions/policies/' + policy['scope_id']: return self.reply(policy)
  self.send_error(404)
 def reply(self,body):
  b=json.dumps(body).encode();self.send_response(200);self.send_header('Content-Type','application/json');self.send_header('Content-Length',str(len(b)));self.end_headers();self.wfile.write(b)
 def do_POST(self):
  body=json.loads(self.rfile.read(int(self.headers.get('Content-Length',0))))
  if self.path == '/api/internal/session-account': return self.reply({'user': body['userId'], 'version': 1})
  if self.path == '/api/internal/agent-revisions/resolve':
   agent = body['agent']
   snapshot = dict(resolved['agentSnapshot'])
   if workspace: snapshot.update(workspace.definition(agent))
   if args.scenario in ('gateway-failover', 'haproxy-drain'):
    snapshot.update(maxIters=8, tools=[{'type': 'agent_toolset', 'configs': [
        {'name': 'execute', 'enabled': True, 'permissionPolicy': {'type': 'always_ask'}}]}])
   view = {'agentId': agent, 'agentVersion': 1}
   return self.reply({'principal': 'platform-user:owner', 'policy': policy, 'view': view,
                      'resolved': {**resolved, 'session': {**resolved['session'], **view}, 'agentSnapshot': snapshot}})
  if not self.path.endswith('/chat/completions'): return self.send_error(404)
  primary=any(t.get('function',{}).get('name')=='execute' for t in body.get('tools',[]))
  kind = 'primary' if primary else 'auxiliary'
  if primary and cancelling.is_set():
   kind = 'cancellation'
  auth = self.headers.get('Authorization')
  replica = {'Bearer fixture-key': 'default', 'Bearer fixture-key-A': 'A', 'Bearer fixture-key-B': 'B'}.get(auth)
  request_id, slot = observations.begin(kind, replica)
  if kind == 'cancellation':
   cancelled.wait(30)
   return
  if not primary:
   delta = {'role': 'assistant', 'content': 'NO_REPLY'}
  else:
   try:
    assert replica is not None, 'unknown model fixture credential'
    if workspace:
     delta = workspace.completion(body, auth)
    elif fx:
     delta = fx.model_reply(body, replica)
    elif not any(m.get('role') == 'tool' for m in body.get('messages', [])):
     delta = {'role': 'assistant', 'tool_calls': [{'index': 0, 'id': 'fixture-call', 'type': 'function',
              'function': {'name': 'execute', 'arguments': json.dumps({
                  'command': 'printf executed >> durable-once.txt; sleep 5; printf done', 'timeout_seconds': 10})}}]}
    else:
     delta = {'role': 'assistant', 'content': 'fixture finished'}
    if delta is None:
     observations.finish(slot, 'disconnected')
     return
    step = delta['tool_calls'][0]['function']['name'] if 'tool_calls' in delta else 'finish'
    observations.finish(slot, step)
   except Exception as error:
    # Send a terminal reply; surface the original threaded assertion on the scenario thread.
    observations.finish(slot, 'error', error)
    delta = {'role': 'assistant', 'content': 'fixture assertion failed'}
  finish = 'tool_calls' if 'tool_calls' in delta else 'stop'
  self.send_response(200);self.send_header('Content-Type','text/event-stream');self.end_headers()
  for d,f in [(delta,None),({},finish)]:
   chunk={'id':'fixture-'+str(request_id),'object':'chat.completion.chunk','created':int(time.time()),'model':'fixture','choices':[{'index':0,'delta':d,'finish_reason':f}]}
   self.wfile.write(('data: '+json.dumps(chunk)+'\n\n').encode())
  self.wfile.write(b'data: [DONE]\n\n');self.wfile.flush()
secret='fixture-jwt-secret-of-at-least-thirty-two-bytes'
def b64(x):return base64.urlsafe_b64encode(x).decode().rstrip('=')
def jwt(user):
 unsigned=b64(json.dumps({'alg':'HS256','typ':'JWT'}).encode())+'.'+b64(json.dumps({'sub':user,'exp':int(time.time())+600}).encode())
 return unsigned+'.'+b64(hmac.new(secret.encode(),unsigned.encode(),hashlib.sha256).digest())
token=jwt('owner')
base=os.environ.copy();base.update({'MANAGED_DURABLE_JDBC_URL':f"jdbc:postgresql://{pg.get('host','localhost')}:{pg.get('port','5432')}/{pg.get('dbname','postgres')}?currentSchema={schema}",'MANAGED_DURABLE_JDBC_USER':pg.get('user','postgres'),'MANAGED_DURABLE_JDBC_PASSWORD':pg.get('password',''),'MANAGED_DURABLE_INITIALIZE_SCHEMA':'true','MANAGED_DURABLE_MQ_ENDPOINT':os.environ['DURABLE_TEST_MQ_ENDPOINT'],'MANAGED_DURABLE_MQ_NAMESPACE':os.getenv('DURABLE_TEST_MQ_NAMESPACE','managed-local'),'MANAGED_AGENTS_VAULT_MASTER_KEY':'fixture-secret-of-at-least-thirty-two-bytes','MANAGED_AGENTS_JWT_SECRET':secret,'MANAGED_AGENTS_INTERNAL_TOKEN':'fixture-control','MANAGED_AGENTS_HANDS_TOKEN':'fixture-hands','MANAGED_DURABLE_SERVICE_URL':f'http://127.0.0.1:{internal}/internal/durable/','MANAGED_DURABLE_INTERNAL_PORT':str(internal),'MANAGED_AGENTS_CONTROL_PLANE_URL':f'http://127.0.0.1:{fixture}','MANAGED_MODEL_FIXTURE':'fixture-key','MANAGED_DURABLE_MODEL_BINDINGS':json.dumps({'fixture':{'provider':'openai','id':'fixture','api':'openai-completions','credentialEnv':'MANAGED_MODEL_FIXTURE','baseUrl':f'http://127.0.0.1:{fixture}/v1'}}),'MANAGED_DURABLE_LOCAL_SANDBOX_ENABLED':'true','MANAGED_DURABLE_LOCAL_SANDBOX_DIRECTORY':str(RUN/'sandboxes'),'MANAGED_DURABLE_BRAIN_PARALLELISM':'1','MANAGED_DURABLE_HANDS_PARALLELISM':'1'})
processes = []
def start(role,p,*,replica=None,internal_port=internal,upstream=None):
 jar=ROOT/'managed-agents'/role/'target'/f'managed-agents-{role}-2.1.0-SNAPSHOT-exec.jar'
 env=base.copy();env['MANAGED_AGENTS_PORT']=str(p)
 env['MANAGED_DURABLE_INTERNAL_PORT']=str(internal_port)
 env['MANAGED_DURABLE_SERVICE_URL']=f'http://127.0.0.1:{internal_port}/internal/durable/'
 if role == 'gateway':
  env.update(MANAGED_AGENTS_GATEWAY_PORT=str(p), MANAGED_AGENTS_AGENT_SERVICE_URL=upstream,
             MANAGED_AGENTS_CONTROL_URL=env['MANAGED_AGENTS_CONTROL_PLANE_URL'])
 elif role == 'tool-worker' and upstream:
  env['MANAGED_DURABLE_SERVICE_URL'] = upstream + '/internal/durable/'
 cwd = RUN
 java = ['java', '-Xmx384m']
 if replica:
  env['MANAGED_DURABLE_OBJECTS']='database'
  env['MANAGED_MODEL_FIXTURE']='fixture-key-'+replica
  cwd=readonly_directory(RUN/replica)
  home=RUN/(replica+'-home')
  home.mkdir()
  java.append('-Duser.home='+str(home))
 log = RUN / (role + '-' + str(len(processes)) + '.log')
 proc = spawn(cleanup, [*java, '-jar', str(jar)], log, cwd=cwd, env=env)
 processes.append(proc)
 path = '/v1/sessions/missing-fixture-session' if role == 'gateway' else '/actuator/health'
 req = urllib.request.Request(f'http://127.0.0.1:{p}' + path, headers={'Authorization': 'Bearer ' + token})
 for _ in range(180):
  if proc.poll() is not None: raise RuntimeError(f'{role} exited; log={log}')
  try:
   with urllib.request.urlopen(req,timeout=1) as r:
    if role != 'gateway' and r.status == 200: return proc
  except urllib.error.HTTPError as e:
   if role == 'gateway' and e.code == 404 and b'NOT_FOUND' in e.read(): return proc
  except OSError: pass
  time.sleep(.5)
 raise RuntimeError('startup timeout '+role)
def call(path,body=None,*,endpoint=service,bearer=token):
 model_snapshot()
 req=urllib.request.Request(f'http://127.0.0.1:{endpoint}'+path,data=None if body is None else json.dumps(body).encode(),headers={'Content-Type':'application/json','Authorization':'Bearer '+bearer,'Idempotency-Key':'fixture-'+hashlib.sha256((path+json.dumps(body)).encode()).hexdigest()})
 try:
  with urllib.request.urlopen(req,timeout=10) as r:return json.load(r)
 except urllib.error.HTTPError as e:raise RuntimeError(str(e)+' '+e.read().decode())
def run_default():
 svc=start('agent-service',service)
 id=call('/v1/sessions',{'agent':'fixture'})['id']
 def command(op,payload):return call('/v1/sessions/'+id+'/requests',{'operation':op,'payload':payload})
 try:
  call('/v1/sessions/'+id+'/events?cursor=not-a-durable-cursor')
  raise AssertionError('Invalid cursor was accepted')
 except RuntimeError as error:
  assert 'HTTP Error 400' in str(error) and 'INVALID' in str(error),str(error)
 receipt=command('submit',{'input':'Run the execute tool once, then answer.','maxModelCalls':10});run=receipt['runId'];assert command('submit',{'input':'Run the execute tool once, then answer.','maxModelCalls':10})==receipt
 wp=start('tool-worker',hands)
 for _ in range(300):
  files=list((RUN/'sandboxes').glob('*/durable-once.txt'))
  if files: break
  time.sleep(.2)
 else: raise RuntimeError('hands did not execute')
 # A provider side effect proves Hands received the durable dispatch. Kill Agent Service before
 # the delayed provider result, then drain and replace Hands before resuming Agent Service.
 svc.kill();svc.wait(10)
 wp.terminate();wp.wait(40)
 wp=start('tool-worker',hands)
 svc=start('agent-service',service)
 for _ in range(180):
  result=command('run',{'runId':run})
  if result['status'] in ['SUCCEEDED','FAILED','CANCELLED']:break
  time.sleep(.2)
 assert result['status']=='SUCCEEDED',result
 assert list((RUN/'sandboxes').glob('*/durable-once.txt')) == files and len(files) == 1, files
 assert files[0].read_text()=='executed',files[0].read_text()
 counts, _ = model_snapshot()
 assert counts['primary']==2,counts
 snapshot=call('/v1/sessions/'+id)['snapshot'];assert 'private fixture prompt' not in json.dumps(snapshot)
 page=call('/v1/sessions/'+id+'/events?limit=1000');assert page['events'] and page['cursor']
 after=call('/v1/sessions/'+id+'/events?cursor='+urllib.parse.quote(page['cursor'])+'&limit=1000');assert not after['events']
 # Public immutable resources, checkpoint restore/fork and lifecycle are exercised against the packaged service.
 file=command('file.put',{'name':'result.bin','mediaType':'application/octet-stream','base64':base64.b64encode(bytes([0,255,1,42])).decode()})
 assert command('file.put',{'name':'result.bin','mediaType':'application/octet-stream','base64':base64.b64encode(bytes([0,255,1,42])).decode()})==file
 assert base64.b64decode(command('file.content',{'id':file['id']})['base64'])==bytes([0,255,1,42])
 artifact=command('artifact.publish',{'fileId':file['id']});assert command('artifact.get',{'id':artifact['id']})['fileId']==file['id']
 command('artifact.delete',{'id':artifact['id']})
 budget=command('budget',{});command('budget.set',{'maxModelCalls':7,'expectedRevision':budget['revision']});assert command('budget',{})['maxModelCalls']==7
 checkpoints=command('checkpoints',{'limit':1000});assert checkpoints
 position=int(checkpoints[-1]['position'])
 fork=command('fork',{'position':position});assert fork['id']!=id
 command('restore',{'position':position,'expectedPosition':position})
 # A cancellation can now race with inference. Hold the fixture response until the Go client cancels.
 cancelling.set()
 origin={'version':1,'tenant':'tenant','namespace':'default','sessionId':id,'commandId':'go-submit','traceId':'go-fixture','actor':actor,'permissionExpiresAt':int(time.time()*1000)+120000}
 env=os.environ.copy();env.update({'MANAGED_AGENTS_AGENT_SERVICE_TEST_URL':f'http://127.0.0.1:{service}','MANAGED_AGENTS_AGENT_SERVICE_TEST_CONTEXT':json.dumps(origin),'MANAGED_AGENTS_AGENT_SERVICE_TEST_TOKEN':'fixture-control'})
 client(['go','test','-p','2','./internal/product','-run','^TestManagedRuntimeLiveAgentService$','-count=1','-v'],
        'go-client.log', env, 120, cwd=ROOT/'managed-agents/control-plane')
 cancelled.set()
 sdk_env=os.environ.copy();sdk_env['MANAGED_AGENTS_TEST_TOKEN']=token
 for executable,script in [('node','clients.mjs'),(sys.executable,'clients.py')]:
  client([executable, str(pathlib.Path(__file__).parent/script), f'http://127.0.0.1:{service}', id, run],
         script + '.log', sdk_env, 40)
 assert command('lifecycle',{'state':'archived'})['lifecycle']=='archived'
 assert command('lifecycle',{'state':'active'})['lifecycle']=='active'
 assert command('lifecycle',{'state':'deleted'})['lifecycle']=='deleted'
 # Reclaim the sandbox once cancellation has settled.
 for _ in range(100):
  if not files[0].exists(): break
  time.sleep(.1)
 else: raise RuntimeError('deleted Session Sandbox was not reclaimed')
 counts, steps = model_snapshot()
 assert counts['primary'] == 2 and steps == [('default', 'execute'), ('default', 'finish')], (counts, steps)
 return {'runId': run, 'executions': 1, 'events': len(page['events'])}

def client(argv, log, env, timeout, cwd=None):
 proc = spawn(cleanup, argv, RUN/log, cwd=cwd, env=env)
 if proc.wait(timeout):
  raise RuntimeError(f'Client exited ({proc.returncode}), see {RUN/log}')

def run_workspace_files():
 a = start('agent-service', service, replica='A')
 owner = workspace.seed(call)
 on_b = partial(call, endpoint=standby)
 b = None
 def replace_at_gate():
  nonlocal b
  b = start('agent-service', standby, replica='B', internal_port=standby_internal)
  a.kill()
  a.wait(10)
  return on_b, 'B'
 gated = workspace.create(call, 'write with approval', 'approval')
 workspace.write(call, gated, 'A', replace_at_gate=replace_at_gate)
 workspace.read(on_b, gated)
 workspace.read_on_b(on_b, owner, jwt('other'))
 start('tool-worker', hands, internal_port=standby_internal)
 workspace.check_hands(on_b, owner, RUN/'sandboxes')
 workspace.check_postgres(dsn, schema)
 assert b.poll() is None and all(not any((RUN/name).iterdir()) for name in ('A', 'B'))
 return {'pids': [a.pid, b.pid], 'sessions': workspace.sessions, 'runs': workspace.runs}


class ReplicaFixture:
 def __init__(self, cleanup):
  self.cleanup = cleanup
  self.dsn, self.schema, self.gateway = dsn, schema, gateway
  self.model_reply = None
  self.sandboxes = RUN / 'sandboxes'
  self.routes = {}
  for name, port, stats, primary, secondary in [
      ('public', public_route, public_stats, service, standby),
      ('hands', hands_route, hands_stats, internal, standby_internal)]:
   self.routes[name] = (HAProxyRoute(cleanup, RUN, name, port, stats, primary, secondary)
                        if auto_route else ManualRoute(cleanup, port, primary))
  self.a = start('agent-service', service, replica='A')
  if auto_route: self.route_states('UP', 'DOWN')
  self.gateway_proc = start('gateway', gateway, upstream=f'http://127.0.0.1:{public_route}')
  self.call = partial(call, endpoint=gateway)

 def route_states(self, primary, secondary):
  observations = {}
  def ready():
   for name, route in self.routes.items():
    observations[name] = route.snapshot()
   for name, rows in observations.items():
    healthy = 'L7OK' if name == 'public' else 'L4OK'
    for replica, expected in [('replica-a', primary), ('replica-b', secondary)]:
     row = rows.get(replica, {})
     if row.get('state') != expected or (expected == 'UP' and row.get('check') != healthy):
      return False
   return True
  try:
   wait_for(ready, f'HAProxy {primary}/{secondary}', 15)
  except AssertionError as error:
   raise AssertionError(f'{error}: {observations}') from error
  return observations

 def start_standby(self):
  self.b = start('agent-service', standby, replica='B', internal_port=standby_internal)
  if auto_route: self.route_states('UP', 'UP')
  return self.b

 def crash_a(self):
  assert self.a.poll() is None and self.b.poll() is None
  started = time.monotonic()
  self.a.kill()
  assert self.a.wait(10) == -signal.SIGKILL
  if auto_route:
   drained = self.route_states('DOWN', 'UP')
   print(json.dumps({'stage': 'automatic-drain', 'routes': drained,
                     'detectionSeconds': round(time.monotonic() - started, 3)}), flush=True)
  else:
   self.routes['public'].target = standby
   self.routes['hands'].target = standby_internal
  assert self.b.poll() is None and self.gateway_proc.poll() is None

 def session(self):
  return Session(self.call, gateway, token)

 def start_hands(self):
  return start('tool-worker', hands, upstream=f'http://127.0.0.1:{hands_route}')

 def check_foreign_session(self, session):
  try:
   self.call(session.path, bearer=jwt('other'))
  except RuntimeError as error:
   assert 'HTTP Error 403' in str(error), str(error)
  else:
   raise AssertionError('Replica B authorized another user')


def terminate(signum, frame):
 raise SystemExit(128 + signum)


signal.signal(signal.SIGTERM, terminate)
print('RUN_DIRECTORY=' + str(RUN), flush=True)
print('POSTGRES_SCHEMA=' + schema, flush=True)
print(json.dumps({'scenario': args.scenario, 'restartHands': restart_hands}), flush=True)
with ExitStack() as cleanup:
 with psycopg.connect(dsn, autocommit=True) as conn:
  conn.execute(psycopg.sql.SQL('CREATE SCHEMA {}').format(psycopg.sql.Identifier(schema)))
 server = ThreadingHTTPServer(('127.0.0.1', fixture), Fixture)
 # Join model handlers before taking the final snapshot. Scenario cleanup releases blocked replies.
 server.daemon_threads = False
 cleanup.callback(server.server_close)
 threading.Thread(target=server.serve_forever, daemon=True).start()
 cleanup.callback(server.shutdown)
 cleanup.callback(cancel_tools, RUN / 'sandboxes')
 cleanup.callback(cancelled.set)
 if workspace:
  result = run_workspace_files()
 elif args.scenario == 'default':
  result = run_default()
 else:
  fx = ReplicaFixture(cleanup)
  if args.scenario == 'active-lease':
   from active_lease import run
   result = run(fx)
  else:
   from gateway_failover import run
   result = run(fx, restart_hands=restart_hands, drain=auto_route)
  assert not pathlib.Path('/workspace').exists()
  assert all(not any((RUN / name).iterdir()) for name in ('A', 'B'))
counts, model_steps = model_snapshot()
assert all(step != 'pending' for _, step in model_steps), model_steps
if args.scenario in ('gateway-failover', 'haproxy-drain'):
 assert model_steps == [('A', 'memory_save'), ('A', 'execute'), ('B', 'memory_get'), ('B', 'finish')], model_steps
elif args.scenario == 'active-lease':
 assert model_steps == [('A', 'finish'), ('A', 'disconnected'), ('B', 'finish')], model_steps

print(json.dumps({**result, 'scenario': args.scenario, 'status': 'passed', 'models': counts, 'modelSteps': model_steps,
                  'directory': str(RUN), 'schema': schema}), flush=True)
