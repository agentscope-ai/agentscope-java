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

import os
import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'control-plane/sdk/python'))
from managed_agents import ServiceClient
base, session, run = sys.argv[1:]
client = ServiceClient(base, api_token=os.environ['MANAGED_AGENTS_TEST_TOKEN'], tenant='tenant', namespace='default').managed_sessions()
assert client.run(session, run)['status'] == 'SUCCEEDED'
page = client.events(session, limit=1)
assert len(page['events']) == 1
stream = client.stream(session, cursor=page['cursor'])
try:
    event = next(stream)
    assert event['session']['sessionId'] == session
    assert int(event['sequence']) > int(page['events'][0]['sequence'])
finally:
    stream.close()
print('Python Durable client: Run and resumed SSE passed')
