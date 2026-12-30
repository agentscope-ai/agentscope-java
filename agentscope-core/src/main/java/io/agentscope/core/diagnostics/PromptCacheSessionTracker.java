/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.diagnostics;

import io.agentscope.core.middleware.ModelRequestPreparer;
import io.agentscope.core.model.ChatUsage;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;

/** Bounded, synchronized, in-memory store of the last successful call per session and purpose. */
final class PromptCacheSessionTracker {

    record SessionKey(
            String userId,
            String sessionId,
            String threadId,
            ModelRequestPreparer.Purpose purpose) {}

    record Entry(
            PromptCacheSnapshot snapshot,
            long inputTokens,
            Instant recordedAt,
            PromptCacheDiagnostic.ReportedCacheState reportedCache) {}

    record Transition(
            Entry previous,
            PromptCacheDiagnostic.ReportedCacheState reportedCache,
            boolean modelChanged,
            Duration idleDuration) {}

    private final int maxEntries;
    private final LinkedHashMap<SessionKey, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);

    PromptCacheSessionTracker(int maxEntries) {
        this.maxEntries = maxEntries;
    }

    synchronized Transition commit(
            SessionKey key, PromptCacheSnapshot current, ChatUsage usage, Instant now) {
        Entry previous = entries.get(key);
        boolean modelChanged =
                previous != null
                        && !previous.snapshot().modelIdentity().equals(current.modelIdentity());
        PromptCacheDiagnostic.ReportedCacheState reported =
                usage != null && (usage.getCachedTokens() > 0 || usage.getCacheCreationTokens() > 0)
                        ? PromptCacheDiagnostic.ReportedCacheState.REPORTED
                        : previous == null || modelChanged
                                ? PromptCacheDiagnostic.ReportedCacheState.UNKNOWN
                                : previous.reportedCache();
        Duration idleDuration =
                previous == null ? Duration.ZERO : Duration.between(previous.recordedAt(), now);
        if (idleDuration.isNegative()) {
            idleDuration = Duration.ZERO;
        }

        entries.put(
                key, new Entry(current, usage == null ? 0 : usage.getInputTokens(), now, reported));
        if (entries.size() > maxEntries) {
            entries.remove(entries.keySet().iterator().next());
        }
        return new Transition(previous, reported, modelChanged, idleDuration);
    }

    synchronized int size() {
        return entries.size();
    }
}
