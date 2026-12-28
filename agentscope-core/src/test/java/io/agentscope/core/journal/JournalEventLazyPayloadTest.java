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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.core.util.JacksonJsonCodec;
import io.agentscope.core.util.JsonCodec;
import io.agentscope.core.util.JsonException;
import io.agentscope.core.util.JsonUtils;
import java.lang.reflect.Type;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JournalEventLazyPayloadTest {
    private JsonCodec previous;

    @BeforeEach
    void rememberCodec() {
        previous = JsonUtils.getJsonCodec();
    }

    @AfterEach
    void restoreCodec() {
        JsonUtils.setJsonCodec(previous);
    }

    @Test
    void constructionDoesNotParsePayloadUntilDataIsRead() {
        var codec = new CountingJsonCodec();
        JsonUtils.setJsonCodec(codec);
        String payload = "{\"stateJson\":\"" + "x".repeat(200_000) + "\"}";

        var event = event("state/checkpoint", payload);

        assertEquals(0, codec.fromJsonCalls.get());
        assertEquals(0, codec.largeFromJsonCalls.get());
        var data = event.data();
        assertEquals(200_000, ((String) data.get("stateJson")).length());
        assertEquals(1, codec.fromJsonCalls.get());
        assertEquals(1, codec.largeFromJsonCalls.get());
    }

    @Test
    void malformedPayloadFailsOnlyWhenRead() {
        JsonUtils.resetToDefault();
        var event = event("state/checkpoint", "{malformed");

        assertThrows(JsonException.class, event::data);
        assertThrows(JsonException.class, event::validatePayload);
    }

    @Test
    void commitRejectsMalformedPayloadWithoutAdvancingHead() {
        JsonUtils.resetToDefault();
        var log =
                new InMemoryThreadJournalStore()
                        .open(
                                new io.agentscope.core.agent.ThreadKey(
                                        "user", "agent", "session", "main"),
                                null);
        var writer = log.acquire("run", java.time.Duration.ofMinutes(1));
        var malformed = event("state/checkpoint", "{malformed");
        try {
            assertThrows(
                    JsonException.class, () -> log.commit(writer, "bad", 0, List.of(malformed)));
            assertEquals(0, log.head().seq());
        } finally {
            log.release(writer);
        }
    }

    @Test
    void projectionDoesNotParseEarlierCheckpointPayloads() {
        var codec = new CountingJsonCodec();
        JsonUtils.setJsonCodec(codec);
        var earlier = event("state/checkpoint", "{\"stateJson\":\"" + "y".repeat(200_000) + "\"}");
        var latest =
                new JournalEvent(
                        JournalEvent.SCHEMA_VERSION,
                        "latest",
                        2,
                        1,
                        "state/checkpoint",
                        "run",
                        "turn",
                        true,
                        "{\"stateJson\":\"{}\"}");
        var log = mock(ThreadJournal.class, CALLS_REAL_METHODS);
        when(log.head())
                .thenReturn(
                        new ThreadJournal.Head(
                                ThreadJournal.FORMAT_VERSION, 2, 1, null, 0, "batch"));
        when(log.readMetadataAfter(0, 2)).thenReturn(List.of(earlier, latest));

        var projection = JournalProjection.read(log);

        assertEquals(2, projection.asOfSeq());
        assertEquals(0, codec.largeFromJsonCalls.get());
    }

    private static JournalEvent event(String type, String payload) {
        return new JournalEvent(
                JournalEvent.SCHEMA_VERSION,
                "event-" + type,
                1,
                1,
                type,
                "run",
                "turn",
                true,
                payload);
    }

    private static final class CountingJsonCodec implements JsonCodec {
        private final JacksonJsonCodec delegate = new JacksonJsonCodec();
        final AtomicInteger fromJsonCalls = new AtomicInteger();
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
            fromJsonCalls.incrementAndGet();
            if (json.length() > 100_000) largeFromJsonCalls.incrementAndGet();
        }
    }
}
