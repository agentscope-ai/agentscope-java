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

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.SessionEventStream;
import io.agentscope.durable.SessionEventStream.PollStatus;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** Single-consumer source of bounded SSE batches. Hosts schedule polls and own the connection. */
public final class DurableSseStream implements AutoCloseable {
    public record Batch(PollStatus status, byte[] bytes) {}

    private static final byte[] HEARTBEAT_FRAME = ":heartbeat\n\n".getBytes(StandardCharsets.UTF_8);
    private final ByteArrayOutputStream buffer;
    private final Supplier<PollStatus> poll;
    private final Runnable cleanup;
    private final Duration age;
    private final Duration interval;
    private final AtomicBoolean closed = new AtomicBoolean();
    private long lastHeartbeat = System.nanoTime() - SseHandsEndpoint.HEARTBEAT.toNanos();

    private DurableSseStream(
            ByteArrayOutputStream buffer,
            Supplier<PollStatus> poll,
            Runnable cleanup,
            Duration age,
            Duration interval) {
        this.buffer = buffer;
        this.poll = poll;
        this.cleanup = cleanup;
        this.age = age;
        this.interval = interval;
    }

    public static DurableSseStream session(
            SessionEventStream session, Runnable wakeup, Duration age, Duration interval) {
        try {
            var buffer = new ByteArrayOutputStream();
            var poller = session.poller(new SseEventWriter(buffer), wakeup);
            return new DurableSseStream(
                    buffer,
                    poller::poll,
                    session::close,
                    SseHandsExecutor.positive(age),
                    SseHandsExecutor.positive(interval));
        } catch (RuntimeException failure) {
            session.close();
            throw failure;
        }
    }

    public static DurableSseStream hands(SseHandsEndpoint endpoint, Runnable wakeup) {
        var stream = endpoint.open();
        try {
            var unsubscribe = stream.onChange(wakeup);
            var buffer = new ByteArrayOutputStream();
            return new DurableSseStream(
                    buffer,
                    () -> {
                        if (stream.closed()) return PollStatus.CLOSED;
                        var delivery = stream.poll();
                        if (delivery == null) return PollStatus.IDLE;
                        buffer.writeBytes(
                                ("data:" + DurableJson.value(delivery) + "\n\n")
                                        .getBytes(StandardCharsets.UTF_8));
                        return PollStatus.MORE;
                    },
                    () -> {
                        try {
                            unsubscribe.run();
                        } finally {
                            stream.close();
                        }
                    },
                    SseHandsEndpoint.CONNECTION_AGE,
                    endpoint.pollInterval());
        } catch (RuntimeException failure) {
            stream.close();
            throw failure;
        }
    }

    public Duration connectionAge() {
        return age;
    }

    public Duration pollInterval() {
        return interval;
    }

    public Batch poll() {
        buffer.reset();
        var status = poll.get();
        if (status == PollStatus.IDLE && buffer.size() == 0) {
            long now = System.nanoTime();
            if (now - lastHeartbeat >= SseHandsEndpoint.HEARTBEAT.toNanos()) {
                buffer.writeBytes(HEARTBEAT_FRAME);
                lastHeartbeat = now;
            }
        }
        return new Batch(status, buffer.toByteArray());
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) cleanup.run();
    }
}
