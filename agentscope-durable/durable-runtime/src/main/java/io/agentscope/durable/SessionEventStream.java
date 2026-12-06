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
package io.agentscope.durable;

import io.agentscope.durable.DurableTypes.EventFilter;
import io.agentscope.durable.DurableTypes.EventPage;
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.Snapshot;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * A replayable Session event stream. Paging, cursor progress, wakeups and resynchronization stay
 * inside Durable; adapters only translate stream callbacks to their transport.
 */
public final class SessionEventStream implements AutoCloseable {
    private static final int PAGE_SIZE = 100;
    private static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(250);

    /** Event delivery callbacks. Only event handling is required for the common case. */
    @FunctionalInterface
    public interface Sink extends Consumer<PublicEvent> {
        /** A best-effort live event with no durable cursor or replay guarantee. */
        default void live(LiveEvent event) {}

        /** The committed Session cursor advanced, including past filtered-out events. */
        default void cursor(String cursor) {}

        /** No event was available before the stream waits for a change. */
        default void idle() {}

        /** Initialize or replace the local projection at the snapshot cursor. */
        default void reset(Snapshot snapshot) {
            throw new DurableException(
                    DurableException.Code.CURSOR_EXPIRED, "Event stream requires a fresh snapshot");
        }
    }

    /** Whether the next poll can make progress without waiting for a notification or timer. */
    public enum PollStatus {
        MORE,
        IDLE,
        CLOSED
    }

    private final DurableSession session;
    private final EventFilter filter;
    private final Snapshot initialSnapshot;
    private final EventPage firstPage;
    private final ArrayBlockingQueue<LiveEvent> live =
            new ArrayBlockingQueue<>(EventStreamOptions.LIVE_BUFFER_CAPACITY);
    private final LivePreviewState previews = new LivePreviewState();
    private final AutoCloseable liveSubscription;
    private final ArrayBlockingQueue<SessionEventPush.Update> commits =
            new ArrayBlockingQueue<>(256);
    private final ArrayBlockingQueue<Boolean> changed = new ArrayBlockingQueue<>(1);
    private final AtomicBoolean repair = new AtomicBoolean();
    private final AutoCloseable pushSubscription;

    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile SessionEventClient reader;
    private volatile Runnable wakeup = () -> {};

    SessionEventStream(DurableSession session, EventFilter filter, EventStreamOptions options) {
        this.session = Objects.requireNonNull(session);
        this.filter = Objects.requireNonNull(filter);
        Objects.requireNonNull(options);
        var push = session.sessionEventPush();
        AutoCloseable pushed =
                push == null
                        ? null
                        : push.subscribe(
                                session.key(),
                                update -> {
                                    if (!closed.get()) {
                                        if (update.repair() || !commits.offer(update))
                                            repair.set(true);
                                        signalChange();
                                    }
                                });
        AutoCloseable subscription = () -> {};
        if (!options.deltas().isEmpty()) {
            try {
                subscription =
                        session.liveEvents()
                                .subscribe(
                                        event -> {
                                            if (!closed.get()
                                                    && session.key().equals(event.session())
                                                    && filter.matches(event)
                                                    && options.accepts(event)) {
                                                live.offer(event);
                                                signalChange();
                                            }
                                        });
            } catch (RuntimeException error) {
                logLiveFailure(error);
            }
        }
        try {
            initialSnapshot = options.startsFromSnapshot() ? session.snapshot(filter) : null;
            if (initialSnapshot != null && !options.deltas().isEmpty())
                previews.seed(initialSnapshot);
            String start = initialSnapshot == null ? options.cursor() : initialSnapshot.cursor();
            firstPage = session.listEvents(filter, start, PAGE_SIZE);
            this.liveSubscription = subscription;
            this.pushSubscription = pushed;
        } catch (RuntimeException error) {
            close(subscription);
            if (pushed != null) close(pushed);
            throw error;
        }
    }

    /**
     * Consume committed events, opted-in previews and snapshot resets as one typed stream. This is
     * the preferred application-facing API; protocol adapters may continue to use {@link Sink}.
     */
    public void forEach(Consumer<SessionStreamEvent> events) {
        forEach(events, null, DEFAULT_POLL_INTERVAL);
    }

    /** Consume the typed stream until the duration expires or the stream is closed. */
    public void forEach(Consumer<SessionStreamEvent> events, Duration duration) {
        forEach(events, duration, DEFAULT_POLL_INTERVAL);
    }

    /** Consume the typed stream with explicit bounds for hosts that manage connection lifetimes. */
    public void forEach(
            Consumer<SessionStreamEvent> events, Duration duration, Duration pollInterval) {
        Objects.requireNonNull(events);
        transferTo(
                new Sink() {
                    @Override
                    public void accept(PublicEvent event) {
                        events.accept(new SessionStreamEvent.Committed(event));
                    }

                    @Override
                    public void live(LiveEvent event) {
                        events.accept(SessionStreamEvent.from(event));
                    }

                    @Override
                    public void reset(Snapshot snapshot) {
                        events.accept(new SessionStreamEvent.SnapshotReset(snapshot));
                    }
                },
                duration,
                pollInterval);
    }

    /** Transfer events until the stream is closed. */
    public void transferTo(Sink sink) {
        transferTo(sink, null, DEFAULT_POLL_INTERVAL);
    }

    /** Transfer events until the duration expires or the stream is closed. */
    public void transferTo(Sink sink, Duration duration) {
        transferTo(sink, duration, DEFAULT_POLL_INTERVAL);
    }

    /** Transfer events with explicit bounds for hosts that manage connection lifetimes. */
    public void transferTo(Sink sink, Duration duration, Duration pollInterval) {
        Objects.requireNonNull(sink);
        Objects.requireNonNull(pollInterval);
        if (duration != null && duration.toMillis() < 1)
            throw new IllegalArgumentException("Positive stream duration required");
        if (pollInterval.toMillis() < 1)
            throw new IllegalArgumentException("Positive poll interval required");

        var poller = poller(sink, () -> {});
        long until = duration == null ? 0 : System.nanoTime() + duration.toNanos();
        try (this) {
            while (!expired(until)) {
                changed.clear();
                var status = poller.poll();
                if (status == PollStatus.CLOSED) return;
                if (status == PollStatus.IDLE && !expired(until)) {
                    sink.idle();
                    changed.poll(waitTime(until, pollInterval).toMillis(), TimeUnit.MILLISECONDS);
                }
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Open a single-consumer poller. The wakeup callback may run on a publisher thread and should
     * only signal availability. Hosts should also poll on a timer to recover from missed wakeups.
     */
    public Poller poller(Sink sink, Runnable onChange) {
        Objects.requireNonNull(sink);
        Objects.requireNonNull(onChange);
        if (!started.compareAndSet(false, true))
            throw new IllegalStateException("Event stream already transferred");
        wakeup = onChange;
        return new Poller(sink);
    }

    /** Reads bounded batches without waiting for the next event. Backend reads can block. */
    public final class Poller {
        private final Sink sink;
        private final PushPosition position =
                new PushPosition(firstPage.cursor(), firstPage.scannedSequence());
        private long recoverThrough = -1;
        private boolean initialized;
        private boolean replayCaughtUp;
        private boolean reset;

        private Poller(Sink sink) {
            this.sink = sink;
        }

        /** Poll serially until closed, and close the owning stream when done. */
        public PollStatus poll() {
            if (closed.get() || reset) return PollStatus.CLOSED;
            try {
                if (!initialized) return initialize();
                return pushSubscription == null ? pollBackend() : pollPushed();
            } catch (IllegalStateException error) {
                if (closed.get()) return PollStatus.CLOSED;
                throw error;
            }
        }

        private PollStatus initialize() {
            initialized = true;
            if (initialSnapshot != null) sink.reset(initialSnapshot);
            for (var event : firstPage.events()) {
                if (closed.get()) return PollStatus.CLOSED;
                durable(sink, event);
            }
            if (pushSubscription != null) {
                long high = Long.parseLong(firstPage.highWatermarkSequence());
                if (high > position.sequence) recoverThrough = high;
                else cursor(position.cursor);
            } else {
                replayCaughtUp = Objects.equals(firstPage.cursor(), firstPage.highWatermark());
                if (replayCaughtUp) drainLive(sink);
                cursor(firstPage.cursor());
            }
            return PollStatus.MORE;
        }

        private PollStatus pollBackend() {
            var current = reader;
            if (current == null) {
                current =
                        new SessionEventClient(
                                session,
                                filter,
                                firstPage.cursor(),
                                this::reset,
                                event -> durable(sink, event),
                                SessionEventStream.this::signalChange);
                current.replayThrough(firstPage.highWatermarkSequence());
                reader = current;
                if (closed.get()) {
                    current.close();
                    return PollStatus.CLOSED;
                }
            }
            String before = current.cursor();
            int delivered = current.poll();
            if (reset) return PollStatus.CLOSED;
            replayCaughtUp |= current.replayCaughtUp();
            if (replayCaughtUp) delivered += drainLive(sink);
            cursor(current.cursor());
            return delivered > 0 || !Objects.equals(before, current.cursor())
                    ? PollStatus.MORE
                    : PollStatus.IDLE;
        }

        private PollStatus pollPushed() {
            if (repair.getAndSet(false)) recoverThrough = Math.max(0, recoverThrough);
            if (recoverThrough >= 0) return recover();
            int processed = 0;
            for (; processed < PAGE_SIZE && !closed.get(); processed++) {
                var update = commits.poll();
                if (update == null) break;
                if (apply(update)) return recover();
            }
            int delivered = drainLive(sink);
            cursor(position.cursor);
            return processed > 0 || delivered > 0 ? PollStatus.MORE : PollStatus.IDLE;
        }

        private boolean apply(SessionEventPush.Update update) {
            if (update.event() == null) {
                long through =
                        filter.threadId() == null
                                ? update.through()
                                : SessionEventCursor.decode(session.key(), update.cursor())
                                        .path(filter.threadId())
                                        .asLong();
                if (through > position.sequence) recoverThrough = through;
                return recoverThrough >= 0;
            }
            var event = filter.threadId() == null ? update.event() : update.threadEvent();
            if (event == null
                    || filter.threadId() != null && !filter.threadId().equals(event.threadId()))
                return false;
            long sequence = Long.parseLong(event.sequence());
            if (sequence > position.sequence + 1) {
                recoverThrough = sequence;
                return true;
            }
            if (sequence > position.sequence) {
                if (filter.matches(event)) durable(sink, event);
                position.advance(event.cursor(), event.sequence());
            }
            return false;
        }

        private PollStatus recover() {
            try {
                var page = session.listEvents(filter, position.cursor, PAGE_SIZE);
                recoverThrough =
                        Math.max(recoverThrough, Long.parseLong(page.highWatermarkSequence()));
                for (var event : page.events()) {
                    if (closed.get()) return PollStatus.CLOSED;
                    durable(sink, event);
                }
                long before = position.sequence;
                position.advance(page.cursor(), page.scannedSequence());
                if (position.sequence >= recoverThrough) {
                    recoverThrough = -1;
                    cursor(position.cursor);
                } else if (position.sequence == before) {
                    throw new DurableException(
                            DurableException.Code.UNAVAILABLE,
                            "Committed event gap is not readable");
                }
                return PollStatus.MORE;
            } catch (DurableException error) {
                if (error.code() != DurableException.Code.CURSOR_EXPIRED) throw error;
                reset(session.snapshot(filter));
                return PollStatus.CLOSED;
            }
        }

        private void cursor(String value) {
            if (filter.threadId() != null) sink.cursor(value);
        }

        private void reset(Snapshot snapshot) {
            sink.reset(snapshot);
            reset = true;
        }
    }

    private void signalChange() {
        changed.offer(true);
        wakeup.run();
    }

    private static final class PushPosition {
        private String cursor;
        private long sequence;

        private PushPosition(String cursor, String sequence) {
            advance(cursor, sequence);
        }

        private void advance(String cursor, String sequence) {
            this.cursor = cursor;
            this.sequence = Long.parseLong(sequence);
        }
    }

    private void durable(Sink sink, PublicEvent event) {
        previews.committed(event);
        sink.accept(event);
    }

    private int drainLive(Sink sink) {
        int delivered = 0;
        for (int i = 0; i < EventStreamOptions.LIVE_BUFFER_CAPACITY; i++) {
            LiveEvent event = live.poll();
            if (event == null || closed.get()) break;
            if (!previews.accepts(event)) continue;
            sink.live(event);
            delivered++;
        }
        return delivered;
    }

    private static boolean expired(long until) {
        return until != 0 && until - System.nanoTime() <= 0;
    }

    private static Duration waitTime(long until, Duration pollInterval) {
        if (until == 0) return pollInterval;
        long remaining = until - System.nanoTime();
        return Duration.ofMillis(
                Math.max(
                        1,
                        Math.min(pollInterval.toMillis(), Duration.ofNanos(remaining).toMillis())));
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        var current = reader;
        if (current != null) current.close();
        closeSubscriptions();
        signalChange();
        live.clear();
        commits.clear();
    }

    private void closeSubscriptions() {
        close(liveSubscription);
        if (pushSubscription != null) close(pushSubscription);
    }

    private static void close(AutoCloseable resource) {
        try {
            resource.close();
        } catch (Exception error) {
            System.getLogger(SessionEventStream.class.getName())
                    .log(
                            System.Logger.Level.WARNING,
                            "Live event subscription failed to close",
                            error);
        }
    }

    private static void logLiveFailure(RuntimeException error) {
        System.getLogger(SessionEventStream.class.getName())
                .log(
                        System.Logger.Level.WARNING,
                        "Live event subscription unavailable; durable streaming continues",
                        error);
    }
}
