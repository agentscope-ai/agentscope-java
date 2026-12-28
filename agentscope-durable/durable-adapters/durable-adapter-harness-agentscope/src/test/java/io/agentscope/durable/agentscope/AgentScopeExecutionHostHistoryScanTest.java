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
package io.agentscope.durable.agentscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.util.JacksonJsonCodec;
import io.agentscope.core.util.JsonCodec;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.LeaseControl;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.HarnessContext;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class AgentScopeExecutionHostHistoryScanTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final GenerateOptions OPTIONS = GenerateOptions.builder().build();
    private static final String LARGE_MARKER = "L".repeat(120_000);

    @Test
    void historyScanReadsMetadataAndOnlyParsesReplayPayloads() {
        var codec = new CountingJsonCodec();
        var previous = JsonUtils.getJsonCodec();
        JsonUtils.setJsonCodec(codec);
        try {
            var thread = new ThreadKey(new SessionKey("test", "session"), "main");
            var durable = mock(HarnessContext.class);
            when(durable.lease()).thenReturn(new Lease(thread, "turn", "owner", 1, 100));
            when(durable.control())
                    .thenReturn(new LeaseControl(TurnStatus.RUNNING, false, 0, 100, 0, 0));
            var journal = mock(BackendThreadJournal.class);
            var events = new ArrayList<JournalEvent>();
            for (int i = 0; i < 20; i++) {
                events.add(
                        event(
                                events.size() + 1,
                                "state/checkpoint",
                                "turn",
                                "{\"stateJson\":\"" + LARGE_MARKER + "\"}"));
            }
            for (int i = 0; i < 10; i++) {
                events.add(
                        event(
                                events.size() + 1,
                                "request/prepared",
                                "old-turn",
                                "{\"padding\":\"" + LARGE_MARKER + "\"}"));
            }
            events.add(
                    event(
                            events.size() + 1,
                            "request/prepared",
                            "turn",
                            "{\"durableRequestHash\":\"hash\",\"durableProviderKey\":\"key\","
                                    + "\"padding\":\""
                                    + LARGE_MARKER
                                    + "\"}"));
            String hash =
                    AgentScopeExecutionHost.requestDigest(
                                    "model", "REASONING", List.of(), List.of(), OPTIONS)
                            .current();
            var outcome = new LinkedHashMap<String, Object>();
            outcome.put("replayHash", hash);
            outcome.put("responses", List.of(Map.of("id", "replayed", "content", List.of())));
            var endData = new LinkedHashMap<String, Object>();
            endData.put("modelCallId", "call-replayed");
            endData.put("status", "completed");
            endData.put(ModelCapture.OUTCOME, outcome);
            events.add(
                    event(
                            events.size() + 1,
                            "model/end",
                            "turn",
                            JsonUtils.getJsonCodec().toJson(endData)));
            var iterations = new AtomicInteger();
            var history = new CountingIterable(events, iterations);
            when(journal.head())
                    .thenReturn(
                            new ThreadJournal.Head(
                                    ThreadJournal.FORMAT_VERSION,
                                    events.size(),
                                    1,
                                    "owner",
                                    100,
                                    null));
            when(journal.scan(anyLong(), anyLong())).thenReturn(history);

            var host = new AgentScopeExecutionHost(durable, journal, null, "route", TIMEOUT, null);

            // The constructor only parses current-turn request/prepared and model/end facts,
            // never the accumulated state/checkpoint history or other turns' payloads.
            assertEquals(1, codec.largeFromJsonCalls.get());
            codec.largeFromJsonCalls.set(0);
            iterations.set(0);
            var invoked = new AtomicBoolean();
            var result =
                    host.stream(
                                    "model",
                                    "REASONING",
                                    List.of(),
                                    List.of(),
                                    OPTIONS,
                                    id -> {
                                        invoked.set(true);
                                        return Flux.empty();
                                    })
                            .blockLast(TIMEOUT);

            assertEquals("replayed", result.getId());
            assertFalse(invoked.get());
            assertEquals(0, codec.largeFromJsonCalls.get());
            assertEquals(1, iterations.get(), "stream must traverse the journal history once");
        } finally {
            JsonUtils.setJsonCodec(previous);
        }
    }

    private static JournalEvent event(long seq, String type, String turnId, String payload) {
        return new JournalEvent(
                JournalEvent.SCHEMA_VERSION,
                "event-" + seq,
                seq,
                1,
                type,
                "run",
                turnId,
                true,
                payload);
    }

    private static final class CountingIterable implements Iterable<JournalEvent> {
        private final List<JournalEvent> events;
        private final AtomicInteger iterations;

        private CountingIterable(List<JournalEvent> events, AtomicInteger iterations) {
            this.events = List.copyOf(events);
            this.iterations = iterations;
        }

        @Override
        public Iterator<JournalEvent> iterator() {
            iterations.incrementAndGet();
            return events.iterator();
        }
    }

    private static final class CountingJsonCodec implements JsonCodec {
        private final JacksonJsonCodec delegate = new JacksonJsonCodec();
        final AtomicInteger largeFromJsonCalls = new AtomicInteger();

        @Override
        public String toJson(Object obj) {
            return delegate.toJson(obj);
        }

        @Override
        public String toPrettyJson(Object obj) {
            return delegate.toPrettyJson(obj);
        }

        @Override
        public <T> T fromJson(String json, Class<T> type) {
            count(json);
            return delegate.fromJson(json, type);
        }

        @Override
        public <T> T fromJson(String json, TypeReference<T> typeRef) {
            count(json);
            return delegate.fromJson(json, typeRef);
        }

        @Override
        public <T> T convertValue(Object from, Class<T> toType) {
            return delegate.convertValue(from, toType);
        }

        @Override
        public <T> T convertValue(Object from, TypeReference<T> toTypeRef) {
            return delegate.convertValue(from, toTypeRef);
        }

        @Override
        public Object convertValue(Object from, Type toType) {
            return delegate.convertValue(from, toType);
        }

        private void count(String json) {
            if (json.length() > 100_000) largeFromJsonCalls.incrementAndGet();
        }
    }
}
