/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.chat.completions.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link ModelListResponse} and {@link ModelInfo}. */
@DisplayName("ModelListResponse Tests")
class ModelListResponseTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("Should serialize standard OpenAI models-list envelope")
    void shouldSerializeModelsListEnvelope() throws Exception {
        ModelListResponse response =
                new ModelListResponse(List.of(new ModelInfo("model-a"), new ModelInfo("model-b")));

        JsonNode json = objectMapper.readTree(objectMapper.writeValueAsString(response));

        assertEquals("list", json.get("object").asText());
        assertEquals(2, json.get("data").size());
        JsonNode first = json.get("data").get(0);
        assertEquals("model-a", first.get("id").asText());
        assertEquals("model", first.get("object").asText());
        assertEquals(ModelInfo.DEFAULT_CREATED, first.get("created").asLong());
        assertEquals("agentscope", first.get("owned_by").asText());
        assertFalse(first.has("ownedBy"));
        assertEquals("model-b", json.get("data").get(1).get("id").asText());
    }

    @Test
    @DisplayName("Should serialize an explicit empty data array")
    void shouldSerializeEmptyDataArray() throws Exception {
        ModelListResponse response = new ModelListResponse(List.of());

        JsonNode json = objectMapper.readTree(objectMapper.writeValueAsString(response));

        assertEquals("list", json.get("object").asText());
        assertEquals(0, json.get("data").size());
    }

    @Test
    @DisplayName("Should have stable defaults")
    void shouldHaveStableDefaults() {
        ModelInfo info = new ModelInfo();

        assertNull(info.getId());
        assertEquals("model", info.getObject());
        assertEquals(0L, info.getCreated());
        assertEquals("agentscope", info.getOwnedBy());
    }
}
