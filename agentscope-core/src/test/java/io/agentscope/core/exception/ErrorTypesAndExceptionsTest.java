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
package io.agentscope.core.exception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agentscope.core.util.JsonCodec;
import io.agentscope.core.util.JsonUtils;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ErrorTypesAndExceptionsTest {

    @Test
    void errorTypeContainsExactNineUpstreamValues() {
        assertEquals(9, ErrorType.values().length);
        assertEquals("authentication", ErrorType.AUTHENTICATION.getValue());
        assertEquals("permission", ErrorType.PERMISSION.getValue());
        assertEquals("rate_limit", ErrorType.RATE_LIMIT.getValue());
        assertEquals("invalid_request", ErrorType.INVALID_REQUEST.getValue());
        assertEquals("upstream", ErrorType.UPSTREAM.getValue());
        assertEquals("connection", ErrorType.CONNECTION.getValue());
        assertEquals("internal", ErrorType.INTERNAL.getValue());
        assertEquals("setup", ErrorType.SETUP.getValue());
        assertEquals("unknown", ErrorType.UNKNOWN.getValue());
    }

    @ParameterizedTest
    @EnumSource(ErrorType.class)
    void errorTypeRoundTripsThroughFromValueAndJson(ErrorType type) {
        JsonCodec codec = JsonUtils.getJsonCodec();

        assertEquals(type, ErrorType.fromValue(type.getValue()));
        assertEquals(type, ErrorType.fromValue(type.name()));
        assertEquals(type, ErrorType.fromValue(type.getValue().toUpperCase(Locale.ROOT)));

        String json = codec.toJson(type);
        assertEquals("\"" + type.getValue() + "\"", json);
        assertEquals(type, codec.fromJson(json, ErrorType.class));
    }

    @Test
    void errorTypeRejectsNullAndUnknownValues() {
        assertThrows(IllegalArgumentException.class, () -> ErrorType.fromValue(null));
        assertThrows(IllegalArgumentException.class, () -> ErrorType.fromValue("not_a_type"));
    }

    @Test
    void errorInfoDefaultsNullTypeToUnknownAndRejectsNullMessage() {
        ErrorInfo defaulted = new ErrorInfo(null, "Fallback message");
        assertEquals(ErrorType.UNKNOWN, defaulted.type());
        assertEquals("Fallback message", defaulted.message());

        assertThrows(NullPointerException.class, () -> new ErrorInfo(ErrorType.INTERNAL, null));
    }

    @Test
    void errorInfoRoundTripsThroughJacksonAndDefaultsOmittedType() {
        JsonCodec codec = JsonUtils.getJsonCodec();
        ErrorInfo original = new ErrorInfo(ErrorType.RATE_LIMIT, "Rate limit exceeded.");

        String json = codec.toJson(original);
        assertEquals("{\"type\":\"rate_limit\",\"message\":\"Rate limit exceeded.\"}", json);
        assertEquals(original, codec.fromJson(json, ErrorInfo.class));

        ErrorInfo withoutType = codec.fromJson("{\"message\":\"Missing type\"}", ErrorInfo.class);
        assertEquals(ErrorType.UNKNOWN, withoutType.type());
        assertEquals("Missing type", withoutType.message());

        ErrorInfo explicitNullType =
                codec.fromJson("{\"type\":null,\"message\":\"Explicit null\"}", ErrorInfo.class);
        assertEquals(ErrorType.UNKNOWN, explicitNullType.type());
        assertEquals("Explicit null", explicitNullType.message());
    }

    @Test
    void errorInfoSupportsJavaSerialization() throws Exception {
        ErrorInfo original = new ErrorInfo(ErrorType.UPSTREAM, "Upstream failed.");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(out)) {
            oos.writeObject(original);
        }
        try (ObjectInputStream ois =
                new ObjectInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            Object restored = ois.readObject();
            assertEquals(original, restored);
        }
    }

    @Test
    void audienceExceptionBaseConstructorsPreserveMessageAndCause() {
        IllegalStateException cause = new IllegalStateException("root cause");

        DeveloperOrientedException devMsg = new DeveloperOrientedException("dev error");
        assertInstanceOf(RuntimeException.class, devMsg);
        assertEquals("dev error", devMsg.getMessage());

        DeveloperOrientedException devMsgCause = new DeveloperOrientedException("dev wrap", cause);
        assertEquals("dev wrap", devMsgCause.getMessage());
        assertSame(cause, devMsgCause.getCause());

        DeveloperOrientedException devCause = new DeveloperOrientedException(cause);
        assertSame(cause, devCause.getCause());

        AgentOrientedException agentMsg = new AgentOrientedException("agent error");
        assertInstanceOf(RuntimeException.class, agentMsg);
        assertEquals("agent error", agentMsg.getMessage());

        AgentOrientedException agentMsgCause = new AgentOrientedException("agent wrap", cause);
        assertEquals("agent wrap", agentMsgCause.getMessage());
        assertSame(cause, agentMsgCause.getCause());

        AgentOrientedException agentCause = new AgentOrientedException(cause);
        assertSame(cause, agentCause.getCause());
    }
}
