// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { renderToStaticMarkup } from 'react-dom/server';
import { expect, it } from 'vitest';
import type { ToolConfigEntry } from '../api/agents';
import { BuiltinToolForm } from './ToolsCatalogPanel';

const read = { id: 'workspace_read_file', requiresExplicitEnable: true };
const ask = { name: read.id, enabled: true, permissionPolicy: { type: 'always_ask' } };

it.each<[ToolConfigEntry[], string]>([
  [[ask], 'Available with approval'],
  [[ask, ask], 'Unavailable (duplicate named entries)'],
  [[{ name: '*', enabled: JSON.parse('"false"') }, ask], 'Unavailable (disabled by *)'],
  [[{ name: '*', enabled: false }, ask], 'Unavailable (disabled by *)'],
  [[{ ...ask, permissionPolicy: { type: 'deny' } }], 'Unavailable (permission policy)'],
])('keeps the configured checkbox and explains Managed availability', (configs, availability) => {
  const html = renderToStaticMarkup(<BuiltinToolForm catalog={[read]} onSave={() => {}}
    tools={[{ type: 'agent_toolset', configs }]} />);
  expect(html).toMatch(/type="checkbox"[^>]* checked=""/);
  expect(html).toContain(availability);
  expect(html).toMatch(/<button[^>]+disabled=""/);
});

it('uses Chinese availability and approval text in the workspace dialog', () => {
  const html = renderToStaticMarkup(<BuiltinToolForm workspaceDraft catalog={[read]} onSave={() => {}}
    tools={[{ type: 'agent_toolset', configs: [ask] }]} />);
  expect(html).toContain('Managed（已保存）');
  expect(html).toContain('可用（需审批）');
});
