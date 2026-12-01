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

import java.util.Optional;
import reactor.core.publisher.Mono;

/**
 * Records and reads cancellation intents by gate key (session).
 *
 * <p>The split is deliberate: a cancel request is <em>written</em> by whichever node received it,
 * and <em>read</em> by whichever node actually holds the run. That makes cancellation work when a
 * request lands on an instance that owns nothing — the case a local interrupt cannot cover.
 *
 * <p>Implementations must not block reactive event-loop threads. {@link
 * CancelAwareExecutionHost} calls {@link #find(String)} at every model/tool boundary, so a blocking
 * store implementation must move its work to {@code Schedulers.boundedElastic()}.
 *
 * <p><strong>Why this is not the same thing as the subagent-side {@code ProtocolTaskRunRegistry}.</strong>
 * Both persist "someone asked for a stop" behind a compare-and-set, and it is tempting to unify
 * them. They coordinate different owners and therefore cannot share one type:
 *
 * <ul>
 *   <li>this store owns <em>turns</em>, keyed by session, read by the parent-side agent loop, and
 *       its scope ends when the turn does;
 *   <li>the registry owns <em>task runs</em>, keyed by task id, read by the child-side executor, and
 *       its scope includes a lease that must expire across processes.
 * </ul>
 *
 * A session can hold many tasks and one turn at a time, while a task outlives any single turn. A
 * merged abstraction would have to key on both and guess which lifetime applies — see the package
 * docs of {@code AbstractProtocolTaskRunRegistry} for the mirror-image argument.
 */
public interface CancelIntentStore {

    /** Records an intent, replacing any expired or differently fenced intent for the same key. */
    Mono<Void> request(String gateKey, CancelIntent intent);

    /** Returns the live intent for {@code gateKey}; expired intents read as empty. */
    Mono<Optional<CancelIntent>> find(String gateKey);

    /**
     * Records that a running turn observed the request and aborted at {@code at}.
     *
     * <p>This is the only piece of evidence a caller can poll: the intent existing proves the
     * request was filed, this marker proves something acted on it. No-op when the intent is gone.
     */
    Mono<Void> markConsumed(String gateKey, java.time.Instant at);

    /** Drops the intent for {@code gateKey}. Idempotent. */
    default Mono<Void> clear(String gateKey) {
        return clearBefore(gateKey, java.time.Instant.MAX);
    }

    /**
     * Drops the intent for {@code gateKey} only when it was requested before {@code before}.
     *
     * <p>This is what keeps a new turn from deleting a request aimed at it. Clearing
     * unconditionally at turn start has a race: a cancel that arrives after the turn acquired its
     * slot but before the clear runs would be erased, and the turn would then run as if nobody had
     * asked it to stop. Fencing by request time closes that window — the turn only discards
     * intents older than its own start, which can only belong to a previous turn.
     *
     * @param gateKey session key the intent is filed under
     * @param before exclusive upper bound; intents requested at or after it are kept
     */
    Mono<Void> clearBefore(String gateKey, java.time.Instant before);

    /**
     * Whether an intent written here is visible to every instance, not just this process.
     *
     * <p>Used together with {@code SessionTurnGate#isDistributed()} to decide whether "no run is
     * active here" can be reported as "nothing is running". A shared store behind a process-local
     * gate is a real deployment: intents travel, run visibility does not, and answering
     * {@code run_gone} there would call a busy session stopped.
     *
     * @return {@code false} for a process-local implementation
     */
    default boolean isDistributed() {
        return false;
    }
}
