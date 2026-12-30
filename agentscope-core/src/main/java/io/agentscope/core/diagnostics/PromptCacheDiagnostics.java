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

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelRequestPreparer;
import io.agentscope.core.middleware.PreparedModelCall;
import io.agentscope.core.model.ChatUsage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Opt-in prompt cache diagnostics middleware.
 *
 * <p>Register it through the normal {@code middleware(...)} builder method. It observes finalized
 * model requests and the matching end events, then sends a {@link PromptCacheDiagnostic} to the
 * configured listener. Nothing runs when this middleware is not registered. The middleware stores
 * only request fingerprints and counters; it never stores prompt text, tool descriptions, schemas,
 * images, or URLs.
 */
public final class PromptCacheDiagnostics implements MiddlewareBase {

    private static final Logger log = LoggerFactory.getLogger(PromptCacheDiagnostics.class);
    private static final String NO_CHANGE = "none";

    private final int noiseFloorTokens;
    private final Duration ttl;
    private final int maxTrackedSessions;
    private final PromptCacheDiagnosticListener listener;
    private final Clock clock;
    private final PromptCacheFingerprinter fingerprinter = new PromptCacheFingerprinter();
    private final PromptCacheSessionTracker tracker;
    private final Map<String, PendingCall> pendingCalls;

    private PromptCacheDiagnostics(Builder builder, Clock clock) {
        this.noiseFloorTokens = builder.noiseFloorTokens;
        this.ttl = builder.ttl;
        this.maxTrackedSessions = builder.maxTrackedSessions;
        this.listener = builder.listener == null ? diagnostic -> {} : builder.listener;
        this.clock = clock;
        this.tracker = new PromptCacheSessionTracker(maxTrackedSessions);
        this.pendingCalls =
                java.util.Collections.synchronizedMap(
                        new LinkedHashMap<>(16, 0.75f, true) {
                            @Override
                            protected boolean removeEldestEntry(
                                    Map.Entry<String, PendingCall> eldest) {
                                return size() > maxTrackedSessions;
                            }
                        });
    }

    /** Creates a builder with diagnostics disabled by non-registration and 1024/5m defaults. */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_PREPARED_MODEL_CALL, ExtensionPoint.ON_AGENT_EVENT);
    }

    @Override
    public Mono<Void> onPreparedModelCall(Agent agent, RuntimeContext ctx, PreparedModelCall call) {
        int activeGroupCount = activeGroupCount(ctx);
        PromptCacheSessionTracker.SessionKey sessionKey = sessionKey(ctx, call.purpose());
        String sessionCorrelationId = sessionCorrelationId(sessionKey);
        String agentCorrelationId = agentCorrelationId(agent);

        return Mono.fromCallable(() -> fingerprinter.fingerprint(call.input(), activeGroupCount))
                .subscribeOn(Schedulers.boundedElastic())
                .doOnNext(
                        snapshot ->
                                pendingCalls.put(
                                        call.callId(),
                                        new PendingCall(
                                                call.callId(),
                                                call.purpose(),
                                                sessionKey,
                                                sessionCorrelationId,
                                                agentCorrelationId,
                                                snapshot)))
                .then()
                .onErrorResume(
                        error -> {
                            log.warn("Prompt cache fingerprinting failed, ignoring", error);
                            return Mono.empty();
                        });
    }

    @Override
    public void onAgentEvent(Agent agent, RuntimeContext ctx, AgentEvent event) {
        if (!(event instanceof ModelCallEndEvent end)) {
            return;
        }
        PendingCall pending = pendingCalls.remove(end.getReplyId());
        if (pending == null) {
            return;
        }
        try {
            Schedulers.boundedElastic()
                    .schedule(
                            () -> {
                                try {
                                    complete(pending, end.getUsage());
                                } catch (Exception error) {
                                    log.warn("Prompt cache diagnostic failed, ignoring", error);
                                }
                            });
        } catch (Exception error) {
            log.warn("Could not schedule prompt cache diagnostic, ignoring", error);
        }
    }

    private void complete(PendingCall pending, ChatUsage usage) {
        Instant now = clock.instant();
        PromptCacheSessionTracker.Transition transition =
                tracker.commit(pending.sessionKey(), pending.snapshot(), usage, now);
        PromptCacheSnapshot previous =
                transition.previous() == null ? null : transition.previous().snapshot();
        long currentInput = usage == null ? 0 : usage.getInputTokens();
        long previousInput =
                transition.previous() == null ? 0 : transition.previous().inputTokens();
        long cached = usage == null ? 0 : usage.getCachedTokens();
        long cacheCreation = usage == null ? 0 : usage.getCacheCreationTokens();
        long missed =
                previous == null ? 0 : Math.max(0, Math.min(previousInput, currentInput) - cached);

        int common = commonSectionCount(previous, pending.snapshot());
        String firstChanged = firstChangedSection(previous, pending.snapshot(), common);
        double ratio = reusablePrefixRatio(previous, pending.snapshot(), common);
        boolean inconsistent =
                previous != null
                        && currentInput > 0
                        && Math.abs(ratio * currentInput - cached) > noiseFloorTokens;

        List<PromptCacheDiagnostic.PossibleCause> causes = new ArrayList<>();
        if (previous == null) {
            causes.add(PromptCacheDiagnostic.PossibleCause.NO_BASELINE);
        } else if (missed >= noiseFloorTokens) {
            if (transition.modelChanged()) {
                causes.add(PromptCacheDiagnostic.PossibleCause.MODEL_CHANGED);
            }
            if (!NO_CHANGE.equals(firstChanged)) {
                causes.add(PromptCacheDiagnostic.PossibleCause.LOCAL_REQUEST_CHANGED);
            }
            if (transition.idleDuration().compareTo(ttl) > 0) {
                causes.add(PromptCacheDiagnostic.PossibleCause.TTL_EXPIRED);
            }
            if (causes.isEmpty()) {
                causes.add(PromptCacheDiagnostic.PossibleCause.INDETERMINATE);
            }
        }

        List<String> changes =
                describeChanges(previous, pending.snapshot(), common, transition.modelChanged());
        PromptCacheDiagnostic diagnostic =
                new PromptCacheDiagnostic(
                        pending.callId(),
                        pending.purpose(),
                        pending.sessionCorrelationId(),
                        pending.agentCorrelationId(),
                        previousInput,
                        currentInput,
                        cached,
                        cacheCreation,
                        missed,
                        noiseFloorTokens,
                        transition.idleDuration(),
                        transition.modelChanged(),
                        transition.reportedCache(),
                        ratio,
                        firstChanged,
                        changes,
                        causes,
                        inconsistent);
        try {
            listener.onDiagnostic(diagnostic);
        } catch (Exception error) {
            log.warn("Prompt cache diagnostic listener failed, ignoring", error);
        }
    }

    private static int commonSectionCount(
            PromptCacheSnapshot previous, PromptCacheSnapshot current) {
        if (previous == null) {
            return 0;
        }
        int limit = Math.min(previous.sections().size(), current.sections().size());
        for (int i = 0; i < limit; i++) {
            if (!previous.sections().get(i).hash().equals(current.sections().get(i).hash())) {
                return i;
            }
        }
        return limit;
    }

    private static String firstChangedSection(
            PromptCacheSnapshot previous, PromptCacheSnapshot current, int common) {
        if (previous == null) {
            return NO_CHANGE;
        }
        int previousSize = previous.sections().size();
        int currentSize = current.sections().size();
        if (common < Math.min(previousSize, currentSize)) {
            return current.sections().get(common).label();
        }
        if (currentSize < previousSize) {
            return previous.sections().get(currentSize).label();
        }
        return NO_CHANGE;
    }

    private static double reusablePrefixRatio(
            PromptCacheSnapshot previous, PromptCacheSnapshot current, int common) {
        if (previous == null || current.totalWeight() <= 0) {
            return 0.0;
        }
        long reusable = 0;
        for (int i = 0; i < common; i++) {
            reusable += current.sections().get(i).weight();
        }
        return Math.min(1.0, (double) reusable / current.totalWeight());
    }

    private static List<String> describeChanges(
            PromptCacheSnapshot previous,
            PromptCacheSnapshot current,
            int common,
            boolean modelChanged) {
        if (previous == null) {
            return List.of();
        }
        List<String> changes = new ArrayList<>();
        if (modelChanged) {
            changes.add("Model or provider changed");
        }
        if (common < Math.min(previous.sections().size(), current.sections().size())) {
            String label = current.sections().get(common).label();
            if ("model+options".equals(label)) {
                changes.add("Model or generation options changed");
            } else if (label.startsWith("system")) {
                changes.add("System prompt changed at " + label);
            } else if (label.startsWith("tools[")) {
                changes.add("Tool definition changed at " + label);
            } else if (label.startsWith("messages[")) {
                changes.add("Message changed at " + label);
            } else {
                changes.add("Request changed at " + label);
            }
        } else if (current.sections().size() < previous.sections().size()) {
            changes.add("Request sections shortened");
        }
        if (current.messageCount() > previous.messageCount()) {
            int added = current.messageCount() - previous.messageCount();
            changes.add(added + (added == 1 ? " message appended" : " messages appended"));
        } else if (current.messageCount() < previous.messageCount()) {
            changes.add(
                    "History shortened: "
                            + previous.messageCount()
                            + " -> "
                            + current.messageCount()
                            + " messages");
        }
        if (current.toolCount() > previous.toolCount()) {
            int added = current.toolCount() - previous.toolCount();
            changes.add(added + (added == 1 ? " tool schema added" : " tool schemas added"));
        } else if (current.toolCount() < previous.toolCount()) {
            int removed = previous.toolCount() - current.toolCount();
            changes.add(
                    removed + (removed == 1 ? " tool schema removed" : " tool schemas removed"));
        }
        if (current.activeGroupCount() != previous.activeGroupCount()) {
            changes.add(
                    "Active tool-group count changed: "
                            + previous.activeGroupCount()
                            + " -> "
                            + current.activeGroupCount());
        }
        if (changes.isEmpty()) {
            changes.add("No local request change detected");
        }
        return changes;
    }

    private static PromptCacheSessionTracker.SessionKey sessionKey(
            RuntimeContext ctx, ModelRequestPreparer.Purpose purpose) {
        return new PromptCacheSessionTracker.SessionKey(
                valueOrEmpty(ctx == null ? null : ctx.getUserId()),
                valueOrEmpty(ctx == null ? null : ctx.getSessionId()),
                valueOrEmpty(ctx == null ? null : ctx.getThreadId()),
                purpose);
    }

    private static int activeGroupCount(RuntimeContext ctx) {
        try {
            if (ctx != null
                    && ctx.getAgentState() != null
                    && ctx.getAgentState().getToolContext() != null) {
                return ctx.getAgentState().getToolContext().getActivatedGroups().size();
            }
        } catch (Exception error) {
            log.debug("Could not read active tool groups for diagnostics", error);
        }
        return 0;
    }

    private static String sessionCorrelationId(PromptCacheSessionTracker.SessionKey key) {
        String material = key.userId() + '\u0000' + key.sessionId() + '\u0000' + key.threadId();
        return sha256Hex(material).substring(0, 16);
    }

    private static String agentCorrelationId(Agent agent) {
        return "agent-" + Integer.toHexString(System.identityHashCode(agent));
    }

    private static String sha256Hex(String material) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }

    private record PendingCall(
            String callId,
            ModelRequestPreparer.Purpose purpose,
            PromptCacheSessionTracker.SessionKey sessionKey,
            String sessionCorrelationId,
            String agentCorrelationId,
            PromptCacheSnapshot snapshot) {}

    /** Builder for {@link PromptCacheDiagnostics}. */
    public static final class Builder {

        private int noiseFloorTokens = 1024;
        private Duration ttl = Duration.ofMinutes(5);
        private int maxTrackedSessions = 1024;
        private PromptCacheDiagnosticListener listener;
        private Clock clock = Clock.systemUTC();

        private Builder() {}

        /** Minimum estimated missed-token count before reporting a cause. */
        public Builder noiseFloorTokens(int noiseFloorTokens) {
            if (noiseFloorTokens < 0) {
                throw new IllegalArgumentException("noiseFloorTokens must be >= 0");
            }
            this.noiseFloorTokens = noiseFloorTokens;
            return this;
        }

        /** Idle duration above which a TTL hint can be reported. */
        public Builder ttl(Duration ttl) {
            this.ttl = Objects.requireNonNull(ttl, "ttl");
            if (ttl.isNegative()) {
                throw new IllegalArgumentException("ttl must be >= 0");
            }
            return this;
        }

        /** Maximum number of tracked session/purpose keys. */
        public Builder maxTrackedSessions(int maxTrackedSessions) {
            if (maxTrackedSessions < 1) {
                throw new IllegalArgumentException("maxTrackedSessions must be >= 1");
            }
            this.maxTrackedSessions = maxTrackedSessions;
            return this;
        }

        /** Listener invoked for each successful model call. */
        public Builder listener(PromptCacheDiagnosticListener listener) {
            this.listener = listener;
            return this;
        }

        Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        /** Builds the middleware. It does nothing unless registered on an agent. */
        public PromptCacheDiagnostics build() {
            return new PromptCacheDiagnostics(this, clock);
        }
    }
}
