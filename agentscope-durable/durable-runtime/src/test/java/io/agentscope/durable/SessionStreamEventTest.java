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
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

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
        var event =
                live(
                        "tool.arguments.delta",
                        Map.of("toolCallId", "call-1", "name", "search", "text", "{\"q\""));

        var delta =
                assertInstanceOf(
                        SessionStreamEvent.EventDelta.class, SessionStreamEvent.from(event));

        assertEquals("call-1", delta.eventId());
        assertEquals(EventDeltaType.TOOL_ARGUMENTS, delta.deltaType());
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
        when(handle.pendingPreviews(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(handle.key()).thenReturn(session);
        when(handle.wakeups()).thenReturn(Wakeups.none());
        var filter = EventFilter.all();
        when(handle.listEvents(eq(filter), any(), eq(100)))
                .thenReturn(new EventPage(List.of(), "0", "0", "0", "0"));
        var executor = Executors.newSingleThreadScheduledExecutor();
        var push = new LinkedBlockingQueue<LiveEvent>();
        var pulled = new ArrayList<LiveEvent>();
        var options = EventStreamOptions.builder().deltas(EventDeltaType.MESSAGE).build();
        try (var stream = new SessionEventStream(handle, filter, options);
                var subscription =
                        new SessionEventSubscription(
                                handle,
                                filter,
                                null,
                                false,
                                snapshot -> {},
                                event -> {},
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
            assertEquals(local, push.poll(3, TimeUnit.SECONDS));
            assertTrue(push.isEmpty());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void slowStreamDropsOnlyExcessPreviews() {
        var handle = mock(DurableSession.class);
        var transport = LiveEvents.local();
        when(handle.liveEvents()).thenReturn(transport);
        when(handle.pendingPreviews(any())).thenAnswer(invocation -> invocation.getArgument(0));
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
            stream.transferTo(
                    new SessionEventStream.Sink() {
                        @Override
                        public void accept(DurableTypes.PublicEvent event) {}

                        @Override
                        public void live(LiveEvent event) {
                            delivered.add(SessionStreamEvent.from(event));
                        }

                        @Override
                        public void idle() {
                            stream.close();
                        }
                    },
                    Duration.ofSeconds(3));
        }
        assertEquals(EventStreamOptions.LIVE_BUFFER_CAPACITY, delivered.size());
    }

    @Test
    void resetSupersedesOnlyCompletedMessagesAndMatchingToolCalls() {

        var snapshot = mock(DurableTypes.Snapshot.class);
        when(snapshot.projection())
                .thenReturn(
                        DurableJson.value(
                                Map.of(
                                        "messages",
                                                Map.of(
                                                        "done",
                                                                Map.of(
                                                                        "complete",
                                                                        true,
                                                                        "messageId",
                                                                        "done"),
                                                        "partial",
                                                                Map.of(
                                                                        "complete",
                                                                        false,
                                                                        "messageId",
                                                                        "partial")),
                                        "tools",
                                                Map.of(
                                                        EventProjection.toolId(
                                                                "main", "turn-1", "call"),
                                                        Map.of(
                                                                "data",
                                                                Map.of("status", "RUNNING"))))));
        java.util.function.Predicate<LiveEvent> superseded =
                e ->
                        !DurableTypes.PreviewIdentity.of(e)
                                .pending(
                                        snapshot.projection().path("messages")::get,
                                        snapshot.projection().path("tools")::get);
        assertTrue(superseded.test(live("message.delta", Map.of("messageId", "done"))));
        assertFalse(superseded.test(live("message.delta", Map.of("messageId", "partial"))));
        var preview = live("tool.arguments.delta", Map.of("toolCallId", "call"));
        assertTrue(superseded.test(preview));
        assertFalse(
                superseded.test(
                        new LiveEvent(
                                "1",
                                "next",
                                session,
                                "main",
                                "turn-2",
                                null,
                                null,
                                2,
                                preview.type(),
                                preview.data())));
    }

    @Test
    void earlierAttemptAndRevisionCannotOverwriteAnActivePreview() {
        var partial = DurableJson.value(Map.of("complete", false, "attempt", 2, "revision", 4));
        var tool =
                DurableJson.value(
                        Map.of(
                                "data",
                                Map.of(
                                        "status",
                                        "GENERATING_ARGUMENTS",
                                        "attempt",
                                        2,
                                        "revision",
                                        4)));
        for (var ref : List.of(Map.of("messageId", "msg"), Map.of("toolCallId", "call"))) {
            var fields = new java.util.HashMap<String, Object>(ref);
            fields.put("attempt", 1);
            fields.put("revision", 20);
            assertFalse(
                    DurableTypes.PreviewIdentity.of(live("message.delta", fields))
                            .pending(k -> partial, k -> tool));
            fields.put("attempt", 2);
            fields.put("revision", 3);
            assertFalse(
                    DurableTypes.PreviewIdentity.of(live("message.delta", fields))
                            .pending(k -> partial, k -> tool));
            fields.put("revision", 4);
            assertTrue(
                    DurableTypes.PreviewIdentity.of(live("message.delta", fields))
                            .pending(k -> partial, k -> tool));
        }
    }

    @Test
    void toolOutputRemainsLiveUntilItsMatchingToolFinishes() {
        var output =
                live("tool.output.delta", Map.of("callId", "call", "attempt", 2, "revision", 3));
        var identity = DurableTypes.PreviewIdentity.of(output);
        assertEquals(EventProjection.toolId("main", "turn-1", "call"), identity.toolKey());
        assertTrue(identity.pending(k -> null, k -> toolAt("RUNNING", 3)));
        assertFalse(identity.pending(k -> null, k -> toolAt("RUNNING", 4)));
        assertFalse(identity.pending(k -> null, k -> toolAt("SUCCEEDED", 3)));
    }

    private com.fasterxml.jackson.databind.JsonNode toolAt(String status, int revision) {
        return DurableJson.value(
                Map.of("data", Map.of("status", status, "attempt", 2, "revision", revision)));
    }

    @Test
    void previewOverflowDropsOnlyBestEffortDataAndOneDrainYieldsAfterOneBatch() {
        var buffer = new PreviewBuffer();
        var event = live("tool.arguments.delta", Map.of("toolCallId", "call", "text", "delta"));
        assertFalse(
                buffer.offer(
                        live(
                                "tool.arguments.delta",
                                Map.of("toolCallId", "large", "text", "界".repeat(24_000)))));
        for (int i = 0; i < PreviewBuffer.CAPACITY; i++) assertTrue(buffer.offer(event));
        assertFalse(buffer.offer(event));
        var session = mock(DurableSession.class);
        when(session.pendingPreviews(any())).thenAnswer(invocation -> invocation.getArgument(0));
        var delivered = new java.util.concurrent.atomic.AtomicInteger();
        assertEquals(
                PreviewBuffer.BATCH,
                buffer.drain(session, ignored -> delivered.incrementAndGet(), () -> false));
        assertEquals(PreviewBuffer.BATCH, delivered.get());
        for (int i = 0; i < PreviewBuffer.BATCH; i++) assertTrue(buffer.offer(event));
        assertFalse(buffer.offer(event));
    }

    @Test
    void matchingTurnCannotAdmitAnotherSessionsLivePreview() {
        var filter = new EventFilter("main", "turn-1", null);
        var preview = live("tool.arguments.delta", Map.of("toolCallId", "same", "text", "private"));
        assertTrue(filter.matches(session, preview));
        assertFalse(filter.matches(new SessionKey("another-tenant", session.sessionId()), preview));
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
