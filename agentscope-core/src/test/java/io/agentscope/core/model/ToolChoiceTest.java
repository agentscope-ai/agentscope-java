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

package io.agentscope.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Tests for ToolChoice sealed interface and its implementations. */
class ToolChoiceTest {

    @Test
    void testAutoCreation() {
        ToolChoice.Auto auto = new ToolChoice.Auto();
        assertNotNull(auto);
        assertTrue(auto instanceof ToolChoice);
    }

    @Test
    void testNoneCreation() {
        ToolChoice.None none = new ToolChoice.None();
        assertNotNull(none);
        assertTrue(none instanceof ToolChoice);
    }

    @Test
    void testRequiredCreation() {
        ToolChoice.Required required = new ToolChoice.Required();
        assertNotNull(required);
        assertTrue(required instanceof ToolChoice);
    }

    @Test
    void testSpecificCreationWithValidToolName() {
        ToolChoice.Specific specific = new ToolChoice.Specific("my_tool");
        assertNotNull(specific);
        assertTrue(specific instanceof ToolChoice);
        assertEquals("my_tool", specific.toolName());
    }

    @Test
    void testSpecificCreationWithNullToolNameThrowsException() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new ToolChoice.Specific(null),
                "Tool name must not be null or empty");
    }

    @Test
    void testSpecificCreationWithEmptyToolNameThrowsException() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new ToolChoice.Specific(""),
                "Tool name must not be null or empty");
    }

    @Test
    void testSpecificCreationWithWhitespaceToolNameThrowsException() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new ToolChoice.Specific("   "),
                "Tool name must not be null or empty");
    }

    @Test
    void testAutoEquality() {
        ToolChoice.Auto auto1 = new ToolChoice.Auto();
        ToolChoice.Auto auto2 = new ToolChoice.Auto();
        assertEquals(auto1, auto2);
        assertEquals(auto1.hashCode(), auto2.hashCode());
    }

    @Test
    void testNoneEquality() {
        ToolChoice.None none1 = new ToolChoice.None();
        ToolChoice.None none2 = new ToolChoice.None();
        assertEquals(none1, none2);
        assertEquals(none1.hashCode(), none2.hashCode());
    }

    @Test
    void testRequiredEquality() {
        ToolChoice.Required required1 = new ToolChoice.Required();
        ToolChoice.Required required2 = new ToolChoice.Required();
        assertEquals(required1, required2);
        assertEquals(required1.hashCode(), required2.hashCode());
    }

    @Test
    void testSpecificEquality() {
        ToolChoice.Specific specific1 = new ToolChoice.Specific("tool1");
        ToolChoice.Specific specific2 = new ToolChoice.Specific("tool1");
        ToolChoice.Specific specific3 = new ToolChoice.Specific("tool2");

        assertEquals(specific1, specific2);
        assertEquals(specific1.hashCode(), specific2.hashCode());
        assertNotEquals(specific1, specific3);
    }

    @Test
    void testDifferentTypesNotEqual() {
        ToolChoice.Auto auto = new ToolChoice.Auto();
        ToolChoice.None none = new ToolChoice.None();
        ToolChoice.Required required = new ToolChoice.Required();
        ToolChoice.Specific specific = new ToolChoice.Specific("tool");

        assertNotEquals(auto, none);
        assertNotEquals(auto, required);
        assertNotEquals(auto, specific);
        assertNotEquals(none, required);
        assertNotEquals(none, specific);
        assertNotEquals(required, specific);
    }

    @Test
    void testInstanceOfChecks() {
        ToolChoice auto = new ToolChoice.Auto();
        ToolChoice none = new ToolChoice.None();
        ToolChoice required = new ToolChoice.Required();
        ToolChoice specific = new ToolChoice.Specific("tool");

        assertTrue(auto instanceof ToolChoice.Auto);
        assertFalse(auto instanceof ToolChoice.None);
        assertFalse(auto instanceof ToolChoice.Required);
        assertFalse(auto instanceof ToolChoice.Specific);

        assertTrue(none instanceof ToolChoice.None);
        assertTrue(required instanceof ToolChoice.Required);
        assertTrue(specific instanceof ToolChoice.Specific);
    }

    @Test
    void testSpecificToolNameAccessor() {
        ToolChoice.Specific specific = new ToolChoice.Specific("generate_response");
        assertEquals("generate_response", specific.toolName());
    }

    @Test
    void preservesSealedSubtypesAndLegacyJsonShape() {
        assertEquals(4, ToolChoice.class.getPermittedSubclasses().length);
        assertTrue(new ToolChoice.Auto().allowedTools().isEmpty());
        assertTrue(new ToolChoice.None().allowedTools().isEmpty());
        assertTrue(new ToolChoice.Required().allowedTools().isEmpty());
        assertTrue(new ToolChoice.Specific("weather").allowedTools().isEmpty());

        var codec = JsonUtils.getJsonCodec();
        assertEquals("{}", codec.toJson(new ToolChoice.Auto()));
        assertEquals("{}", codec.toJson(new ToolChoice.None()));
        assertEquals("{}", codec.toJson(new ToolChoice.Required()));
        assertEquals(
                "{\"toolName\":\"weather\"}", codec.toJson(new ToolChoice.Specific("weather")));
        assertEquals(
                "{\"allowedTools\":[\"weather\"]}",
                codec.toJson(new ToolChoice.Auto(List.of("weather"))));

        // Legacy and subset JSON shapes must deserialize cleanly.
        assertEquals(new ToolChoice.Auto(), codec.fromJson("{}", ToolChoice.Auto.class));
        assertEquals(new ToolChoice.None(), codec.fromJson("{}", ToolChoice.None.class));
        assertEquals(new ToolChoice.Required(), codec.fromJson("{}", ToolChoice.Required.class));
        assertEquals(
                new ToolChoice.Auto(),
                codec.fromJson("{\"allowedTools\":null}", ToolChoice.Auto.class));
        assertEquals(
                new ToolChoice.Auto(List.of("weather")),
                codec.fromJson("{\"allowedTools\":[\"weather\"]}", ToolChoice.Auto.class));
        assertEquals(
                new ToolChoice.Specific("weather"),
                codec.fromJson("{\"toolName\":\"weather\"}", ToolChoice.Specific.class));
        assertEquals(
                new ToolChoice.Specific("weather", List.of("weather")),
                codec.fromJson(
                        "{\"toolName\":\"weather\",\"allowedTools\":[\"weather\"]}",
                        ToolChoice.Specific.class));
    }

    @Test
    void allowedToolsIsImmutableDeduplicatedAndPreservesOrder() {
        var names = new ArrayList<>(List.of("b", "a", "b"));
        var auto = new ToolChoice.Auto(names);
        names.clear();
        assertEquals(List.of("b", "a"), auto.allowedTools());
        assertThrows(UnsupportedOperationException.class, () -> auto.allowedTools().clear());
        assertEquals(new ToolChoice.Auto(), new ToolChoice.Auto(null));
        assertEquals(new ToolChoice.Auto(), new ToolChoice.Auto(List.of()));
        assertEquals(new ToolChoice.Required(), new ToolChoice.Required(null));
        assertEquals(new ToolChoice.None(), new ToolChoice.None(null));
        assertEquals(new ToolChoice.Specific("a"), new ToolChoice.Specific("a", null));
    }

    @Test
    void rejectsNullOrBlankAllowedToolNames() {
        assertThrows(IllegalArgumentException.class, () -> new ToolChoice.Auto(List.of(" ")));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ToolChoice.Required(Collections.singletonList(null)));
        assertThrows(IllegalArgumentException.class, () -> new ToolChoice.None(List.of("")));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ToolChoice.Specific("a", Collections.singletonList(null)));
    }

    @Test
    void validatesUnknownAndConflictingToolChoices() {
        var available = List.of("b", "a");
        ToolChoice.validateToolChoice(null, available);
        ToolChoice.validateToolChoice(new ToolChoice.Auto(List.of("a")), available);
        ToolChoice.validateToolChoice(new ToolChoice.None(List.of("a")), available);
        ToolChoice.validateToolChoice(new ToolChoice.Specific("a", List.of("a", "b")), available);
        // Calls without tool schemas skip available-tool membership checks (matching Python).
        ToolChoice.validateToolChoice(new ToolChoice.Specific("legacy_tool"), List.of());
        ToolChoice.validateToolChoice(new ToolChoice.Specific("legacy_tool"), null);
        ToolChoice.validateToolChoice(new ToolChoice.Auto(List.of("a")), List.of());
        ToolChoice.validateToolChoice(new ToolChoice.Auto(List.of("a")), null);
        ToolChoice.validateToolChoice(new ToolChoice.Required(List.of("a")), List.of());
        ToolChoice.validateToolChoice(new ToolChoice.None(List.of("a")), List.of());

        var unknown =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ToolChoice.validateToolChoice(
                                        new ToolChoice.Auto(List.of("a", "x")), available));
        assertTrue(unknown.getMessage().contains("'x'"));
        assertTrue(unknown.getMessage().contains("[a, b]"));

        assertThrows(
                IllegalArgumentException.class,
                () -> ToolChoice.validateToolChoice(new ToolChoice.None(List.of("x")), available));
        assertThrows(
                IllegalArgumentException.class,
                () -> ToolChoice.validateToolChoice(new ToolChoice.Specific("x"), available));

        var conflict =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ToolChoice.validateToolChoice(
                                        new ToolChoice.Specific("b", List.of("a")), available));
        assertTrue(conflict.getMessage().contains("'b'"));
        assertTrue(conflict.getMessage().contains("[a]"));

        // Self-contradictory Specific/allowedTools still fails even when availableTools is empty.
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ToolChoice.validateToolChoice(
                                new ToolChoice.Specific("b", List.of("a")), List.of()));
    }

    @Test
    void validateAndFilterToolsPreservesOriginalSchemaOrderOrRetainsAll() {
        var schemas =
                List.of(
                        ToolSchema.builder().name("a").description("first").build(),
                        ToolSchema.builder().name("b").description("second").build(),
                        ToolSchema.builder().name("c").description("third").build());
        var choice = new ToolChoice.Auto(List.of("c", "a"));

        var filtered = ToolChoice.validateAndFilterTools(schemas, choice, true);
        assertEquals(List.of("a", "c"), filtered.stream().map(ToolSchema::getName).toList());

        var retained = ToolChoice.validateAndFilterTools(schemas, choice, false);
        assertEquals(List.of("a", "b", "c"), retained.stream().map(ToolSchema::getName).toList());

        assertNull(ToolChoice.validateAndFilterTools(null, choice, true));
        assertEquals(List.of(), ToolChoice.validateAndFilterTools(List.of(), choice, true));
    }
}
