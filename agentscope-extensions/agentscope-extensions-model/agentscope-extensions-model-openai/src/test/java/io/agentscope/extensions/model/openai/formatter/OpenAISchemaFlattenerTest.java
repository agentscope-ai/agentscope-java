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
package io.agentscope.extensions.model.openai.formatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OpenAISchemaFlattenerTest {

    private static Map<String, Object> obj(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }

    private static Map<String, Object> addressSchema() {
        return obj(
                "$defs",
                obj(
                        "Address",
                        obj("type", "object", "properties", obj("city", obj("type", "string")))),
                "type",
                "object",
                "properties",
                obj("home", obj("$ref", "#/$defs/Address")));
    }

    @Test
    @DisplayName("null and schemas without definition blocks pass through unchanged")
    void noDefsUnchanged() {
        assertNull(OpenAISchemaFlattener.flatten(null));
        Map<String, Object> plain =
                obj("type", "object", "properties", obj("a", obj("type", "string")));
        assertSame(plain, OpenAISchemaFlattener.flatten(plain));
    }

    @Test
    @DisplayName("local $ref is inlined and $defs dropped")
    void inlinesRefAndDropsDefs() {
        Map<String, Object> flat = OpenAISchemaFlattener.flatten(addressSchema());
        assertFalse(flat.containsKey("$defs"));
        Map<?, ?> home = (Map<?, ?>) ((Map<?, ?>) flat.get("properties")).get("home");
        assertEquals("object", home.get("type"));
        assertEquals(obj("city", obj("type", "string")), home.get("properties"));
    }

    @Test
    @DisplayName("legacy definitions block resolves like $defs")
    void legacyDefinitions() {
        Map<String, Object> schema =
                obj(
                        "definitions",
                        obj("A", obj("type", "string")),
                        "properties",
                        obj("x", obj("$ref", "#/definitions/A")));
        Map<String, Object> flat = OpenAISchemaFlattener.flatten(schema);
        assertFalse(flat.containsKey("definitions"));
        assertEquals(obj("type", "string"), ((Map<?, ?>) flat.get("properties")).get("x"));
    }

    @Test
    @DisplayName("references inside definitions resolve transitively")
    void nestedRefs() {
        Map<String, Object> schema =
                obj(
                        "$defs",
                        obj(
                                "A", obj("$ref", "#/$defs/B"),
                                "B", obj("type", "integer")),
                        "properties",
                        obj("x", obj("$ref", "#/$defs/A")));
        Map<String, Object> flat = OpenAISchemaFlattener.flatten(schema);
        assertEquals(obj("type", "integer"), ((Map<?, ?>) flat.get("properties")).get("x"));
    }

    @Test
    @DisplayName("circular references degrade to a plain object schema")
    void circularRef() {
        Map<String, Object> schema =
                obj(
                        "$defs",
                        obj(
                                "Node",
                                obj(
                                        "type",
                                        "object",
                                        "properties",
                                        obj("next", obj("$ref", "#/$defs/Node")))),
                        "properties",
                        obj("root", obj("$ref", "#/$defs/Node")));
        Map<String, Object> flat = OpenAISchemaFlattener.flatten(schema);
        Map<?, ?> root = (Map<?, ?>) ((Map<?, ?>) flat.get("properties")).get("root");
        Map<?, ?> next = (Map<?, ?>) ((Map<?, ?>) root.get("properties")).get("next");
        assertEquals("object", next.get("type"));
        assertEquals("(circular: Node)", next.get("description"));
    }

    @Test
    @DisplayName("annotation siblings override the referenced target")
    void annotationSiblingWins() {
        Map<String, Object> schema =
                obj(
                        "$defs",
                        obj("A", obj("type", "string", "description", "orig")),
                        "properties",
                        obj("x", obj("$ref", "#/$defs/A", "description", "override")));
        Map<String, Object> flat = OpenAISchemaFlattener.flatten(schema);
        Map<?, ?> x = (Map<?, ?>) ((Map<?, ?>) flat.get("properties")).get("x");
        assertEquals("override", x.get("description"));
        assertEquals("string", x.get("type"));
    }

    @Test
    @DisplayName("conflicting constraints beside a $ref are preserved via allOf")
    void conflictingConstraintsUseAllOf() {
        Map<String, Object> schema =
                obj(
                        "$defs",
                        obj(
                                "A",
                                obj(
                                        "type",
                                        "object",
                                        "properties",
                                        obj("a", obj("type", "string")))),
                        "properties",
                        obj("x", obj("$ref", "#/$defs/A", "minProperties", 1)));
        Map<String, Object> flat = OpenAISchemaFlattener.flatten(schema);
        Map<?, ?> x = (Map<?, ?>) ((Map<?, ?>) flat.get("properties")).get("x");
        assertEquals(1, x.get("minProperties"));
        List<?> allOf = assertInstanceOf(List.class, x.get("allOf"));
        assertEquals(1, allOf.size());
        assertEquals("object", ((Map<?, ?>) allOf.get(0)).get("type"));
    }

    @Test
    @DisplayName("instance-valued keywords are kept verbatim, not schema-resolved")
    void instanceValuesVerbatim() {
        Map<String, Object> defaultValue = obj("$ref", "#/$defs/A");
        Map<String, Object> schema =
                obj(
                        "$defs",
                        obj("A", obj("type", "string")),
                        "default",
                        defaultValue,
                        "enum",
                        List.of(obj("$ref", "literal")),
                        "properties",
                        obj("x", obj("$ref", "#/$defs/A")));
        Map<String, Object> flat = OpenAISchemaFlattener.flatten(schema);
        assertSame(defaultValue, flat.get("default"));
        assertEquals(List.of(obj("$ref", "literal")), flat.get("enum"));
    }

    @Test
    @DisplayName("discriminator mapping into removed defs is dropped; other mappings kept")
    void discriminatorHandling() {
        Map<String, Object> defs = obj("A", obj("type", "object"));
        Map<String, Object> intoDefs =
                obj(
                        "$defs", defs,
                        "discriminator",
                                obj("propertyName", "kind", "mapping", obj("a", "#/$defs/A")),
                        "properties", obj("kind", obj("type", "string")));
        assertFalse(OpenAISchemaFlattener.flatten(intoDefs).containsKey("discriminator"));

        Map<String, Object> external =
                obj(
                        "$defs", defs,
                        "discriminator",
                                obj("propertyName", "kind", "mapping", obj("a", "https://x/A")),
                        "properties", obj("kind", obj("type", "string")));
        assertTrue(OpenAISchemaFlattener.flatten(external).containsKey("discriminator"));
    }

    @Test
    void preservesDefinitionsForDynamicAndRecursiveReferences() {
        for (String keyword : List.of("$dynamicRef", "$recursiveRef")) {
            Map<String, Object> schema = addressSchema();
            schema.put("allOf", List.of(obj(keyword, "#/$defs/Address")));
            assertSame(schema, OpenAISchemaFlattener.flatten(schema));
        }
    }

    @Test
    void propertyNamedDynamicRefDoesNotPreventInlining() {
        Map<String, Object> schema = addressSchema();
        schema.put("properties", obj("$dynamicRef", obj("$ref", "#/$defs/Address")));
        Map<String, Object> flattened = OpenAISchemaFlattener.flatten(schema);
        assertFalse(flattened.containsKey("$defs"));
        Map<?, ?> properties = assertInstanceOf(Map.class, flattened.get("properties"));
        assertEquals(
                obj("type", "object", "properties", obj("city", obj("type", "string"))),
                properties.get("$dynamicRef"));
    }

    @Test
    void rootIdPreservesAbsoluteAndFragmentReferences() {
        String id = "https://example.org/tool";
        for (String keyword : List.of("$defs", "definitions")) {
            String pointer = "#/" + keyword + "/City";
            Map<String, Object> schema =
                    obj(
                            "$id",
                            id,
                            "type",
                            "object",
                            keyword,
                            obj("City", obj("type", "string")),
                            "properties",
                            obj(
                                    "city", obj("$ref", id + pointer),
                                    "destination", obj("$ref", pointer)));
            assertSame(schema, OpenAISchemaFlattener.flatten(schema));
            OpenAIRequest request = new OpenAIRequest();
            ToolSchema tool =
                    ToolSchema.builder().name("lookup").description("d").parameters(schema).build();
            new OpenAIChatFormatter().applyTools(request, List.of(tool));
            Map<String, Object> sent = request.getTools().get(0).getFunction().getParameters();
            assertEquals(obj("City", obj("type", "string")), sent.get(keyword));
            assertEquals(schema, sent);
        }
    }

    @Test
    void relativeRootIdPreservesFragmentOnlySchema() {
        Map<String, Object> schema = addressSchema();
        schema.put("$id", "tools/lookup");
        assertSame(schema, OpenAISchemaFlattener.flatten(schema));
    }

    @Test
    @DisplayName("schemas with $id or anchors keep their definition blocks")
    void namedResourcesUntouched() {
        Map<String, Object> withId =
                obj(
                        "$defs", obj("A", obj("$id", "urn:a", "type", "string")),
                        "properties", obj("x", obj("$ref", "#/$defs/A")));
        assertSame(withId, OpenAISchemaFlattener.flatten(withId));

        Map<String, Object> withAnchor =
                obj(
                        "$defs", obj("A", obj("$anchor", "a", "type", "string")),
                        "properties", obj("x", obj("$ref", "#/$defs/A")));
        assertSame(withAnchor, OpenAISchemaFlattener.flatten(withAnchor));
    }

    @Test
    @DisplayName("unresolvable and external references are preserved")
    void unresolvableRefKept() {
        Map<String, Object> schema =
                obj(
                        "$defs",
                        obj("A", obj("type", "string")),
                        "properties",
                        obj(
                                "x", obj("$ref", "#/$defs/Missing"),
                                "y", obj("$ref", "https://example.com/s.json")));
        Map<String, Object> props =
                (Map<String, Object>) OpenAISchemaFlattener.flatten(schema).get("properties");
        assertEquals("#/$defs/Missing", ((Map<?, ?>) props.get("x")).get("$ref"));
        assertEquals("https://example.com/s.json", ((Map<?, ?>) props.get("y")).get("$ref"));
    }

    @Test
    @DisplayName("JSON Pointer escapes, percent encoding and array indices resolve")
    void pointerForms() {
        Map<String, Object> schema =
                obj(
                        "$defs",
                        obj(
                                "a/b", obj("type", "string"),
                                "m~n", obj("type", "integer"),
                                "a b", obj("type", "boolean")),
                        "anyOf",
                        List.of(obj("type", "string"), obj("type", "number")),
                        "properties",
                        obj(
                                "slash", obj("$ref", "#/$defs/a~1b"),
                                "tilde", obj("$ref", "#/$defs/m~0n"),
                                "space", obj("$ref", "#/$defs/a%20b"),
                                "branch", obj("$ref", "#/anyOf/1")));
        Map<?, ?> props = (Map<?, ?>) OpenAISchemaFlattener.flatten(schema).get("properties");
        assertEquals("string", ((Map<?, ?>) props.get("slash")).get("type"));
        assertEquals("integer", ((Map<?, ?>) props.get("tilde")).get("type"));
        assertEquals("boolean", ((Map<?, ?>) props.get("space")).get("type"));
        assertEquals("number", ((Map<?, ?>) props.get("branch")).get("type"));
    }

    @Test
    @DisplayName("boolean schemas survive: false kept, true target adds no constraints")
    void booleanSchemas() {
        Map<String, Object> schema =
                obj(
                        "$defs",
                        obj("T", true, "F", false),
                        "additionalProperties",
                        false,
                        "properties",
                        obj(
                                "t", obj("$ref", "#/$defs/T", "description", "d"),
                                "f", obj("$ref", "#/$defs/F")));
        Map<String, Object> flat = OpenAISchemaFlattener.flatten(schema);
        assertEquals(false, flat.get("additionalProperties"));
        Map<?, ?> props = (Map<?, ?>) flat.get("properties");
        assertEquals(obj("description", "d"), props.get("t"));
        assertEquals(false, props.get("f"));
    }

    @Test
    @DisplayName("dependentRequired property names are kept verbatim, even keyword-looking ones")
    void dependentRequiredVerbatim() {
        Map<String, Object> dependentRequired =
                obj(
                        "$defs", List.of("x"),
                        "$ref", List.of("x"),
                        "definitions", List.of("x"),
                        "$id", List.of("x"),
                        "normal", List.of("x"));
        Map<String, Object> schema =
                obj(
                        "$defs",
                        obj("A", obj("type", "string")),
                        "dependentRequired",
                        dependentRequired,
                        "properties",
                        obj("x", obj("$ref", "#/$defs/A")));
        Map<String, Object> flat = OpenAISchemaFlattener.flatten(schema);
        assertFalse(flat.containsKey("$defs"));
        assertSame(dependentRequired, flat.get("dependentRequired"));
    }

    @Test
    @DisplayName("user property names that look like keywords are not treated as keywords")
    void keywordLookingPropertyNames() {
        Map<String, Object> schema =
                obj(
                        "$defs",
                        obj("A", obj("type", "string")),
                        "properties",
                        obj(
                                "$ref", obj("type", "string"),
                                "$id", obj("$ref", "#/$defs/A"),
                                "$defs", obj("$ref", "#/$defs/A")));
        Map<?, ?> props = (Map<?, ?>) OpenAISchemaFlattener.flatten(schema).get("properties");
        assertEquals(obj("type", "string"), props.get("$ref"));
        assertEquals(obj("type", "string"), props.get("$defs"));
        assertEquals(obj("type", "string"), props.get("$id"));
    }

    @Test
    @DisplayName("applyTools sends flattened parameters")
    void applyToolsFlattens() {
        OpenAIRequest request = new OpenAIRequest();
        ToolSchema tool =
                ToolSchema.builder()
                        .name("lookup")
                        .description("d")
                        .parameters(addressSchema())
                        .build();
        new OpenAIChatFormatter().applyTools(request, List.of(tool));
        Map<String, Object> sent = request.getTools().get(0).getFunction().getParameters();
        assertFalse(sent.containsKey("$defs"));
        Map<?, ?> home = (Map<?, ?>) ((Map<?, ?>) sent.get("properties")).get("home");
        assertEquals("object", home.get("type"));
    }
}
