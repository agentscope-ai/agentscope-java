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
package io.agentscope.durable.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableProtocol.Request;
import io.agentscope.durable.DurableTypes.SessionKey;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DurableHttpSubmitTest {
    @Test
    void submitHeaderAndBodyNormalizeToTheSameRequest() {
        var key = List.of("order-12345");
        var bodyOnly = parse(submitEnvelope("order-12345"), null);
        var withoutRequestId = submitEnvelope(null);
        assertEquals(bodyOnly, parse(withoutRequestId, key));
        assertFalse(withoutRequestId.path("payload").has("requestId"));
        assertEquals(bodyOnly, parse(submitEnvelope("order-12345"), key));
    }

    @Test
    void submitStillRequiresOneUnambiguousRequestId() {
        assertInvalid(submitEnvelope(null), null);
        assertInvalid(submitEnvelope(null), List.of());
        assertInvalid(submitEnvelope("body"), List.of("header"));
        assertInvalid(submitEnvelope("body"), List.of(" "));
        assertInvalid(submitEnvelope(null), Collections.singletonList(null));
        assertInvalid(submitEnvelope(null), List.of("first", "second"));
        assertInvalid(submitEnvelope(null), List.of("first, second"));

        var nullRequestId = (ObjectNode) submitEnvelope(null);
        ((ObjectNode) nullRequestId.get("payload")).putNull("requestId");
        assertInvalid(nullRequestId, List.of("order-12345"));
    }

    @Test
    void headerDoesNotChangeOtherOperations() {
        var payload =
                Map.of(
                        "session", new SessionKey("tenant", "session"),
                        "threadId", "main",
                        "turnId", "turn_123");
        var request = new Request(DurableHttp.VERSION, "getTurn", DurableJson.value(payload));
        assertEquals(request, parse(DurableJson.value(request), List.of("ignored")));
    }

    private static Request parse(JsonNode envelope, List<String> keys) {
        var normalized = DurableHttpApi.applyIdempotencyKey(envelope, keys);
        DurableProtocol.validateRequest(DurableProtocol.Endpoint.USER, normalized);
        return DurableJson.convert(normalized, Request.class);
    }

    private static void assertInvalid(JsonNode envelope, List<String> keys) {
        assertEquals(
                DurableException.Code.INVALID,
                assertThrows(DurableException.class, () -> parse(envelope, keys)).code());
    }

    private static JsonNode submitEnvelope(String requestId) {
        var payload = new HashMap<String, Object>();
        payload.put("session", new SessionKey("tenant", "session"));
        payload.put("threadId", "main");
        payload.put("input", Input.text("process order"));
        if (requestId != null) payload.put("requestId", requestId);
        return DurableJson.value(
                new Request(DurableHttp.VERSION, "submit", DurableJson.value(payload)));
    }
}
