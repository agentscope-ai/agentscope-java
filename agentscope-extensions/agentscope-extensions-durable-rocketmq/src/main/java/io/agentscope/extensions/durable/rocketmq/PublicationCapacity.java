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
package io.agentscope.extensions.durable.rocketmq;

import io.agentscope.durable.DurableException;
import java.util.concurrent.Semaphore;

/** Fair admission before a durable send is reserved. Closure also wakes blocked producers. */
final class PublicationCapacity implements AutoCloseable {
    private final Semaphore permits;
    private volatile boolean closed;

    PublicationCapacity(int limit) {
        if (limit < 1) throw new IllegalArgumentException("Positive publication capacity required");
        permits = new Semaphore(limit, true);
    }

    Permit acquire() {
        if (closed) throw unavailable();
        try {
            permits.acquire();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE,
                    "Publication admission interrupted",
                    interrupted);
        }
        if (closed) {
            permits.release();
            throw unavailable();
        }
        return new Permit();
    }

    /** A recovery scan must leave its durable candidate untouched when normal senders need capacity. */
    Permit tryAcquire() {
        if (closed || permits.hasQueuedThreads() || !permits.tryAcquire()) return null;
        if (closed) {
            permits.release();
            return null;
        }
        return new Permit();
    }

    private static DurableException unavailable() {
        return new DurableException(DurableException.Code.UNAVAILABLE, "Publication lane closed");
    }

    final class Permit implements AutoCloseable {
        private boolean transferred;

        void transfer() {
            transferred = true;
        }

        @Override
        public void close() {
            if (!transferred) permits.release();
        }
    }

    void complete() {
        permits.release();
    }

    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            // One sentinel circulates through all waiters, including threads racing with close.
            permits.release();
        }
    }
}
