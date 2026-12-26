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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link CompactionStartEvent} and {@link CompactionEndEvent}. */
class CompactionEventsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void startEventRoundTripsThroughAgentEvent() throws Exception {
        CompactionStartEvent original =
                new CompactionStartEvent(
                        CompactionStartEvent.TriggerReason.MESSAGE_THRESHOLD, 30, 4200, 31);

        String json = mapper.writeValueAsString(original);
        assertTrue(json.contains("\"type\":\"COMPACTION_START\""), json);

        AgentEvent deserialized = mapper.readValue(json, AgentEvent.class);
        assertTrue(deserialized instanceof CompactionStartEvent, json);
        CompactionStartEvent start = (CompactionStartEvent) deserialized;
        assertEquals(AgentEventType.COMPACTION_START, start.getType());
        assertEquals(original.getId(), start.getId());
        assertEquals(original.getCreatedAt(), start.getCreatedAt());
        assertEquals(
                CompactionStartEvent.TriggerReason.MESSAGE_THRESHOLD, start.getTriggerReason());
        assertEquals(30, start.getThresholdValue());
        assertEquals(4200, start.getEstimatedTokens());
        assertEquals(31, start.getMessageCount());
    }

    @Test
    void endEventRoundTripsThroughAgentEvent() throws Exception {
        CompactionEndEvent original =
                new CompactionEndEvent(CompactionEndEvent.Outcome.COMPACTED, 31, 12, 4200, 900);

        String json = mapper.writeValueAsString(original);
        assertTrue(json.contains("\"type\":\"COMPACTION_END\""), json);

        AgentEvent deserialized = mapper.readValue(json, AgentEvent.class);
        assertTrue(deserialized instanceof CompactionEndEvent, json);
        CompactionEndEvent end = (CompactionEndEvent) deserialized;
        assertEquals(AgentEventType.COMPACTION_END, end.getType());
        assertEquals(original.getId(), end.getId());
        assertEquals(original.getCreatedAt(), end.getCreatedAt());
        assertEquals(CompactionEndEvent.Outcome.COMPACTED, end.getOutcome());
        assertEquals(31, end.getOriginalMessageCount());
        assertEquals(12, end.getCompactedMessageCount());
        assertEquals(4200, end.getBeforeTokens());
        assertEquals(900, end.getAfterTokens());
    }

    @Test
    void failedEndEventRoundTripsThroughAgentEvent() throws Exception {
        CompactionEndEvent original =
                new CompactionEndEvent(CompactionEndEvent.Outcome.FAILED, 31, 31, 4200, 4200);

        AgentEvent deserialized =
                mapper.readValue(mapper.writeValueAsString(original), AgentEvent.class);
        assertTrue(deserialized instanceof CompactionEndEvent);
        CompactionEndEvent end = (CompactionEndEvent) deserialized;
        assertEquals(CompactionEndEvent.Outcome.FAILED, end.getOutcome());
        assertEquals(end.getBeforeTokens(), end.getAfterTokens());
    }
}
