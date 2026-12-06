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
                                        changed.offer(true);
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
                                                changed.offer(true);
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
        if (!started.compareAndSet(false, true))
            throw new IllegalStateException("Event stream already transferred");
        if (closed.get()) return;
        SessionEventClient current = null;
        long until = duration == null ? 0 : System.nanoTime() + duration.toNanos();
        try {
            if (initialSnapshot != null) sink.reset(initialSnapshot);
            for (var event : firstPage.events()) {
                if (closed.get()) return;
                durable(sink, event);
            }
            if (pushSubscription != null) {
                transferPushed(sink, until, pollInterval);
                return;
            }
            boolean replayCaughtUp = Objects.equals(firstPage.cursor(), firstPage.highWatermark());
            if (replayCaughtUp) drainLive(sink);
            if (filter.threadId() != null) sink.cursor(firstPage.cursor());
            if (closed.get() || expired(until)) return;
            var reset = new AtomicBoolean();
            current =
                    new SessionEventClient(
                            session,
                            filter,
                            firstPage.cursor(),
                            snapshot -> {
                                reset.set(true);
                                sink.reset(snapshot);
                            },
                            event -> durable(sink, event));
            reader = current;
            current.replayThrough(firstPage.highWatermarkSequence());
            if (closed.get()) return;
            while (!closed.get()) {
                String before = current.cursor();
                int delivered = current.poll();
                if (reset.get()) return;
                replayCaughtUp = replayCaughtUp || current.replayCaughtUp();
                if (replayCaughtUp) delivered += drainLive(sink);
                if (filter.threadId() != null) sink.cursor(current.cursor());
                if (expired(until)) return;
                if (delivered == 0 && Objects.equals(before, current.cursor())) {
                    sink.idle();
                    current.awaitChanges(waitTime(until, pollInterval));
                }
            }
        } catch (IllegalStateException error) {
            if (!closed.get()) throw error;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            reader = null;
            if (current != null) current.close();
            closeSubscriptions();
            closed.set(true);
            live.clear();
        }
    }

    private void transferPushed(Sink sink, long until, Duration pollInterval)
            throws InterruptedException {
        var position = new PushPosition(firstPage.cursor(), firstPage.scannedSequence());
        long initialThrough = Long.parseLong(firstPage.highWatermarkSequence());
        if (position.sequence < initialThrough && !recover(sink, position, initialThrough, until))
            return;
        if (filter.threadId() != null) sink.cursor(position.cursor);
        while (!closed.get() && !expired(until)) {
            if (repair.getAndSet(false) && !recover(sink, position, 0, until)) return;
            for (int i = 0; i < 256 && !closed.get(); i++) {
                var update = commits.poll();
                if (update == null) break;
                var event = filter.threadId() == null ? update.event() : update.threadEvent();
                if (update.event() == null) {
                    long through =
                            filter.threadId() == null
                                    ? update.through()
                                    : SessionEventCursor.decode(session.key(), update.cursor())
                                            .path(filter.threadId())
                                            .asLong();
                    if (through > position.sequence && !recover(sink, position, through, until))
                        return;
                } else if (event != null
                        && (filter.threadId() == null
                                || filter.threadId().equals(event.threadId()))) {
                    long sequence = Long.parseLong(event.sequence());
                    if (sequence > position.sequence + 1
                            && !recover(sink, position, sequence, until)) return;
                    if (sequence > position.sequence) {
                        if (filter.matches(event)) durable(sink, event);
                        position.advance(event.cursor(), event.sequence());
                    }
                }
            }
            drainLive(sink);
            if (filter.threadId() != null) sink.cursor(position.cursor);
            if (closed.get() || expired(until)) return;
            if (changed.poll(waitTime(until, pollInterval).toMillis(), TimeUnit.MILLISECONDS)
                    == null) sink.idle();
        }
    }

    private boolean recover(Sink sink, PushPosition position, long through, long until) {
        try {
            do {
                if (closed.get() || expired(until)) return false;
                var page = session.listEvents(filter, position.cursor, PAGE_SIZE);
                through = Math.max(through, Long.parseLong(page.highWatermarkSequence()));
                for (var event : page.events()) {
                    if (closed.get()) return false;
                    durable(sink, event);
                }
                long before = position.sequence;
                position.advance(page.cursor(), page.scannedSequence());
                if (position.sequence >= through) return true;
                if (position.sequence == before)
                    throw new DurableException(
                            DurableException.Code.UNAVAILABLE,
                            "Committed event gap is not readable");
            } while (!closed.get());
            return false;
        } catch (DurableException error) {
            if (error.code() != DurableException.Code.CURSOR_EXPIRED) throw error;
            sink.reset(session.snapshot(filter));
            return false;
        }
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
        changed.offer(true);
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
