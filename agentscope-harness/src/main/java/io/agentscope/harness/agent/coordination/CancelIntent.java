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
package io.agentscope.harness.agent.coordination;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * A recorded request to stop the turn identified by a gate key.
 *
 * <p>An intent is deliberately independent of any run handle: it can be written before the run it
 * targets exists, or after the node that held it has gone. Whoever observes it decides whether it
 * applies, using {@link #matches(String)}.
 *
 * <p>{@code runId} is the fence. A run-scoped intent ({@code runId != null}) stops exactly that run
 * and never a later one submitted for the same session; a session-scoped intent ({@code runId ==
 * null}) stops whichever run is current, which is why a new run must clear stale intents before it
 * starts (see {@link CancelIntentStore#clear(String)}).
 *
 * @param runId the fenced run id, or {@code null} for a session-scoped intent
 * @param source who asked for the stop, for diagnostics
 * @param requestedAt when the request was recorded
 * @param expiresAt when the intent stops being meaningful
 * @param consumedAt when a running turn observed the request and aborted, or {@code null} while it
 *     is still pending; this is what a caller polls to learn the request took effect
 */
public record CancelIntent(
        String runId, String source, Instant requestedAt, Instant expiresAt, Instant consumedAt) {

    /** Default lifetime: covers a turn, long enough for a slow owner to observe it. */
    public static final Duration DEFAULT_TTL = Duration.ofMinutes(30);

    /** A pending intent (not observed yet). */
    public CancelIntent(String runId, String source, Instant requestedAt, Instant expiresAt) {
        this(runId, source, requestedAt, expiresAt, null);
    }

    public CancelIntent {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(requestedAt, "requestedAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        if (expiresAt.isBefore(requestedAt)) {
            throw new IllegalArgumentException("expiresAt must not precede requestedAt");
        }
    }

    /** A session-scoped intent that stops the current run of the gate key. */
    public static CancelIntent sessionScoped(String source, Duration ttl) {
        Instant now = Instant.now();
        return new CancelIntent(null, source, now, now.plus(ttl == null ? DEFAULT_TTL : ttl));
    }

    /** A run-scoped intent that can only ever stop {@code runId}. */
    public static CancelIntent runScoped(String runId, String source, Duration ttl) {
        Instant now = Instant.now();
        return new CancelIntent(runId, source, now, now.plus(ttl == null ? DEFAULT_TTL : ttl));
    }

    /**
     * Whether this intent applies to a run.
     *
     * <p>A session-scoped intent matches any run; a run-scoped one matches only its own. An intent
     * whose fence is blank is treated as session-scoped rather than as "matches nothing", so a
     * malformed fence cannot silently disable cancellation.
     */
    public boolean matches(String activeRunId) {
        if (runId == null || runId.isBlank()) {
            return true;
        }
        return activeRunId != null && runId.equals(activeRunId);
    }

    /** Whether a running turn has already observed this request. */
    public boolean isConsumed() {
        return consumedAt != null;
    }

    /** Returns a copy marked as observed at {@code at}, keeping the original request time. */
    public CancelIntent consumedAt(Instant at) {
        return new CancelIntent(runId, source, requestedAt, expiresAt, at);
    }

    /** Whether the intent is past its lifetime at {@code now}. */
    public boolean isExpired(Instant now) {
        return !expiresAt.isAfter(now);
    }
}
