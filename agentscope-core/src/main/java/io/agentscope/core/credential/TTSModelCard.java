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
package io.agentscope.core.credential;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/** Speech catalog metadata, independent of chat context limits. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TTSModelCard(
        String name,
        String label,
        String status,
        @JsonProperty("input_types") List<String> inputTypes,
        @JsonProperty("output_types") List<String> outputTypes,
        boolean realtime,
        @JsonProperty("voice_cloning") boolean voiceCloning,
        @JsonProperty("parameter_overrides") Map<String, Object> parameterOverrides,
        List<String> voices) {
    public TTSModelCard {
        inputTypes = inputTypes == null ? List.of() : List.copyOf(inputTypes);
        outputTypes = outputTypes == null ? List.of() : List.copyOf(outputTypes);
        parameterOverrides = parameterOverrides == null ? Map.of() : Map.copyOf(parameterOverrides);
        voices = voices == null ? List.of() : List.copyOf(voices);
    }

    /** Voice selection schema populated from provider presets. */
    public Map<String, Object> parameterSchema() {
        Map<String, Object> properties = new java.util.LinkedHashMap<>(parameterOverrides);
        if (!voices.isEmpty())
            properties.put(
                    "voice", Map.of("type", "string", "enum", voices, "default", voices.get(0)));
        return Map.of("type", "object", "properties", Map.copyOf(properties));
    }
}
