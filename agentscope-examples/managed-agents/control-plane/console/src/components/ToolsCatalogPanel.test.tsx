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

import { renderToStaticMarkup } from 'react-dom/server';
import { expect, it } from 'vitest';
import { BuiltinToolForm } from './ToolsCatalogPanel';

const catalog = [{ id: 'read', harnessName: 'read_file' }, { id: 'workspace_read_file', requiresExplicitEnable: true }];

it.each([true, false])('renders the same deny and explicit opt-in settings for workspaceDraft=%s', workspaceDraft => {
  const html = renderToStaticMarkup(<BuiltinToolForm
    workspaceDraft={workspaceDraft} catalog={catalog} tools={[{
      type: 'agent_toolset', configs: [{ name: 'read_file', permissionPolicy: { type: 'deny' } }],
    }]} onSave={() => {}} />);
  expect(html.match(/type="checkbox"[^>]*>/g)).toEqual([
    expect.stringContaining('checked=""'), expect.not.stringContaining('checked=""'),
  ]);
  expect(html).toMatch(/<option value="deny" selected="">/);
  expect(html).toMatch(/<button[^>]+disabled=""/);
});

it('asks for repair before rendering editable controls for duplicate groups', () => {
  const html = renderToStaticMarkup(<BuiltinToolForm
    catalog={catalog} tools={[{ type: 'agent_toolset' }, { type: 'agent_toolset' }]} onSave={() => {}} />);
  expect(html).toContain('role="alert"');
  expect(html).toContain('Repair the duplicate groups');
  expect(html).not.toContain('<button');
  expect(html).not.toContain('<input');
});
