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

import com.fasterxml.jackson.core.type.TypeReference;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;

/**
 * Interface for JSON serialization and deserialization operations.
 *
 * <p>This interface provides a unified abstraction for JSON processing,
 * allowing users to replace the default Jackson-based implementation
 * with custom implementations if needed.
 *
 * <p>Usage:
 * <pre>{@code
 * // Get the codec instance
 * JsonCodec codec = JsonUtils.getJsonCodec();
 *
 * // Serialize object to JSON
 * String json = codec.toJson(myObject);
 *
 * // Deserialize JSON to object
 * MyClass obj = codec.fromJson(json, MyClass.class);
 *
 * // Deserialize with generic type
 * List<MyClass> list = codec.fromJson(json, new TypeReference<List<MyClass>>() {});
 * }</pre>
 *
 * @see JacksonJsonCodec
 * @see JsonUtils
 */
public interface JsonCodec {

    /**
     * Serialize an object to JSON string.
     *
     * @param obj the object to serialize
     * @return JSON string representation
     * @throws JsonException if serialization fails
     */
    String toJson(Object obj);

    /**
     * Serialize an object to pretty-printed JSON string.
     *
     * @param obj the object to serialize
     * @return pretty-printed JSON string representation
     * @throws JsonException if serialization fails
     */
    String toPrettyJson(Object obj);

    /**
     * Writes an object as UTF-8 JSON directly to the given stream, without closing the stream.
     *
     * <p>The caller owns the stream; implementations must leave it open. The default
     * implementation delegates to {@link #toJson(Object)} and encodes the result as UTF-8.
     * Implementations that can stream JSON without building the whole string should override
     * this method.
     *
     * @param out the output stream to write UTF-8 JSON to; never closed by this method
     * @param obj the object to serialize
     * @throws IOException if writing to the stream fails
     * @throws JsonException if serialization fails
     */
    default void writeTo(OutputStream out, Object obj) throws IOException {
        out.write(toJson(obj).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Deserialize a JSON string to an object of the specified type.
     *
     * @param json the JSON string to deserialize
     * @param type the target class type
     * @param <T> the type parameter
     * @return deserialized object
     * @throws JsonException if deserialization fails
     */
    <T> T fromJson(String json, Class<T> type);

    /**
     * Deserialize a JSON string to an object with generic type.
     *
     * <p>Use this method when deserializing to generic types like {@code List<MyClass>}.
     *
     * @param json the JSON string to deserialize
     * @param typeRef the type reference for generic types
     * @param <T> the type parameter
     * @return deserialized object
     * @throws JsonException if deserialization fails
     */
    <T> T fromJson(String json, TypeReference<T> typeRef);

    /**
     * Convert an object to another type.
     *
     * <p>This is useful for converting Map to typed objects or vice versa.
     *
     * @param from the source object
     * @param toType the target class type
     * @param <T> the type parameter
     * @return converted object
     * @throws JsonException if conversion fails
     */
    <T> T convertValue(Object from, Class<T> toType);

    /**
     * Convert an object to another generic type.
     *
     * @param from the source object
     * @param toTypeRef the type reference for generic types
     * @param <T> the type parameter
     * @return converted object
     * @throws JsonException if conversion fails
     */
    <T> T convertValue(Object from, TypeReference<T> toTypeRef);

    /**
     * Convert an object to another type using Java reflection Type.
     *
     * <p>This method preserves generic type information from parameterized types
     * such as {@code List<MyClass>} or {@code Map<String, MyClass>}.
     *
     * <p>Example usage:
     * <pre>{@code
     * // For a method parameter declared as List<OrderItem>
     * Type paramType = parameter.getParameterizedType();
     * List<OrderItem> items = (List<OrderItem>) codec.convertValue(value, paramType);
     * }</pre>
     *
     * @param from the source object
     * @param toType the target type (can be Class, ParameterizedType, etc.)
     * @return converted object
     * @throws JsonException if conversion fails
     */
    Object convertValue(Object from, Type toType);
}
