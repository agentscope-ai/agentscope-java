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

import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deletes expired cancel intents from a shared store.
 *
 * <p>Intents carry an {@code expiresAt} and reads already ignore expired entries, so this is
 * hygiene rather than correctness: without it the namespace grows by one entry per stopped turn.
 *
 * <p>Only one replica sweeps at a time — the claim goes through {@link StoreBackedPeriodicGate},
 * which is itself CAS-based. Starting the reaper on every replica is therefore safe and expected.
 *
 * <p>The reaper is opt-in: it owns a thread, and an embedding application may prefer to schedule
 * {@link StoreBackedCancelIntentStore#pruneExpired(int)} from its own job runner.
 */
public final class CancelIntentReaper implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CancelIntentReaper.class);

    /** Upper bound per sweep, so one run cannot monopolize the store. */
    static final int MAX_PER_SWEEP = 500;

    private static final String CLAIM_NAME = "cancel-intent-reaper";

    private final StoreBackedCancelIntentStore intents;
    private final StoreBackedPeriodicGate gate;
    private final ScheduledExecutorService scheduler;

    private CancelIntentReaper(
            StoreBackedCancelIntentStore intents,
            StoreBackedPeriodicGate gate,
            ScheduledExecutorService scheduler) {
        this.intents = intents;
        this.gate = gate;
        this.scheduler = scheduler;
    }

    /**
     * Starts a daemon reaper.
     *
     * @param intents the store to sweep
     * @param store the shared store backing the cross-replica claim
     * @param interval how often to attempt a sweep; also the minimum gap between sweeps cluster-wide
     * @return a handle whose {@link #close()} stops the thread
     */
    public static CancelIntentReaper start(
            StoreBackedCancelIntentStore intents, BaseStore store, Duration interval) {
        Objects.requireNonNull(intents, "intents");
        Objects.requireNonNull(store, "store");
        Duration gap =
                interval == null || interval.isNegative() || interval.isZero()
                        ? Duration.ofMinutes(1)
                        : interval;
        ScheduledExecutorService scheduler =
                Executors.newSingleThreadScheduledExecutor(
                        runnable -> {
                            Thread thread = new Thread(runnable, "agentscope-cancel-reaper");
                            thread.setDaemon(true);
                            return thread;
                        });
        CancelIntentReaper reaper =
                new CancelIntentReaper(intents, new StoreBackedPeriodicGate(store), scheduler);
        scheduler.scheduleWithFixedDelay(
                reaper::sweepQuietly, gap.toMillis(), gap.toMillis(), TimeUnit.MILLISECONDS);
        return reaper;
    }

    /** One sweep, claiming the cluster-wide slot first. Visible for tests. */
    int sweepOnce(Duration minimumGap) {
        if (!gate.tryClaim(CLAIM_NAME, minimumGap)) {
            return 0;
        }
        return intents.pruneExpired(MAX_PER_SWEEP);
    }

    private void sweepQuietly() {
        try {
            int removed = sweepOnce(Duration.ofMinutes(1));
            if (removed > 0) {
                log.debug("Removed {} expired cancel intents", removed);
            }
        } catch (RuntimeException e) {
            // A failed sweep is retried on the next tick; it must never kill the schedule.
            log.warn("Cancel intent sweep failed: {}", e.getMessage());
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
