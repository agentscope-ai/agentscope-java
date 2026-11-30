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
package io.agentscope.extensions.durable.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableJson;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code close()} must not return while a connection borrowed from the store is still in use,
 * otherwise the in-flight write races with whatever teardown the caller performs next.
 */
class JdbcRecordStoreCloseTest {

    /** Long enough for {@code close()} to be entered, short enough to keep the test quick. */
    private static final long HOLD_MILLIS = 400;

    @TempDir Path directory;

    private JdbcRecordStore store;

    @BeforeEach
    void open() {
        store = newStore();
    }

    @AfterEach
    void close() {
        if (store != null) store.close();
    }

    private JdbcRecordStore newStore() {
        return JdbcRecordStore.sqlite(directory.resolve("durable.db"));
    }

    @Test
    void closeWaitsForAnInFlightTransactionToReturnItsConnection() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean committed = new AtomicBoolean(false);
        try {
            var transaction =
                    executor.submit(
                            () ->
                                    store.transaction(
                                            "session",
                                            tx -> {
                                                started.countDown();
                                                hold();
                                                tx.put("", DurableJson.value("written"));
                                                committed.set(true);
                                                return null;
                                            }));
            assertTrue(started.await(5, TimeUnit.SECONDS), "transaction did not start");

            long closedAt = System.nanoTime();
            store.close();
            long drainMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closedAt);

            assertTrue(
                    committed.get(),
                    "close() returned while a transaction still held a borrowed connection");
            // A borrow that is never counted down makes close() fall through to its drain
            // timeout instead of being notified; the held transaction is orders of magnitude
            // shorter, so a prompt return proves the countdown reached zero.
            assertTrue(
                    drainMillis < 3_000,
                    "close() waited " + drainMillis + "ms instead of being notified");
            assertNull(transaction.get(5, TimeUnit.SECONDS));
        } finally {
            executor.shutdown();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }

        // The write that close() waited for is durable once close() returns.
        var reopened = newStore();
        try {
            reopened.transaction(
                    "session",
                    tx -> {
                        assertEquals("written", tx.get("").asText());
                        return null;
                    });
        } finally {
            reopened.close();
        }
    }

    @Test
    void closeStillRejectsOperationsStartedAfterIt() {
        store.close();
        assertThrows(
                IllegalStateException.class,
                () ->
                        store.transaction(
                                "session",
                                tx -> {
                                    tx.put("", DurableJson.value("written"));
                                    return null;
                                }));
    }

    @Test
    void repeatedCloseDoesNotBlock() {
        store.close();
        long secondCloseAt = System.nanoTime();
        store.close();
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - secondCloseAt);
        assertTrue(elapsedMillis < 3_000, "second close() blocked for " + elapsedMillis + "ms");
    }

    /** Holds the borrowed connection open, then lets the transaction finish on its own. */
    private void hold() {
        try {
            Thread.sleep(HOLD_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
