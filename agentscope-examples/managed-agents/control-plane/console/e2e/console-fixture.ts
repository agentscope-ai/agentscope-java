// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import type { Page, Route } from '@playwright/test';

export async function mockConsoleApi(
  page: Page,
  handler: (path: string, route: Route, json: (data: unknown) => Promise<void>) => Promise<boolean | void>,
  { roles = ['admin', 'developer', 'operator', 'member'], kind }: { roles?: string[]; kind?: 'personal' } = {},
) {
  const token = `test.${Buffer.from(JSON.stringify({ username: 'alice', roles })).toString('base64url')}.test`;
  await page.addInitScript(t => localStorage.setItem('managed_agents_token', t), token);
  page.on('pageerror', error => { throw error; });
  await page.route('**/api/**', async route => {
    const path = new URL(route.request().url()).pathname;
    if (!path.startsWith('/api/')) return route.continue();
    const json = (data: unknown) => route.fulfill({ contentType: 'application/json', body: JSON.stringify(data) });
    if (path === '/api/auth/dev-session') return route.fulfill({ status: 404 });
    if (path === '/api/auth/me') return json({ username: 'alice', roles, isAdmin: roles.includes('admin') });
    if (path === '/api/v1/me/scope') return json({ tenant: 'default', namespace: 'default', mode: 'single', selectorVisible: false, namespaces: [{ tenant: 'default', name: 'default', roles, kind }] });
    if (await handler(path, route, json)) return;
    if (path.endsWith('/events/stream')) return route.fulfill({ contentType: 'text/event-stream', body: '' });
    return json({ items: [], events: [], turns: [], commands: [], summary: {}, preferences: {} });
  });
}
