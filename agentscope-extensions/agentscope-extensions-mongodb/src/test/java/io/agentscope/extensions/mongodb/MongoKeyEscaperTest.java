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
package io.agentscope.extensions.mongodb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Covers the escaping rules {@code MongoAgentStateStore} and {@code MongoBaseStore} rely on to store
 * caller-supplied map keys as MongoDB field names.
 */
class MongoKeyEscaperTest {

    private static Map<String, Object> mapOf(String key, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
    }

    private static String escapedKey(String key) {
        return MongoKeyEscaper.escape(mapOf(key, "v")).keySet().iterator().next();
    }

    private static String unescapedKey(String key) {
        return MongoKeyEscaper.unescape(mapOf(key, "v")).keySet().iterator().next();
    }

    @Test
    void testEscapeLeavesPlainKeyUnchanged() {
        Map<String, Object> input = mapOf("sessionId", "abc");

        Map<String, Object> escaped = MongoKeyEscaper.escape(input);

        assertEquals(Map.of("sessionId", "abc"), escaped);
        assertNotSame(input, escaped);
    }

    @Test
    void testEscapeHandlesEmptyMap() {
        assertEquals(Map.of(), MongoKeyEscaper.escape(new LinkedHashMap<>()));
        assertEquals(Map.of(), MongoKeyEscaper.unescape(new LinkedHashMap<>()));
    }

    @Test
    void testEscapeSharesLeafValuesWithInput() {
        Object leaf = new Object();

        Map<String, Object> escaped = MongoKeyEscaper.escape(mapOf("k", leaf));

        assertSame(leaf, escaped.get("k"));
    }

    @Test
    void testEscapeEncodesEachRestrictedCharacter() {
        assertEquals("\\E", escapedKey("."));
        assertEquals("\\$", escapedKey("$"));
        assertEquals("\\N", escapedKey("\0"));
        assertEquals("\\\\", escapedKey("\\"));
    }

    @Test
    void testEscapeEncodesRestrictedCharactersInsideLongerKeys() {
        assertEquals("user\\Eprofile\\Ename", escapedKey("user.profile.name"));
        assertEquals("a\\Eb", escapedKey("a.b"));
        assertEquals("\\$ref", escapedKey("$ref"));
        assertEquals("trail\\\\", escapedKey("trail\\"));
        assertEquals("mix\\Eof\\$all\\Nkinds\\\\", escapedKey("mix.of$all\0kinds\\"));
    }

    @Test
    void testEscapePreservesInsertionOrder() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("z.plain", 1);
        input.put("a$second", 2);
        input.put("m\\third", 3);

        List<String> escapedKeys = new ArrayList<>(MongoKeyEscaper.escape(input).keySet());

        assertEquals(List.of("z\\Eplain", "a\\$second", "m\\\\third"), escapedKeys);
    }

    @Test
    void testUnescapeIsIdentityForPlainTextKeys() {
        assertEquals("plainKey", unescapedKey("plainKey"));
        assertEquals(Map.of("a", 1, "b", 2), MongoKeyEscaper.unescape(Map.of("a", 1, "b", 2)));
    }

    @Test
    void testLiteralEscapeSequenceIsNotConfusedWithEscapedDot() {
        // The javadoc guarantee: a key literally containing \E is stored as \\E and restored to
        // \E, never read back as an escaped dot.
        assertEquals("\\E", escapedKey("."));
        assertEquals("\\\\E", escapedKey("\\E"));
        assertEquals(".", unescapedKey("\\E"));
        assertEquals("\\E", unescapedKey("\\\\E"));
    }

    @Test
    void testRoundTripRestoresAdversarialKeys() {
        List<String> keys =
                List.of(
                        "plain",
                        ".",
                        "..",
                        "$",
                        "$$",
                        "\0",
                        "\\",
                        "\\\\",
                        "\\E",
                        "\\$",
                        "\\N",
                        "a.b",
                        "$ref",
                        "nested.deep.key",
                        "trail\\",
                        "\\lead",
                        "a\0b",
                        "dot\\.literal",
                        "$.mixed\\",
                        "  spaced . key  ");

        for (String key : keys) {
            assertEquals(
                    key, unescapedKey(escapedKey(key)), "round trip failed for key <" + key + ">");
        }
    }

    @Test
    void testDistinctKeysDoNotCollapseIntoOneFieldName() {
        // The production failure mode this guards: two different state keys escaping to the same
        // MongoDB field name, so one silently overwrites the other on write.
        List<String> keys =
                List.of(".", "\\E", "$", "\\$", "\0", "\\N", "\\", "\\E.", "a.b", "a\\Eb", "$$x");
        Map<String, Object> input = new LinkedHashMap<>();
        for (String key : keys) {
            input.put(key, key);
        }

        Map<String, Object> escaped = MongoKeyEscaper.escape(input);

        assertEquals(keys.size(), escaped.size(), "distinct keys collapsed into one field name");
        assertEquals(input, MongoKeyEscaper.unescape(escaped));
    }

    @Test
    void testUnescapeKeepsUnknownEscapeSequence() {
        // Only reachable from data written before escaping existed; both characters survive.
        assertEquals("\\X", unescapedKey("\\X"));
        assertEquals("a\\qb", unescapedKey("a\\qb"));
        assertEquals("\\1.2", unescapedKey("\\1.2"));
    }

    @Test
    void testUnescapeKeepsTrailingBackslash() {
        assertEquals("abc\\", unescapedKey("abc\\"));
        assertEquals("\\", unescapedKey("\\"));
    }

    @Test
    void testEscapeRecursesIntoNestedMaps() {
        Map<String, Object> inner = mapOf("inner.key", "leaf");

        Map<String, Object> escaped = MongoKeyEscaper.escape(mapOf("outer.key", inner));

        assertEquals(Map.of("outer\\Ekey", Map.of("inner\\Ekey", "leaf")), escaped);
    }

    @Test
    void testEscapeRecursesIntoMapsInsideLists() {
        Map<String, Object> item = mapOf("list.item", 1);

        Map<String, Object> escaped = MongoKeyEscaper.escape(mapOf("top", List.of(item)));

        assertEquals(Map.of("top", List.of(Map.of("list\\Eitem", 1))), escaped);
    }

    @Test
    void testEscapeRecursesIntoNestedLists() {
        Map<String, Object> deep = mapOf("deep.key", "x");

        Map<String, Object> escaped = MongoKeyEscaper.escape(mapOf("k", List.of(List.of(deep))));

        assertEquals(Map.of("k", List.of(List.of(Map.of("deep\\Ekey", "x")))), escaped);
    }

    @Test
    void testEscapeLeavesNonMapListItemsUntouched() {
        Object leaf = new Object();
        List<Object> items = new ArrayList<>();
        items.add(leaf);
        items.add("text");
        items.add(42);

        Map<String, Object> escaped = MongoKeyEscaper.escape(mapOf("k", items));

        List<?> escapedItems = (List<?>) escaped.get("k");
        assertNotSame(items, escapedItems);
        assertSame(leaf, escapedItems.get(0));
        assertEquals("text", escapedItems.get(1));
        assertEquals(42, escapedItems.get(2));
    }

    @Test
    void testRoundTripRestoresNestedStructure() {
        Map<String, Object> inner = mapOf("inner.$key", "v");
        List<Object> list = new ArrayList<>();
        list.add(mapOf("list.dot", 1));
        list.add("plain string");
        list.add(42);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("top.plain", inner);
        input.put("$operator", list);
        input.put("no-special", true);

        assertEquals(input, MongoKeyEscaper.unescape(MongoKeyEscaper.escape(input)));
    }
}
