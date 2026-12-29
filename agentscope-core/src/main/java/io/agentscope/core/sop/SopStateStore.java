/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.sop;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.journal.JournalSchedulers;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopRunState;
import io.agentscope.core.sop.state.SopRunState.Owner;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import io.agentscope.core.state.ConflictPolicy;
import io.agentscope.core.state.VersionedState;
import io.agentscope.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.NoSuchElementException;
import java.util.Objects;
import reactor.core.publisher.Mono;

/**
 * Checkpoints SOP progress in a caller-owned {@link AgentStateStore}. The caller restores
 * each agent's conversation separately and supplies the original user, session and thread.
 * A store can serve multiple runs. Each writer keeps its own version.
 */
public final class SopStateStore {
    private final AgentStateStore store;
    private final ConflictPolicy policy;

    /**
     * Use {@link ConflictPolicy#FAIL} with a versioned store to reject stale writes, or
     * {@link ConflictPolicy#OVERWRITE} for a single writer. Step histories cannot be appended.
     */
    public SopStateStore(AgentStateStore store, ConflictPolicy policy) {
        this.store = Objects.requireNonNull(store, "store");
        this.policy = Objects.requireNonNull(policy, "policy");
        if (policy == ConflictPolicy.APPEND_MERGE) {
            throw new IllegalArgumentException("Cannot merge SOP run snapshots");
        }
        if (policy == ConflictPolicy.FAIL && !store.supportsVersioning()) {
            throw new IllegalArgumentException("FAIL requires a versioned state store");
        }
    }

    /**
     * Capture a detached snapshot now and write it on subscription. Call at a settled step
     * boundary, before advancing the run. With FAIL, pass zero for a new run and the last
     * loaded or saved version thereafter. OVERWRITE ignores the expected version.
     *
     * @return the version assigned to this write, or {@link AgentStateStore#UNVERSIONED}
     *     on stores without versioning
     */
    public Mono<Long> save(SopRunState state, long expectedVersion, RuntimeContext context) {
        String key = key(state.id(), context);
        if (policy == ConflictPolicy.FAIL && expectedVersion < 0) {
            throw new IllegalArgumentException("FAIL requires a non-negative expected version");
        }
        SopRunState snapshot = snapshot(state, context);
        return Mono.fromCallable(
                        () -> {
                            String user = context.getUserId();
                            String session = context.getSessionId();
                            long expected =
                                    policy == ConflictPolicy.FAIL
                                            ? expectedVersion
                                            : AgentStateStore.UNVERSIONED;
                            long version =
                                    store.saveIfVersion(user, session, key, snapshot, expected);
                            if (version == AgentStateStore.UNVERSIONED
                                    && policy == ConflictPolicy.FAIL) {
                                throw new ConcurrentSessionModificationException(
                                        user, session, key, expected);
                            }
                            return version;
                        })
                .subscribeOn(JournalSchedulers.commits());
    }

    /**
     * Load a detached snapshot for {@link SopEngine#SopEngine(Sop, SopRunState)}.
     * A missing run signals {@link NoSuchElementException} instead of starting a new run.
     */
    public Mono<VersionedState<SopRunState>> load(String runId, RuntimeContext context) {
        String key = key(runId, context);
        return Mono.fromCallable(
                        () -> {
                            var result =
                                    store.getVersioned(
                                            context.getUserId(),
                                            context.getSessionId(),
                                            key,
                                            SopRunState.class);
                            if (!result.isPresent()) {
                                throw new NoSuchElementException("SOP run not found");
                            }
                            if (!runId.equals(result.value().id())) {
                                throw new IllegalStateException("Stored SOP run ID does not match");
                            }
                            return new VersionedState<>(
                                    snapshot(result.value(), context), result.version());
                        })
                .subscribeOn(JournalSchedulers.commits());
    }

    private static SopRunState snapshot(SopRunState state, RuntimeContext context) {
        var owner = new Owner(context.getUserId(), context.getSessionId(), context.getThreadId());
        if (state.owner() != null && !state.owner().equals(owner)) {
            throw new IllegalStateException("This SOP run belongs to another session");
        }
        for (var step : state.steps()) {
            if (step.getPhase() == SopPhase.RUNNING) {
                throw new IllegalStateException("Cannot checkpoint an in-flight SOP step");
            }
            var reply = step.getPendingReply();
            if (reply != null
                    && !owner.equals(
                            new Owner(reply.userId(), reply.sessionId(), reply.threadId()))) {
                throw new IllegalStateException(
                        "The pending tool request belongs to another session");
            }
        }
        // In-memory stores retain references. Detach nested messages and custom step fields too.
        var codec = JsonUtils.getJsonCodec();
        return codec.fromJson(codec.toJson(state), SopRunState.class);
    }

    private static String key(String runId, RuntimeContext context) {
        if (runId.isBlank()) throw new IllegalArgumentException("An SOP run ID is required");
        String user = context.getUserId();
        var thread =
                new ThreadKey(
                        "__anon__".equals(user) ? null : user,
                        "sop",
                        context.getSessionId(),
                        context.getThreadId());
        // Include the full identity even if a backend maps two sessions to the same directory.
        // The digest also keeps custom run IDs safe for filenames and bounded SQL keys.
        String entry = thread.storagePath() + "/" + runId;
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return "sop_run_"
                    + HexFormat.of()
                            .formatHex(digest.digest(entry.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
