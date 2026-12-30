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
package io.agentscope.core.classifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class ClassifierContractsTest {
    private final ClassifierRequest request =
            new ClassifierRequest(
                    new ClassifierRequest.Text("example"), Map.of("q", new BinaryQuestion(null)));
    private final Map<String, BinaryAnswer> answers = Map.of("q", new BinaryAnswer(.7));

    @Test
    void usageDistinguishesMissingFromZeroAndSnapshotsMetadata() {
        var fields = new HashMap<String, Object>();
        fields.put("cachedTokens", null);
        var builder =
                ClassifierUsage.builder()
                        .inputTokens(120L)
                        .duration(Duration.ofMillis(45))
                        .metadata(fields);
        var usage = builder.build();
        var same = builder.build();
        fields.clear();
        assertEquals(120L, usage.inputTokens());
        assertNull(usage.outputTokens());
        assertEquals(Duration.ofMillis(45), usage.duration());
        assertEquals(Collections.singletonMap("cachedTokens", null), usage.metadata());
        assertThrows(UnsupportedOperationException.class, usage.metadata()::clear);
        assertEquals(same, usage);
        assertEquals(same.hashCode(), usage.hashCode());
        assertNotEquals(
                ClassifierUsage.builder().inputTokens(120L).duration(Duration.ofMillis(45)).build(),
                usage);
        assertTrue(usage.toString().contains("outputTokens=null"));
        var unknown = ClassifierUsage.of(null, null, null);
        assertNull(unknown.inputTokens());
        assertNull(unknown.duration());
        assertEquals(Map.of(), unknown.metadata());
        assertNotEquals(unknown, ClassifierUsage.of(0L, 0L, Duration.ZERO));
    }

    @Test
    void invalidUsageIdentifiesOffendingField() {
        assertTrue(
                assertThrows(
                                IllegalArgumentException.class,
                                () -> ClassifierUsage.of(-1L, null, null))
                        .getMessage()
                        .contains("inputTokens"));
        assertTrue(
                assertThrows(
                                IllegalArgumentException.class,
                                () -> ClassifierUsage.of(null, -1L, null))
                        .getMessage()
                        .contains("outputTokens"));
        assertTrue(
                assertThrows(
                                IllegalArgumentException.class,
                                () -> ClassifierUsage.of(null, null, Duration.ofNanos(-1)))
                        .getMessage()
                        .contains("duration"));
        assertTrue(
                assertThrows(
                                NullPointerException.class,
                                () -> ClassifierUsage.builder().metadata(null).build())
                        .getMessage()
                        .contains("metadata"));
        assertTrue(
                assertThrows(
                                NullPointerException.class,
                                () ->
                                        ClassifierUsage.builder()
                                                .metadata(Collections.singletonMap(null, 1))
                                                .build())
                        .getMessage()
                        .contains("metadata"));
    }

    @Test
    void responsePreservesDefaultsAndIdentity() {
        var plain = new ClassifierResponse(request, answers);
        assertNull(plain.model());
        assertNull(plain.usage());
        assertTrue(plain.metadata().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> plain.metadata().put("a", 1));
        var fields = new HashMap<String, Object>();
        fields.put("id", "abc");
        var usage = ClassifierUsage.of(Long.MAX_VALUE, 0L, Duration.ZERO);
        var response =
                ClassifierResponse.builder(request, answers)
                        .model("sample")
                        .usage(usage)
                        .metadata(fields)
                        .build();
        var other = new ClassifierResponse(request, answers, "sample", usage, fields);
        fields.clear();
        assertEquals(2, new HashSet<>(List.of(response, other)).size());
        assertEquals(answers, response.answers());
        assertEquals("sample", response.model());
        assertSame(usage, response.usage());
        assertEquals(Map.of("id", "abc"), response.metadata());
        assertThrows(UnsupportedOperationException.class, response.metadata()::clear);
        for (String detail : List.of("sample", "abc", "0.7", usage.toString())) {
            assertTrue(response.toString().contains(detail));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> ClassifierResponse.builder(request, answers).model(" \t").build());
        assertThrows(
                NullPointerException.class,
                () -> ClassifierResponse.builder(request, answers).metadata(null).build());
        assertThrows(
                NullPointerException.class,
                () ->
                        ClassifierResponse.builder(request, answers)
                                .metadata(Collections.singletonMap(null, 1))
                                .build());
    }

    @Test
    @SuppressWarnings("unchecked")
    void metadataSnapshotsNestedContainersAndKeepsUsageHashStable() {
        var innerMap = new LinkedHashMap<String, Object>();
        innerMap.put("depth", 1);
        innerMap.put("nothing", null);
        var details = new ArrayList<Object>();
        details.add(1);
        details.add(innerMap);
        var fields = new LinkedHashMap<String, Object>();
        fields.put("details", details);
        fields.put("cachedTokens", null);
        var customLeaf = new StringBuilder("opaque");
        fields.put("custom", customLeaf);

        var usage = ClassifierUsage.builder().inputTokens(5L).metadata(fields).build();
        int hash = usage.hashCode();
        var set = new HashSet<>(List.of(usage));

        details.add(2);
        innerMap.put("depth", 99);
        fields.clear();

        var snapList = (List<Object>) usage.metadata().get("details");
        assertEquals(2, snapList.size());
        assertEquals(1, snapList.get(0));
        var snapInner = (Map<String, Object>) snapList.get(1);
        assertEquals(1, snapInner.get("depth"));
        assertTrue(snapInner.containsKey("nothing"));
        assertNull(snapInner.get("nothing"));
        assertTrue(usage.metadata().containsKey("cachedTokens"));
        assertNull(usage.metadata().get("cachedTokens"));
        assertEquals(
                List.of("details", "cachedTokens", "custom"),
                List.copyOf(usage.metadata().keySet()));
        assertSame(customLeaf, usage.metadata().get("custom"));
        assertEquals(hash, usage.hashCode());
        assertTrue(set.contains(usage));

        assertThrows(UnsupportedOperationException.class, () -> usage.metadata().put("x", 1));
        assertThrows(UnsupportedOperationException.class, () -> snapList.add(3));
        assertThrows(UnsupportedOperationException.class, () -> snapInner.put("depth", 2));
        var expectedInner = new LinkedHashMap<String, Object>();
        expectedInner.put("depth", 1);
        expectedInner.put("nothing", null);
        var expectedFields = new LinkedHashMap<String, Object>();
        expectedFields.put("details", List.of(1, expectedInner));
        expectedFields.put("cachedTokens", null);
        expectedFields.put("custom", customLeaf);
        assertEquals(
                usage, ClassifierUsage.builder().inputTokens(5L).metadata(expectedFields).build());

        var responseFields = new LinkedHashMap<String, Object>();
        var responseNested = new ArrayList<>(List.of("a"));
        responseFields.put("list", responseNested);
        responseFields.put("nullValue", null);
        var response =
                ClassifierResponse.builder(request, answers).metadata(responseFields).build();
        var sameValues = new ClassifierResponse(request, answers, null, null, response.metadata());
        responseNested.add("b");
        responseFields.clear();
        var responseList = (List<Object>) response.metadata().get("list");
        assertEquals(List.of("a"), responseList);
        assertTrue(response.metadata().containsKey("nullValue"));
        assertThrows(UnsupportedOperationException.class, () -> responseList.add("c"));
        assertNotEquals(response, sameValues);
        assertEquals(2, new HashSet<>(List.of(response, sameValues)).size());
    }

    @Test
    void metadataRejectsCyclicContainersButAllowsSharedOnes() {
        var cyclicList = new ArrayList<Object>();
        cyclicList.add(cyclicList);
        assertThrows(
                IllegalArgumentException.class,
                () -> ClassifierUsage.builder().metadata(Map.of("loop", cyclicList)).build());
        var cyclicMap = new LinkedHashMap<String, Object>();
        cyclicMap.put("self", cyclicMap);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ClassifierResponse.builder(request, answers)
                                .metadata(Map.of("loop", cyclicMap))
                                .build());
        var indirect = new ArrayList<Object>();
        var outer = new LinkedHashMap<String, Object>();
        outer.put("list", indirect);
        indirect.add(outer);
        assertThrows(
                IllegalArgumentException.class,
                () -> ClassifierUsage.builder().metadata(outer).build());

        var shared = new ArrayList<>(List.of("x"));
        var usage = ClassifierUsage.builder().metadata(Map.of("a", shared, "b", shared)).build();
        shared.add("y");
        assertEquals(List.of("x"), usage.metadata().get("a"));
        assertSame(usage.metadata().get("a"), usage.metadata().get("b"));
    }

    @Test
    void responseReusesSnapshotsOfNestedSharedMapsAndLists() {
        var leaf = new ArrayList<>(List.of("x"));
        var branch = Map.of("left", leaf, "right", leaf, "distinct", new ArrayList<>(leaf));
        var response =
                ClassifierResponse.builder(request, answers)
                        .metadata(Map.of("branches", List.of(branch, branch)))
                        .build();
        leaf.clear();

        var branches = (List<?>) response.metadata().get("branches");
        assertSame(branches.get(0), branches.get(1));
        var snapshot = (Map<?, ?>) branches.get(0);
        assertSame(snapshot.get("left"), snapshot.get("right"));
        assertNotSame(snapshot.get("left"), snapshot.get("distinct"));
        assertEquals(List.of("x"), snapshot.get("left"));
    }

    @Test
    void contentValidatesBareImageMimeTokensForBothSources() {
        for (String mime :
                List.of(
                        "image/png",
                        "image/jpeg",
                        "image/webp",
                        "image/svg+xml",
                        "image/vnd.microsoft.icon",
                        "image/x-icon",
                        "IMAGE/PNG",
                        "Image/Avif")) {
            assertEquals(
                    1,
                    new ClassifierRequest.Content(List.of(data(new Base64Source(mime, "YQ=="))))
                            .blocks()
                            .size(),
                    mime);
            assertEquals(
                    1,
                    new ClassifierRequest.Content(
                                    List.of(data(new URLSource("https://example.com/img", mime))))
                            .blocks()
                            .size(),
                    mime);
        }
        for (String mime :
                List.of(
                        "image//png",
                        "image/png,foo",
                        "image/;base64",
                        "image/png;",
                        "image/png;base64",
                        "image/*",
                        "image/p*ng",
                        "image/p png",
                        "image/\tpng",
                        "image/p\u0000ng",
                        "image/png\u007f",
                        "image/png@",
                        "image/p=ng",
                        "image/图片",
                        "IMAGE/",
                        "İmage/png",
                        "ımage/png")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new ClassifierRequest.Content(
                                    List.of(data(new Base64Source(mime, "YQ==")))),
                    mime);
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new ClassifierRequest.Content(
                                    List.of(data(new URLSource("https://example.com/img", mime)))),
                    mime);
        }
    }

    @Test
    void contentPreservesOrderedTextAndImages() {
        var blocks =
                new ArrayList<ContentBlock>(
                        List.of(
                                TextBlock.builder().text("look").build(),
                                data(new Base64Source("IMAGE/webp", "abcd")),
                                data(new URLSource("https://example.com/a.jpg")),
                                data(new URLSource("http://example.com/b", "Image/PNG"))));
        var content = new ClassifierRequest.Content(blocks);
        assertEquals(blocks, content.blocks());
        blocks.clear();
        assertEquals(4, content.blocks().size());
        assertThrows(UnsupportedOperationException.class, content.blocks()::clear);
    }

    @Test
    void contentRejectsUnsupportedBlocksAndSources() {
        assertEquals(
                "blocks",
                assertThrows(NullPointerException.class, () -> new ClassifierRequest.Content(null))
                        .getMessage());
        assertThrows(
                NullPointerException.class,
                () -> new ClassifierRequest.Content(Collections.singletonList(null)));
        assertThrows(
                IllegalArgumentException.class, () -> new ClassifierRequest.Content(List.of()));
        var source = new Base64Source("image/png", "YQ==");
        for (ContentBlock block :
                List.of(
                        new ImageBlock(source),
                        new AudioBlock(source),
                        DocumentBlock.builder().source(source).build(),
                        ThinkingBlock.builder().thinking("thought").build(),
                        new ToolUseBlock("id", "name", Map.of()),
                        data(new Source()),
                        data(new Base64Source("audio/wav", "abc")),
                        data(new Base64Source(" ", "abc")),
                        data(new Base64Source("image/", "abc")),
                        data(new Base64Source("image/ png", "abc")),
                        data(new Base64Source("image/png ", "abc")),
                        data(new Base64Source("image/png", " ")),
                        data(new URLSource("https://example.com", "video/mp4")),
                        data(new URLSource("https://example.com", "image/\tpng")),
                        data(new URLSource("https://example.com", "")))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new ClassifierRequest.Content(List.of(block)));
        }
        for (String url :
                List.of(
                        "file:///tmp/photo",
                        "ftp://example.com",
                        "https://user@example.com/img",
                        "http://@example.com",
                        "https:foo",
                        "https:///nohost",
                        " ",
                        "relative",
                        "https://a b")) {
            var error =
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> new ClassifierRequest.Content(List.of(data(new URLSource(url)))),
                            url);
            assertEquals(
                    "blocks must be text or image data (Base64 or HTTP(S) without userinfo)",
                    error.getMessage(),
                    url);
        }
    }

    @Test
    void customQuestionAndAnswerTravelAlongsideBuiltIns() {
        record Count(int value) implements ClassifierAnswer {}
        record CountQuestion(String instructions) implements ClassifierQuestion {
            @Override
            public boolean accepts(ClassifierAnswer answer) {
                return answer instanceof Count;
            }
        }
        var mixed =
                new ClassifierRequest(
                        request.state(),
                        Map.of(
                                "count",
                                new CountQuestion("How many?"),
                                "q",
                                new BinaryQuestion(null),
                                "topic",
                                new ChoiceQuestion(null, Map.of("fruit", "edible")),
                                "size",
                                ScoreQuestion.ofLabels(null, List.of("small", "large")),
                                "unknown",
                                new BinaryQuestion(null)));
        ClassifierModel model =
                input ->
                        Mono.fromSupplier(
                                () ->
                                        new ClassifierResponse(
                                                input,
                                                Map.of(
                                                        "count",
                                                        new Count(3),
                                                        "q",
                                                        new BinaryAnswer(.8),
                                                        "topic",
                                                        new ChoiceAnswer("fruit"),
                                                        "size",
                                                        new ScoreAnswer(1),
                                                        "unknown",
                                                        new RefusalAnswer())));
        StepVerifier.create(model.classify(mixed))
                .assertNext(
                        response -> assertEquals(3, response.answer("count", Count.class).value()))
                .verifyComplete();
    }

    private static DataBlock data(Source source) {
        return DataBlock.builder().source(source).build();
    }
}
