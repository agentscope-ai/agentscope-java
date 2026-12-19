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

import io.agentscope.core.util.JsonUtils;
import java.util.Map;
import java.util.Objects;

/**
 * An immutable native fact. Payload is JSON captured at acceptance, never a mutable Msg reference.
 *
 * <p>Construction and scanning do not parse {@code payloadJson}; payloads are parsed lazily by
 * {@link #payload(Class)} / {@link #data()}. Persistent writes must call {@link #validatePayload()}
 * at the commit boundary so malformed payloads never enter a journal.
 */
public record JournalEvent(
        int schemaVersion,
        String eventId,
        long seq,
        long occurredAt,
        String type,
        String executionRunId,
        String turnId,
        boolean required,
        String payloadJson) {
    public static final int SCHEMA_VERSION = 2;

    public JournalEvent {
        if (schemaVersion != SCHEMA_VERSION || seq < 1)
            throw new IllegalArgumentException("Unsupported event envelope");
        Objects.requireNonNull(eventId);
        Objects.requireNonNull(type);
        Objects.requireNonNull(payloadJson);
        // Payload JSON is parsed lazily by payload()/data(). Eager parsing here made every scan
        // of a large journal history pay for payloads that observers never inspect.
    }

    public <T> T payload(Class<T> type) {
        return JsonUtils.getJsonCodec().fromJson(payloadJson, type);
    }

    /**
     * Validates {@code payloadJson} under the currently configured codec and returns this event.
     * Journal implementations must call this before persisting an event.
     */
    public JournalEvent validatePayload() {
        JsonUtils.getJsonCodec().fromJson(payloadJson, Object.class);
        return this;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> data() {
        return payload(Map.class);
    }
}
