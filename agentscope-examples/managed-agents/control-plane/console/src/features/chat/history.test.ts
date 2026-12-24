// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { describe, expect, it } from 'vitest';
import type { RecentSession } from '@agentscope-ai/managed-agents-sdk';
import type { Chat } from '@/api/chats';
import { mergeHistory } from './history';

const chat: Chat = {
  id: 'console', sessionId: 'descriptor', runtimeSessionId: 'native', runtimeKind: 'managed',
  title: 'Quick conversation', agentName: 'Worker', agentId: 'agent', status: 'active', pinned: false,
  tenant: 'default', namespace: 'personal', creatorRef: 'me', version: 1, lastReadSeq: 0,
  createdAt: '2026-01-01T00:00:00Z', updatedAt: '2026-01-01T00:00:00Z',
};
const backing: RecentSession = {
  sessionId: 'native', agentId: 'agent', title: 'native', lifecycle: 'active', version: 1,
  createdAt: Date.parse(chat.createdAt), updatedAt: Date.parse(chat.updatedAt) + 500, unread: true, unreadCount: 1,
};
const personal = { ...backing, sessionId: 'personal', updatedAt: backing.updatedAt + 1 };
const filters = { view: 'active', search: '', inbound: false, onlyUnread: false, firstPage: true, loadingChats: false } as const;

describe('Chat history', () => {
  it('keeps the console actions once and orders pinned and recent conversations together', () => {
    const pinned = { ...chat, pinned: true };
    expect(mergeHistory([chat], [personal, backing], filters)).toEqual([personal, chat]);
    expect(mergeHistory([pinned], [personal, backing], filters)).toEqual([pinned, personal]);
    expect(mergeHistory([chat], [backing], { ...filters, firstPage: false })).toEqual([]);
  });

  it.each(['archived', 'deleted'] as const)('hides a %s Chat even if its underlying Session is active', status => {
    const hidden = { ...chat, status };
    expect(mergeHistory([hidden], [backing], filters)).toEqual([]);
    expect(mergeHistory([hidden], [backing], { ...filters, view: status })).toEqual([hidden]);
  });

  it('uses the SDK results for unread and shared filters and searches console titles', () => {
    expect(mergeHistory([chat], [backing], { ...filters, onlyUnread: true })).toEqual([chat]);
    expect(mergeHistory([chat], [personal], { ...filters, inbound: true })).toEqual([personal]);
    expect(mergeHistory([chat], [], { ...filters, search: 'quick' })).toEqual([chat]);
  });
});
