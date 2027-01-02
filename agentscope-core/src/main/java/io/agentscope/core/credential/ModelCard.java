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

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Metadata for one candidate chat model. Only the original three fields are serialized for
 * legacy cards. Catalog files may also use {@code name} and {@code parameter_overrides}.
 * Parameter metadata is descriptive; it does not change the options used to create a model.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ModelCard(
        @JsonProperty("model_name") @JsonAlias("name") String modelName,
        @JsonProperty("display_name") String displayName,
        @JsonProperty("context_size") Integer contextSize,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("label") String label,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("status") Status status,
        @JsonInclude(JsonInclude.Include.NON_NULL)
                @JsonProperty("deprecated_at")
                @JsonFormat(shape = JsonFormat.Shape.STRING)
                LocalDateTime deprecatedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL)
                @JsonProperty("release_date")
                @JsonFormat(shape = JsonFormat.Shape.STRING)
                LocalDate releaseDate,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("input_types")
                List<String> inputTypes,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("output_types")
                List<String> outputTypes,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("output_size") Integer outputSize,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("parameter_schema")
                Map<String, Object> parameterSchema,
        @JsonInclude(JsonInclude.Include.NON_NULL)
                @JsonProperty("parameters_overrides")
                @JsonAlias("parameter_overrides")
                Map<String, Object> parametersOverrides) {

    /** Lifecycle declared by the provider. */
    public enum Status {
        @JsonProperty("active")
        ACTIVE,
        @JsonProperty("deprecated")
        DEPRECATED,
        @JsonProperty("sunset")
        SUNSET
    }

    /** Retains the original constructor for callers without catalog metadata. */
    public ModelCard(String modelName, String displayName, Integer contextSize) {
        this(
                modelName,
                displayName,
                contextSize,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    @JsonCreator
    public ModelCard {
        if (displayName == null) {
            displayName = label;
        }
        inputTypes = inputTypes == null ? null : List.copyOf(inputTypes);
        outputTypes = outputTypes == null ? null : List.copyOf(outputTypes);
        parameterSchema = copy(parameterSchema);
        parametersOverrides = copy(parametersOverrides);
    }

    private static Map<String, Object> copy(Map<String, Object> values) {
        // Null overrides are meaningful: they denote a removed parameter.
        return values == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }
}
