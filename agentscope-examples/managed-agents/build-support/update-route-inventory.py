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

"""Generate the declared Java route inventory; routing/authentication still require source review."""
from pathlib import Path
import csv
import re

ROOT = Path(__file__).resolve().parents[2]
SERVICE = ROOT / 'managed-agents'
DESTINATION = Path(__file__).with_name('agent-service-java-routes.csv')
FIELDS = ['method', 'url', 'caller', 'authorization', 'semantics', 'current_handler',
          'target_public_owner', 'status', 'source', 'line']
ANNOTATION = re.compile(r'@(Request|Get|Post|Put|Delete|Patch)Mapping\b(?:\s*\(([^;]*?)\))?', re.S)


def route_rows():
    rows = []
    for source in sorted(SERVICE.glob('**/src/main/java/**/*.java')):
        content = source.read_text()
        if '@RestController' not in content and '@Controller' not in content:
            continue
        class_start = re.search(r'\bclass\s+\w+', content)
        if not class_start:
            continue
        matches = list(ANNOTATION.finditer(content))
        prefixes = ['']
        for match in matches:
            if match.start() < class_start.start():
                prefixes = re.findall(r'"([^"\n]*)"', match.group(2) or '') or ['']
        for match in matches:
            if match.start() < class_start.start():
                continue
            arguments = match.group(2) or ''
            # Only path/value literals are paths; consumes/produces are media types.
            paths = re.findall(r'"([^"\n]*)"', re.split(r'\b(?:consumes|produces|headers|params)\s*=', arguments)[0]) or ['']
            verbs = [match.group(1).upper()] if match.group(1) != 'Request' else re.findall(r'RequestMethod\.(\w+)', arguments) or ['ANY']
            for prefix in prefixes:
                for path in paths:
                    for verb in verbs:
                        component = source.relative_to(SERVICE).parts[0]
                        rows.append(dict(zip(FIELDS, [verb, prefix.rstrip('/') + path,
                            '见处理器实现', '见处理器及安全配置', '静态路由声明', component,
                            component, '声明不代表 Control Plane 已对外开放', str(source.relative_to(SERVICE)),
                            str(content.count('\n', 0, match.start()) + 1)])))
    return rows


def render():
    import io
    output = io.StringIO(newline='')
    writer = csv.DictWriter(output, FIELDS, lineterminator='\n')
    writer.writeheader()
    writer.writerows(route_rows())
    return output.getvalue()


if __name__ == '__main__':
    DESTINATION.write_text(render())
    print(f'Wrote {len(route_rows())} current Java route declarations to {DESTINATION}')
