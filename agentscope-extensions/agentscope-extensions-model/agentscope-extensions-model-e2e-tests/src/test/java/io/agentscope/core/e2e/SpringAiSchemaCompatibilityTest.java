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

package io.agentscope.core.e2e;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.util.JsonSchemaUtils;
import org.junit.jupiter.api.Test;
import org.springframework.ai.converter.BeanOutputConverter;

class SpringAiSchemaCompatibilityTest {

    @Test
    void bothFrameworksGenerateSchemasOnTheSameClasspath() {
        ObjectMapper mapper = new ObjectMapper();
        assertAll(
                "Schema generation with both frameworks on the classpath",
                () ->
                        assertBookSchema(
                                mapper.valueToTree(
                                        JsonSchemaUtils.generateSchemaFromClass(Book.class))),
                () ->
                        assertBookSchema(
                                mapper.readTree(
                                        new BeanOutputConverter<>(Book.class).getJsonSchema())));
    }

    private static void assertBookSchema(JsonNode schema) {
        assertEquals("object", schema.path("type").asText());
        assertEquals("string", schema.at("/properties/title/type").asText());
        assertEquals("integer", schema.at("/properties/pages/type").asText());
    }

    public record Book(String title, int pages) {}
}
