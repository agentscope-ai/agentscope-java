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
package io.agentscope.core.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.ThreadKey;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class InvocationRecorderExportTest {

    @Test
    void exportRequestedDuringAnInFlightDrainIsNotDropped() throws InterruptedException {
        ThreadJournal log =
                new InMemoryThreadJournalStore()
                        .open(new ThreadKey("user-1", "agent-1", "session-1", "main"), null);
        CountDownLatch firstAcceptEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstAccept = new CountDownLatch(1);
        CountDownLatch secondAccepted = new CountDownLatch(1);
        List<String> accepted = new CopyOnWriteArrayList<>();

        JournalExportSink sink =
                new JournalExportSink() {
                    @Override
                    public String name() {
                        return "test-sink";
                    }

                    @Override
                    public void accept(JournalEvent event) {
                        if (firstAcceptEntered.getCount() > 0) {
                            firstAcceptEntered.countDown();
                            try {
                                releaseFirstAccept.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException error) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        accepted.add(event.type());
                        if (accepted.size() >= 2) {
                            secondAccepted.countDown();
                        }
                    }
                };

        InvocationRecorder recorder = new InvocationRecorder(log, "turn-1", "run-1", sink);

        recorder.append("test/first", Map.of("n", 1), false);
        recorder.flushNow();
        assertTrue(firstAcceptEntered.await(5, TimeUnit.SECONDS));

        // Committed while the drain is blocked inside accept(); close() also disposes the
        // heartbeat, so no later tick can trigger the export of this event.
        recorder.append("test/second", Map.of("n", 2), false);
        recorder.flushNow();
        recorder.close();

        releaseFirstAccept.countDown();

        assertTrue(secondAccepted.await(5, TimeUnit.SECONDS));
        assertEquals(List.of("test/first", "test/second"), accepted);
    }

    @Test
    void failedDrainIsRetriedInsteadOfDropped() throws InterruptedException {
        ThreadJournal log =
                new InMemoryThreadJournalStore()
                        .open(new ThreadKey("user-1", "agent-1", "session-1", "main"), null);
        CountDownLatch delivered = new CountDownLatch(1);
        List<String> accepted = new CopyOnWriteArrayList<>();
        var failOnce = new java.util.concurrent.atomic.AtomicBoolean(true);

        JournalExportSink sink =
                new JournalExportSink() {
                    @Override
                    public String name() {
                        return "retry-sink";
                    }

                    @Override
                    public void accept(JournalEvent event) {
                        if (failOnce.compareAndSet(true, false)) {
                            throw new RuntimeException("simulated drain failure");
                        }
                        accepted.add(event.type());
                        delivered.countDown();
                    }
                };

        InvocationRecorder recorder = new InvocationRecorder(log, "turn-1", "run-1", sink);
        recorder.append("test/retry", Map.of("n", 1), false);
        recorder.flushNow();

        // First drain attempt fails; the backoff redrive (2s) must still deliver afterwards.
        assertTrue(delivered.await(15, TimeUnit.SECONDS));
        assertEquals(List.of("test/retry"), accepted);
        recorder.close();
    }

    @Test
    void closeFlushesTheExportTail() throws InterruptedException {
        ThreadJournal log =
                new InMemoryThreadJournalStore()
                        .open(new ThreadKey("user-1", "agent-1", "session-1", "main"), null);
        CountDownLatch flushed = new CountDownLatch(1);

        JournalExportSink sink =
                new JournalExportSink() {
                    @Override
                    public String name() {
                        return "close-sink";
                    }

                    @Override
                    public void accept(JournalEvent event) {}

                    @Override
                    public void flush() {
                        flushed.countDown();
                    }
                };

        InvocationRecorder recorder = new InvocationRecorder(log, "turn-1", "run-1", sink);
        recorder.append("test/tail", Map.of("n", 1), false);
        recorder.flushNow();
        recorder.close();

        // A parked turn produces no further commits, so close() must push the tail itself.
        assertTrue(flushed.await(5, TimeUnit.SECONDS));
    }
}
