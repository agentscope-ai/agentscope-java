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
package io.agentscope.core.agent.accumulator;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.ToolUseBlock;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for ToolCallsAccumulator.
 */
@DisplayName("ToolCallsAccumulator Tests")
class ToolCallsAccumulatorTest {

    private ToolCallsAccumulator accumulator;

    @BeforeEach
    void setUp() {
        accumulator = new ToolCallsAccumulator();
    }

    @Test
    void generatedIdsBelongToIndividualCalls() {
        ToolUseBlock first = ToolUseBlock.builder().name("first").build();
        accumulator.add(first);
        String streamedId = accumulator.getAccumulatedToolCall(null).getId();
        accumulator.add(ToolUseBlock.builder().name("second").build());

        List<ToolUseBlock> calls = accumulator.buildAllToolCalls();
        assertEquals(streamedId, calls.get(0).getId());
        assertNotEquals(streamedId, calls.get(1).getId());

        accumulator.reset();
        accumulator.add(first);
        assertNotEquals(streamedId, accumulator.buildAllToolCalls().get(0).getId());
    }

    @Test
    @DisplayName("Should accumulate metadata from tool call chunks")
    void testAccumulateMetadata() {
        // First chunk with thoughtSignature
        byte[] signature = "test-thought-signature".getBytes();
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(ToolUseBlock.METADATA_THOUGHT_SIGNATURE, signature);

        ToolUseBlock chunk1 =
                ToolUseBlock.builder().id("call_1").name("get_weather").metadata(metadata).build();

        // Second chunk with arguments (no metadata)
        Map<String, Object> args = new HashMap<>();
        args.put("city", "Tokyo");

        ToolUseBlock chunk2 =
                ToolUseBlock.builder().id("call_1").name("get_weather").input(args).build();

        // Accumulate both chunks
        accumulator.add(chunk1);
        accumulator.add(chunk2);

        // Build and verify
        List<ToolUseBlock> result = accumulator.buildAllToolCalls();

        assertEquals(1, result.size());
        ToolUseBlock toolCall = result.get(0);

        assertEquals("call_1", toolCall.getId());
        assertEquals("get_weather", toolCall.getName());
        assertEquals("Tokyo", toolCall.getInput().get("city"));

        // Verify metadata is preserved
        assertNotNull(toolCall.getMetadata());
        assertTrue(toolCall.getMetadata().containsKey(ToolUseBlock.METADATA_THOUGHT_SIGNATURE));
        assertArrayEquals(
                signature,
                (byte[]) toolCall.getMetadata().get(ToolUseBlock.METADATA_THOUGHT_SIGNATURE));
    }

    @Test
    @DisplayName("Should accumulate without metadata")
    void testAccumulateWithoutMetadata() {
        Map<String, Object> args = new HashMap<>();
        args.put("query", "test");

        ToolUseBlock chunk = ToolUseBlock.builder().id("call_2").name("search").input(args).build();

        accumulator.add(chunk);

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();

        assertEquals(1, result.size());
        ToolUseBlock toolCall = result.get(0);

        assertEquals("call_2", toolCall.getId());
        assertEquals("search", toolCall.getName());
        // Metadata should be empty (null metadata passed to builder)
        assertTrue(toolCall.getMetadata().isEmpty());
    }

    @Test
    @DisplayName("Should handle parallel tool calls with different metadata")
    void testParallelToolCallsWithMetadata() {
        // First tool call with metadata
        byte[] sig1 = "sig-1".getBytes();
        Map<String, Object> metadata1 = new HashMap<>();
        metadata1.put(ToolUseBlock.METADATA_THOUGHT_SIGNATURE, sig1);

        ToolUseBlock call1 =
                ToolUseBlock.builder()
                        .id("call_a")
                        .name("tool_a")
                        .input(Map.of("param", "value_a"))
                        .metadata(metadata1)
                        .build();

        // Second tool call without metadata
        ToolUseBlock call2 =
                ToolUseBlock.builder()
                        .id("call_b")
                        .name("tool_b")
                        .input(Map.of("param", "value_b"))
                        .build();

        accumulator.add(call1);
        accumulator.add(call2);

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();

        assertEquals(2, result.size());

        // First call should have metadata
        ToolUseBlock resultA =
                result.stream().filter(t -> "call_a".equals(t.getId())).findFirst().orElse(null);
        assertNotNull(resultA);
        assertTrue(resultA.getMetadata().containsKey(ToolUseBlock.METADATA_THOUGHT_SIGNATURE));

        // Second call should not have metadata
        ToolUseBlock resultB =
                result.stream().filter(t -> "call_b".equals(t.getId())).findFirst().orElse(null);
        assertNotNull(resultB);
        assertTrue(resultB.getMetadata().isEmpty());
    }

    @Test
    @DisplayName("Should save raw content to content field in build()")
    void testBuildSavesRawContentToContentField() {
        // Simulate streaming chunks with raw content
        ToolUseBlock chunk1 =
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("get_weather")
                        .content("{\"city\":")
                        .build();

        ToolUseBlock chunk2 =
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("__fragment__")
                        .content("\"Beijing\"}")
                        .build();

        accumulator.add(chunk1);
        accumulator.add(chunk2);

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();

        assertEquals(1, result.size());
        ToolUseBlock toolCall = result.get(0);

        // Verify content field contains accumulated raw content
        assertEquals("{\"city\":\"Beijing\"}", toolCall.getContent());
        // Verify input was parsed from raw content
        assertEquals("Beijing", toolCall.getInput().get("city"));
    }

    @Test
    @DisplayName("Should get accumulated tool call by ID")
    void testGetAccumulatedToolCallById() {
        ToolUseBlock call1 =
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("weather")
                        .input(Map.of("city", "Tokyo"))
                        .build();

        ToolUseBlock call2 =
                ToolUseBlock.builder()
                        .id("call_2")
                        .name("calculator")
                        .input(Map.of("expr", "1+1"))
                        .build();

        accumulator.add(call1);
        accumulator.add(call2);

        // Get by specific ID
        ToolUseBlock result1 = accumulator.getAccumulatedToolCall("call_1");
        assertNotNull(result1);
        assertEquals("call_1", result1.getId());
        assertEquals("weather", result1.getName());
        assertEquals("Tokyo", result1.getInput().get("city"));

        ToolUseBlock result2 = accumulator.getAccumulatedToolCall("call_2");
        assertNotNull(result2);
        assertEquals("call_2", result2.getId());
        assertEquals("calculator", result2.getName());
    }

    @Test
    @DisplayName("Should fallback to lastToolCallKey when ID is null or empty")
    void testGetAccumulatedToolCallFallbackToLastKey() {
        ToolUseBlock call =
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("weather")
                        .input(Map.of("city", "Tokyo"))
                        .build();

        accumulator.add(call);

        // Get with null ID should fallback to last key
        ToolUseBlock resultNull = accumulator.getAccumulatedToolCall(null);
        assertNotNull(resultNull);
        assertEquals("call_1", resultNull.getId());

        // Get with empty ID should fallback to last key
        ToolUseBlock resultEmpty = accumulator.getAccumulatedToolCall("");
        assertNotNull(resultEmpty);
        assertEquals("call_1", resultEmpty.getId());
    }

    @Test
    @DisplayName("Should return null when no tool calls accumulated")
    void testGetAccumulatedToolCallReturnsNullWhenEmpty() {
        ToolUseBlock result = accumulator.getAccumulatedToolCall("nonexistent");
        assertNull(result);

        ToolUseBlock resultNull = accumulator.getAccumulatedToolCall(null);
        assertNull(resultNull);
    }

    @Test
    @DisplayName("Should get all accumulated tool calls")
    void testGetAllAccumulatedToolCalls() {
        ToolUseBlock call1 =
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("weather")
                        .input(Map.of("city", "Tokyo"))
                        .build();

        ToolUseBlock call2 =
                ToolUseBlock.builder()
                        .id("call_2")
                        .name("calculator")
                        .input(Map.of("expr", "1+1"))
                        .build();

        accumulator.add(call1);
        accumulator.add(call2);

        List<ToolUseBlock> result = accumulator.getAllAccumulatedToolCalls();

        assertEquals(2, result.size());
        assertTrue(result.stream().anyMatch(t -> "call_1".equals(t.getId())));
        assertTrue(result.stream().anyMatch(t -> "call_2".equals(t.getId())));
    }

    @Test
    @DisplayName("Should accumulate multiple parallel tool calls with streaming chunks")
    void testMultipleParallelToolCallsWithStreamingChunks() {
        // Simulate interleaved streaming chunks for two parallel tool calls
        ToolUseBlock chunk1a =
                ToolUseBlock.builder().id("call_1").name("weather").content("{\"city\":").build();

        ToolUseBlock chunk2a =
                ToolUseBlock.builder()
                        .id("call_2")
                        .name("calculator")
                        .content("{\"expr\":")
                        .build();

        ToolUseBlock chunk1b =
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("__fragment__")
                        .content("\"Beijing\"}")
                        .build();

        ToolUseBlock chunk2b =
                ToolUseBlock.builder()
                        .id("call_2")
                        .name("__fragment__")
                        .content("\"1+1\"}")
                        .build();

        // Add chunks in interleaved order
        accumulator.add(chunk1a);
        accumulator.add(chunk2a);
        accumulator.add(chunk1b);
        accumulator.add(chunk2b);

        // Verify both tool calls are accumulated correctly
        ToolUseBlock result1 = accumulator.getAccumulatedToolCall("call_1");
        assertNotNull(result1);
        assertEquals("weather", result1.getName());
        assertEquals("{\"city\":\"Beijing\"}", result1.getContent());
        assertEquals("Beijing", result1.getInput().get("city"));

        ToolUseBlock result2 = accumulator.getAccumulatedToolCall("call_2");
        assertNotNull(result2);
        assertEquals("calculator", result2.getName());
        assertEquals("{\"expr\":\"1+1\"}", result2.getContent());
        assertEquals("1+1", result2.getInput().get("expr"));

        // Verify getAllAccumulatedToolCalls returns both
        List<ToolUseBlock> allCalls = accumulator.getAllAccumulatedToolCalls();
        assertEquals(2, allCalls.size());
    }

    @Test
    @DisplayName("Should produce valid JSON content when streaming is interrupted mid-arguments")
    void testInterruptedStreamingProducesValidJsonContent() {
        // Simulate streaming that gets interrupted mid-arguments:
        // Model was outputting {"query": "hello wor... but got cut off
        ToolUseBlock chunk1 =
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("search")
                        .content("{\"query\": \"hello wor")
                        .build();

        accumulator.add(chunk1);

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());

        ToolUseBlock toolCall = result.get(0);
        // Content should fall back to "{}" since the raw content is invalid JSON
        assertEquals("{}", toolCall.getContent());
        // Input should be empty since parsing failed
        assertTrue(toolCall.getInput().isEmpty());
    }

    @Test
    @DisplayName("Should serialize parsed input as content when no argument fragments arrived")
    void testInputOnlyCompleteBlockSerializesInputAsContent() {
        // A provider that emits the complete tool call in one chunk without streamed argument
        // fragments (content unset, parsed input only). Fabricating "{}" here would mask the
        // intact input for every content-first consumer (required-parameter validation,
        // request builders, compaction).
        Map<String, Object> input = new HashMap<>();
        input.put("query", "beijing");
        accumulator.add(ToolUseBlock.builder().id("call_1").name("search").input(input).build());

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());

        ToolUseBlock built = result.get(0);
        assertTrue(
                built.getContent() != null && built.getContent().contains("beijing"),
                "content: " + built.getContent());
        assertEquals(input, built.getInput());
    }

    @Test
    @DisplayName("Should fall back to empty-object content when input cannot be serialized")
    void testUnserializableInputFallsBackToEmptyObjectContent() {
        // A serialization failure must never propagate out of the accumulator and fail the
        // reply stream: fall back to "{}" (the resolveToolCallArgsJson recovery) while the
        // input map remains available to a call that passes schema validation (a
        // required-parameter tool is rejected by validation before execution).
        Map<String, Object> input = new HashMap<>();
        input.put("query", "beijing");
        input.put("bad", new Object());
        accumulator.add(ToolUseBlock.builder().id("call_1").name("search").input(input).build());

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());

        ToolUseBlock built = result.get(0);
        assertEquals("{}", built.getContent());
        assertEquals(input, built.getInput());
    }

    @Test
    @DisplayName("Should keep truncated input-only calls with complete args executable")
    void testTruncatedInputOnlyBlockWithArgsIsNotMalformed() {
        // An output-limit stop after the parsed input already arrived complete: the arguments
        // are whole, so the call must stay executable — truncation alone is not malformation.
        Map<String, Object> input = new HashMap<>();
        input.put("query", "beijing");
        accumulator.add(ToolUseBlock.builder().id("call_1").name("search").input(input).build());

        ToolUseBlock built = accumulator.buildAllToolCalls(true).get(0);

        assertFalse(built.hasMalformedArguments());
        assertTrue(
                built.getContent() != null && built.getContent().contains("beijing"),
                "content: " + built.getContent());
    }

    @Test
    @DisplayName("Should mark argument-less input-only start malformed when truncated")
    void testTruncatedInputOnlyBlockWithoutArgsIsMalformed() {
        // Without fragments or parsed arguments, an output-limit stop cannot establish that
        // the empty tool-call start was a complete no-arg call.
        accumulator.add(ToolUseBlock.builder().id("call_1").name("search").build());

        ToolUseBlock built = accumulator.buildAllToolCalls(true).get(0);

        assertTrue(built.hasMalformedArguments());
    }

    @Test
    @DisplayName("Should keep a true no-argument call unmarked")
    void testNoArgInputOnlyBlockStaysUnmarked() {
        // The other cell of the matrix: no fragments and no arguments on a completed stream
        // is a legitimate no-arg call — "{}" content, no malformed marker.
        accumulator.add(ToolUseBlock.builder().id("call_1").name("search").build());

        ToolUseBlock built = accumulator.buildAllToolCalls().get(0);

        assertFalse(built.hasMalformedArguments());
        assertEquals("{}", built.getContent());
    }

    @Test
    @DisplayName("Should produce valid JSON content when multiple chunks are interrupted")
    void testInterruptedMultiChunkStreamingProducesValidJsonContent() {
        // First chunk starts the arguments
        ToolUseBlock chunk1 =
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("get_weather")
                        .content("{\"city\":")
                        .build();

        // Second chunk is a partial value — streaming interrupted here
        ToolUseBlock chunk2 =
                ToolUseBlock.builder().id("call_1").name("__fragment__").content("\"Bei").build();

        accumulator.add(chunk1);
        accumulator.add(chunk2);

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());

        ToolUseBlock toolCall = result.get(0);
        assertEquals("{}", toolCall.getContent());
        assertTrue(toolCall.getInput().isEmpty());
    }

    @Test
    @DisplayName("Should handle non-object JSON content like arrays or null")
    void testNonObjectJsonContentFallsBackToEmpty() {
        ToolUseBlock chunk =
                ToolUseBlock.builder().id("call_1").name("tool").content("[1, 2, 3]").build();

        accumulator.add(chunk);

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());
        // Arrays are not valid JSON objects for tool call arguments
        assertEquals("{}", result.get(0).getContent());
    }

    @Test
    @DisplayName("Should preserve valid content even when input was populated via merge")
    void testValidContentPreservedWithMergedInput() {
        // First chunk: input populated via parsed args
        Map<String, Object> args = new HashMap<>();
        args.put("city", "Tokyo");
        ToolUseBlock chunk1 =
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("weather")
                        .input(args)
                        .content("{\"city\": \"Tokyo\"}")
                        .build();

        accumulator.add(chunk1);

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());

        ToolUseBlock toolCall = result.get(0);
        // Valid JSON content should be preserved
        assertEquals("{\"city\": \"Tokyo\"}", toolCall.getContent());
        assertEquals("Tokyo", toolCall.getInput().get("city"));
    }

    @Test
    @DisplayName(
            "Should repair null input values from complete raw JSON (#768 HTML streaming case)")
    void testRepairNullInputValuesFromCompleteRawContent() {
        // Early chunk: keys present but values null (partial/early parse of incomplete JSON)
        Map<String, Object> partialArgs = new HashMap<>();
        partialArgs.put("file_path", null);
        partialArgs.put("content", null);

        String html =
                "<html>\n  <body class=\"main\">\n    <p>Hello \"world\"</p>\n  </body>\n</html>";
        String completeJson =
                "{\"file_path\":\"index.html\",\"content\":"
                        + io.agentscope.core.util.JsonUtils.getJsonCodec().toJson(html)
                        + "}";

        ToolUseBlock chunk1 =
                ToolUseBlock.builder()
                        .id("call_html")
                        .name("write_text_file")
                        .input(partialArgs)
                        .content(completeJson)
                        .build();

        accumulator.add(chunk1);

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());
        ToolUseBlock toolCall = result.get(0);

        assertEquals("index.html", toolCall.getInput().get("file_path"));
        assertEquals(html, toolCall.getInput().get("content"));
    }

    @Test
    @DisplayName("Should not let null input from later chunks overwrite earlier non-null values")
    void testNullInputDoesNotOverwriteNonNullArgs() {
        Map<String, Object> goodArgs = new HashMap<>();
        goodArgs.put("file_path", "a.md");
        goodArgs.put("content", "hello");

        Map<String, Object> nullArgs = new HashMap<>();
        nullArgs.put("file_path", null);
        nullArgs.put("content", null);

        accumulator.add(
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("write_text_file")
                        .input(goodArgs)
                        .content("{\"file_path\":\"a.md\",\"content\":\"hello\"}")
                        .build());
        accumulator.add(
                ToolUseBlock.builder().id("call_1").name("__fragment__").input(nullArgs).build());

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());
        assertEquals("a.md", result.get(0).getInput().get("file_path"));
        assertEquals("hello", result.get(0).getInput().get("content"));
    }

    @Test
    @DisplayName("Empty continuation name must not clobber a captured real name")
    void testEmptyContinuationNameDoesNotOverwriteRealName() {
        accumulator.add(
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("run_query")
                        .content("{\"q\": \"se")
                        .build());
        // OpenAI-style continuation deltas commonly carry an empty-string name
        accumulator.add(
                ToolUseBlock.builder().id("call_1").name("").content("lect * from t\"}").build());

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());
        assertEquals(
                "run_query",
                result.get(0).getName(),
                "an empty continuation name must not overwrite the captured name");
    }

    @Test
    @DisplayName("Id-less empty-name chunk attaches to the pending call, not a new builder")
    void testIdlessEmptyNameChunkReusesPendingCallKey() {
        accumulator.add(
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("run_query")
                        .content("{\"q\": \"se")
                        .build());
        // No id, empty name: must be treated as a fragment of call_1 (via
        // lastToolCallKey), not as a fresh "name:" builder
        accumulator.add(ToolUseBlock.builder().name("").content("lect * from t\"}").build());

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(
                1,
                result.size(),
                "an empty-name chunk without id is a continuation of the pending call");
        assertEquals("run_query", result.get(0).getName());
        assertEquals(
                "{\"q\": \"select * from t\"}",
                result.get(0).getContent(),
                "the continuation content must merge into the pending call");
    }

    @Test
    @DisplayName("Should mark truncated raw arguments as malformed")
    void testInterruptedStreamingMarksMalformedArguments() {
        accumulator.add(
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("write_text_file")
                        .content("{\"file_path\": \"src/Main.ja")
                        .build());

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());
        ToolUseBlock toolCall = result.get(0);

        assertEquals("{}", toolCall.getContent());
        assertTrue(
                toolCall.hasMalformedArguments(),
                "truncated arguments must carry the malformed marker");
        assertTrue(
                Boolean.TRUE.equals(
                        toolCall.getMetadata().get(ToolUseBlock.METADATA_MALFORMED_ARGUMENTS)));
    }

    @Test
    @DisplayName("Should not mark complete raw arguments as malformed")
    void testCompleteArgumentsNotMarkedMalformed() {
        accumulator.add(
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("write_text_file")
                        .content("{\"file_path\": \"a.md\"}")
                        .build());

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());
        assertFalse(result.get(0).hasMalformedArguments());
    }

    @Test
    @DisplayName("Should not mark calls whose arguments arrive only via input merge")
    void testInputOnlyChunksNotMarkedMalformed() {
        accumulator.add(
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("weather")
                        .input(Map.of("city", "Tokyo"))
                        .build());

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());
        assertFalse(result.get(0).hasMalformedArguments());
    }

    @Test
    @DisplayName("Should keep prior metadata when marking malformed arguments")
    void testExistingMetadataPreservedWhenMarkingMalformed() {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(ToolUseBlock.METADATA_THOUGHT_SIGNATURE, "sig".getBytes());

        accumulator.add(
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("tool")
                        .metadata(metadata)
                        .content("{\"partial\":")
                        .build());

        List<ToolUseBlock> result = accumulator.buildAllToolCalls();
        assertEquals(1, result.size());
        ToolUseBlock toolCall = result.get(0);

        assertTrue(toolCall.hasMalformedArguments());
        assertArrayEquals(
                "sig".getBytes(),
                (byte[]) toolCall.getMetadata().get(ToolUseBlock.METADATA_THOUGHT_SIGNATURE));
    }

    @Test
    @DisplayName("getToolCallIdentity resolves parallel calls across placeholders and partial JSON")
    void testGetToolCallIdentityExplicitParallelCalls() {
        accumulator.add(
                ToolUseBlock.builder().id("call_1").name("weather").content("{\"city\":").build());
        accumulator.add(
                ToolUseBlock.builder()
                        .id("call_2")
                        .name("calculator")
                        .content("{\"expr\":")
                        .build());
        accumulator.add(
                ToolUseBlock.builder().id("call_1").name("__fragment__").content("\"Bei").build());
        accumulator.add(ToolUseBlock.builder().id("call_2").name("").content("\"1+").build());

        ToolCallsAccumulator.ToolCallIdentity first = accumulator.getToolCallIdentity("call_1");
        ToolCallsAccumulator.ToolCallIdentity second = accumulator.getToolCallIdentity("call_2");
        assertNotNull(first);
        assertEquals("call_1", first.id());
        assertEquals("weather", first.name());
        assertNotNull(second);
        assertEquals("call_2", second.id());
        assertEquals("calculator", second.name());

        // Identity lookups must not disturb later finalization of the same builders.
        accumulator.add(
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("__fragment__")
                        .content("jing\"}")
                        .build());
        accumulator.add(
                ToolUseBlock.builder().id("call_2").name("__fragment__").content("1\"}").build());
        List<ToolUseBlock> finals = accumulator.buildAllToolCalls();
        assertEquals(2, finals.size());
        assertEquals("{\"city\":\"Beijing\"}", finals.get(0).getContent());
        assertEquals("{\"expr\":\"1+1\"}", finals.get(1).getContent());
        assertFalse(finals.get(0).hasMalformedArguments());
        assertFalse(finals.get(1).hasMalformedArguments());
    }

    @Test
    @DisplayName("getToolCallIdentity returns null on an empty accumulator")
    void testGetToolCallIdentityReturnsNullWhenEmpty() {
        assertNull(accumulator.getToolCallIdentity(null));
        assertNull(accumulator.getToolCallIdentity(""));
        assertNull(accumulator.getToolCallIdentity("nonexistent"));
    }

    @Test
    @DisplayName("getToolCallIdentity falls back to the last tool call for null or empty IDs")
    void testGetToolCallIdentityFallbackToLastKey() {
        accumulator.add(
                ToolUseBlock.builder()
                        .id("call_1")
                        .name("weather")
                        .content("{\"city\":\"Tokyo\"}")
                        .build());

        ToolCallsAccumulator.ToolCallIdentity byNull = accumulator.getToolCallIdentity(null);
        assertNotNull(byNull);
        assertEquals("call_1", byNull.id());
        assertEquals("weather", byNull.name());

        ToolCallsAccumulator.ToolCallIdentity byEmpty = accumulator.getToolCallIdentity("");
        assertNotNull(byEmpty);
        assertEquals("call_1", byEmpty.id());
        assertEquals("weather", byEmpty.name());
    }

    @Test
    @DisplayName("getToolCallIdentity generates one stable ID and resolves it after last key moves")
    void testGetToolCallIdentityMissingIdStableAcrossCallsAndReset() {
        accumulator.add(ToolUseBlock.builder().name("first").content("{\"a\":").build());

        ToolCallsAccumulator.ToolCallIdentity first = accumulator.getToolCallIdentity(null);
        assertNotNull(first);
        assertNotNull(first.id());
        assertTrue(first.id().startsWith("tool_call_"));
        assertEquals("first", first.name());
        assertEquals(first.id(), accumulator.getAccumulatedToolCall(null).getId());

        accumulator.add(ToolUseBlock.builder().name("second").content("{\"b\":").build());

        // lastToolCallKey now points at the second call; lookup by the generated ID still
        // resolves the first builder.
        ToolCallsAccumulator.ToolCallIdentity firstById =
                accumulator.getToolCallIdentity(first.id());
        assertNotNull(firstById);
        assertEquals(first.id(), firstById.id());
        assertEquals("first", firstById.name());

        ToolCallsAccumulator.ToolCallIdentity second = accumulator.getToolCallIdentity(null);
        assertNotNull(second);
        assertEquals("second", second.name());
        assertNotEquals(first.id(), second.id());

        List<ToolUseBlock> finals = accumulator.buildAllToolCalls();
        assertEquals(first.id(), finals.get(0).getId());
        assertEquals(second.id(), finals.get(1).getId());

        accumulator.reset();
        assertNull(accumulator.getToolCallIdentity(null));
        accumulator.add(ToolUseBlock.builder().name("first").content("{\"a\":1}").build());
        ToolCallsAccumulator.ToolCallIdentity afterReset = accumulator.getToolCallIdentity(null);
        assertNotNull(afterReset);
        assertNotEquals(first.id(), afterReset.id());
    }

    @Test
    @DisplayName("getToolCallIdentity keeps placeholder and empty continuation names hidden")
    void testGetToolCallIdentityPlaceholderNamesStayNull() {
        accumulator.add(
                ToolUseBlock.builder()
                        .id("call_p")
                        .name("__fragment__")
                        .content("{\"a\":")
                        .build());

        ToolCallsAccumulator.ToolCallIdentity before = accumulator.getToolCallIdentity("call_p");
        assertNotNull(before);
        assertEquals("call_p", before.id());
        assertNull(before.name());

        accumulator.add(ToolUseBlock.builder().id("call_p").name("").content("1").build());
        assertNull(accumulator.getToolCallIdentity("call_p").name());

        accumulator.add(ToolUseBlock.builder().id("call_p").name("search").content("}").build());
        ToolCallsAccumulator.ToolCallIdentity after = accumulator.getToolCallIdentity("call_p");
        assertNotNull(after);
        assertEquals("search", after.name());
    }

    @Test
    @DisplayName(
            "getToolCallIdentity works on incomplete JSON and leaves malformed detection intact")
    void testGetToolCallIdentityIndependentOfJsonParsing() throws Exception {
        accumulator.add(
                ToolUseBlock.builder()
                        .id("call_j")
                        .name("write_file")
                        .content("{\"path\":\"a")
                        .build());

        ToolCallsAccumulator.ToolCallIdentity identity = accumulator.getToolCallIdentity("call_j");
        assertNotNull(identity);
        assertEquals("call_j", identity.id());
        assertEquals("write_file", identity.name());

        // A build() on incomplete JSON would attempt parsing and record the parse exception in
        // parseFailure; the identity lookup must leave the builder's parse state untouched.
        Map<?, ?> builders = (Map<?, ?>) privateField(accumulator, "builders");
        assertEquals(1, builders.size());
        Object builder = builders.values().iterator().next();
        assertNull(
                privateField(builder, "parseFailure"),
                "identity lookup must not attempt JSON parsing");

        ToolUseBlock finalized = accumulator.buildAllToolCalls().get(0);
        assertTrue(finalized.hasMalformedArguments());
    }

    private static Object privateField(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
