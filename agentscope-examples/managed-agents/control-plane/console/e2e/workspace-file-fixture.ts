// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { createHash } from 'node:crypto';

export function workspaceFile(path: string, content: string) {
  const revision = createHash('sha256').update(content, 'utf8').digest('hex');
  return { path, content, revision };
}
