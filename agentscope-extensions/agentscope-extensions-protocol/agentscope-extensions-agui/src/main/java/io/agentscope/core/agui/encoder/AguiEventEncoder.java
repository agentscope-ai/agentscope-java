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
package io.agentscope.core.agui.encoder;

import io.agentscope.core.agui.AguiException;
import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.core.util.JsonException;
import io.agentscope.core.util.JsonUtils;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Encoder for AG-UI events to Server-Sent Events (SSE) format.
 *
 * <p>This encoder serializes AG-UI events to the SSE wire format:
 * <pre>
 * data: {"type":"EVENT_TYPE",...}\n\n
 * </pre>
 *
 * <p>The encoder is thread-safe and can be shared across multiple requests.
 */
public class AguiEventEncoder {

    private static final String SSE_JSON_LEADING_SPACE = " ";

    /**
     * Creates a new AguiEventEncoder.
     */
    public AguiEventEncoder() {}

    /**
     * Encode an AG-UI event to SSE format.
     *
     * <p>The output format is:
     * <pre>
     * data: {"type":"EVENT_TYPE",...}\n\n
     * </pre>
     *
     * @param event The event to encode
     * @return The SSE-formatted string
     * @throws AguiException.EncodingException if the event cannot be serialized
     */
    public String encode(AguiEvent event) {
        try {
            String json = JsonUtils.getJsonCodec().toJson(event);
            return "data: " + json + "\n\n";
        } catch (JsonException e) {
            throw new AguiException.EncodingException("Failed to encode AG-UI event", e);
        }
    }

    /**
     * Encode an AG-UI event to JSON string only (without SSE wrapper).
     *
     * <p>Note: The returned string has a leading space to ensure compatibility
     * with AG-UI client libraries that expect SSE format "data: {...}" (with space).
     * Spring WebFlux generates "data:" prefix, so the leading space produces
     * the expected "data: {...}" format.
     *
     * @param event The event to encode
     * @return The JSON string with leading space for SSE compatibility
     * @throws AguiException.EncodingException if the event cannot be serialized
     */
    public String encodeToJson(AguiEvent event) {
        try {
            // Add leading space for SSE compatibility: "data:" + " {...}" = "data: {...}"
            return SSE_JSON_LEADING_SPACE + JsonUtils.getJsonCodec().toJson(event);
        } catch (JsonException e) {
            throw new AguiException.EncodingException("Failed to encode AG-UI event to JSON", e);
        }
    }

    /**
     * Stream an AG-UI event as JSON with the same leading-space wire format as {@link
     * #encodeToJson(AguiEvent)}, without materializing the JSON string or a UTF-8 byte array.
     *
     * <p>The caller owns {@code out}; it is never closed even if the installed codec closes the
     * stream it receives. A serialization failure may leave the leading space or a partial JSON
     * prefix in the stream.
     *
     * @param out the output stream to write UTF-8 JSON to; never closed by this method
     * @param event The event to encode
     * @throws IOException if writing to the stream fails
     * @throws AguiException.EncodingException if the event cannot be serialized
     */
    public void writeTo(OutputStream out, AguiEvent event) throws IOException {
        OutputStream target = new NonClosingOutputStream(out);
        try {
            target.write(SSE_JSON_LEADING_SPACE.charAt(0));
            JsonUtils.getJsonCodec().writeTo(target, event);
        } catch (JsonException e) {
            throw new AguiException.EncodingException("Failed to encode AG-UI event to JSON", e);
        }
    }

    /** Keeps the caller-owned stream open when a custom codec closes its output stream. */
    private static final class NonClosingOutputStream extends FilterOutputStream {

        private NonClosingOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            out.write(bytes, offset, length);
        }

        @Override
        public void close() throws IOException {
            flush();
        }
    }

    /**
     * Encode a comment in SSE format.
     *
     * <p>Comments can be used as keep-alive signals:
     * <pre>
     * : comment text\n\n
     * </pre>
     *
     * @param comment The comment text
     * @return The SSE-formatted comment
     */
    public String encodeComment(String comment) {
        return ": " + comment + "\n\n";
    }

    /**
     * Generate a keep-alive comment.
     *
     * @return An SSE keep-alive comment
     */
    public String keepAlive() {
        return ": keep-alive\n\n";
    }
}
