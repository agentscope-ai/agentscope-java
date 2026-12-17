// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { expect, test } from '@playwright/test';

test('provider setup exposes models and removal updates the catalog atomically', async ({ page }) => {
  const token = `test.${Buffer.from(JSON.stringify({ username: 'admin', roles: ['admin'] })).toString('base64url')}.test`;
  await page.addInitScript(t => localStorage.setItem('managed_agents_token', t), token);
  const preset = { name: 'Example', id: 'example', baseUrl: 'https://example.org/v1', api: 'openai-completions', models: ['small', 'large'] };
  const provider = { id: preset.id, api: preset.api, baseUrl: preset.baseUrl, configured: true };
  const models = preset.models.map(id => ({ alias: id, id, provider: preset.id, scopes: [], parameters: {} }));
  const deployed = { alias: 'default', id: 'fixture', provider: 'local', deployed: true };
  let catalog = { revision: 0, providers: [] as typeof provider[], models: [] as typeof models, defaultAlias: 'default' };
  const writes: Record<string, unknown>[] = [];
  await page.route('**/api/**', route => {
    const path = new URL(route.request().url()).pathname;
    if (!path.startsWith('/api/')) return route.continue();
    const json = (value: unknown) => route.fulfill({ json: value });
    if (path === '/api/auth/dev-session') return route.fulfill({ status: 404 });
    if (path === '/api/auth/me') return json({ userId: 'admin', username: 'admin', roles: ['admin'], isAdmin: true });
    if (path === '/api/v1/me/scope') return json({ tenant: 'default', namespace: 'default', mode: 'single', selectorVisible: false,
      namespaces: [{ tenant: 'default', name: 'default', roles: ['admin'] }] });
    if (path === '/api/v1/managed-models') return json({ revision: catalog.revision, defaultAlias: catalog.defaultAlias, items: [deployed, ...catalog.models] });
    if (path === '/api/admin/model-catalog') {
      if (route.request().method() === 'GET') return json({ ...catalog, presets: [preset] });
      const body = route.request().postDataJSON();
      writes.push(body);
      catalog = { revision: catalog.revision + 1, defaultAlias: body.defaultAlias, providers: body.providers.length ? [provider] : [],
        models: body.syncProvider ? models : body.models };
      return json({ catalog: { ...catalog, presets: [preset] }, pending: false,
        sync: body.syncProvider ? { source: 'preset', added: 2 } : undefined });
    }
    return json({ items: [] });
  });
  const button = (name: string) => page.getByRole('button', { name, exact: true });
  await page.goto('/agent-center/models?tenant=default&namespace=default');
  await button('Add provider').click();
  await expect(page.getByLabel('Provider name')).toHaveValue('example');
  await page.getByLabel('API key').fill('test-only');
  await button('Save provider').click();
  await expect(button('Delete model small')).toBeVisible();
  expect(writes[0]).toMatchObject({ syncProvider: 'example', providers: [{ id: 'example', api: preset.api, baseUrl: preset.baseUrl }] });
  await expect(button('Delete model default')).toHaveCount(0);
  page.once('dialog', dialog => dialog.dismiss());
  await button('Delete model small').click();
  expect(writes).toHaveLength(1);
  page.on('dialog', dialog => dialog.accept());
  await button('Delete model small').click();
  await expect(button('Delete model small')).toHaveCount(0);
  expect(writes[1].models).toEqual([models[1]]);
  expect(writes[1]).not.toHaveProperty('syncProvider');
  await button('Set default').click();
  await expect(page.getByText(/Platform default/).locator('strong')).toHaveText('large');
  await button('Providers').click();
  await button('Delete provider example').click();
  await expect(button('Edit provider')).toHaveCount(0);
  expect(writes[3]).toMatchObject({ revision: 3, defaultAlias: 'default', providers: [], models: [] });
});
