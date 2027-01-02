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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.genai.types.Candidate;
import com.google.genai.types.CodeExecutionResult;
import com.google.genai.types.Content;
import com.google.genai.types.ExecutableCode;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.Language;
import com.google.genai.types.Outcome;
import com.google.genai.types.Part;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class GeminiCodeExecutionRoundTripTest {

    private final GeminiResponseParser parser = new GeminiResponseParser();
    private final GeminiMessageConverter converter = new GeminiMessageConverter();

    @Test
    void idlessCodeExecutionRetainsAnInternalIdWithoutInventingAProviderId() {
        List<ContentBlock> blocks = parse(code(null, "print(1)"), result(null, "1"));

        ToolUseBlock call = (ToolUseBlock) blocks.get(0);
        ToolResultBlock result = (ToolResultBlock) blocks.get(1);
        assertEquals(call.getId(), result.getId());
        assertTrue(!call.getId().isBlank());

        List<Part> replay = replay(blocks);
        assertPair(replay, 0, null, "print(1)", "1");
    }

    @Test
    void multipleIdlessPairsKeepSeparateInternalIdsAndOriginalProviderFields() {
        List<ContentBlock> blocks =
                parse(
                        code(null, "print(1)"),
                        result(null, "1"),
                        code(null, "print(2)"),
                        result(null, "2"));

        ToolUseBlock firstCall = (ToolUseBlock) blocks.get(0);
        ToolResultBlock firstResult = (ToolResultBlock) blocks.get(1);
        ToolUseBlock secondCall = (ToolUseBlock) blocks.get(2);
        ToolResultBlock secondResult = (ToolResultBlock) blocks.get(3);
        assertEquals(firstCall.getId(), firstResult.getId());
        assertEquals(secondCall.getId(), secondResult.getId());
        assertNotEquals(firstCall.getId(), secondCall.getId());

        List<Part> replay = replay(blocks);
        assertPair(replay, 0, null, "print(1)", "1");
        assertPair(replay, 2, null, "print(2)", "2");
    }

    @Test
    void explicitProviderIdIsReplayedUnchanged() {
        // A real provider ID may look like a synthetic internal ID.
        String providerId = "code_execution_123";
        List<ContentBlock> blocks = parse(code(providerId, "print(3)"), result(providerId, "3"));
        assertEquals(providerId, ((ToolUseBlock) blocks.get(0)).getId());
        assertEquals(providerId, ((ToolResultBlock) blocks.get(1)).getId());

        assertPair(replay(blocks), 0, providerId, "print(3)", "3");
    }

    @Test
    void legacyCodeExecutionBlocksWithoutTheNewMetadataKeepTheirExplicitId() {
        String id = "legacy-explicit-id";
        ToolUseBlock call =
                ToolUseBlock.builder()
                        .id(id)
                        .name("CODE_EXECUTION")
                        .input(Map.of("language", "PYTHON", "code", "print(4)"))
                        .metadata(
                                Map.of(
                                        ToolUseBlock.METADATA_SERVER_TOOL,
                                        true,
                                        GeminiResponseParser.METADATA_CODE_EXECUTION,
                                        true))
                        .build();
        ToolResultBlock result =
                ToolResultBlock.builder()
                        .id(id)
                        .name("CODE_EXECUTION")
                        .metadata(
                                Map.of(
                                        ToolResultBlock.METADATA_SERVER_TOOL,
                                        true,
                                        GeminiResponseParser.METADATA_CODE_EXECUTION,
                                        true,
                                        GeminiResponseParser.METADATA_CODE_EXECUTION_RESULT,
                                        result(id, "4")
                                                .codeExecutionResult()
                                                .orElseThrow()
                                                .toJson()))
                        .build();

        assertPair(replay(List.of(call, result)), 0, id, "print(4)", "4");
    }

    private static Part code(String id, String text) {
        ExecutableCode.Builder builder =
                ExecutableCode.builder().language(Language.Known.PYTHON).code(text);
        if (id != null) {
            builder.id(id);
        }
        return Part.builder().executableCode(builder.build()).build();
    }

    private static Part result(String id, String output) {
        CodeExecutionResult.Builder builder =
                CodeExecutionResult.builder().outcome(Outcome.Known.OUTCOME_OK).output(output);
        if (id != null) {
            builder.id(id);
        }
        return Part.builder().codeExecutionResult(builder.build()).build();
    }

    private List<ContentBlock> parse(Part... parts) {
        GenerateContentResponse response =
                GenerateContentResponse.builder()
                        .candidates(
                                List.of(
                                        Candidate.builder()
                                                .content(
                                                        Content.builder()
                                                                .role("model")
                                                                .parts(List.of(parts))
                                                                .build())
                                                .build()))
                        .build();
        return parser.parseResponse(response, Instant.now()).getContent();
    }

    private List<Part> replay(List<ContentBlock> blocks) {
        Msg assistant =
                Msg.builder().name("assistant").role(MsgRole.ASSISTANT).content(blocks).build();
        return converter.convertMessages(List.of(assistant)).get(0).parts().orElseThrow();
    }

    private static void assertPair(
            List<Part> parts, int index, String id, String code, String output) {
        ExecutableCode replayedCode = parts.get(index).executableCode().orElseThrow();
        CodeExecutionResult replayedResult =
                parts.get(index + 1).codeExecutionResult().orElseThrow();
        assertEquals(Optional.ofNullable(id), replayedCode.id());
        assertEquals(Optional.ofNullable(id), replayedResult.id());
        assertEquals(code, replayedCode.code().orElseThrow());
        assertEquals(Language.Known.PYTHON, replayedCode.language().orElseThrow().knownEnum());
        assertEquals(output, replayedResult.output().orElseThrow());
        assertEquals(Outcome.Known.OUTCOME_OK, replayedResult.outcome().orElseThrow().knownEnum());
    }
}
