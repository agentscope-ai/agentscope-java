// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { DEFAULT_AGENT_NAME, PERSONAL_AGENT } from '@agentscope-ai/managed-agents-sdk';

// Only alias the old generated name for display. Forms and API payloads keep the saved name.
export function agentLabel(name: string, agentKey?: string): string {
  return agentKey === PERSONAL_AGENT && name === 'Personal Agent' ? DEFAULT_AGENT_NAME : name;
}
