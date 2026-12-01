/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.agentprotocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * The process-local lease registry's fencing rules.
 *
 * <p>These are the cases a single instance still hits: a heartbeat from a lease that has already
 * been replaced, a release arriving after expiry, and calls on a task that has no lease at all. They
 * decide whether a dead run's late write can keep a live run out, so they are pinned here rather
 * than left to the store-level tests.
 */
class InMemoryProtocolTaskRunRegistryTest {

    private static final Duration TTL = Duration.ofSeconds(30);

    private final InMemoryProtocolTaskRunRegistry registry = new InMemoryProtocolTaskRunRegistry();

    @Test
    void anOlderLeaseCannotExtendTheCurrentOne() {
        ProtocolTaskLease older = registry.tryAcquire("t1", TTL).orElseThrow();
        registry.delete("t1");
        ProtocolTaskLease current = registry.tryAcquire("t1", TTL).orElseThrow();

        assertFalse(
                registry.renew(older, TTL),
                "a heartbeat carrying a replaced lease id must not extend the new holder");
        assertEquals(
                current.leaseId(),
                registry.find("t1").orElseThrow().leaseId(),
                "the replaced lease must not have altered the stored holder");
        assertTrue(registry.renew(current, TTL), "the current lease still renews");
    }

    /**
     * A release that arrives after expiry must be a no-op rather than a delete: the entry may
     * already be the one a second instance is taking over, and removing it would erase that
     * acquisition. What is observable is that the task stays acquirable afterwards.
     */
    @Test
    void releasingAnExpiredLeaseDoesNotDisturbTheNextAcquisition() throws Exception {
        ProtocolTaskLease expired = registry.tryAcquire("t2", Duration.ofMillis(1)).orElseThrow();
        Thread.sleep(5);

        registry.release(expired);

        assertTrue(
                registry.tryAcquire("t2", TTL).isPresent(),
                "a stale release must leave the task acquirable");
    }

    @Test
    void everyOperationToleratesAbsentInput() {
        assertFalse(registry.renew(null, TTL));
        registry.release(null);
        registry.delete(null);
        assertTrue(registry.find(null).isEmpty());
        assertFalse(registry.isCancelled(null));
        assertEquals(
                ProtocolTaskRunRegistry.CancelRequestResult.NO_LIVE_RUN,
                registry.requestCancel("t-none"),
                "no live run was signalled when only an intent was recorded");
        assertTrue(
                registry.isCancelled("t-none"),
                "the pre-acquisition cancel intent must remain visible");
    }

    @Test
    void cancellationBeforeAcquireIsAdoptedByTheNextLease() {
        assertEquals(
                ProtocolTaskRunRegistry.CancelRequestResult.NO_LIVE_RUN,
                registry.requestCancel("t-intent"));
        assertTrue(registry.isCancelled("t-intent"));

        ProtocolTaskLease lease = registry.tryAcquire("t-intent", TTL).orElseThrow();
        assertTrue(
                registry.isCancelled("t-intent"),
                "the pre-acquisition intent must survive until the run observes it");

        registry.release(lease);
        assertFalse(
                registry.isCancelled("t-intent"),
                "releasing the owning lease clears the consumed cancel intent");
        assertTrue(registry.find("t-intent").isEmpty());
    }

    @Test
    void theOwnerIdNamesTheInstance() {
        assertTrue(
                registry.ownerId().contains(":"),
                "owner id must name host and process, got " + registry.ownerId());
    }
}
