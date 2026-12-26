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

"""Shared SSE assertions for the current process fixtures."""

import json
from urllib.request import Request, urlopen


def read_sse(address, headers, count):
    events = []
    frame = {}
    with urlopen(Request(address, headers={"Accept": "text/event-stream", **headers}), timeout=8) as response:
        assert response.headers.get_content_type() == "text/event-stream"
        while len(events) < count:
            line = response.readline().decode().rstrip("\r\n")
            if not line:
                if "data" in frame:
                    event = json.loads(frame["data"])
                    assert frame["id"] == event["cursor"]
                    assert frame["event"] == event["type"]
                    events.append(event)
                frame = {}
            elif not line.startswith(":"):
                key, _, value = line.partition(":")
                frame[key] = value.lstrip()
    return events
