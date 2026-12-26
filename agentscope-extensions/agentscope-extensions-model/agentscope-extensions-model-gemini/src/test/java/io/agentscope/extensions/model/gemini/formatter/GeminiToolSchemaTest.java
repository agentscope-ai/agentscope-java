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
package io.agentscope.extensions.model.gemini.formatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.genai.types.GenerateContentConfig;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.ToolValidator;
import io.agentscope.core.util.JsonCodec;
import io.agentscope.core.util.JsonUtils;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GeminiToolSchemaTest {
    private static final JsonCodec JSON = JsonUtils.getJsonCodec();

    @Test
    void inlinesLocalReferencesAndMergesNestedConjunctions() {
        assertParameters(
                """
                {"type":"object","$defs":{"City":{"type":"object",
                  "properties":{"name":{"type":"string","minLength":1}},"required":["name"]}},
                 "properties":{"address":{"allOf":[{"$ref":"#/$defs/City"},
                    {"properties":{"name":{"minLength":2},"zip":{"type":"string"}},
                     "required":["name","zip"]}],"description":"Address"}}}
                """,
                """
                {"type":"object","properties":{"address":{"type":"object",
                  "properties":{"name":{"type":"string","minLength":2},"zip":{"type":"string"}},
                  "required":["name","zip"],"description":"Address"}}}
                """);
    }

    @Test
    void combinesRefSiblingsAndIntersectsEnumAndBounds() {
        assertParameters(
                """
                {"type":"object","definitions":{"Code":{"type":"string","enum":["uk","de"],
                "minLength":1,"maxLength":4}},"properties":{"code":{"$ref":"#/definitions/Code",
                "enum":["de","fr"],"minLength":2,"maxLength":3,"default":"de"}}}
                """,
                """
                {"type":"object","properties":{"code":{"type":"string","enum":["de"],
                "minLength":2,"maxLength":3,"default":"de"}}}
                """);
    }

    @Test
    void convertsDistinctAlternativesWithoutRelaxingRequiredOrType() {
        assertParameters(
                """
                {"type":"object","properties":{"value":{"oneOf":[{"type":"string"},{"type":"integer"}]},
                "other":{"type":"string","nullable":true},"flag":{"type":"boolean","nullable":false}},
                "required":["value","other"]}
                """,
                """
                {"type":"object","properties":{"value":{"anyOf":[{"type":"string"},{"type":"integer"}]},
                "other":{"type":"string"},"flag":{"type":"boolean"}},
                "required":["value","other"]}
                """);
    }

    @Test
    void nullableDoesNotWidenTypesAcrossReferenceBoundaries() {
        String schema =
                """
                {"type":"object","nullable":true,
                 "$defs":{"Nullable":{"type":"string","nullable":true},"Text":{"type":"string"}},
                 "properties":{"a":{"$ref":"#/$defs/Nullable","type":"string"},
                    "b":{"$ref":"#/$defs/Text","type":"string","nullable":true},
                    "c":{"type":"integer","minimum":0,"nullable":true},
                    "d":{"type":["string","null"],"nullable":true}},"required":["a","b","c","d"]}
                """;
        String expected =
                """
                {"type":"object","properties":{"a":{"type":"string"},"b":{"type":"string"},
                 "c":{"type":"integer","minimum":0},"d":{"type":["string","null"]}},
                 "required":["a","b","c","d"]}
                """;
        assertParameters(schema, expected);
        for (String json : List.of(schema, expected)) {
            Map<String, Object> parameters = JSON.fromJson(json, new TypeReference<>() {});
            assertNull(
                    ToolValidator.validateInput(
                            "{\"a\":\"x\",\"b\":\"y\",\"c\":1,\"d\":null}", parameters));
            assertNotNull(
                    ToolValidator.validateInput(
                            "{\"a\":\"x\",\"b\":\"y\",\"c\":null,\"d\":null}", parameters));
        }
    }

    @Test
    void preservesOtherDialectsAndOpaqueExtensionData() {
        for (String schema :
                List.of(
                        """
                        {"$schema":"http://json-schema.org/draft-07/schema#","type":"object",
                         "properties":{"v":{"$ref":"#/definitions/Text","minLength":3}},
                         "definitions":{"Text":{"type":"string","minLength":1}}}
                        """,
                        """
                        {"$schema":"https://json-schema.org/draft/2019-09/schema","type":"object",
                         "properties":{"v":{"type":"array","items":false,"prefixItems":[{"type":"integer"}]}}}
                        """,
                        """
                        {"type":"object","$defs":{"A":{"type":"string"}},
                         "x-form":{"$ref":"#/$defs/A","title":"metadata"}}
                        """)) {
            assertParameters(schema, schema);
        }
    }

    @Test
    void recognizesTaggedObjectAlternatives() {
        assertParameters(
                """
                {"type":"object","properties":{"action":{"oneOf":[
                  {"type":"object","properties":{"kind":{"const":"file"}},"required":["kind"]},
                  {"type":"object","properties":{"kind":{"enum":["dir"]}},"required":["kind"]}]}}}
                """,
                """
                {"type":"object","properties":{"action":{"anyOf":[
                  {"type":"object","properties":{"kind":{"const":"file"}},"required":["kind"]},
                  {"type":"object","properties":{"kind":{"enum":["dir"]}},"required":["kind"]}]}}}
                """);
    }

    @Test
    void doesNotIntroduceRootOrSiblingUnions() {
        String schema =
                """
                {"type":"object","oneOf":[{"type":"string"},{"type":"object"}],
                 "properties":{"action":{"allOf":[{"type":"object","properties":{"id":{"type":"integer"}}},
                    {"anyOf":[{"required":["id"]},{"required":["name"]}]}]}}}
                """;
        assertParameters(schema, schema);
    }

    @Test
    void convertsUniformTuplesWithoutRequiringAllPositionsOrDroppingLimits() {
        assertParameters(
                """
                {"type":"object","properties":{
                "point":{"type":"array","prefixItems":[{"type":"number"},{"type":"number"}],
                         "items":false,"minItems":1},
                "codes":{"type":"array","prefixItems":[{"type":"string"},{"type":"string"}],
                         "maxItems":1},
                "tags":{"type":"array","prefixItems":[{"type":"string"}],"items":{"type":"string"}}}}
                """,
                """
                {"type":"object","properties":{
                "point":{"type":"array","items":{"type":"number"},"minItems":1,"maxItems":2},
                "codes":{"type":"array","items":{"type":"string"},"maxItems":1},
                "tags":{"type":"array","items":{"type":"string"}}}}
                """);
    }

    @Test
    void doesNotRewriteLiteralValuesOrPropertyNames() {
        assertParameters(
                """
                {"type":"object","properties":{
                  "oneOf":{"type":"string","nullable":true},
                  "allOf":{"default":{"nullable":true,"type":"string","$ref":"#/$defs/M"}},
                  "const":{"const":{"oneOf":[{"type":"string"},{"type":"boolean"}]}},
                  "enum":{"enum":[{"type":"number","nullable":false}]}
                },"additionalProperties":false,"required":["oneOf","allOf"]}
                """,
                """
                {"type":"object","properties":{
                  "oneOf":{"type":"string"},
                  "allOf":{"default":{"nullable":true,"type":"string","$ref":"#/$defs/M"}},
                  "const":{"const":{"oneOf":[{"type":"string"},{"type":"boolean"}]}},
                  "enum":{"enum":[{"type":"number","nullable":false}]}
                },"additionalProperties":false,"required":["oneOf","allOf"]}
                """);
    }

    @Test
    void preservesConstraintsThatHaveNoLosslessSimplification() {
        String parameters =
                """
                {"type":"object","properties":{
                  "union":{"oneOf":[{"type":"number"},{"type":"integer"}]},
                  "both":{"oneOf":[{"type":"number"},{"type":"string"}],"anyOf":[{"type":"string"}]},
                  "mixed":{"type":"array","prefixItems":[{"type":"string"},{"type":"number"}],"items":false},
                  "tail":{"type":"array","prefixItems":[{"type":"integer"}]},
                  "conflict":{"allOf":[{"type":"integer"},{"type":"string"}]},
                  "closed":{"allOf":[{"properties":{"x":{}},"additionalProperties":false},
                                     {"properties":{"y":{}},"required":["y"]}]},
                  "disjoint":{"allOf":[{"enum":["a"]},{"enum":["b"]}]}
                }}
                """;
        assertParameters(parameters, parameters);
    }

    @Test
    void preservesRecursiveUnresolvedAndNamedResourcesAsNativeSchemas() {
        for (String schema :
                List.of(
                        """
                        {"type":"object","$defs":{"Node":{"type":"object","properties":{
                          "child":{"$ref":"#/$defs/Node"}}}},"properties":{"tree":{"$ref":"#/$defs/Node"}}}
                        """,
                        """
                        {"type":"object","$defs":{"Node":{"type":"string"}},
                         "properties":{"missing":{"$ref":"#/$defs/Unknown"}}}
                        """,
                        """
                        {"type":"object","$id":"urn:test","properties":{"code":{"$ref":"#code"}},
                         "$defs":{"Code":{"$anchor":"code","type":"string"}}}
                        """)) {
            assertParameters(schema, schema);
        }
    }

    @Test
    void normalizesInsideArraysAndMapsButPreservesAnUnrestrictedTail() {
        assertParameters(
                """
                {"type":"object","additionalProperties":{"type":"array","items":{
                     "type":"object","properties":{"id":{"type":"string","nullable":true}}}},
                 "properties":{"tail":{"type":"array","prefixItems":[{"type":"string"}],
                    "maxItems":9223372036854775808}}}
                """,
                """
                {"type":"object","additionalProperties":{"type":"array","items":{
                     "type":"object","properties":{"id":{"type":"string"}}}},
                 "properties":{"tail":{"type":"array","prefixItems":[{"type":"string"}],
                    "maxItems":9223372036854775808}}}
                """);
    }

    @Test
    void resolvesLocalPointersBeforeRewritingTheReferencedKeyword() {
        assertParameters(
                """
                {"type":"object","properties":{
                  "alias":{"$ref":"#/properties/choice/oneOf/0"},
                  "choice":{"oneOf":[{"type":"string"},{"type":"boolean"}]}}}
                """,
                """
                {"type":"object","properties":{
                  "alias":{"type":"string"},
                  "choice":{"anyOf":[{"type":"string"},{"type":"boolean"}]}}}
                """);
    }

    @Test
    void doesNotDropConstraintsInsideOtherJavaContainers() {
        Map<String, Object> reference = Map.of("$ref", "#/$defs/Value");
        for (Object field :
                List.of(
                        Map.of("oneOf", new Object[] {reference, Map.of("type", "integer")}),
                        JSON.fromJson("{\"$ref\":\"#/$defs/Value\"}", JsonNode.class),
                        Map.of(
                                "allOf",
                                List.of(
                                        Map.of("required", new String[] {"a"}),
                                        Map.of("required", List.of("b")))),
                        Map.of(
                                "allOf",
                                List.of(
                                        Map.of("enum", Set.of("x")),
                                        Map.of("enum", List.of("x", "y")))))) {
            Map<String, Object> parameters =
                    Map.of(
                            "type", "object",
                            "$defs", Map.of("Value", Map.of("type", "string")),
                            "properties", Map.of("a", reference, "b", field));
            assertEquals(parameters, declaration(parameters));
        }
    }

    @Test
    void preservesExplicitNullLiteralsInTheDeclaration() {
        String schema =
                """
                {"type":"object","$defs":{"Value":{"default":null,"const":null}},
                 "properties":{"x":{"$ref":"#/$defs/Value"},"y":{"enum":[null,{"key":null}]}}}
                """;
        Map<String, Object> parameters = JSON.fromJson(schema, new TypeReference<>() {});
        Object raw = declaration(parameters);
        // The SDK omits null-valued map entries in JSON, so inspect its declaration directly.
        assertEquals(
                JSON.fromJson(
                        """
                        {"type":"object","properties":{"x":{"default":null,"const":null},
                         "y":{"enum":[null,{"key":null}]}}}
                        """,
                        Object.class),
                raw);
    }

    private static Object declaration(Map<String, Object> parameters) {
        ToolSchema tool =
                ToolSchema.builder()
                        .name("test")
                        .description("test")
                        .parameters(parameters)
                        .build();
        return new GeminiToolsHelper()
                .convertToGeminiTool(List.of(tool))
                .functionDeclarations()
                .orElseThrow()
                .get(0)
                .parametersJsonSchema()
                .orElseThrow();
    }

    private static void assertParameters(String input, String expected) {
        Map<String, Object> parameters = JSON.fromJson(input, new TypeReference<>() {});
        ToolSchema tool =
                ToolSchema.builder()
                        .name("lookup")
                        .description("Look up a city")
                        .parameters(parameters)
                        .build();
        GenerateContentConfig.Builder config = GenerateContentConfig.builder();
        new GeminiChatFormatter().applyTools(config, List.of(tool));
        JsonNode declaration =
                JSON.fromJson(config.build().toJson(), JsonNode.class)
                        .at("/tools/0/functionDeclarations/0");
        assertEquals("lookup", declaration.path("name").asText());
        assertEquals(
                JSON.fromJson(expected, JsonNode.class), declaration.path("parametersJsonSchema"));
        assertEquals(JSON.fromJson(input, Object.class), tool.getParameters());
    }
}
