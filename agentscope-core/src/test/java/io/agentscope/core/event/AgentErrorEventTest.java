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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.tool.ToolSuspendException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link AgentErrorEvent} classification, redaction, and JSON round-trip. */
class AgentErrorEventTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Nested
    @DisplayName("JSON serialization")
    class JsonRoundTrip {

        @Test
        @DisplayName("serializes and deserializes through AgentEvent polymorphism")
        void roundTrip() throws Exception {
            AgentErrorEvent original =
                    new AgentErrorEvent(
                            "reply-1",
                            AgentErrorCode.MODEL_ERROR,
                            "provider unavailable",
                            "ModelException");

            String json = mapper.writeValueAsString(original);
            assertTrue(json.contains("\"type\":\"AGENT_ERROR\""));
            assertTrue(json.contains("\"code\":\"MODEL_ERROR\""));

            AgentEvent deserialized = mapper.readValue(json, AgentEvent.class);
            AgentErrorEvent back = assertInstanceOf(AgentErrorEvent.class, deserialized);
            assertEquals("reply-1", back.getReplyId());
            assertEquals(AgentErrorCode.MODEL_ERROR, back.getCode());
            assertEquals("provider unavailable", back.getMessage());
            assertEquals("ModelException", back.getCauseType());
            assertEquals(AgentEventType.AGENT_ERROR, back.getType());
        }

        @Test
        @DisplayName("deserializes and redacts secrets in message")
        void deserializesWithRedaction() throws Exception {
            String json =
                    "{"
                            + "\"type\":\"AGENT_ERROR\","
                            + "\"id\":\"evt-1\","
                            + "\"createdAt\":\"2026-01-01T00:00:00Z\","
                            + "\"replyId\":\"reply-1\","
                            + "\"code\":\"INTERNAL\","
                            + "\"message\":\"failed api_key=sk-live-secret123 Authorization:"
                            + " Bearer abc.def.ghi\","
                            + "\"causeType\":\"RuntimeException\""
                            + "}";

            AgentEvent deserialized = mapper.readValue(json, AgentEvent.class);
            AgentErrorEvent back = assertInstanceOf(AgentErrorEvent.class, deserialized);
            String message = back.getMessage();
            assertFalse(message.contains("sk-live-secret123"));
            assertFalse(message.contains("abc.def.ghi"));
            assertTrue(message.contains("[REDACTED]"));
        }
    }

    @Nested
    @DisplayName("from(Throwable) classification")
    class Classification {

        @Test
        void timeout() {
            AgentErrorEvent event =
                    AgentErrorEvent.from("r1", new TimeoutException("deadline exceeded"));
            assertEquals(AgentErrorCode.TIMEOUT, event.getCode());
            assertEquals("TimeoutException", event.getCauseType());
        }

        @Test
        void interrupted() {
            AgentErrorEvent event =
                    AgentErrorEvent.from(
                            "r1", new RuntimeException("wrap", new InterruptedException("stop")));
            assertEquals(AgentErrorCode.INTERRUPTED, event.getCode());
        }

        @Test
        void invalidInput() {
            AgentErrorEvent event =
                    AgentErrorEvent.from("r1", new IllegalArgumentException("bad arg"));
            assertEquals(AgentErrorCode.INVALID_INPUT, event.getCode());
        }

        @Test
        void modelError() {
            AgentErrorEvent event = AgentErrorEvent.from("r1", new ModelException("upstream 500"));
            assertEquals(AgentErrorCode.MODEL_ERROR, event.getCode());
        }

        @Test
        void toolError() {
            AgentErrorEvent event =
                    AgentErrorEvent.from("r1", new ToolSuspendException("suspended"));
            assertEquals(AgentErrorCode.TOOL_ERROR, event.getCode());
        }

        @Test
        void internalFallback() {
            AgentErrorEvent event = AgentErrorEvent.from(null, new RuntimeException("boom"));
            assertEquals(AgentErrorCode.INTERNAL, event.getCode());
            assertNull(event.getReplyId());
            assertEquals("RuntimeException", event.getCauseType());
        }
    }

    @Nested
    @DisplayName("message redaction")
    class Redaction {

        @Test
        @DisplayName("redacts api keys, bearer tokens, and authorization material")
        void redactsSecrets() {
            AgentErrorEvent event =
                    AgentErrorEvent.from(
                            "r1",
                            new RuntimeException(
                                    "auth failed api_key=sk-live-secret123 Authorization: Bearer"
                                            + " abc.def.ghi sk-abcdefghijklmnopqrstuv"));
            String message = event.getMessage();
            assertFalse(message.contains("sk-live-secret123"));
            assertFalse(message.contains("abc.def.ghi"));
            assertFalse(message.contains("sk-abcdefghijklmnopqrstuv"));
            assertTrue(message.contains("[REDACTED]"));
        }

        @Test
        @DisplayName("truncates overly long messages")
        void truncatesLongMessages() {
            String longMsg = "x".repeat(2000);
            AgentErrorEvent event = AgentErrorEvent.from("r1", new RuntimeException(longMsg));
            assertEquals(500, event.getMessage().length());
        }

        @Test
        @DisplayName("JsonCreator constructor redacts secrets")
        void jsonCreatorConstructorRedactsSecrets() {
            AgentErrorEvent event =
                    new AgentErrorEvent(
                            "evt-1",
                            "2026-01-01T00:00:00Z",
                            "r1",
                            AgentErrorCode.INTERNAL,
                            "leak Bearer abc.def.ghi and api_key=sk-live-secret123",
                            "RuntimeException");
            String message = event.getMessage();
            assertFalse(message.contains("abc.def.ghi"));
            assertFalse(message.contains("sk-live-secret123"));
            assertTrue(message.contains("[REDACTED]"));
        }

        @Test
        @DisplayName("public constructor redacts secrets")
        void publicConstructorRedactsSecrets() {
            AgentErrorEvent event =
                    new AgentErrorEvent(
                            "r1",
                            AgentErrorCode.INTERNAL,
                            "Authorization: Bearer abc.def.ghi",
                            "RuntimeException");
            assertFalse(event.getMessage().contains("abc.def.ghi"));
            assertTrue(event.getMessage().contains("[REDACTED]"));
        }
    }
}
