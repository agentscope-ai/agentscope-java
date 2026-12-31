/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.spring.boot.agui.mvc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.core.agui.encoder.AguiEventEncoder;
import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.core.util.JsonCodec;
import io.agentscope.core.util.JsonException;
import io.agentscope.core.util.JsonUtils;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpOutputMessage;
import org.springframework.http.MediaType;

class RawSseJsonHttpMessageConverterTest {

    private final RawSseJsonHttpMessageConverter converter = new RawSseJsonHttpMessageConverter();

    @AfterEach
    void resetCodec() {
        JsonUtils.resetToDefault();
    }

    @Test
    void writesLeadingSpaceAndUtf8JsonWithoutClosingResponse() throws Exception {
        AguiEvent event =
                new AguiEvent.ToolCallResult(
                        "thread-1", "run-1", "call-1", "中文 🚀 \"quoted\"\nline", "tool", null);
        RecordingOutputMessage message = new RecordingOutputMessage();

        assertTrue(converter.canWrite(RawSseJson.class, MediaType.APPLICATION_JSON));
        assertFalse(converter.canWrite(AguiEvent.ToolCallResult.class, MediaType.APPLICATION_JSON));
        converter.write(new RawSseJson(event), MediaType.APPLICATION_JSON, message);

        assertArrayEquals(
                new AguiEventEncoder().encodeToJson(event).getBytes(StandardCharsets.UTF_8),
                message.body.toByteArray());
        assertFalse(message.closed, "the response stream must stay open for later SSE frames");
    }

    @Test
    void markerFailsFastWhenGenericJsonConversionIsAttempted() {
        AguiEvent event = new AguiEvent.RunFinished("thread-1", "run-1");

        assertThrows(
                JsonException.class, () -> JsonUtils.getJsonCodec().toJson(new RawSseJson(event)));
        assertThrows(UnsupportedOperationException.class, () -> new RawSseJson(event).getEvent());
    }

    @Test
    void delegatesToCustomCodecAndKeepsResponseOpenWhenCodecClosesItsStream() throws Exception {
        JsonCodec codec = mock(JsonCodec.class);
        doAnswer(
                        invocation -> {
                            OutputStream out = invocation.getArgument(0);
                            out.write("{\"custom\":true}".getBytes(StandardCharsets.UTF_8));
                            out.close();
                            return null;
                        })
                .when(codec)
                .writeTo(any(), any());
        JsonUtils.setJsonCodec(codec);
        RecordingOutputMessage message = new RecordingOutputMessage();
        AguiEvent event = new AguiEvent.RunFinished("thread-1", "run-1");

        converter.write(new RawSseJson(event), MediaType.APPLICATION_JSON, message);

        verify(codec).writeTo(any(), any());
        assertEquals(" {\"custom\":true}", message.body.toString(StandardCharsets.UTF_8));
        assertFalse(message.closed, "a custom codec must not close the response stream");
    }

    @Test
    void defaultWriteToFallsBackToToJsonUtf8() throws Exception {
        JsonCodec codec = new ToJsonOnlyCodec("{\"fallback\":\"中文\"}");
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        codec.writeTo(out, new Object());

        assertArrayEquals(
                "{\"fallback\":\"中文\"}".getBytes(StandardCharsets.UTF_8), out.toByteArray());
    }

    private static final class ToJsonOnlyCodec implements JsonCodec {

        private final String json;

        private ToJsonOnlyCodec(String json) {
            this.json = json;
        }

        @Override
        public String toJson(Object obj) {
            return json;
        }

        @Override
        public String toPrettyJson(Object obj) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T fromJson(String json, Class<T> type) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T fromJson(String json, TypeReference<T> typeRef) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T convertValue(Object from, Class<T> toType) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T convertValue(Object from, TypeReference<T> toTypeRef) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Object convertValue(Object from, Type toType) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class RecordingOutputMessage implements HttpOutputMessage {

        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final HttpHeaders headers = new HttpHeaders();
        private boolean closed;

        @Override
        public OutputStream getBody() {
            return new OutputStream() {
                @Override
                public void write(int b) {
                    body.write(b);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) {
                    body.write(bytes, offset, length);
                }

                @Override
                public void close() throws IOException {
                    closed = true;
                }
            };
        }

        @Override
        public HttpHeaders getHeaders() {
            return headers;
        }
    }
}
