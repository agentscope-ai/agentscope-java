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
package io.agentscope.core.sop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.util.JsonCodec;
import io.agentscope.core.util.JsonException;
import io.agentscope.core.util.JsonSchemaUtils;
import io.agentscope.core.util.JsonUtils;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SopSchemaTest {

    private final JsonCodec codec = JsonUtils.getJsonCodec();

    @Test
    void executorSchemaRequiresTheHandoverText() {
        var schema = JsonSchemaUtils.generateSchemaFromClass(Handover.class);
        assertEquals(List.of("handover"), schema.get("required"));
        JsonNode properties = codec.convertValue(schema.get("properties"), JsonNode.class);
        assertEquals(1, properties.size());
        assertEquals("string", properties.at("/handover/type").asText());
        assertFalse(properties.at("/handover/description").asText().isBlank());
    }

    @Test
    void verifierSchemaRequiresOnlyTheDecision() {
        var schema = JsonSchemaUtils.generateSchemaFromClass(Verdict.class);
        assertEquals(List.of("passed"), schema.get("required"));
        JsonNode properties = codec.convertValue(schema.get("properties"), JsonNode.class);
        assertEquals(2, properties.size());
        assertEquals("boolean", properties.at("/passed/type").asText());
        assertEquals("string", properties.at("/message/type").asText());
        assertFalse(properties.at("/passed/description").asText().isBlank());
        assertFalse(properties.at("/message/description").asText().isBlank());
    }

    @Test
    void preservesTheHandoverAndRefusalAndDefaultsAnOmittedMessage() {
        assertEquals(
                new Handover("Draft"), codec.fromJson("{\"handover\":\"Draft\"}", Handover.class));
        Verdict accepted = codec.convertValue(Map.of("passed", true), Verdict.class);
        assertEquals(new Verdict(true), accepted);
        assertEquals("", accepted.message());
        Verdict rejected = new Verdict(false, "Add a chart");
        assertEquals(rejected, codec.fromJson(codec.toJson(rejected), Verdict.class));
    }

    @Test
    void missingOrNullValuesCannotBecomeEmptyWorkOrARefusal() {
        assertThrows(JsonException.class, () -> codec.fromJson("{}", Handover.class));
        assertThrows(
                JsonException.class, () -> codec.fromJson("{\"handover\":null}", Handover.class));
        assertThrows(JsonException.class, () -> codec.fromJson("{}", Verdict.class));
        assertThrows(JsonException.class, () -> codec.fromJson("{\"passed\":null}", Verdict.class));
    }
}
