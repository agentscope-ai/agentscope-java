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

package io.agentscope.core.util;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Jackson-based implementation of {@link JsonCodec}.
 *
 * <p>This is the default implementation used by {@link JsonUtils}. It uses
 * Jackson's ObjectMapper with the following configuration:
 * <ul>
 *   <li>{@code FAIL_ON_UNKNOWN_PROPERTIES = false} - allows unknown fields in JSON</li>
 *   <li>{@code StreamReadConstraints.maxStringLength = Integer.MAX_VALUE} - reads back any
 *       string value {@link #toJson} can emit; the other read constraints keep their
 *       Jackson defaults</li>
 * </ul>
 *
 * <p>Users can access the underlying ObjectMapper via {@link #getObjectMapper()}
 * for advanced operations not covered by the JsonCodec interface.
 *
 * @see JsonCodec
 * @see JsonUtils
 */
public class JacksonJsonCodec implements JsonCodec {

    private static final Logger log = LoggerFactory.getLogger(JacksonJsonCodec.class);

    private final ObjectMapper objectMapper;

    /**
     * Creates a new JacksonJsonCodec with default ObjectMapper configuration.
     */
    public JacksonJsonCodec() {
        this.objectMapper = createDefaultObjectMapper();
    }

    /**
     * Creates a new JacksonJsonCodec with a custom ObjectMapper.
     *
     * @param objectMapper the ObjectMapper to use
     */
    public JacksonJsonCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Creates the default ObjectMapper with standard configuration.
     *
     * @return configured ObjectMapper
     */
    private static ObjectMapper createDefaultObjectMapper() {
        // toJson puts no cap on string values, yet Jackson's default read constraints reject
        // any single string above 20,000,000 characters. Every AgentStateStore persists
        // through this codec and inline Base64 media routinely exceeds that, so the default
        // turned a successful save into a state that could never be loaded again (#3465).
        // The reader must accept whatever the writer emitted; nesting depth, number and name
        // length keep their defaults.
        JsonFactory factory =
                JsonFactory.builder()
                        .streamReadConstraints(
                                StreamReadConstraints.builder()
                                        .maxStringLength(Integer.MAX_VALUE)
                                        .build())
                        .build();
        ObjectMapper mapper = new ObjectMapper(factory);
        mapper.registerModule(new JavaTimeModule());
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        return mapper;
    }

    /**
     * Get the underlying ObjectMapper for advanced operations.
     *
     * @return the ObjectMapper instance
     */
    public ObjectMapper getObjectMapper() {
        return objectMapper;
    }

    @Override
    public String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize object to JSON: {}", e.getMessage(), e);
            throw new JsonException("Failed to serialize object to JSON", e);
        }
    }

    @Override
    public String toPrettyJson(Object obj) {
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize object to pretty JSON: {}", e.getMessage(), e);
            throw new JsonException("Failed to serialize object to pretty JSON", e);
        }
    }

    @Override
    public void writeTo(OutputStream out, Object obj) throws IOException {
        try {
            // Per-call writer options: leave the caller-owned stream open, and emit supplementary
            // characters as raw UTF-8 so the bytes match toJson(obj).getBytes(UTF_8) (the
            // streaming generator escapes surrogate pairs by default). The shared ObjectMapper
            // configuration itself is left untouched.
            objectMapper
                    .writer()
                    .without(JsonGenerator.Feature.AUTO_CLOSE_TARGET)
                    .with(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
                    .writeValue(out, obj);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize object to JSON: {}", e.getMessage(), e);
            throw new JsonException("Failed to serialize object to JSON", e);
        }
    }

    @Override
    public <T> T fromJson(String json, Class<T> type) {
        try {
            return objectMapper
                    .readerFor(type)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(json);
        } catch (JsonProcessingException e) {
            throw new JsonException("Failed to deserialize JSON to " + type.getName(), e);
        }
    }

    @Override
    public <T> T fromJson(String json, TypeReference<T> typeRef) {
        try {
            return objectMapper
                    .readerFor(typeRef)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(json);
        } catch (JsonProcessingException e) {
            throw new JsonException("Failed to deserialize JSON", e);
        }
    }

    @Override
    public <T> T convertValue(Object from, Class<T> toType) {
        try {
            return objectMapper.convertValue(from, toType);
        } catch (IllegalArgumentException e) {
            throw new JsonException("Failed to convert value to " + toType.getName(), e);
        }
    }

    @Override
    public <T> T convertValue(Object from, TypeReference<T> toTypeRef) {
        try {
            return objectMapper.convertValue(from, toTypeRef);
        } catch (IllegalArgumentException e) {
            throw new JsonException("Failed to convert value", e);
        }
    }

    @Override
    public Object convertValue(Object from, Type toType) {
        try {
            JavaType javaType = objectMapper.getTypeFactory().constructType(toType);
            return objectMapper.convertValue(from, javaType);
        } catch (IllegalArgumentException e) {
            throw new JsonException("Failed to convert value to " + toType.getTypeName(), e);
        }
    }
}
