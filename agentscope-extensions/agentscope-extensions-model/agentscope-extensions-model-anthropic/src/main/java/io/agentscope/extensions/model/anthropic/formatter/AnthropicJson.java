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
package io.agentscope.extensions.model.anthropic.formatter;

import com.anthropic.core.JsonValue;
import com.anthropic.core.ObjectMappers;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.json.JsonMapper;

/** Preserves the previous SDK's JSON conversion for AgentScope request values. */
final class AnthropicJson {
    // SDK 3.10 started retaining null-valued map entries. Preserve the previous inclusion rule
    // at our conversion boundary, without changing explicit SDK JSON values or JSON trees.
    private static final JsonMapper MAPPER =
            ObjectMappers.jsonMapper()
                    .rebuild()
                    .defaultPropertyInclusion(
                            JsonInclude.Value.construct(
                                    JsonInclude.Include.NON_ABSENT, JsonInclude.Include.NON_ABSENT))
                    .build();

    private AnthropicJson() {}

    static JsonValue from(Object value) {
        if (value == null || value instanceof JsonValue) {
            return JsonValue.from(value);
        }
        return MAPPER.convertValue(value, JsonValue.class);
    }

    static JsonValue fromToolSchema(Object value) {
        return JsonValue.from(MAPPER.valueToTree(value));
    }
}
