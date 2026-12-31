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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.state.ListHashUtil;
import io.agentscope.core.util.JsonCodec;
import io.agentscope.core.util.JsonUtils;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MsgTest {

    @Test
    void testBasicMsgCreation() {
        TextBlock textBlock = TextBlock.builder().text("Hello World").build();
        Msg msg = Msg.builder().name("user").role(MsgRole.USER).content(textBlock).build();

        assertEquals("user", msg.getName());
        assertEquals(MsgRole.USER, msg.getRole());
        assertEquals(textBlock, msg.getFirstContentBlock());
    }

    @Test
    void testBuilderWithTextBlock() {
        TextBlock textBlock = TextBlock.builder().text("Hello World").build();
        Msg msg = Msg.builder().name("user").role(MsgRole.USER).content(textBlock).build();

        assertTrue(msg.getFirstContentBlock() instanceof TextBlock);
        assertEquals("Hello World", ((TextBlock) msg.getFirstContentBlock()).getText());
    }

    @Test
    void testBuilderWithImageBlock() {
        URLSource urlSource = URLSource.builder().url("https://example.com/image.jpg").build();
        ImageBlock imageBlock = ImageBlock.builder().source(urlSource).build();
        Msg msg = Msg.builder().name("user").role(MsgRole.USER).content(imageBlock).build();

        assertTrue(msg.getFirstContentBlock() instanceof ImageBlock);
    }

    @Test
    void testBuilderWithAudioBlock() {
        Base64Source base64Source =
                Base64Source.builder().mediaType("audio/mp3").data("base64audiodata").build();
        AudioBlock audioBlock = AudioBlock.builder().source(base64Source).build();
        Msg msg = Msg.builder().name("user").role(MsgRole.USER).content(audioBlock).build();

        assertTrue(msg.getFirstContentBlock() instanceof AudioBlock);
    }

    @Test
    void testBuilderWithVideoBlock() {
        URLSource urlSource = URLSource.builder().url("https://example.com/video.mp4").build();
        VideoBlock videoBlock = VideoBlock.builder().source(urlSource).build();
        Msg msg = Msg.builder().name("user").role(MsgRole.USER).content(videoBlock).build();

        assertTrue(msg.getFirstContentBlock() instanceof VideoBlock);
    }

    @Test
    void testBuilderWithThinkingBlock() {
        ThinkingBlock thinkingBlock =
                ThinkingBlock.builder().thinking("Let me think about this...").build();
        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .role(MsgRole.ASSISTANT)
                        .content(thinkingBlock)
                        .build();

        assertTrue(msg.getFirstContentBlock() instanceof ThinkingBlock);
        assertEquals(
                "Let me think about this...",
                ((ThinkingBlock) msg.getFirstContentBlock()).getThinking());
    }

    @Test
    void testBuilderPattern() {
        // Test that builder methods can be chained
        TextBlock textBlock = TextBlock.builder().text("System message").build();
        Msg msg = Msg.builder().name("test").role(MsgRole.SYSTEM).content(textBlock).build();

        assertNotNull(msg);
        assertEquals("test", msg.getName());
        assertEquals(MsgRole.SYSTEM, msg.getRole());
        assertEquals("System message", ((TextBlock) msg.getFirstContentBlock()).getText());
    }

    @Test
    void testGetTextContentWithSingleTextBlock() {
        TextBlock textBlock = TextBlock.builder().text("Hello, world!").build();
        Msg msg = Msg.builder().name("user").role(MsgRole.USER).content(textBlock).build();

        assertEquals("Hello, world!", msg.getTextContent());
    }

    @Test
    void testGetTextContentWithMultipleTextBlocks() {
        TextBlock textBlock1 = TextBlock.builder().text("First line").build();
        TextBlock textBlock2 = TextBlock.builder().text("Second line").build();
        TextBlock textBlock3 = TextBlock.builder().text("Third line").build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .role(MsgRole.ASSISTANT)
                        .content(textBlock1, textBlock2, textBlock3)
                        .build();

        assertEquals("First line\nSecond line\nThird line", msg.getTextContent());
    }

    @Test
    void testGetTextContentWithMixedContentTypes() {
        URLSource urlSource = URLSource.builder().url("https://example.com/image.jpg").build();
        ImageBlock imageBlock = ImageBlock.builder().source(urlSource).build();
        TextBlock textBlock1 = TextBlock.builder().text("Here's an image for you:").build();
        TextBlock textBlock2 = TextBlock.builder().text("I hope you like it!").build();

        Msg msg =
                Msg.builder()
                        .name("multimodal-assistant")
                        .role(MsgRole.ASSISTANT)
                        .content(textBlock1, imageBlock, textBlock2)
                        .build();

        assertEquals("Here's an image for you:\nI hope you like it!", msg.getTextContent());
    }

    @Test
    void testGetTextContentWithNoTextBlocks() {
        URLSource urlSource = URLSource.builder().url("https://example.com/image.jpg").build();
        ImageBlock imageBlock = ImageBlock.builder().source(urlSource).build();

        Msg msg =
                Msg.builder().name("image-bot").role(MsgRole.ASSISTANT).content(imageBlock).build();

        assertEquals("", msg.getTextContent());
    }

    @Test
    void testGetTextContentWithEmptyMessage() {
        Msg msg = Msg.builder().name("empty-bot").role(MsgRole.ASSISTANT).build();

        assertEquals("", msg.getTextContent());
    }

    @Test
    void testGetTextContentWithToolBlocks() {
        ToolUseBlock toolUseBlock =
                ToolUseBlock.builder()
                        .id("tool-123")
                        .name("calculator")
                        .input(Map.of("x", 5, "y", 3))
                        .build();
        TextBlock textBlock = TextBlock.builder().text("I'll calculate that for you.").build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .role(MsgRole.ASSISTANT)
                        .content(textBlock, toolUseBlock)
                        .build();

        assertEquals("I'll calculate that for you.", msg.getTextContent());
    }

    @Test
    void testGetTextContentWithEmptyTextBlock() {
        TextBlock emptyTextBlock = TextBlock.builder().text("").build();
        TextBlock normalTextBlock = TextBlock.builder().text("Normal text").build();

        Msg msg =
                Msg.builder()
                        .name("assistant")
                        .role(MsgRole.ASSISTANT)
                        .content(emptyTextBlock, normalTextBlock)
                        .build();

        assertEquals("\nNormal text", msg.getTextContent());
    }

    @Test
    void testTextContentConvenienceMethod() {
        // Test the convenience method for setting text content directly
        Msg msg = Msg.builder().name("user").textContent("Hello World").build();

        assertEquals("user", msg.getName());
        assertEquals(MsgRole.USER, msg.getRole());
        assertEquals("Hello World", msg.getTextContent());
        assertTrue(msg.getFirstContentBlock() instanceof TextBlock);
        assertEquals("Hello World", ((TextBlock) msg.getFirstContentBlock()).getText());
    }

    @Test
    void messagesBuiltFromSeparateObjectsCompareEqual() {
        Msg first = message("m-user-1", "hello");
        Msg second = message("m-user-1", "hello");

        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
    }

    @Test
    void binaryMetadataIsComparedByContentRatherThanArrayIdentity() {
        byte[] signature = {1, 2, 3};
        Msg first = signedMessage(signature.clone());
        Msg second = signedMessage(signature.clone());

        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
    }

    @Test
    void binaryMetadataSurvivesBase64StringRoundTrip() {
        byte[] signature = {1, 2, 3};
        String base64Form = Base64.getEncoder().encodeToString(signature);

        // Jackson serialises byte[] as a Base64 String and deserialises it back as a String,
        // so a message rebuilt from storage carries a String where the original had a byte[].
        Msg withBytes = signedMessage(signature);
        Msg withString = signedMessageWithString(base64Form);

        assertEquals(withBytes, withString);
        assertEquals(withBytes.hashCode(), withString.hashCode());
    }

    @Test
    void binaryMetadataOnlyEqualsCanonicalBase64AndMatchesHash() {
        Msg binary = messageWithMetadata(new byte[] {1});
        Msg canonical = messageWithMetadata("AQ==");
        Msg unpadded = messageWithMetadata("AQ");
        Msg nonCanonicalPadBits = messageWithMetadata("AR==");
        Msg whitespacePadded = messageWithMetadata(" AQ== ");

        assertEquals(binary, canonical);
        assertEquals(canonical, binary);
        assertEquals(binary.hashCode(), canonical.hashCode());

        assertNotEquals(binary, unpadded);
        assertNotEquals(unpadded, binary);
        assertNotEquals(binary, nonCanonicalPadBits);
        assertNotEquals(binary, whitespacePadded);
        assertNotEquals(canonical, unpadded);
    }

    @Test
    void binaryMetadataRemainsDistinctFromBoxedArraysAndLists() {
        Msg binary = messageWithMetadata(new byte[] {1});
        Msg boxed = messageWithMetadata(new Byte[] {1});
        Msg ints = messageWithMetadata(new int[] {1});
        Msg list = messageWithMetadata(List.of((byte) 1));

        assertNotEquals(binary, boxed);
        assertNotEquals(boxed, binary);
        assertNotEquals(binary, ints);
        assertNotEquals(binary, list);
        assertNotEquals(list, binary);
    }

    @Test
    void emptyBinaryMetadataMatchesEmptyBase64String() {
        Msg emptyBytes = messageWithMetadata(new byte[0]);
        Msg emptyString = messageWithMetadata("");
        Msg emptyBoxed = messageWithMetadata(new Byte[0]);

        assertEquals(emptyBytes, emptyString);
        assertEquals(emptyString, emptyBytes);
        assertEquals(emptyBytes.hashCode(), emptyString.hashCode());
        assertNotEquals(emptyBytes, emptyBoxed);
    }

    @Test
    void nestedBinaryArraysRemainDistinctFromBoxedArrays() {
        Msg binary = messageWithMetadata(new byte[][] {new byte[] {1}});
        Msg boxed = messageWithMetadata(new Byte[][] {new Byte[] {1}});
        Msg objectArrayWithBytes = messageWithMetadata(new Object[] {new byte[] {1}});
        Msg objectArrayWithBase64 = messageWithMetadata(new Object[] {"AQ=="});

        assertNotEquals(binary, boxed);
        assertNotEquals(boxed, binary);
        assertEquals(objectArrayWithBytes, objectArrayWithBase64);
        assertEquals(objectArrayWithBytes.hashCode(), objectArrayWithBase64.hashCode());
    }

    @Test
    void binaryMetadataSurvivesJsonRoundTripAndHasMatches() {
        JsonCodec codec = JsonUtils.getJsonCodec();
        for (int length = 0; length < 4; length++) {
            byte[] payload = new byte[length];
            for (int i = 0; i < length; i++) {
                payload[i] = (byte) (i + 1);
            }
            Msg original = messageWithMetadata(payload);
            Msg restored = codec.fromJson(codec.toJson(original), Msg.class);
            Msg encoded = messageWithMetadata(Base64.getEncoder().encodeToString(payload));

            assertEquals(original, restored);
            assertEquals(restored, original);
            assertEquals(encoded, restored);
            assertEquals(restored, encoded);
            assertEquals(original.hashCode(), restored.hashCode());
            assertEquals(encoded.hashCode(), restored.hashCode());

            Set<Msg> seen = Set.of(original);
            assertTrue(seen.contains(restored));
            assertEquals(
                    ListHashUtil.computeHash(List.of(original)),
                    ListHashUtil.computeHash(List.of(restored)));
        }
    }

    @Test
    void thoughtSignatureSurvivesJsonRoundTrip() {
        JsonCodec codec = JsonUtils.getJsonCodec();
        Msg original = signedMessage(new byte[] {1});
        Msg restored = codec.fromJson(codec.toJson(original), Msg.class);

        assertEquals(original, restored);
        assertEquals(restored, original);
        assertEquals(original.hashCode(), restored.hashCode());
        assertEquals(
                ListHashUtil.computeHash(List.of(original)),
                ListHashUtil.computeHash(List.of(restored)));
    }

    @Test
    void tokenUsageTakesPartInEquality() {
        Msg withoutUsage = message("m-assistant-1", "hello");
        Msg withUsage =
                Msg.builder()
                        .id("m-assistant-1")
                        .timestamp("2026-05-08 14:00:00.000")
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("hello").build())
                        .usage(new ChatUsage(11, 7, 0.5))
                        .build();

        assertNotEquals(withoutUsage, withUsage);
    }

    private static Msg message(String id, String text) {
        return Msg.builder()
                .id(id)
                .timestamp("2026-05-08 14:00:00.000")
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static Msg messageWithMetadata(Object payload) {
        return Msg.builder()
                .id("m-meta-1")
                .timestamp("2026-05-08 14:00:00.000")
                .role(MsgRole.USER)
                .content(TextBlock.builder().text("sample").build())
                .metadata(Map.of("payload", payload))
                .build();
    }

    private static Msg signedMessage(byte[] signature) {
        return Msg.builder()
                .id("m-tool-1")
                .timestamp("2026-05-08 14:00:00.000")
                .role(MsgRole.ASSISTANT)
                .content(
                        ToolUseBlock.builder()
                                .id("call-1")
                                .name("search")
                                .input(Map.of("query", "weather"))
                                .metadata(
                                        Map.of(ToolUseBlock.METADATA_THOUGHT_SIGNATURE, signature))
                                .build())
                .build();
    }

    private static Msg signedMessageWithString(String signature) {
        return Msg.builder()
                .id("m-tool-1")
                .timestamp("2026-05-08 14:00:00.000")
                .role(MsgRole.ASSISTANT)
                .content(
                        ToolUseBlock.builder()
                                .id("call-1")
                                .name("search")
                                .input(Map.of("query", "weather"))
                                .metadata(
                                        Map.of(ToolUseBlock.METADATA_THOUGHT_SIGNATURE, signature))
                                .build())
                .build();
    }
}
