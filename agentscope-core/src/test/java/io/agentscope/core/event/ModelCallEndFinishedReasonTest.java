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
package io.agentscope.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.model.FinishedReason;
import org.junit.jupiter.api.Test;

/** Tests the normalized finished reason on {@link ModelCallEndEvent} and its wire format. */
class ModelCallEndFinishedReasonTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void carriesNormalizedFinishedReasonAndKeepsGeneratedIdentity() {
        ModelCallEndEvent event =
                new ModelCallEndEvent("reply-1", null, FinishedReason.INTERRUPTED);

        assertNotNull(event.getId());
        assertNotNull(event.getCreatedAt());
        assertEquals("reply-1", event.getReplyId());
        assertEquals(FinishedReason.INTERRUPTED, event.getFinishedReason());
    }

    @Test
    void legacyConstructorsRemainCompatible() {
        ModelCallEndEvent convenience = new ModelCallEndEvent("reply-2", null);
        assertNotNull(convenience.getId());
        assertNotNull(convenience.getCreatedAt());
        assertNull(convenience.getFinishedReason());

        ModelCallEndEvent full =
                new ModelCallEndEvent("id-1", "2026-01-01T00:00:00Z", "reply-3", null);
        assertEquals("id-1", full.getId());
        assertEquals("2026-01-01T00:00:00Z", full.getCreatedAt());
        assertNull(full.getFinishedReason());
    }

    @Test
    void serializesFinishedReasonWithWireValueAndDeserializesItBack() throws Exception {
        ModelCallEndEvent event =
                ModelCallEndEvent.forCall(
                        "reply-1", null, FinishedReason.INTERRUPTED, "MAX_TOKENS");

        String json = mapper.writeValueAsString(event);
        assertTrue(json.contains("\"finishedReason\":\"interrupted\""), json);
        assertTrue(json.contains("\"finishReason\":\"MAX_TOKENS\""), json);

        AgentEvent restored = mapper.readValue(json, AgentEvent.class);
        assertTrue(restored instanceof ModelCallEndEvent);
        assertEquals(
                FinishedReason.INTERRUPTED, ((ModelCallEndEvent) restored).getFinishedReason());
        assertEquals("MAX_TOKENS", ((ModelCallEndEvent) restored).getFinishReason());
    }

    @Test
    void legacyPayloadWithoutFinishedReasonDeserializesToNull() throws Exception {
        String json =
                "{\"type\":\"MODEL_CALL_END\",\"id\":\"id-2\","
                        + "\"createdAt\":\"2026-01-01T00:00:00Z\",\"replyId\":\"reply-2\"}";

        AgentEvent restored = mapper.readValue(json, AgentEvent.class);

        assertTrue(restored instanceof ModelCallEndEvent);
        ModelCallEndEvent event = (ModelCallEndEvent) restored;
        assertEquals("reply-2", event.getReplyId());
        assertNull(event.getFinishedReason());
        assertNull(event.getFinishReason());
    }

    @Test
    void unknownFinishedReasonValueDoesNotDropTheEvent() throws Exception {
        String json =
                "{\"type\":\"MODEL_CALL_END\",\"id\":\"id-3\","
                        + "\"createdAt\":\"2026-01-01T00:00:00Z\",\"replyId\":\"reply-3\","
                        + "\"finishedReason\":\"some_future_reason\"}";

        AgentEvent restored = mapper.readValue(json, AgentEvent.class);

        assertTrue(restored instanceof ModelCallEndEvent);
        ModelCallEndEvent event = (ModelCallEndEvent) restored;
        assertEquals("reply-3", event.getReplyId());
        assertNull(event.getFinishedReason());
    }
}
