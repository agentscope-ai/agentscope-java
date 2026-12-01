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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.gateway.HarnessGateway;
import io.agentscope.harness.agent.gateway.SessionTurnGate;
import io.agentscope.harness.agent.gateway.StoreBackedSessionTurnGate;
import io.agentscope.harness.agent.gateway.TurnLease;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Confirmation distinguishes "request recorded" from "a turn actually aborted". */
class HarnessGatewayAwaitStoppedTest {

    private static final String SESSION = "session-1";

    @Test
    @DisplayName("an idle session reports run_gone instead of timing out")
    void idleSessionReportsRunGone() {
        HarnessGateway gateway = HarnessGateway.create();

        CancelOutcome outcome = gateway.awaitStopped(SESSION, Duration.ofMillis(300)).block();

        assertTrue(outcome.accepted(), "an unconfirmed wait is not a rejected request");
        assertTrue(outcome.confirmed(), "nothing was running, so nothing is left to stop");
        assertEquals(CancelOutcome.CONFIDENCE_RUN_GONE, outcome.confidence());
    }

    @Test
    @DisplayName("a recorded request on an idle session also reports run_gone")
    void recordedRequestOnIdleSessionReportsRunGone() {
        HarnessGateway gateway = HarnessGateway.create();
        gateway.getCancelIntentStore()
                .request(SESSION, CancelIntent.sessionScoped("test", Duration.ofMinutes(1)))
                .block();

        CancelOutcome outcome = gateway.awaitStopped(SESSION, Duration.ofMillis(300)).block();

        assertEquals(CancelOutcome.CONFIDENCE_RUN_GONE, outcome.confidence());
    }

    @Test
    @DisplayName("a session that is still running is not reported as stopped")
    void runningSessionIsNotConfirmed() throws Exception {
        HarnessGateway gateway = HarnessGateway.create();
        // Holding the gate is exactly what "a turn is in progress" looks like to the gateway.
        try (TurnLease lease = gateway.getSessionTurnGate().acquire(SESSION)) {
            CancelOutcome outcome = gateway.awaitStopped(SESSION, Duration.ofMillis(300)).block();

            assertFalse(outcome.confirmed(), "a busy session must never read as stopped");
            assertEquals(CancelOutcome.CONFIDENCE_NOT_CONFIRMED, outcome.confidence());
        }
    }

    @Test
    @DisplayName("a distributed gate lets run_gone be reported")
    void distributedGateReportsRunGone() {
        HarnessGateway gateway = HarnessGateway.create();
        gateway.setSessionTurnGate(new DistributedStubGate());

        CancelOutcome outcome = gateway.awaitStopped(SESSION, Duration.ofMillis(300)).block();

        assertEquals(CancelOutcome.CONFIDENCE_RUN_GONE, outcome.confidence());
    }

    @Test
    @DisplayName("shared stops behind a local gate are not treated as evidence of a stop")
    void sharedStoreWithLocalGateDoesNotClaimRunGone() {
        HarnessGateway gateway = HarnessGateway.create();
        gateway.setCancelIntentStore(new StoreBackedCancelIntentStore(new FakeVersionedStore()));

        CancelOutcome outcome = gateway.awaitStopped(SESSION, Duration.ofMillis(300)).block();

        assertFalse(
                outcome.confirmed(),
                "another instance may be running this session; local visibility proves nothing");
        assertEquals(CancelOutcome.CONFIDENCE_NOT_CONFIRMED, outcome.confidence());
    }

    @Test
    @DisplayName("once a turn aborts, the wait confirms it")
    void consumedIntentConfirms() {
        HarnessGateway gateway = HarnessGateway.create();
        gateway.getCancelIntentStore()
                .request(SESSION, CancelIntent.sessionScoped("test", Duration.ofMinutes(1)))
                .block();
        gateway.getCancelIntentStore().markConsumed(SESSION, Instant.now()).block();

        CancelOutcome outcome = gateway.awaitStopped(SESSION, Duration.ofSeconds(2)).block();

        assertTrue(outcome.confirmed());
        assertEquals(CancelOutcome.CONFIDENCE_TURN_OBSERVED, outcome.confidence());
    }

    @Test
    @DisplayName("a turn held by another replica is not reported as stopped")
    void leaseHeldByAnotherReplicaIsNotRunGone() throws Exception {
        InMemoryStore shared = new InMemoryStore();
        StoreBackedSessionTurnGate gateA = new StoreBackedSessionTurnGate(shared);
        HarnessGateway replicaB = HarnessGateway.create();
        replicaB.setSessionTurnGate(new StoreBackedSessionTurnGate(shared));

        TurnLease leaseOnA = gateA.acquire(SESSION);
        try {
            CancelOutcome outcome = replicaB.awaitStopped(SESSION, Duration.ofMillis(300)).block();

            assertFalse(
                    outcome.confirmed(),
                    "the session runs on the other replica, so it is definitely not stopped");
        } finally {
            leaseOnA.close();
        }
    }

    @Test
    @DisplayName("once the other replica releases, the session reports run_gone")
    void releasedLeaseReportsRunGoneAcrossReplicas() throws Exception {
        InMemoryStore shared = new InMemoryStore();
        StoreBackedSessionTurnGate gateA = new StoreBackedSessionTurnGate(shared);
        HarnessGateway replicaB = HarnessGateway.create();
        replicaB.setSessionTurnGate(new StoreBackedSessionTurnGate(shared));

        gateA.acquire(SESSION).close();

        CancelOutcome outcome = replicaB.awaitStopped(SESSION, Duration.ofMillis(500)).block();

        assertEquals(CancelOutcome.CONFIDENCE_RUN_GONE, outcome.confidence());
    }

    @Test
    @DisplayName("one call wires routing, intents and ownership over the same store")
    void clusterCoordinationWiresAllThree() {
        InMemoryStore shared = new InMemoryStore();
        HarnessGateway replica = HarnessGateway.create();

        replica.enableClusterCoordination(shared);

        assertInstanceOf(StoreBackedCancelIntentStore.class, replica.getCancelIntentStore());
        assertInstanceOf(StoreBackedSessionTurnGate.class, replica.getSessionTurnGate());
        assertTrue(replica.getSessionTurnGate().isDistributed());
    }

    @Test
    @DisplayName("a stop filed on one replica lands on the key the owner uses")
    void stopResolvesTheCanonicalKeyAcrossReplicas() {
        InMemoryStore shared = new InMemoryStore();
        HarnessGateway owner = HarnessGateway.create();
        owner.enableClusterCoordination(shared);
        owner.registerExternalSession(SESSION, "web|r:room-1");

        HarnessGateway other = HarnessGateway.create();
        other.enableClusterCoordination(shared);

        CancelOutcome outcome = other.cancel(SESSION, "user-stop").block();

        assertEquals(
                "web|r:room-1",
                outcome.gateKey(),
                "without the shared routing table a stop lands on the raw session id and the"
                        + " owning turn never sees it");
    }

    @Test
    @DisplayName("a blank session is rejected rather than silently accepted")
    void blankSessionIsRejected() {
        HarnessGateway gateway = HarnessGateway.create();
        CancelOutcome outcome = gateway.awaitStopped(" ", Duration.ofMillis(100)).block();
        assertFalse(outcome.accepted());
    }

    /** A cluster-wide gate: nothing runs anywhere, and {@code isRunning} answers for all nodes. */
    private static final class DistributedStubGate implements SessionTurnGate {

        @Override
        public TurnLease acquire(String key) {
            return () -> {};
        }

        @Override
        public boolean isRunning(String key) {
            return false;
        }

        @Override
        public boolean isDistributed() {
            return true;
        }
    }
}
