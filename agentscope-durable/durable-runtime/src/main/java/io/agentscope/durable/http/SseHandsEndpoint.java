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

package io.agentscope.durable.http;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.ExecutionMessages.Event;
import io.agentscope.durable.QueuedExecutor;
import io.agentscope.durable.http.HandsProtocol.Delivery;
import io.agentscope.durable.http.HandsProtocol.Receipt;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class SseHandsEndpoint {
    static final Duration HEARTBEAT = Duration.ofSeconds(5);
    static final Duration CONNECTION_AGE = Duration.ofMinutes(2);

    private final HandsMailbox mailbox;
    private final QueuedExecutor executor;
    private final Duration pollInterval;
    private final BooleanSupplier closed;
    private final Semaphore streams = new Semaphore(64);

    SseHandsEndpoint(
            HandsMailbox mailbox,
            QueuedExecutor executor,
            Duration pollInterval,
            BooleanSupplier closed) {
        this.mailbox = mailbox;
        this.executor = executor;
        this.pollInterval = pollInterval;
        this.closed = closed;
    }

    Duration pollInterval() {
        return pollInterval;
    }

    public boolean acknowledge(JsonNode payload, Consumer<SessionKey> authorize) {
        var receipt = DurableJson.convert(payload, Receipt.class);
        authorize.accept(receipt.session());
        return mailbox.acknowledge(receipt);
    }

    public boolean receive(JsonNode payload, Consumer<SessionKey> authorize) {
        DurableProtocol.validate("executionEvent", payload);
        var event = DurableJson.convert(payload, Event.class);
        authorize.accept(event.request().session());
        executor.receive(event);
        return true;
    }

    CommandStream open() {
        if (closed.getAsBoolean() || !streams.tryAcquire())
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE, "Hands stream capacity unavailable");
        return new CommandStream();
    }

    final class CommandStream implements AutoCloseable {
        private Delivery pending;

        Delivery poll() {
            if (pending != null && mailbox.pending(pending)) return null;
            pending = mailbox.claim();
            return pending;
        }

        boolean closed() {
            return closed.getAsBoolean();
        }

        Runnable onChange(Runnable listener) {
            return mailbox.onChange(listener);
        }

        @Override
        public void close() {
            streams.release();
        }
    }
}
