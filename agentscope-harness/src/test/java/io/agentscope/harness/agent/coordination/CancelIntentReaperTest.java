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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Expired intents are removed, live ones are kept, and only one replica sweeps at a time. */
class CancelIntentReaperTest {

    private static final String LIVE = "session-live";
    private static final String STALE = "session-stale";

    @Test
    @DisplayName("a sweep removes expired intents and keeps live ones")
    void sweepRemovesOnlyExpired() {
        FakeVersionedStore store = new FakeVersionedStore();
        StoreBackedCancelIntentStore intents = new StoreBackedCancelIntentStore(store);
        intents.request(LIVE, CancelIntent.sessionScoped("stop", Duration.ofMinutes(5))).block();
        intents.request(
                        STALE,
                        new CancelIntent(
                                null,
                                "stop",
                                Instant.now().minusSeconds(600),
                                Instant.now().minusSeconds(1)))
                .block();

        CancelIntentReaper reaper = CancelIntentReaper.start(intents, store, Duration.ofHours(1));
        try {
            int removed = reaper.sweepOnce(Duration.ZERO);
            assertEquals(1, removed);
            assertTrue(intents.find(LIVE).block().isPresent());
            assertTrue(intents.find(STALE).block().isEmpty());
        } finally {
            reaper.close();
        }
    }

    @Test
    @DisplayName("a second replica does not sweep again inside the claim window")
    void claimPreventsDuplicateSweeps() {
        FakeVersionedStore store = new FakeVersionedStore();
        StoreBackedCancelIntentStore intents = new StoreBackedCancelIntentStore(store);
        intents.request(
                        STALE,
                        new CancelIntent(
                                null,
                                "stop",
                                Instant.now().minusSeconds(600),
                                Instant.now().minusSeconds(1)))
                .block();

        CancelIntentReaper first = CancelIntentReaper.start(intents, store, Duration.ofHours(1));
        CancelIntentReaper second = CancelIntentReaper.start(intents, store, Duration.ofHours(1));
        try {
            assertEquals(1, first.sweepOnce(Duration.ofMinutes(10)));
            assertEquals(0, second.sweepOnce(Duration.ofMinutes(10)));
        } finally {
            first.close();
            second.close();
        }
    }
}
