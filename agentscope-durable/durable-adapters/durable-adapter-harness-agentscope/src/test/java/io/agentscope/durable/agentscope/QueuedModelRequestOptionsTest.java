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
package io.agentscope.durable.agentscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.util.JacksonJsonCodec;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class QueuedModelRequestOptionsTest {
    private static final ThreadKey THREAD =
            new ThreadKey(new SessionKey("tenant", "session"), "main");

    static Stream<ToolChoice> choices() {
        return Stream.of(
                new ToolChoice.Auto(),
                new ToolChoice.None(),
                new ToolChoice.Required(),
                new ToolChoice.Specific("lookup"),
                null);
    }

    @ParameterizedTest
    @MethodSource("choices")
    void queuePreservesGenerationAndToolChoiceWhileWorkerOwnsConnectionsAndExecution(
            ToolChoice choice) {
        var config = ExecutionConfig.MODEL_DEFAULTS;
        var options =
                GenerateOptions.builder()
                        .temperature(0.3)
                        .maxTokens(128)
                        .maxCompletionTokens(256)
                        .thinkingBudget(64)
                        .reasoningEffort("low")
                        .parallelToolCalls(false)
                        .responseFormat(ResponseFormat.jsonObject())
                        .additionalBodyParam("provider_option", Map.of("enabled", true))
                        .toolChoice(choice)
                        .executionConfig(config)
                        .apiKey("local-fixture-key")
                        .baseUrl("https://unused.invalid")
                        .endpointPath("/fixture")
                        .additionalHeader("X-Fixture", "local")
                        .additionalQueryParam("fixture", "local")
                        .build();
        var request =
                QueuedModelRequest.prepare(
                        THREAD,
                        "turn",
                        "call",
                        "fixture",
                        List.of(new UserMessage("Say hello.")),
                        List.of(),
                        options);
        for (var excluded :
                List.of(
                        "executionConfig",
                        "apiKey",
                        "baseUrl",
                        "endpointPath",
                        "additionalHeaders",
                        "additionalQueryParams")) {
            assertFalse(request.options().has(excluded), excluded);
        }
        var decoded = request.decodeOptions();
        assertEquals(choice, decoded.getToolChoice());
        assertEquals(0.3, decoded.getTemperature());
        assertEquals(128, decoded.getMaxTokens());
        assertEquals(256, decoded.getMaxCompletionTokens());
        assertEquals(64, decoded.getThinkingBudget());
        assertEquals("low", decoded.getReasoningEffort());
        assertEquals(false, decoded.getParallelToolCalls());
        assertEquals("json_object", decoded.getResponseFormat().getType());
        assertEquals(options.getAdditionalBodyParams(), decoded.getAdditionalBodyParams());
        assertNull(decoded.getExecutionConfig());
        assertNull(decoded.getApiKey());
        assertTrue(decoded.getAdditionalHeaders().isEmpty());
        assertSame(config, options.getExecutionConfig());
        assertSame(config.getRetryOn(), options.getExecutionConfig().getRetryOn());
        assertEquals("local-fixture-key", options.getApiKey());
    }

    @Test
    void customCodecCannotChangeThePreparedOptionsLayoutOrForwardWorkerOwnedFields() {
        var options =
                GenerateOptions.builder()
                        .temperature(0.3)
                        .maxTokens(128)
                        .toolChoice(new ToolChoice.Specific("lookup"))
                        .executionConfig(ExecutionConfig.MODEL_DEFAULTS)
                        .apiKey("local-fixture-key")
                        .baseUrl("https://unused.invalid")
                        .endpointPath("/fixture")
                        .additionalHeader("X-Fixture", "local")
                        .additionalQueryParam("fixture", "local")
                        .build();
        var expected =
                QueuedModelRequest.prepare(
                        THREAD, "turn", "call", "fixture", List.of(), List.of(), options);
        var hash =
                AgentScopeExecutionHost.requestHash(
                        "fixture", "REASONING", List.of(), List.of(), options);
        var original = JsonUtils.getJsonCodec();
        var custom = new JacksonJsonCodec();
        custom.getObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        QueuedModelRequest request;
        try {
            JsonUtils.setJsonCodec(custom);
            request =
                    QueuedModelRequest.prepare(
                            THREAD, "turn", "call", "fixture", List.of(), List.of(), options);
            assertEquals(expected.options(), request.options());
            assertFalse(request.options().has("api_key"));
            assertFalse(request.options().has("base_url"));
            assertFalse(request.options().has("additional_headers"));
            assertFalse(request.options().has("execution_config"));
            assertFalse(request.options().has("tool_choice"));
            assertEquals(
                    hash,
                    AgentScopeExecutionHost.requestHash(
                            "fixture", "REASONING", List.of(), List.of(), options));
        } finally {
            JsonUtils.setJsonCodec(original);
        }
        var decoded = request.decodeOptions();
        assertEquals(new ToolChoice.Specific("lookup"), decoded.getToolChoice());
        assertEquals(0.3, decoded.getTemperature());
        assertEquals(128, decoded.getMaxTokens());
        assertNull(decoded.getApiKey());
        assertNull(decoded.getBaseUrl());
        assertNull(decoded.getEndpointPath());
        assertTrue(decoded.getAdditionalHeaders().isEmpty());
        assertTrue(decoded.getAdditionalQueryParams().isEmpty());
        assertNull(decoded.getExecutionConfig());
    }

    @Test
    void supportedRequestsKeepTheirExistingIdentityAndGenerationChangesStillMatter() {
        var input = UserMessage.builder().id("input-1").textContent("Say hello.").build();
        var options =
                GenerateOptions.builder()
                        .temperature(0.3)
                        .maxTokens(128)
                        .executionConfig(ExecutionConfig.builder().maxAttempts(3).build())
                        .build();
        var hash =
                AgentScopeExecutionHost.requestHash(
                        "fixture", "REASONING", List.of(input), List.of(), options);
        // Captured from main before this fix; do not recompute it with the implementation under
        // test.
        assertEquals("fd6eb1bed4b0d087b51080848545e388c4287b5c7723d6509d22ad730003300c", hash);
        var changed =
                GenerateOptions.mergeOptions(
                        GenerateOptions.builder().temperature(0.7).build(), options);
        assertNotEquals(
                hash,
                AgentScopeExecutionHost.requestHash(
                        "fixture", "REASONING", List.of(input), List.of(), changed));
        var deadline =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder().timeout(Duration.ofSeconds(30)).build())
                        .build();
        assertNotEquals(
                hash,
                AgentScopeExecutionHost.requestHash(
                        "fixture", "REASONING", List.of(input), List.of(), deadline));
    }
}
