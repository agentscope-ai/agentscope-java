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
package io.agentscope.harness.agent.gateway;

/**
 * Per-key mutual exclusion for gateway turns (user/channel inbound runs and subagent notification).
 *
 * <p>Implementations include {@link LocalSessionTurnGate} (process-local fair semaphore) and
 * control-plane hosted locks for cross-node coordination. When using a distributed turn gate,
 * {@link io.agentscope.core.ReActAgent} {@code conflictPolicy} should be set to {@code FAIL} so
 * concurrent state writes surface as errors rather than silent overwrites.
 */
public interface SessionTurnGate {

    /**
     * Acquires the turn slot for the given key, blocking until available or throwing when busy.
     *
     * @param key canonical gate key (typically {@link MsgContext#canonicalKey()})
     * @return a lease that must be closed to release the slot
     * @throws InterruptedException if the waiting thread is interrupted
     * @throws TurnBusyException if the slot is held and the implementation uses a short acquire
     *     timeout (distributed gates); the gateway propagates this as a stream error so callers can
     *     retry or back off
     */
    TurnLease acquire(String key) throws InterruptedException, TurnBusyException;

    /**
     * Non-blocking check: returns {@code true} when a turn is currently held for the given key.
     * Used by {@link WakeupDispatcher} to skip sessions that are already active.
     *
     * <p>It also answers "is this session running anywhere?" for stop confirmation. When {@link
     * #isDistributed()} is {@code false}, a {@code false} return only means "not running on this
     * instance", which must not be reported to a caller as "nothing is running".
     *
     * @param key canonical gate key
     * @return {@code true} when a turn is in progress for the key
     */
    boolean isRunning(String key);

    /**
     * Whether {@link #isRunning(String)} sees every instance that may hold a turn.
     *
     * <p>{@link LocalSessionTurnGate}, the default, is process-local: with several instances a
     * session running on another one reads as idle here. Callers that turn "not running" into a
     * positive answer (see {@code CancelOutcome#CONFIDENCE_RUN_GONE}) must check this flag first,
     * otherwise they report a healthy session as stopped. Same contract as {@code
     * ProtocolTaskRunRegistry#isDistributed()}.
     *
     * @return {@code false} for a process-local implementation, {@code true} when the answer covers
     *     the whole cluster
     */
    default boolean isDistributed() {
        return false;
    }
}
