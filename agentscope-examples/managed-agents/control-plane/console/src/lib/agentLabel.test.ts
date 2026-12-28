// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { expect, it } from 'vitest';
import { agentLabel } from './agentLabel';

it('only replaces the legacy generated label of the default Agent', () => {
  expect(agentLabel('Personal Agent', 'personal-default')).toBe('Assistant');
  expect(agentLabel('Helios', 'personal-default')).toBe('Helios');
  expect(agentLabel('Personal Agent', 'user-defined')).toBe('Personal Agent');
});
