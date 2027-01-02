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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.durable.DurableTypes.EventFilter;
import io.agentscope.durable.DurableTypes.EventPage;
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.Snapshot;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SessionStreamEventTest {
    private final SessionKey session = new SessionKey("tenant", "session");

    @Test
    void deltasAreOptInPerConnectionAndMapToTypedEventsWithoutACursor() {
        var message =
                live(
                        "message.delta",
                        Map.of("messageId", "message-1", "blockId", "text-1", "text", "hi"));
        var defaults = EventStreamOptions.defaults();
        var enabled =
                EventStreamOptions.builder()
                        .after("cursor-1")
                        .deltas(EventDeltaType.MESSAGE)
                        .build();

        assertFalse(defaults.accepts(message));
        assertTrue(enabled.accepts(message));
        assertEquals("cursor-1", enabled.cursor());
        var delta =
                assertInstanceOf(
                        SessionStreamEvent.EventDelta.class, SessionStreamEvent.from(message));
        assertEquals("message-1", delta.eventId());
        assertEquals(EventDeltaType.MESSAGE, delta.deltaType());
        assertEquals("text-1", delta.blockId());
        assertEquals("hi", delta.data().path("text").asText());
    }

    @Test
    void toolArgumentDeltasUseTheToolCallAsTheirStablePreviewId() {
        String callId = "😀".repeat(256);
        var event =
                live(
                        "tool.arguments.delta",
                        Map.of("toolCallId", callId, "name", "search", "text", "{\"q\""));

        var delta =
                assertInstanceOf(
                        SessionStreamEvent.EventDelta.class, SessionStreamEvent.from(event));

        assertEquals(callId, delta.eventId());
        assertEquals(EventDeltaType.TOOL_ARGUMENTS, delta.deltaType());
    }

    @ParameterizedTest
    @ValueSource(strings = {"interaction.requested", "interaction.resolved"})
    void pushedInteractionExposesTheSameKeyAsReplayWithoutChangingTheStoredEvent(String type) {
        String nativeId = "😀".repeat(128);
        String literal = "interaction:" + nativeId;
        var data =
                DurableJson.value(
                        Map.of(
                                "id",
                                "approval",
                                "requestId",
                                nativeId,
                                "key",
                                literal,
                                "turnId",
                                "turn",
                                "kind",
                                "confirmation",
                                "status",
                                type.equals("interaction.requested") ? "pending" : "resolved"));
        var raw =
                new PublicEvent(
                        "1", "ask", session, "main", "turn", null, null, "1", "cursor", 1, type,
                        data);

        var pushed = new SessionEventPush.Update(raw, raw, null, 0, false);
        var replayed = new EventPage(List.of(raw), "cursor", "cursor", "1", "1").events().get(0);
        assertEquals(
                "interaction-ref:" + DurableJson.hash(nativeId),
                replayed.data().required("key").asText());
        assertEquals(replayed, pushed.event());
        assertEquals(replayed, pushed.threadEvent());
        assertEquals(literal, raw.data().required("key").asText());
    }

    @Test
    void defaultDurableStreamDoesNotDependOnTheLiveTransport() {
        var handle = mock(DurableSession.class);
        var liveEvents = mock(LiveEvents.class);
        when(handle.liveEvents()).thenReturn(liveEvents);
        when(handle.listEvents(eq(EventFilter.all()), eq(null), eq(100)))
                .thenReturn(new EventPage(List.of(), "0", "0", "0", "0"));

        try (var ignored =
                new SessionEventStream(handle, EventFilter.all(), EventStreamOptions.defaults())) {
            verify(liveEvents, never()).subscribe(any());
        }
    }

    @Test
    void streamsAndSubscriptionsRejectOtherSessionsOnTheSameLiveTransport() throws Exception {
        var handle = mock(DurableSession.class);
        var transport = LiveEvents.local();
        when(handle.liveEvents()).thenReturn(transport);
        when(handle.key()).thenReturn(session);
        when(handle.wakeups()).thenReturn(Wakeups.none());
        var filter = EventFilter.all();
        when(handle.listEvents(eq(filter), any(), eq(100)))
                .thenReturn(new EventPage(List.of(), "0", "0", "0", "0"));
        var executor = Executors.newSingleThreadScheduledExecutor();
        var push = new LinkedBlockingQueue<SessionStreamEvent>();
        var pulled = new ArrayList<LiveEvent>();
        var options = EventStreamOptions.builder().deltas(EventDeltaType.MESSAGE).build();
        try (var stream = new SessionEventStream(handle, filter, options);
                var subscription =
                        new SessionEventSubscription(
                                handle,
                                filter,
                                options,
                                push::add,
                                error -> {},
                                executor,
                                Duration.ofMillis(10),
                                Duration.ofMillis(10),
                                closed -> {})) {
            subscription.start();
            var data = Map.of("messageId", "m1", "blockId", "b1", "text", "example");
            transport.publish(live(new SessionKey("other", "session"), "message.delta", data));
            transport.publish(live(new SessionKey("tenant", "different"), "message.delta", data));
            var local = live("message.delta", data);
            transport.publish(local);
            stream.transferTo(
                    new SessionEventStream.Sink() {
                        @Override
                        public void accept(DurableTypes.PublicEvent event) {}

                        @Override
                        public void live(LiveEvent event) {
                            pulled.add(event);
                        }
                    },
                    Duration.ofMillis(20));
            assertEquals(List.of(local), pulled);
            assertEquals(SessionStreamEvent.from(local), push.poll(3, TimeUnit.SECONDS));
            assertTrue(push.isEmpty());
        } finally {
            executor.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void snapshotSuppressesPreviewsForCommittedMessagesAndFinishedTurns(boolean subscription)
            throws Exception {
        var handle = mock(DurableSession.class);
        var transport = LiveEvents.local();
        var filter = EventFilter.all();
        when(handle.liveEvents()).thenReturn(transport);
        when(handle.key()).thenReturn(session);
        when(handle.wakeups()).thenReturn(Wakeups.none());
        var snapshot =
                new Snapshot(
                        session,
                        List.of(
                                new TurnView(
                                        new ThreadKey(session, "main"),
                                        "turn-finished",
                                        TurnStatus.SUCCEEDED,
                                        1,
                                        1,
                                        "input",
                                        false,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null)),
                        DurableJson.value(
                                Map.of(
                                        "messages",
                                        Map.of(
                                                "complete",
                                                Map.of(
                                                        "messageId",
                                                        "complete",
                                                        "complete",
                                                        true)))),
                        "5",
                        "snapshot-cursor");
        var staleMessage =
                live(
                        "thinking.delta",
                        Map.of("messageId", "complete", "blockId", "b", "text", "stale"));
        var staleTurn =
                new LiveEvent(
                        "1",
                        "late-turn",
                        session,
                        "main",
                        "turn-finished",
                        "run-1",
                        "step-1",
                        2,
                        "message.delta",
                        DurableJson.value(
                                Map.of("messageId", "late", "blockId", "b", "text", "late")));
        var current =
                live(
                        "message.delta",
                        Map.of("messageId", "current", "blockId", "b", "text", "fresh"));
        Runnable previews =
                () -> {
                    transport.publish(staleMessage);
                    transport.publish(staleTurn);
                    transport.publish(current);
                };
        when(handle.snapshot(filter))
                .thenAnswer(
                        call -> {
                            if (!subscription) previews.run();
                            return snapshot;
                        });
        when(handle.listEvents(eq(filter), eq(snapshot.cursor()), eq(100)))
                .thenReturn(
                        new EventPage(List.of(), snapshot.cursor(), snapshot.cursor(), "5", "5"));
        var options =
                EventStreamOptions.builder()
                        .fromSnapshot()
                        .deltas(EventDeltaType.MESSAGE, EventDeltaType.THINKING)
                        .build();
        var reset = new SessionStreamEvent.SnapshotReset(snapshot);
        var expected = SessionStreamEvent.from(current);
        if (subscription) {
            var events = new LinkedBlockingQueue<SessionStreamEvent>();
            var executor = Executors.newSingleThreadScheduledExecutor();
            try (var stream =
                    new SessionEventSubscription(
                            handle,
                            filter,
                            options,
                            event -> {
                                events.add(event);
                                if (event instanceof SessionStreamEvent.SnapshotReset)
                                    previews.run();
                            },
                            error -> {},
                            executor,
                            Duration.ofMillis(10),
                            Duration.ofMillis(10),
                            closed -> {})) {
                stream.start();
                assertEquals(reset, events.poll(3, TimeUnit.SECONDS));
                assertEquals(expected, events.poll(3, TimeUnit.SECONDS));
                assertTrue(events.isEmpty());
            } finally {
                executor.shutdownNow();
            }
        } else {
            var events = new ArrayList<SessionStreamEvent>();
            try (var stream = new SessionEventStream(handle, filter, options)) {
                stream.forEach(events::add, Duration.ofMillis(20));
            }
            assertEquals(List.of(reset, expected), events);
        }
    }

    @Test
    void slowStreamDropsOnlyExcessPreviews() {
        var handle = mock(DurableSession.class);
        var transport = LiveEvents.local();
        when(handle.liveEvents()).thenReturn(transport);
        when(handle.key()).thenReturn(session);
        when(handle.wakeups()).thenReturn(Wakeups.none());
        when(handle.listEvents(eq(EventFilter.all()), any(), eq(100)))
                .thenReturn(new EventPage(List.of(), "0", "0", "0", "0"));
        var options = EventStreamOptions.builder().deltas(EventDeltaType.MESSAGE).build();
        var delivered = new ArrayList<SessionStreamEvent>();
        try (var stream = new SessionEventStream(handle, EventFilter.all(), options)) {
            for (int index = 0; index < EventStreamOptions.LIVE_BUFFER_CAPACITY + 10; index++) {
                transport.publish(
                        live(
                                "message.delta",
                                Map.of("messageId", "m1", "blockId", "b1", "text", "" + index)));
            }
            stream.forEach(delivered::add, Duration.ofMillis(20));
        }
        assertEquals(EventStreamOptions.LIVE_BUFFER_CAPACITY, delivered.size());
    }

    private LiveEvent live(String type, Map<String, ?> data) {
        return live(session, type, data);
    }

    private LiveEvent live(SessionKey scope, String type, Map<String, ?> data) {
        return new LiveEvent(
                "1",
                type + "-source",
                scope,
                "main",
                "turn-1",
                "run-1",
                "step-1",
                1,
                type,
                DurableJson.value(data));
    }
}
