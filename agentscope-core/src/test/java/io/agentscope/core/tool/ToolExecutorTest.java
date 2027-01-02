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
package io.agentscope.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.CapabilitySurface;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolErrorMetadata;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.test.SampleTools;
import io.agentscope.core.tool.test.ToolTestUtils;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;

/**
 * Unit tests for ToolExecutor.
 *
 * <p>These tests verify execution paths that invoke the executor itself so regressions in
 * scheduling, ordering, timeout handling, and error propagation are detected.
 */
@Tag("unit")
@DisplayName("ToolExecutor Unit Tests")
class ToolExecutorTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    private Toolkit toolkit;

    /**
     * Direct-execution tests bypass the agent {@code call()} entry, so the grant layer's
     * fail-closed semantics would deny every backend tool. Seed ALLOW_ALL explicitly.
     */
    private static RuntimeContext grantRc() {
        RuntimeContext rc = RuntimeContext.empty();
        rc.put(CapabilitySurface.class, CapabilitySurface.ALLOW_ALL);
        return rc;
    }

    @BeforeEach
    void setUp() {
        toolkit = new Toolkit();
        toolkit.registerTool(new SampleTools());
    }

    @Test
    @DisplayName("Should execute multiple tool calls in parallel via Toolkit")
    void shouldExecuteToolsInParallel() {
        Map<String, Object> addInput = Map.of("a", 10, "b", 20);
        Map<String, Object> concatInput = Map.of("str1", "Hello", "str2", "World");

        ToolUseBlock addCall =
                ToolUseBlock.builder()
                        .id("call-add")
                        .name("add")
                        .input(addInput)
                        .content(JsonUtils.getJsonCodec().toJson(addInput))
                        .build();
        ToolUseBlock concatCall =
                ToolUseBlock.builder()
                        .id("call-concat")
                        .name("concat")
                        .input(concatInput)
                        .content(JsonUtils.getJsonCodec().toJson(concatInput))
                        .build();

        List<ToolResultBlock> responses =
                toolkit.callTools(List.of(addCall, concatCall), null, null, grantRc())
                        .block(TIMEOUT);

        assertNotNull(responses, "Executor should return responses for tool calls");
        assertEquals(2, responses.size(), "All tool calls should be executed");

        Map<String, ToolResultBlock> responsesById =
                responses.stream()
                        .collect(Collectors.toMap(ToolResultBlock::getId, Function.identity()));

        ToolResultBlock addResponse = responsesById.get("call-add");
        ToolResultBlock concatResponse = responsesById.get("call-concat");

        assertNotNull(addResponse, "Add tool response should be present");
        assertEquals("30", extractFirstText(addResponse), "Add tool result mismatch");

        assertNotNull(concatResponse, "Concat tool response should be present");
        assertEquals(
                "\"HelloWorld\"", extractFirstText(concatResponse), "Concat tool result mismatch");
    }

    private static class VersionedTool extends ToolBase {
        private final String version;
        private final AtomicInteger calls = new AtomicInteger();

        VersionedTool(String name, String version, boolean safe) {
            super(
                    ToolBase.builder()
                            .name(name)
                            .description("Return version")
                            .inputSchema(Map.of("type", "object"))
                            .concurrencySafe(safe));
            this.version = version;
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            calls.incrementAndGet();
            return Mono.just(ToolResultBlock.text(version));
        }
    }

    private static ToolUseBlock call(String id, String name) {
        return ToolUseBlock.builder().id(id).name(name).content("{}").build();
    }

    @Test
    void parallelBatchResolvesRegistrationsOnEachSubscription() {
        toolkit.registerAgentTool(new VersionedTool("version", "original", true));
        var calls = List.of(call("one", "version"), call("two", "version"));
        var batch = toolkit.callTools(calls, null, null, grantRc());

        assertEquals(
                List.of("original", "original"),
                batch.block(TIMEOUT).stream().map(this::extractFirstText).toList());
        toolkit.replaceAgentTool(new VersionedTool("version", "replacement", false));
        assertEquals(
                List.of("replacement", "replacement"),
                batch.block(TIMEOUT).stream().map(this::extractFirstText).toList());
    }

    @Test
    void queuedCallUsesCurrentGroupMembership() {
        var original = new VersionedTool("version", "original", true);
        toolkit.registerAgentTool(original);
        toolkit.createToolGroup("selected", "Selected tools", true);
        toolkit.createToolGroup("other", "Other tools", true);
        toolkit.addToolToGroup("selected", "version");
        toolkit.addToolToGroup("other", "version");
        var rc = RuntimeContext.empty();
        rc.put(
                CapabilitySurface.class,
                new CapabilitySurface(null, Set.of("selected"), Set.of("first")));

        var results =
                runQueuedBatch(
                        List.of(call("one", "first"), call("two", "version")),
                        rc,
                        () -> toolkit.removeToolGroups(List.of("selected")));

        assertSame(original, toolkit.getTool("version"));
        assertNotFound(results.get(1), "two", "version");
        assertEquals(0, original.calls.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void queuedCallsDoNotRunRemovedOrReplacedRegistrations(boolean parallel) {
        toolkit = new Toolkit(ToolkitConfig.builder().parallel(parallel).build());
        var removed = new VersionedTool("removed", "removed", true);
        var original = new VersionedTool("version", "original", true);
        var replacement = new VersionedTool("version", "replacement", false);
        toolkit.registerAgentTool(removed);
        toolkit.registerAgentTool(original);
        toolkit.createToolGroup("temporary", "Temporary tools", true);
        toolkit.addToolToGroup("temporary", "removed");

        var results =
                runQueuedBatch(
                        List.of(
                                call("one", "first"),
                                call("two", "removed"),
                                call("three", "version")),
                        grantRc(),
                        () -> {
                            toolkit.removeToolGroups(List.of("temporary"));
                            toolkit.replaceAgentTool(replacement);
                        });

        assertNotFound(results.get(1), "two", "removed");
        assertNotFound(results.get(2), "three", "version");
        assertEquals(0, removed.calls.get());
        assertEquals(0, original.calls.get());
        assertEquals(0, replacement.calls.get());
    }

    private List<ToolResultBlock> runQueuedBatch(
            List<ToolUseBlock> calls, RuntimeContext rc, Runnable afterFirst) {
        // A non-concurrent first call finishes before the executor subscribes to the next chunk.
        toolkit.registerAgentTool(new VersionedTool("first", "done", false));
        var callback =
                new ToolExecutionCallback() {
                    @Override
                    public void onResult(ToolUseBlock call, ToolResultBlock result) {
                        if (call.getName().equals("first")) {
                            afterFirst.run();
                        }
                    }
                };
        var results =
                toolkit.callToolsWithCallback(calls, null, null, rc, null, callback).block(TIMEOUT);
        assertNotNull(results);
        assertEquals(calls.size(), results.size());
        assertEquals("done", extractFirstText(results.get(0)));
        return results;
    }

    private static void assertNotFound(ToolResultBlock result, String id, String name) {
        assertEquals(id, result.getId());
        assertEquals(name, result.getName());
        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals(ToolErrorMetadata.of(ToolErrorKind.NOT_FOUND, name), result.getMetadata());
    }

    @Test
    @DisplayName("Should execute input-only tool call when raw content is absent")
    void shouldExecuteInputOnlyToolCallWithoutContent() {
        ToolUseBlock addCall =
                ToolUseBlock.builder()
                        .id("call-input-only")
                        .name("add")
                        .input(Map.of("a", 10, "b", 20))
                        .build();

        ToolResultBlock response =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(addCall).build())
                        .block(TIMEOUT);

        assertNotNull(response, "Executor should return a response for input-only calls");
        assertEquals(
                "30",
                extractFirstText(response),
                "Schema validation must validate the parsed input when raw content is absent");
    }

    @Test
    @DisplayName("Should not execute malformed-argument calls through direct Toolkit paths")
    void shouldNotExecuteMalformedCallWithPartialInput() {
        // A truncated call carries merged input beside the malformed marker — the merged args
        // can even look complete; the executor must refuse the call like the agent loop
        // does, instead of executing it from that input.
        ToolUseBlock truncated =
                ToolUseBlock.builder()
                        .id("call-malformed")
                        .name("add")
                        .input(Map.of("a", 10, "b", 20))
                        .content("{}")
                        .metadata(Map.of(ToolUseBlock.METADATA_MALFORMED_ARGUMENTS, true))
                        .build();

        ToolResultBlock response =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(truncated).build())
                        .block(TIMEOUT);

        assertNotNull(response);
        assertEquals(
                ToolResultState.ERROR,
                response.getState(),
                "malformed calls must be refused, not executed from merged input: "
                        + extractFirstText(response));
        // The guard must be the rejecting layer here: "{}" content would also fail schema
        // validation (add's parameters are required), so the message pins which one fired.
        assertTrue(
                extractFirstText(response).contains("malformed"),
                "expected the malformed guard, got: " + extractFirstText(response));
        assertEquals(
                ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT, "add"),
                response.getMetadata());
    }

    @Test
    @DisplayName("Should not execute malformed calls with blank content through direct Toolkit")
    void shouldNotExecuteMalformedCallWithBlankContent() {
        // Marker with no usable content must resolve to "{}" (not fall back to the merged
        // input), keeping direct Toolkit paths aligned with the agent loop's refusal.
        ToolUseBlock truncated =
                ToolUseBlock.builder()
                        .id("call-malformed-blank")
                        .name("add")
                        .input(Map.of("a", 10, "b", 20))
                        .metadata(Map.of(ToolUseBlock.METADATA_MALFORMED_ARGUMENTS, true))
                        .build();

        ToolResultBlock response =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(truncated).build())
                        .block(TIMEOUT);

        assertNotNull(response);
        assertEquals(
                ToolResultState.ERROR,
                response.getState(),
                "malformed calls with blank content must not execute from merged input: "
                        + extractFirstText(response));
        assertTrue(
                extractFirstText(response).contains("malformed"),
                "expected the malformed guard, got: " + extractFirstText(response));
        assertEquals(
                ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT, "add"),
                response.getMetadata());
    }

    @Test
    @DisplayName("Should not execute malformed calls with valid content through direct Toolkit")
    void shouldNotExecuteMalformedCallWithValidContent() {
        // The merged input beside a malformed marker can coincidentally form a complete,
        // schema-valid object; execution must still be refused like the agent loop does,
        // instead of running a call whose raw arguments were truncated or corrupt.
        ToolUseBlock truncated =
                ToolUseBlock.builder()
                        .id("call-malformed-valid")
                        .name("add")
                        .input(Map.of("a", 10, "b", 20))
                        .content("{\"a\":10,\"b\":20}")
                        .metadata(Map.of(ToolUseBlock.METADATA_MALFORMED_ARGUMENTS, true))
                        .build();

        ToolResultBlock response =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(truncated).build())
                        .block(TIMEOUT);

        assertNotNull(response);
        assertEquals(
                ToolResultState.ERROR,
                response.getState(),
                "malformed calls must not execute even when the merged input looks complete:"
                        + " "
                        + extractFirstText(response));
    }

    @Test
    @DisplayName("Should wrap tool errors inside executor response")
    void shouldReturnErrorWhenToolThrows() {
        Map<String, Object> errorInput = Map.of("message", "test failure");
        ToolUseBlock errorCall =
                ToolUseBlock.builder()
                        .id("call-error")
                        .name("error_tool")
                        .input(errorInput)
                        .content(JsonUtils.getJsonCodec().toJson(errorInput))
                        .build();

        List<ToolResultBlock> responses =
                toolkit.callTools(List.of(errorCall), null, null, grantRc()).block(TIMEOUT);

        assertNotNull(responses, "Executor should return an error response");
        assertEquals(1, responses.size(), "Single failing call should yield one response");

        String content = extractFirstText(responses.get(0));
        assertEquals(
                "Error: Tool execution failed: Tool error: test failure",
                content,
                "Error message should be wrapped by executor");
    }

    @Test
    @DisplayName("Should convert empty tool publishers to error responses")
    void shouldReturnErrorWhenToolCompletesEmpty() {
        toolkit.registerTool(
                new AgentTool() {
                    @Override
                    public String getName() {
                        return "empty_tool";
                    }

                    @Override
                    public String getDescription() {
                        return "Tool that completes without a result";
                    }

                    @Override
                    public Map<String, Object> getParameters() {
                        return Map.of("type", "object", "properties", Map.of());
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        return Mono.empty();
                    }
                });

        Map<String, Object> emptyInput = Map.of();
        ToolUseBlock emptyCall =
                ToolUseBlock.builder()
                        .id("call-empty")
                        .name("empty_tool")
                        .input(emptyInput)
                        .content(JsonUtils.getJsonCodec().toJson(emptyInput))
                        .build();

        List<ToolResultBlock> responses =
                toolkit.callTools(List.of(emptyCall), null, null, grantRc()).block(TIMEOUT);

        assertNotNull(responses, "Executor should return an error response");
        assertEquals(1, responses.size(), "Empty completion should still yield one response");
        assertEquals("call-empty", responses.get(0).getId(), "Response should keep tool call id");
        assertEquals("empty_tool", responses.get(0).getName(), "Response should keep tool name");
        assertEquals(
                "Error: Tool execution failed: Tool completed without returning a result",
                extractFirstText(responses.get(0)));
    }

    @Test
    @DisplayName("Should return suspended result for external tools")
    void shouldReturnSuspendedResultForExternalTools() {
        toolkit.registerSchema(
                ToolSchema.builder()
                        .name("external_api")
                        .description("Execute API outside the agent runtime")
                        .parameters(
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of("endpoint", Map.of("type", "string"))))
                        .build());

        Map<String, Object> input = Map.of("endpoint", "/users");
        ToolUseBlock externalCall =
                ToolUseBlock.builder()
                        .id("call-external")
                        .name("external_api")
                        .input(input)
                        .content(JsonUtils.getJsonCodec().toJson(input))
                        .build();

        List<ToolResultBlock> responses =
                toolkit.callTools(List.of(externalCall), null, null, grantRc()).block(TIMEOUT);

        assertNotNull(responses, "Executor should return a suspended response");
        assertEquals(1, responses.size(), "Single external call should yield one response");

        ToolResultBlock response = responses.get(0);
        assertEquals("call-external", response.getId(), "Response should keep tool call id");
        assertEquals("external_api", response.getName(), "Response should keep tool name");
        assertTrue(response.isSuspended(), "External tool should surface as suspended");
        assertEquals(ToolResultState.SUSPENDED, response.getState());
        assertTrue(
                response.getOutput().isEmpty(),
                "External tool suspension must not fabricate output");
    }

    @Test
    @DisplayName("Should validate external tool input before suspension")
    void shouldValidateExternalToolInputBeforeSuspension() {
        toolkit.registerSchema(
                ToolSchema.builder()
                        .name("external_api")
                        .description("Execute API outside the agent runtime")
                        .parameters(
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of("endpoint", Map.of("type", "string")),
                                        "required",
                                        List.of("endpoint")))
                        .build());

        Map<String, Object> input = Map.of("endpoint", 42);
        ToolUseBlock invalidExternalCall =
                ToolUseBlock.builder()
                        .id("call-invalid-external")
                        .name("external_api")
                        .input(input)
                        .content(JsonUtils.getJsonCodec().toJson(input))
                        .build();

        List<ToolResultBlock> responses =
                toolkit.callTools(List.of(invalidExternalCall), null, null, grantRc())
                        .block(TIMEOUT);

        assertNotNull(responses, "Executor should return a validation response");
        assertEquals(1, responses.size(), "Single external call should yield one response");

        ToolResultBlock response = responses.get(0);
        assertEquals(
                "call-invalid-external", response.getId(), "Response should keep tool call id");
        assertEquals("external_api", response.getName(), "Response should keep tool name");
        assertTrue(!response.isSuspended(), "Invalid external input must not suspend");

        String errorText = extractFirstText(response);
        assertTrue(
                errorText.startsWith("Error: Parameter validation failed for tool 'external_api'"),
                "External tool should fail validation before suspension: " + errorText);
        assertEquals(
                ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT, "external_api"),
                response.getMetadata());
    }

    @Test
    @DisplayName("Should reject inactive grouped external tools before suspension")
    void shouldRejectInactiveGroupedExternalToolsBeforeSuspension() {
        toolkit.createToolGroup("inactiveExternal", "Inactive external tools", false);
        toolkit.registration()
                .agentTool(
                        new SchemaOnlyTool(
                                ToolSchema.builder()
                                        .name("external_inactive")
                                        .description("Inactive external API")
                                        .parameters(
                                                Map.of(
                                                        "type",
                                                        "object",
                                                        "properties",
                                                        Map.of(
                                                                "endpoint",
                                                                Map.of("type", "string"))))
                                        .build()))
                .group("inactiveExternal")
                .apply();

        Map<String, Object> input = Map.of("endpoint", "/users");
        ToolUseBlock externalCall =
                ToolUseBlock.builder()
                        .id("call-inactive-external")
                        .name("external_inactive")
                        .input(input)
                        .content(JsonUtils.getJsonCodec().toJson(input))
                        .build();

        List<ToolResultBlock> responses =
                toolkit.callTools(List.of(externalCall), null, null, grantRc()).block(TIMEOUT);

        assertNotNull(responses, "Executor should return an authorization response");
        assertEquals(1, responses.size(), "Single external call should yield one response");

        ToolResultBlock response = responses.get(0);
        assertEquals("call-inactive-external", response.getId(), "Response should keep call id");
        assertEquals("external_inactive", response.getName(), "Response should keep tool name");
        assertTrue(!response.isSuspended(), "Inactive external tool must not suspend");
        assertEquals(
                "Error: Unauthorized tool call: 'external_inactive' is not available",
                extractFirstText(response));
        assertEquals(
                ToolErrorMetadata.of(ToolErrorKind.PERMISSION_DENIED, "external_inactive"),
                response.getMetadata());
    }

    @Test
    @DisplayName("Should NOT specially handle InterruptedException in error path")
    void testToolErrorWithoutInterruptSpecialCase() {
        // Create a tool that throws RuntimeException with InterruptedException cause
        toolkit.registerTool(
                new AgentTool() {
                    @Override
                    public String getName() {
                        return "interrupted_tool";
                    }

                    @Override
                    public String getDescription() {
                        return "Tool that simulates interrupted error";
                    }

                    @Override
                    public Map<String, Object> getParameters() {
                        Map<String, Object> schema = new HashMap<>();
                        schema.put("type", "object");
                        schema.put("properties", new HashMap<>());
                        return schema;
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        return Mono.error(
                                new RuntimeException(
                                        "Execution error",
                                        new InterruptedException("Thread interrupted")));
                    }
                });

        Map<String, Object> emptyInput = Map.of();
        ToolUseBlock interruptedCall =
                ToolUseBlock.builder()
                        .id("call-interrupt")
                        .name("interrupted_tool")
                        .input(emptyInput)
                        .content(JsonUtils.getJsonCodec().toJson(emptyInput))
                        .build();

        List<ToolResultBlock> responses =
                toolkit.callTools(List.of(interruptedCall), null, null, grantRc()).block(TIMEOUT);

        assertNotNull(responses, "Should return error response");
        assertEquals(1, responses.size(), "Should have one response");

        String errorText = extractFirstText(responses.get(0));
        // Should be standard error format, not special interrupted result
        assertTrue(
                errorText.startsWith("Error:"), "Should use standard error format: " + errorText);
        assertTrue(
                errorText.contains("Tool execution failed")
                        || errorText.contains("Execution error"),
                "Should contain error message");
    }

    @Test
    @DisplayName("Should handle concurrent tool execution with errors")
    void testConcurrentToolExecutionWithErrors() {
        // Register a tool that sometimes fails (thread-safe counter)
        AtomicInteger callCount = new AtomicInteger(0);
        toolkit.registerTool(
                new AgentTool() {
                    @Override
                    public String getName() {
                        return "flaky_tool";
                    }

                    @Override
                    public String getDescription() {
                        return "Tool that fails on first call";
                    }

                    @Override
                    public Map<String, Object> getParameters() {
                        Map<String, Object> schema = new HashMap<>();
                        schema.put("type", "object");
                        schema.put("properties", new HashMap<>());
                        return schema;
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        int count = callCount.getAndIncrement();
                        if (count == 0) {
                            return Mono.error(new RuntimeException("First call failed"));
                        }
                        return Mono.just(
                                ToolResultBlock.of(
                                        TextBlock.builder()
                                                .text("Call " + count + " succeeded")
                                                .build()));
                    }
                });

        // Execute multiple calls in parallel
        Map<String, Object> emptyInput = Map.of();
        Map<String, Object> addInput = Map.of("a", 1, "b", 2);
        ToolUseBlock call1 =
                ToolUseBlock.builder()
                        .id("call-1")
                        .name("flaky_tool")
                        .input(emptyInput)
                        .content(JsonUtils.getJsonCodec().toJson(emptyInput))
                        .build();
        ToolUseBlock call2 =
                ToolUseBlock.builder()
                        .id("call-2")
                        .name("flaky_tool")
                        .input(emptyInput)
                        .content(JsonUtils.getJsonCodec().toJson(emptyInput))
                        .build();
        ToolUseBlock call3 =
                ToolUseBlock.builder()
                        .id("call-3")
                        .name("add")
                        .input(addInput)
                        .content(JsonUtils.getJsonCodec().toJson(addInput))
                        .build();

        List<ToolResultBlock> responses =
                toolkit.callTools(List.of(call1, call2, call3), null, null, grantRc())
                        .block(TIMEOUT);

        assertNotNull(responses, "Should return responses");
        assertEquals(3, responses.size(), "Should have three responses");

        // Count how many calls succeeded vs failed
        long errorCount =
                responses.stream().filter(r -> extractFirstText(r).startsWith("Error:")).count();
        long successCount =
                responses.stream()
                        .filter(
                                r ->
                                        extractFirstText(r).contains("succeeded")
                                                || extractFirstText(r).equals("3"))
                        .count();

        // Exactly one flaky_tool call should fail (the first one to execute)
        // and two should succeed (one flaky_tool + one add)
        assertEquals(1, errorCount, "Exactly one call should fail");
        assertEquals(2, successCount, "Exactly two calls should succeed");
    }

    @Test
    @DisplayName("Should apply preset parameters after explicit ToolCallParam input")
    void shouldApplyPresetParametersAfterExplicitInput() {
        class OverrideTool {
            @Tool(description = "Test preset precedence with explicit ToolCallParam input")
            public ToolResultBlock testOverride(
                    @ToolParam(name = "param1") String param1,
                    @ToolParam(name = "param2") String param2) {
                return ToolResultBlock.text(
                        String.format("param1: %s, param2: %s", param1, param2));
            }
        }

        toolkit.registration()
                .tool(new OverrideTool())
                .presetParameters(
                        Map.of(
                                "testOverride",
                                Map.of("param1", "preset_value1", "param2", "preset_value2")))
                .apply();

        Map<String, Object> explicitInput = Map.of("param1", "agent_value1");
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-override")
                        .name("testOverride")
                        .input(Map.of())
                        .content("{}")
                        .build();

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .input(explicitInput)
                                        .runtimeContext(grantRc())
                                        .build())
                        .block(TIMEOUT);

        assertNotNull(result, "Result should not be null");
        String resultText = extractFirstText(result);
        assertTrue(
                resultText.contains("param1: preset_value1"),
                "Preset value should override explicit ToolCallParam input");
        assertTrue(resultText.contains("param2: preset_value2"), "Preset value should be used");
    }

    @Test
    @DisplayName("Should use only preset parameters when both input sources are absent")
    void shouldUseOnlyPresetParametersWhenInputsAbsent() {
        class PresetOnlyTool {
            @Tool(description = "Test preset usage when no explicit inputs are present")
            public ToolResultBlock presetOnly(@ToolParam(name = "param1") String param1) {
                return ToolResultBlock.text("param1: " + param1);
            }
        }

        toolkit.registration()
                .tool(new PresetOnlyTool())
                .presetParameters(Map.of("presetOnly", Map.of("param1", "preset_value1")))
                .apply();

        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-preset-only")
                        .name("presetOnly")
                        .content("{}")
                        .build();

        ToolResultBlock result =
                toolkit.callTool(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(grantRc())
                                        .build())
                        .block(TIMEOUT);

        assertNotNull(result, "Result should not be null");
        assertEquals("param1: preset_value1", extractFirstText(result));
    }

    @Test
    @DisplayName("Should report not found when the backend registration is absent")
    void shouldNotExecuteWhenRegisteredMetadataIsAbsent() {
        AgentTool echoTool =
                new AgentTool() {
                    @Override
                    public String getName() {
                        return "metadata_gap_tool";
                    }

                    @Override
                    public String getDescription() {
                        return "Tool for simulating a metadata lookup gap";
                    }

                    @Override
                    public Map<String, Object> getParameters() {
                        return Map.of("type", "object", "properties", Map.of());
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        return Mono.just(
                                ToolResultBlock.text("value: " + param.getInput().get("value")));
                    }
                };

        ToolRegistry registryWithMetadataGap =
                new ToolRegistry() {
                    @Override
                    RegisteredToolFunction getRegisteredTool(String name) {
                        return null;
                    }
                };
        registryWithMetadataGap.registerTool(
                echoTool.getName(), echoTool, new RegisteredToolFunction(echoTool, null, null));
        ToolExecutor executor =
                new ToolExecutor(
                        toolkit,
                        registryWithMetadataGap,
                        new ToolGroupManager(),
                        ToolkitConfig.defaultConfig());
        Map<String, Object> input = Map.of("value", "caller_value");
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("call-metadata-gap")
                        .name(echoTool.getName())
                        .input(input)
                        .content(JsonUtils.getJsonCodec().toJson(input))
                        .build();

        ToolResultBlock result =
                executor.execute(
                                ToolCallParam.builder()
                                        .toolUseBlock(toolCall)
                                        .runtimeContext(grantRc())
                                        .build())
                        .block(TIMEOUT);

        assertNotNull(result, "Result should not be null");
        assertEquals(ToolResultState.ERROR, result.getState());
        assertEquals(
                ToolErrorMetadata.of(ToolErrorKind.NOT_FOUND, echoTool.getName()),
                result.getMetadata());
    }

    @Test
    @DisplayName("Should format all error messages consistently")
    void testErrorMessageFormat() {
        // Register various failing tools
        toolkit.registerTool(
                new AgentTool() {
                    @Override
                    public String getName() {
                        return "null_pointer_tool";
                    }

                    @Override
                    public String getDescription() {
                        return "Tool that throws NPE";
                    }

                    @Override
                    public Map<String, Object> getParameters() {
                        return Map.of("type", "object", "properties", new HashMap<>());
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        return Mono.error(new NullPointerException("Null value encountered"));
                    }
                });

        toolkit.registerTool(
                new AgentTool() {
                    @Override
                    public String getName() {
                        return "illegal_arg_tool";
                    }

                    @Override
                    public String getDescription() {
                        return "Tool that throws IllegalArgumentException";
                    }

                    @Override
                    public Map<String, Object> getParameters() {
                        return Map.of("type", "object", "properties", new HashMap<>());
                    }

                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        return Mono.error(
                                new IllegalArgumentException("Invalid argument provided"));
                    }
                });

        // Execute both tools
        Map<String, Object> emptyInput = Map.of();
        ToolUseBlock npeCall =
                ToolUseBlock.builder()
                        .id("npe")
                        .name("null_pointer_tool")
                        .input(emptyInput)
                        .content(JsonUtils.getJsonCodec().toJson(emptyInput))
                        .build();
        ToolUseBlock argCall =
                ToolUseBlock.builder()
                        .id("arg")
                        .name("illegal_arg_tool")
                        .input(emptyInput)
                        .content(JsonUtils.getJsonCodec().toJson(emptyInput))
                        .build();

        List<ToolResultBlock> responses =
                toolkit.callTools(List.of(npeCall, argCall), null, null, grantRc()).block(TIMEOUT);

        assertNotNull(responses, "Should return responses");
        assertEquals(2, responses.size(), "Should have two responses");

        // Both should follow same error format
        for (int i = 0; i < responses.size(); i++) {
            String errorText = extractFirstText(responses.get(i));
            assertTrue(
                    errorText.startsWith("Error:"),
                    "Error " + i + " should start with 'Error:': " + errorText);
            assertTrue(
                    errorText.contains("Tool execution failed")
                            || errorText.contains("encountered")
                            || errorText.contains("provided"),
                    "Error " + i + " should contain meaningful message: " + errorText);
        }
    }

    private String extractFirstText(ToolResultBlock response) {
        assertTrue(
                ToolTestUtils.isValidToolResultBlock(response),
                "Tool response should contain content");
        List<ContentBlock> outputs = response.getOutput();
        if (outputs.isEmpty()) return "";
        return ((TextBlock) outputs.get(0)).getText();
    }
}
