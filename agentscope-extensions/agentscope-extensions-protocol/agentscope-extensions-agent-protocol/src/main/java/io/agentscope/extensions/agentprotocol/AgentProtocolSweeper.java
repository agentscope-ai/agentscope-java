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
package io.agentscope.extensions.agentprotocol;

import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional timer that settles task records nobody else settles.
 *
 * <p>Convergence normally happens on the read path: whoever asks about a task gives a dead run the
 * chance to be marked failed. That covers everything a client waits on, and it is why the framework
 * does not require a scheduler. It does not cover rows nobody asks about — a task whose instance
 * died while no client polls it, or a pause whose session sits idle — and those keep a session
 * occupied until somebody looks.
 *
 * <p>This timer closes that gap by calling the same repair in bulk. Three properties matter:
 *
 * <ul>
 *   <li><b>It settles, it does not delete.</b> Retention stays a deployment decision; a sweep that
 *       removed records would silently discard the audit trail.
 *   <li><b>It is off by default</b> (interval {@code 0}). A single process that is always read from
 *       needs nothing here, and an extra timer that nobody watched is a liability.
 *   <li><b>One failure never stops the schedule.</b> A shared registry being unreachable for one
 *       tick must not disable convergence until restart, so every tick catches its own exceptions.
 * </ul>
 *
 * <p>Two instances sweeping at once is harmless: the repair is idempotent, and a different terminal
 * status is refused by the record. Turning the timer on therefore needs no leader election.
 */
public final class AgentProtocolSweeper implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AgentProtocolSweeper.class);

    /** Bounded so one tick cannot spend unbounded time when a deployment has many open tasks. */
    private static final int BATCH_SIZE = 200;

    private final AgentProtocolTaskStore store;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean enumerationUnsupported = new AtomicBoolean();

    /**
     * Where the next tick starts enumerating.
     *
     * <p>Without it, a deployment with more open tasks than one batch would re-examine the same first
     * page every tick: a batch of live records would hide everything behind them, and those records
     * would never be settled. A short page means the walk reached the end, so the cursor restarts.
     */
    private int cursor;

    /**
     * What the last completed tick did, plus how long it has been failing.
     *
     * <p>A timer that runs but settles nothing is indistinguishable from a healthy one in the logs:
     * both are silent. These counters are the smallest set that answers "is it working" without a
     * metrics dependency — the last page size, how much it fixed, and whether it keeps failing.
     */
    private volatile long lastExamined;

    private volatile long lastSettled;
    private final AtomicLong totalSettled = new AtomicLong();
    private volatile int consecutiveFailures;
    private volatile Instant lastSuccessAt;

    /**
     * Starts the timer when {@code sweep-interval-ms} is positive; otherwise constructs an inert
     * instance so the bean graph stays the same in both deployments.
     */
    public AgentProtocolSweeper(AgentProtocolTaskStore store, AgentProtocolProperties properties) {
        this.store = store;
        long intervalMs = properties == null ? 0L : properties.getSweepIntervalMs();
        if (intervalMs <= 0) {
            this.scheduler = null;
            return;
        }
        this.scheduler =
                Executors.newSingleThreadScheduledExecutor(
                        r -> {
                            Thread t = new Thread(r);
                            t.setDaemon(true);
                            t.setName("agent-protocol-sweep");
                            return t;
                        });
        scheduler.scheduleWithFixedDelay(this::tick, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        log.info(
                "Agent Protocol sweep enabled: settling orphaned task records every {} ms",
                intervalMs);
    }

    private void tick() {
        try {
            AgentProtocolTaskStore.SweepOutcome outcome = store.sweep(BATCH_SIZE, cursor);
            cursor = outcome.examined() < BATCH_SIZE ? 0 : cursor + outcome.examined();
            lastExamined = outcome.examined();
            lastSettled = outcome.settled();
            totalSettled.addAndGet(outcome.settled());
            consecutiveFailures = 0;
            lastSuccessAt = Instant.now();
            if (outcome.settled() > 0) {
                log.info("Agent Protocol sweep settled {} task record(s)", outcome.settled());
            }
        } catch (UnsupportedOperationException e) {
            consecutiveFailures++;
            // Logged once: repeating it every tick would fill the log with the same fact.
            if (enumerationUnsupported.compareAndSet(false, true)) {
                log.warn(
                        "Agent Protocol sweep is enabled but the task repository cannot enumerate"
                                + " records, so it can never settle anything. Either implement"
                                + " ProtocolTaskRepository#list or set"
                                + " agent-protocol.sweep-interval-ms=0.",
                        e);
            }
        } catch (RuntimeException e) {
            consecutiveFailures++;
            log.warn("Agent Protocol sweep failed; retrying on the next tick", e);
        }
    }

    /** Whether a timer is actually running; visible for tests and health checks. */
    public boolean isEnabled() {
        return scheduler != null;
    }

    /** How many records the last completed tick examined; 0 before the first tick. */
    public long lastExamined() {
        return lastExamined;
    }

    /** How many records the last completed tick settled; 0 before the first tick. */
    public long lastSettled() {
        return lastSettled;
    }

    /** How many records this timer has settled since startup. */
    public long totalSettled() {
        return totalSettled.get();
    }

    /**
     * Consecutive failed ticks.
     *
     * <p>Reset by any successful tick. A number that keeps climbing while the timer is enabled means
     * the repository cannot be enumerated or the shared store is unreachable — either way the
     * convergence the timer promises is not happening.
     */
    public int consecutiveFailures() {
        return consecutiveFailures;
    }

    /** When the last tick completed successfully; {@code null} before the first one. */
    public Instant lastSuccessAt() {
        return lastSuccessAt;
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
