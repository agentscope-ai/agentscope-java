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
package io.agentscope.core.message;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.util.JacksonJsonCodec;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ValueEqualityTest {

    @Test
    void canonicalBinaryMetadataSurvivesDefaultJsonRoundTrip() {
        JacksonJsonCodec codec = new JacksonJsonCodec();
        for (byte[] bytes :
                List.of(
                        new byte[0],
                        new byte[] {1},
                        new byte[] {1, 2},
                        new byte[] {1, 2, 3},
                        new byte[] {-1, 0, 1, -2})) {
            Msg original = message(bytes);
            Msg restored = codec.fromJson(codec.toJson(original), Msg.class);
            Msg rebuilt = message(bytes.clone());
            assertEquals(
                    Base64.getEncoder().encodeToString(bytes),
                    restored.getMetadata().get("payload"));
            assertEquivalent(original, rebuilt);
            assertEquivalent(original, restored);
            assertEquivalent(restored, rebuilt);
            assertTrue(new HashSet<>(List.of(original)).contains(restored));
        }
    }

    @Test
    void unpaddedBase64IsNotTheCanonicalBinaryRepresentation() {
        byte[] bytes = {1};
        String canonical = Base64.getEncoder().encodeToString(bytes);
        String unpadded = Base64.getEncoder().withoutPadding().encodeToString(bytes);

        assertEquivalent(message(bytes), message(canonical));
        assertDistinct(message(bytes), message(unpadded));
        assertDistinct(message(canonical), message(unpadded));
    }

    @Test
    void noncanonicalPaddingBitsDoNotMakeDistinctStringsEquivalent() {
        byte[] bytes = {1};
        String canonical = Base64.getEncoder().encodeToString(bytes);
        // The decoder also accepts nonzero unused padding bits, but this is not the exact
        // canonical string emitted by the default serializer.
        String noncanonical = "AR==";
        assertEquals("AQ==", canonical);
        assertEquivalent(message(bytes), message(canonical));
        assertDistinct(message(bytes), message(noncanonical));
        assertDistinct(message(canonical), message(noncanonical));
    }

    @Test
    void primitiveBinaryIsDistinctFromNumericArraysAndLists() {
        byte[] bytes = {1};
        Byte[] boxed = {1};
        Object[] objects = {(byte) 1};
        assertDistinct(message(bytes), message(boxed));
        assertDistinct(message(bytes), message(objects));
        assertDistinct(message(bytes), message(List.of((byte) 1)));
        assertDistinct(message(boxed), message(List.of((byte) 1)));
        assertEquivalent(message(boxed), message(objects));
    }

    @Test
    void emptyBinaryDoesNotEqualEmptyNumericArray() {
        assertEquivalent(message(new byte[0]), message(""));
        assertDistinct(message(new byte[0]), message(new Byte[0]));
        assertDistinct(message(new byte[0]), message(new int[0]));
        assertDistinct(message(new byte[0]), message(List.of()));
    }

    @Test
    void nestedBinaryValuesHaveCoherentEqualityAndHash() {
        byte[] bytes = {1, 2};
        Msg original = message(Map.of("items", List.of(Map.of("binary", bytes))));
        Msg canonical = message(Map.of("items", List.of(Map.of("binary", "AQI="))));
        Msg noncanonical = message(Map.of("items", List.of(Map.of("binary", "AQI"))));
        JacksonJsonCodec codec = new JacksonJsonCodec();
        Msg restored = codec.fromJson(codec.toJson(original), Msg.class);

        assertEquivalent(original, canonical);
        assertEquivalent(original, restored);
        assertEquivalent(canonical, restored);
        assertDistinct(original, noncanonical);
    }

    @Test
    void preservesNonBinaryValueSemantics() {
        assertTrue(ValueEquality.equal(new int[] {1, 2}, new Integer[] {1, 2}));
        assertEquals(
                ValueEquality.hash(new int[] {1, 2}), ValueEquality.hash(new Integer[] {1, 2}));
        assertTrue(ValueEquality.equal(new String[] {"a", "b"}, new String[] {"a", "b"}));
        assertEquals(
                ValueEquality.hash(new String[] {"a", "b"}),
                ValueEquality.hash(new String[] {"a", "b"}));
        assertFalse(ValueEquality.equal(new int[] {1, 2}, List.of(1, 2)));
        assertFalse(ValueEquality.equal(new int[] {1, 2}, new int[] {2, 1}));
        assertEquivalent(
                message(Map.of("text", "plain", "ordered", List.of(1, 2))),
                message(Map.of("ordered", List.of(1, 2), "text", "plain")));
        assertDistinct(message("AQ=="), message("AQ"));
    }

    private static Msg message(Object payload) {
        return Msg.builder()
                .id("fixed-id")
                .timestamp("2026-05-08 14:00:00.000")
                .role(MsgRole.USER)
                .content(TextBlock.builder().text("sample").build())
                .metadata(Map.of("payload", payload))
                .build();
    }

    private static void assertEquivalent(Msg left, Msg right) {
        assertEquals(left, right);
        assertEquals(right, left);
        assertEquals(left.hashCode(), right.hashCode());
    }

    private static void assertDistinct(Msg left, Msg right) {
        assertNotEquals(left, right);
        assertNotEquals(right, left);
    }
}
