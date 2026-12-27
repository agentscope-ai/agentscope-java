// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
// Resolve aliases lazily so embedded clients and tests may change their environment.
export function setting(key: string) {
  return process.env[`AGENTSCOPE_${key}`] ?? process.env[`SAA_${key}`];
}
