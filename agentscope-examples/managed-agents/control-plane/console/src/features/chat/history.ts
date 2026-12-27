// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import type { RecentSession } from '@agentscope-ai/managed-agents-sdk';
import type { Chat, ChatStatus } from '@/api/chats';

interface Filters {
  view: ChatStatus;
  search: string;
  inbound: boolean;
  onlyUnread: boolean;
  firstPage: boolean;
  loadingChats: boolean;
}

// The console owns pin / archive / trash. A Chat's backing Session can still
// be active in the SDK inbox, including after the user moves it to the trash.
export function mergeHistory(chats: Chat[], sessions: RecentSession[], filters: Filters) {
  const { view, search, inbound, onlyUnread, firstPage, loadingChats } = filters;
  const managed = new Map(chats.filter(chat => chat.runtimeKind === 'managed').map(chat => [chat.runtimeSessionId, chat]));
  const query = search.trim().toLowerCase();
  const rows: (Chat | RecentSession)[] = [];
  const updated = new Map<string, number>();
  for (const session of sessions) {
    if (loadingChats || session.lifecycle !== view) continue;
    const chat = managed.get(session.sessionId);
    if (!chat) rows.push(session);
    else if (chat.status === view) updated.set(chat.id, session.updatedAt);
  }
  for (const chat of chats) {
    if (chat.status !== view) continue;
    // Only the SDK knows which sessions are shared with me or unread.
    if (inbound || onlyUnread) {
      if (updated.has(chat.id)) rows.push(chat);
    } else if (firstPage && (chat.title + ' ' + chat.agentName).toLowerCase().includes(query)) {
      rows.push(chat);
    }
  }
  const pinned = (row: Chat | RecentSession) => Number('pinned' in row && row.pinned);
  const time = (row: Chat | RecentSession) => 'runtimeKind' in row
    ? Math.max(Date.parse(row.updatedAt), updated.get(row.id) ?? 0) : row.updatedAt;
  return rows.sort((a, b) => pinned(b) - pinned(a) || time(b) - time(a));
}
